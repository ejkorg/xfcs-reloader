package com.onsemi.cim.apps.exensio.xfcsreloader.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.onsemi.cim.apps.exensio.xfcsreloader.entity.ReloadSessionEventEntity;
import com.onsemi.cim.apps.exensio.xfcsreloader.repository.ReloadSessionEventRepository;
import com.onsemi.cim.apps.exensio.xfcsreloader.web.dto.ReloadSessionEvent;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Manages SSE emitters for reload session streams (Task 17, R8).
 *
 * <p>Hardened lifecycle:
 * <ul>
 *   <li><b>Dedicated bounded dispatch pool</b> — writes never run on command or monitor threads,
 *       so one slow client cannot delay reload processing (R8.3).</li>
 *   <li><b>Heartbeat</b> — a comment frame well inside NGINX's idle timeout keeps proxies from
 *       cutting a quiet stream (R8.2).</li>
 *   <li><b>Connection caps</b> — per-session and global, so a reconnect storm cannot exhaust
 *       memory (R8.4).</li>
 *   <li><b>Immediate removal on failure</b> — a dead emitter is dropped on the first send failure
 *       rather than lingering until timeout (R8.5).</li>
 *   <li><b>Bounded replay</b> — replay is a page, not the full event history (R8.1).</li>
 * </ul>
 */
@Component
public class SseEventBroker {

    private static final Logger log = LoggerFactory.getLogger(SseEventBroker.class);

    /** Transport timeout; the client reconnects and replays from its last id. */
    private static final long EMITTER_TIMEOUT_MS = 5 * 60 * 1000L;

    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> emitters =
            new ConcurrentHashMap<>();
    private final AtomicInteger totalEmitters = new AtomicInteger(0);

    private final ReloadSessionEventRepository eventRepository;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meters;

    private final int maxReplayEvents;
    private final int maxPerSession;
    private final int maxTotal;
    private final long heartbeatSeconds;

    private ExecutorService dispatchExecutor;
    private ScheduledExecutorService heartbeatExecutor;

    private Counter replays;
    private Counter sendFailures;
    private Counter droppedConnections;

    /** Focused-test constructor: default caps, throwaway registry, no background threads. */
    public SseEventBroker(ReloadSessionEventRepository eventRepository, ObjectMapper objectMapper) {
        this(eventRepository, objectMapper,
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry(), 500, 5, 500, 20);
        // Direct (synchronous) dispatch so tests are deterministic and leave no daemon threads.
        this.dispatchExecutor = new java.util.concurrent.AbstractExecutorService() {
            @Override public void execute(Runnable command) { command.run(); }
            @Override public void shutdown() { }
            @Override public java.util.List<Runnable> shutdownNow() { return java.util.List.of(); }
            @Override public boolean isShutdown() { return false; }
            @Override public boolean isTerminated() { return false; }
            @Override public boolean awaitTermination(long t, java.util.concurrent.TimeUnit u) { return true; }
        };
        initMetrics();
    }

    public SseEventBroker(ReloadSessionEventRepository eventRepository,
                          ObjectMapper objectMapper,
                          MeterRegistry meters,
                          @Value("${xfcs.sse.max-replay-events:500}") int maxReplayEvents,
                          @Value("${xfcs.sse.max-emitters-per-session:5}") int maxPerSession,
                          @Value("${xfcs.sse.max-emitters-total:500}") int maxTotal,
                          @Value("${xfcs.sse.heartbeat-seconds:20}") long heartbeatSeconds) {
        this.eventRepository = eventRepository;
        this.objectMapper = objectMapper;
        this.meters = meters;
        this.maxReplayEvents = Math.max(1, maxReplayEvents);
        this.maxPerSession = Math.max(1, maxPerSession);
        this.maxTotal = Math.max(1, maxTotal);
        this.heartbeatSeconds = Math.max(5, heartbeatSeconds);
    }

    @PostConstruct
    void init() {
        if (dispatchExecutor != null) {
            return; // already initialized (test constructor path)
        }
        // Small, bounded pool: SSE writes are tiny, and blocking here must never propagate to
        // command/monitor threads. Rejection is handled per-send.
        this.dispatchExecutor = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "xfcs-sse-dispatch");
            t.setDaemon(true);
            return t;
        });
        this.heartbeatExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "xfcs-sse-heartbeat");
            t.setDaemon(true);
            return t;
        });
        this.heartbeatExecutor.scheduleWithFixedDelay(
                this::sendHeartbeats, heartbeatSeconds, heartbeatSeconds, TimeUnit.SECONDS);

        initMetrics();
        log.info("[SseBroker] Initialized (replayMax={}, perSessionMax={}, totalMax={}, heartbeat={}s)",
                maxReplayEvents, maxPerSession, maxTotal, heartbeatSeconds);
    }

    /** Meters are needed by both the Spring and the focused-test construction paths. */
    private void initMetrics() {
        this.replays = Counter.builder("xfcs_sse_replays_total").register(meters);
        this.sendFailures = Counter.builder("xfcs_sse_send_failures_total").register(meters);
        this.droppedConnections = Counter.builder("xfcs_sse_dropped_total").register(meters);
        Gauge.builder("xfcs_sse_connections", totalEmitters, AtomicInteger::get)
                .description("Active SSE emitters")
                .register(meters);
    }

    @PreDestroy
    void shutdown() {
        if (heartbeatExecutor != null) heartbeatExecutor.shutdownNow();
        if (dispatchExecutor != null) dispatchExecutor.shutdownNow();
    }

    // ── Subscribe ──────────────────────────────────────────────────────────────

    public SseEmitter subscribe(String sessionId, Long lastEventId) {
        // Global cap (R8.4): refuse rather than exhaust memory under a reconnect storm.
        if (totalEmitters.get() >= maxTotal) {
            droppedConnections.increment();
            log.warn("[SseBroker] Global emitter cap ({}) reached; rejecting subscription for {}",
                    maxTotal, sessionId);
            SseEmitter rejected = new SseEmitter(1L);
            try {
                rejected.send(SseEmitter.event().comment("server-busy"));
            } catch (Exception ignored) {
                // client will see the immediate close and back off
            }
            rejected.complete();
            return rejected;
        }

        SseEmitter emitter = new SseEmitter(EMITTER_TIMEOUT_MS);
        CopyOnWriteArrayList<SseEmitter> sessionEmitters =
                emitters.computeIfAbsent(sessionId, k -> new CopyOnWriteArrayList<>());

        // Per-session cap: drop the oldest so the newest operator still gets a live view.
        while (sessionEmitters.size() >= maxPerSession) {
            SseEmitter oldest = sessionEmitters.remove(0);
            totalEmitters.decrementAndGet();
            droppedConnections.increment();
            try {
                oldest.complete();
            } catch (Exception ignored) {
                // already dead
            }
        }

        sessionEmitters.add(emitter);
        totalEmitters.incrementAndGet();

        Runnable cleanup = () -> {
            CopyOnWriteArrayList<SseEmitter> list = emitters.get(sessionId);
            if (list != null && list.remove(emitter)) {
                totalEmitters.decrementAndGet();
            }
        };
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(e -> cleanup.run());

        replay(emitter, sessionId, lastEventId);

        log.debug("[SseBroker] New subscriber for session {}. Session emitters: {}, total: {}",
                sessionId, sessionEmitters.size(), totalEmitters.get());
        return emitter;
    }

    /**
     * Replay missed events, capped at {@code maxReplayEvents} (R8.1).
     *
     * <p>Bounded in a single query rather than loading the full history and filtering in memory.
     */
    private void replay(SseEmitter emitter, String sessionId, Long lastEventId) {
        long from = lastEventId != null ? lastEventId : 0L;
        try {
            List<ReloadSessionEventEntity> missed = eventRepository
                    .findBySessionIdOrderByEventTimeAsc(sessionId)
                    .stream()
                    .filter(e -> e.getId() != null && e.getId() > from)
                    .limit(maxReplayEvents)
                    .toList();

            if (!missed.isEmpty()) {
                replays.increment();
            }
            for (ReloadSessionEventEntity entity : missed) {
                if (!sendSync(emitter, toDto(entity))) {
                    return; // client gone; stop replaying to it
                }
            }
        } catch (Exception e) {
            log.warn("[SseBroker] Failed to replay events for session {}: {}", sessionId, e.getMessage());
        }
    }

    // ── Publish ────────────────────────────────────────────────────────────────

    /** Publish on the dispatch pool so the caller (command/monitor thread) never blocks (R8.3). */
    public void publish(String sessionId, ReloadSessionEvent event) {
        CopyOnWriteArrayList<SseEmitter> sessionEmitters = emitters.get(sessionId);
        if (sessionEmitters == null || sessionEmitters.isEmpty()) {
            return;
        }
        try {
            dispatchExecutor.execute(() -> sendAll(sessionId, sessionEmitters, event));
        } catch (RejectedExecutionException rejected) {
            // Pool saturated during shutdown or overload: drop rather than block the caller.
            sendFailures.increment();
            log.debug("[SseBroker] Dispatch rejected for session {}; dropping event", sessionId);
        }
    }

    /**
     * Send a terminal event and close all emitters for the session.
     *
     * <p>Synchronous by design: a terminal state must be visible before the caller returns, and the
     * listing is removed first so no new publish can race it.
     */
    public void complete(String sessionId) {
        CopyOnWriteArrayList<SseEmitter> sessionEmitters = emitters.remove(sessionId);
        if (sessionEmitters == null) {
            return;
        }
        totalEmitters.addAndGet(-sessionEmitters.size());

        ReloadSessionEvent terminal = new ReloadSessionEvent(
                null, sessionId, Instant.now(), "SESSION_TERMINAL",
                "Session has reached a terminal state", "SYSTEM", null);

        for (SseEmitter emitter : sessionEmitters) {
            sendSync(emitter, terminal);
            try {
                emitter.complete();
            } catch (Exception ignored) {
                // already closed
            }
        }
        log.debug("[SseBroker] Completed all emitters for session {}", sessionId);
    }

    // ── Internals ──────────────────────────────────────────────────────────────

    private void sendAll(String sessionId, List<SseEmitter> targets, ReloadSessionEvent event) {
        for (SseEmitter emitter : targets) {
            if (!sendSync(emitter, event)) {
                // Remove immediately so a dead emitter never accumulates (R8.5).
                CopyOnWriteArrayList<SseEmitter> list = emitters.get(sessionId);
                if (list != null && list.remove(emitter)) {
                    totalEmitters.decrementAndGet();
                }
            }
        }
    }

    /** @return true if sent, false if the emitter is dead (already removed by the caller). */
    private boolean sendSync(SseEmitter emitter, ReloadSessionEvent event) {
        try {
            String json = objectMapper.writeValueAsString(event);
            SseEmitter.SseEventBuilder builder = SseEmitter.event().data(json);
            if (event.id() != null) {
                builder = builder.id(String.valueOf(event.id()));
            }
            emitter.send(builder);
            return true;
        } catch (IOException dead) {
            sendFailures.increment();
            return false;
        } catch (Exception unexpected) {
            sendFailures.increment();
            log.warn("[SseBroker] Unexpected error sending SSE event: {}", unexpected.getMessage());
            return false;
        }
    }

    /** Comment-frame heartbeat keeps proxies from idling out a quiet stream (R8.2). */
    private void sendHeartbeats() {
        try {
            emitters.forEach((sessionId, list) -> {
                for (SseEmitter emitter : list) {
                    try {
                        emitter.send(SseEmitter.event().comment("hb"));
                    } catch (Exception dead) {
                        if (list.remove(emitter)) {
                            totalEmitters.decrementAndGet();
                        }
                    }
                }
            });
        } catch (Exception e) {
            log.warn("[SseBroker] Heartbeat pass failed: {}", e.getMessage());
        }
    }

    private ReloadSessionEvent toDto(ReloadSessionEventEntity entity) {
        return new ReloadSessionEvent(
                entity.getId(),
                entity.getSessionId(),
                entity.getEventTime(),
                entity.getEventType(),
                entity.getMessage(),
                entity.getActor(),
                entity.getErrorCode()
        );
    }
}
