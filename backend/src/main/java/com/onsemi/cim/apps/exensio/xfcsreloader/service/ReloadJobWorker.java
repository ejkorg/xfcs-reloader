package com.onsemi.cim.apps.exensio.xfcsreloader.service;

import com.onsemi.cim.apps.exensio.xfcsreloader.web.dto.ReloadRequest;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Drains the durable reload-job queue (Task 12, design AD-4).
 *
 * <p><strong>Disabled by default</strong> ({@code xfcs.job-worker-enabled=false}). The current
 * controller-driven dispatch stays authoritative until this path is verified against a real
 * database — enabling it is a deliberate, reversible cutover, not an implicit behavior change.
 *
 * <p>Staging runs <em>outside</em> any transaction (R6.1): the lease is committed first by
 * {@link ReloadJobService}, then file I/O happens with no DB connection held, then the outcome is
 * committed in a second short transaction.
 */
@Service
public class ReloadJobWorker {

    private static final Logger log = LoggerFactory.getLogger(ReloadJobWorker.class);

    private final ReloadJobService jobService;
    private final ReloadExecutionService executionService;
    private final ReloadSessionService sessionService;
    private final boolean enabled;
    private final long pollIntervalSeconds;

    private ScheduledExecutorService scheduler;
    private final AtomicBoolean running = new AtomicBoolean(false);

    public ReloadJobWorker(ReloadJobService jobService,
                           ReloadExecutionService executionService,
                           ReloadSessionService sessionService,
                           @Value("${xfcs.job-worker-enabled:false}") boolean enabled,
                           @Value("${xfcs.job-worker-poll-seconds:5}") long pollIntervalSeconds) {
        this.jobService = jobService;
        this.executionService = executionService;
        this.sessionService = sessionService;
        this.enabled = enabled;
        this.pollIntervalSeconds = Math.max(1, pollIntervalSeconds);
    }

    @PostConstruct
    public void init() {
        if (!enabled) {
            log.info("[JobWorker] Durable job worker disabled (xfcs.job-worker-enabled=false); "
                    + "controller-driven dispatch remains active.");
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "xfcs-job-worker");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(this::safeDrain, pollIntervalSeconds, pollIntervalSeconds, TimeUnit.SECONDS);
        log.info("[JobWorker] Durable job worker started as '{}' (poll={}s)",
                jobService.workerId(), pollIntervalSeconds);
    }

    @PreDestroy
    public void shutdown() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            log.info("[JobWorker] Durable job worker stopped.");
        }
    }

    /** One drain pass. Public so an admin endpoint or a test can trigger it deterministically. */
    public void drain() {
        ReloadJobService.LeasedJob job = jobService.claimNext();
        while (job != null) {
            try {
                // Recover the payload from the session record, then stage with NO transaction open.
                WorkPayload payload = sessionService.loadWorkPayload(job.sessionId());
                if (payload.files().isEmpty()) {
                    // Nothing to stage: fail the job rather than report a false success.
                    throw new IllegalStateException("Job payload empty for session " + job.sessionId());
                }
                executionService.processSession(job.sessionId(), payload.actor(), payload.files());
                jobService.markSucceeded(job.id());
            } catch (Exception e) {
                boolean retryable = ReloadJobService.isRetryable(e);
                log.warn("[JobWorker] Job {} (session {}) failed: {}", job.id(), job.sessionId(), e.getMessage(), e);
                jobService.markFailed(job.id(), e, retryable);
            }
            job = jobService.claimNext();
        }
    }

    private void safeDrain() {
        if (!running.compareAndSet(false, true)) {
            return; // previous run still in progress
        }
        try {
            drain();
        } catch (Exception e) {
            log.error("[JobWorker] Unexpected error draining job queue: {}", e.getMessage(), e);
        } finally {
            running.set(false);
        }
    }

    /** Payload recovered from the session's persisted details (actor + file selections). */
    public record WorkPayload(String actor, List<ReloadRequest.ReloadFileItem> files) {}
}
