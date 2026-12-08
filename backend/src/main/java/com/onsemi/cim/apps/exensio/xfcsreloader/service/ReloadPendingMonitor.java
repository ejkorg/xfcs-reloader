package com.onsemi.cim.apps.exensio.xfcsreloader.service;

import com.onsemi.cim.apps.exensio.xfcsreloader.config.XfcsProperties;
import com.onsemi.cim.apps.exensio.xfcsreloader.domain.FileState;
import com.onsemi.cim.apps.exensio.xfcsreloader.domain.SessionState;
import com.onsemi.cim.apps.exensio.xfcsreloader.domain.SessionStates;
import com.onsemi.cim.apps.exensio.xfcsreloader.domain.StateMachine;
import com.onsemi.cim.apps.exensio.xfcsreloader.entity.ReloadPendingFileEntity;
import com.onsemi.cim.apps.exensio.xfcsreloader.entity.ReloadSessionEntity;
import com.onsemi.cim.apps.exensio.xfcsreloader.entity.ReloadSessionEventEntity;
import com.onsemi.cim.apps.exensio.xfcsreloader.repository.ReloadPendingFileRepository;
import com.onsemi.cim.apps.exensio.xfcsreloader.repository.ReloadSessionEventRepository;
import com.onsemi.cim.apps.exensio.xfcsreloader.repository.ReloadSessionRepository;
import com.onsemi.cim.apps.exensio.xfcsreloader.web.dto.ReloadSessionEvent;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.onsemi.cim.apps.exensio.xfcsreloader.service.exensio.BatchLookupResult;
import com.onsemi.cim.apps.exensio.xfcsreloader.service.exensio.ExensioClient;
import com.onsemi.cim.apps.exensio.xfcsreloader.service.exensio.ExensioPgcKeyResolver;
import com.onsemi.cim.apps.exensio.xfcsreloader.config.ExensioProperties;
import java.io.IOException;
import java.nio.file.*;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Single authoritative component for all pending-file scanning, session finalization,
 * and stuck-session detection. Publishes every event to {@link SseEventBroker}.
 */
@Component
public class ReloadPendingMonitor {

    private static final Logger log = LoggerFactory.getLogger(ReloadPendingMonitor.class);

    private static final List<String> TERMINAL_STATUSES =
            List.of("completed", "failed", "partially_failed", "cancelled");

    /**
     * Grace period before the monitor finalizes a cancellation itself (Task 9). Long enough for a
     * running staging worker to reach a safe point and finalize first, so the two never fight.
     */
    private static final long CANCELLATION_GRACE_SECONDS = 120L;

    /**
     * Statuses that indicate a file has cleared ETL pre-processing and is awaiting
     * Exensio confirmation. Derived from {@link FileState} so the enum stays the single source of
     * truth for persisted values (includes the legacy {@code exensio_loading} alias).
     */
    static final Set<String> ETL_COMPLETE_STATUSES = Set.of(
            FileState.ETL_COMPLETE.code(),
            FileState.EXENSIO_LOADING.code());

    /**
     * Returns {@code true} when all files in the list have cleared ETL pre-processing —
     * i.e. none remain in {@code "pending"} or {@code "staging"} status.
     *
     * <p>An empty or null list returns {@code false}: the session either already
     * finished or has nothing to confirm.</p>
     *
     * @param sessionFiles files belonging to a single session
     * @return {@code true} iff the ETL fence is crossed for this session
     */
    static boolean isEtlFenceCrossed(List<ReloadPendingFileEntity> sessionFiles) {
        if (sessionFiles == null || sessionFiles.isEmpty()) return false;
        return sessionFiles.stream()
                .noneMatch(f -> "pending".equals(f.getFileStatus())
                             || "staging".equals(f.getFileStatus()));
    }

    private final ReloadSessionRepository sessionRepository;
    private final ReloadSessionEventRepository eventRepository;
    private final ReloadPendingFileRepository pendingFileRepository;
    private final SseEventBroker sseEventBroker;
    private final XfcsProperties xfcsProperties;
    private final EnvFolderResolver envFolderResolver;
    private final ScheduledExecutorService monitorExecutor;
    private final ExensioProperties exensioProperties;
    private final ExensioClient exensioClient;

    @Autowired(required = false)
    private PpLogQueryService ppLogQueryService;

    @Autowired(required = false)
    private ReloadSessionCompletionEmailService completionEmailService;

    /** Singleton scan lease (Task 14). Optional so focused tests can construct without Spring. */
    @Autowired(required = false)
    private SchedulerLockService schedulerLockService;

    /** Bounded due-page size for the steady-state scan (Task 14, R7.1). */
    @org.springframework.beans.factory.annotation.Value("${xfcs.pending-scan-batch-size:200}")
    private int pendingScanBatchSize = 200;

    /** Must exceed the scan interval so the lease does not expire mid-scan (Task 14). */
    @org.springframework.beans.factory.annotation.Value("${xfcs.pending-scan-lease-seconds:120}")
    private long pendingScanLeaseSeconds = 120;

    public ReloadPendingMonitor(ReloadSessionRepository sessionRepository,
                                ReloadSessionEventRepository eventRepository,
                                ReloadPendingFileRepository pendingFileRepository,
                                SseEventBroker sseEventBroker,
                                XfcsProperties xfcsProperties,
                                EnvFolderResolver envFolderResolver,
                                ExensioProperties exensioProperties,
                                ExensioClient exensioClient) {
        this.sessionRepository = sessionRepository;
        this.eventRepository = eventRepository;
        this.pendingFileRepository = pendingFileRepository;
        this.sseEventBroker = sseEventBroker;
        this.xfcsProperties = xfcsProperties;
        this.envFolderResolver = envFolderResolver;
        this.exensioProperties = exensioProperties;
        this.exensioClient = exensioClient;
        this.monitorExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "xfcs-pending-monitor");
            t.setDaemon(true);
            return t;
        });
    }

    @PostConstruct
    public void init() {
        log.info("[PendingMonitor] Initialized. Background scanning active.");
        cleanupOrphanedPendingFiles();

        long intervalSec = Math.max(1, xfcsProperties.getPendingMonitorIntervalSec());
        log.info("[PendingMonitor] Starting monitor loop with interval={}s", intervalSec);
        monitorExecutor.scheduleWithFixedDelay(this::safeScanPendingFiles, intervalSec, intervalSec, TimeUnit.SECONDS);
    }

    @PreDestroy
    public void shutdown() {
        try {
            monitorExecutor.shutdownNow();
            log.info("[PendingMonitor] Monitor loop stopped.");
        } catch (Exception ignored) {
        }
    }

    private void safeScanPendingFiles() {
        try {
            scanPendingFiles();
        } catch (Exception e) {
            log.error("[PendingMonitor] Unhandled error in monitor loop: {}", e.getMessage(), e);
        }
    }

    /**
     * On startup, remove pending file entries for sessions that are already terminal,
     * then re-trigger the Exensio batch lookup for any session whose ETL fence was
     * crossed before the restart (all remaining files are in {@code etl_complete} /
     * {@code exensio_loading} state).
     */
    private void cleanupOrphanedPendingFiles() {
        try {
            List<ReloadPendingFileEntity> allPending = pendingFileRepository.findAll();
            if (allPending.isEmpty()) return;

            // Phase 1: drop pending rows that belong to already-terminal sessions.
            for (ReloadPendingFileEntity pf : allPending) {
                sessionRepository.findById(pf.getSessionId()).ifPresent(session -> {
                    String status = session.getStatus() == null ? "" : session.getStatus().toLowerCase();
                    if (TERMINAL_STATUSES.contains(status)) {
                        pendingFileRepository.deleteById(pf.getAbsPath());
                    }
                });
            }
            pendingFileRepository.flush();
            log.info("[PendingMonitor] Startup cleanup: removed orphaned pending entries for terminal sessions.");

            // Phase 2: re-trigger Exensio for sessions whose ETL fence was already
            // crossed before the restart (all files are in etl_complete / exensio_loading).
            if (exensioProperties.isEnabled()) {
                List<ReloadPendingFileEntity> stillPending = pendingFileRepository.findAll();
                Map<String, List<ReloadPendingFileEntity>> bySession =
                        stillPending.stream()
                                .collect(java.util.stream.Collectors.groupingBy(
                                        ReloadPendingFileEntity::getSessionId));

                for (Map.Entry<String, List<ReloadPendingFileEntity>> entry : bySession.entrySet()) {
                    String sessionId = entry.getKey();
                    List<ReloadPendingFileEntity> sessionFiles = entry.getValue();

                    if (!isEtlFenceCrossed(sessionFiles)) {
                        // Session still has pending/staging files — normal scan will handle them.
                        continue;
                    }

                    List<ReloadPendingFileEntity> etlComplete = sessionFiles.stream()
                            .filter(f -> ETL_COMPLETE_STATUSES.contains(f.getFileStatus()))
                            .toList();

                    if (etlComplete.isEmpty()) {
                        // Fence crossed but no etl_complete files (all failed/terminal) — nothing to do.
                        continue;
                    }

                    log.info("[PendingMonitor] Startup resume: session={} has {} etl_complete file(s) " +
                            "with ETL fence already crossed — re-triggering Exensio batch.",
                            sessionId, etlComplete.size());

                    Set<String> sessionsToFinalize = new HashSet<>();
                    int pgcKey = resolvePgcKeyForSession(sessionId);
                    triggerExensioForSession(sessionId, etlComplete, sessionsToFinalize, pgcKey);
                    for (String sid : sessionsToFinalize) {
                        finalizeSessionIfDone(sid);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("[PendingMonitor] Startup cleanup failed: {}", e.getMessage());
        }
    }

    /** Lock name + lease for the singleton monitor lease (Task 14, R7.3). */
    private static final String MONITOR_LOCK = "xfcs-pending-monitor";

    @Transactional
    public void scanPendingFiles() {
        // Task 14 (R7.3): at most one instance scans at a time. If the lease is held elsewhere we
        // skip entirely rather than duplicate scans and duplicate finalization.
        if (schedulerLockService != null
                && !schedulerLockService.tryLock(MONITOR_LOCK, Math.max(60, pendingScanLeaseSeconds))) {
            return;
        }
        try {
            List<ReloadPendingFileEntity> pending;
            try {
                // Task 14 (R7.1): only DUE, non-terminal rows, in a bounded page — not findAll().
                pending = pendingFileRepository.findDuePage(
                        Instant.now(),
                        org.springframework.data.domain.PageRequest.of(0, pendingScanBatchSize));
            } catch (Exception e) {
                log.warn("[PendingMonitor] Failed to query pending files: {}", e.getMessage());
                return;
            }

            if (pending.isEmpty()) {
                log.debug("[PendingMonitor] No pending files to scan.");
                try {
                    long activeSessions = sessionRepository.countByStatusNotIn(TERMINAL_STATUSES);
                    if (activeSessions > 0) {
                        log.warn("[PendingMonitor] No pending files found, but {} active sessions exist. " +
                                        "Pending registration may have failed or not committed.",
                                activeSessions);
                    }
                } catch (Exception ignored) {
                    // best-effort diagnostics only
                }
                checkStuckSessions();
                finalizeOrphanedCancellations();
                return;
            }
            log.info("[PendingMonitor] Scanning {} pending files...", pending.size());

            // Old backend parity: validate session existence in batch and drop orphaned pending rows.
            // This avoids endless scanning noise for stale rows whose parent session no longer exists.
            Set<String> sessionIds = new HashSet<>();
            for (ReloadPendingFileEntity pf : pending) {
                if (pf.getSessionId() != null && !pf.getSessionId().isBlank()) {
                    sessionIds.add(pf.getSessionId());
                }
            }
            Set<String> validSessionIds = new HashSet<>();
            if (!sessionIds.isEmpty()) {
                for (ReloadSessionEntity s : sessionRepository.findAllById(sessionIds)) {
                    if (s != null && s.getSessionId() != null) {
                        validSessionIds.add(s.getSessionId());
                    }
                }
            }

            List<String> toRemove = new ArrayList<>();
            Set<String> sessionsToFinalize = new HashSet<>();

            for (ReloadPendingFileEntity pf : pending) {
                try {
                    if (pf.getSessionId() == null || pf.getSessionId().isBlank() ||
                            !validSessionIds.contains(pf.getSessionId())) {
                        log.warn("[PendingMonitor] Dropping orphan pending entry: absPath={} sessionId={}",
                                pf.getAbsPath(), pf.getSessionId());
                        toRemove.add(pf.getAbsPath());
                        continue;
                    }

                    // Task 11 (R7.2): capture state before the per-file work so we can tell whether
                    // this scan cycle actually advanced the session.
                    String statusBefore = pf.getFileStatus();
                    String lastPathBefore = pf.getLastKnownPath();

                    String fName = pf.getFileName();
                    String environment = pf.getEnvironment();

                    log.info("[PendingMonitor] Checking file: {} | env: {} | absPath: {}",
                            fName, environment, pf.getAbsPath());

                    // Resolve the env root at scan time (same as old backend).
                    // This ensures we always use the correct inbox path even if the DB
                    // stored a stale/fallback inboxRoot from before the SSH fix.
                    Path envRoot = envFolderResolver.resolveInboxFolder(environment);
                    log.info("[PendingMonitor] Resolved env root for '{}': {}", environment, envRoot);

                    // Recursively search for the file from the env root (unlimited depth)
                    Optional<Path> foundOpt = findFileRecursively(envRoot, fName);

                    if (foundOpt.isEmpty()) {
                        log.info("[PendingMonitor] File not found in env tree: {} (root={})", fName, envRoot);
                        continue;
                    }

                    Path foundPath = foundOpt.get();
                    String foundStr = foundPath.toString().replace("\\", "/").toLowerCase();
                    String absPathLower = pf.getAbsPath() == null ? "" : pf.getAbsPath().replace("\\", "/").toLowerCase();

                    log.info("[PendingMonitor] Found: {}", foundPath);

                    if (foundStr.equals(absPathLower)) {
                        // Still at inbox root — staging
                        if (!"staging".equals(pf.getFileStatus())) {
                            applyFileState(pf, FileState.STAGING);
                            pendingFileRepository.save(pf);
                        }
                        if (pf.getLastKnownPath() == null || !pf.getLastKnownPath().equals(foundPath.toString())) {
                            appendEvent(pf.getSessionId(), "file_staging",
                                    "Still staging (in inbox root): " + pf.getFileName() + " (Lot: " + pf.getUserLotId() + ")",
                                    pf.getRequester(), null);
                            pf.setLastKnownPath(foundPath.toString());
                            pendingFileRepository.save(pf);
                        }
                        continue;
                    }

                    if (foundStr.contains("/processed/") || foundStr.endsWith("/processed")) {
                        // Determine output destination from pp_log first (most reliable),
                        // falling back to outbox directory scanning.
                        String destination = null;

                        if (ppLogQueryService != null) {
                            try {
                                PpLogQueryService.PpLogResult ppResult = ppLogQueryService.queryByLotAndEnv(
                                        pf.getUserLotId(), pf.getEnvironment(), pf.getFileName(), pf.getCreatedAt());
                                if (ppResult != null && ppResult.destination() != null
                                        && !ppResult.destination().isBlank()
                                        && !"NOT_PROCESSED".equals(ppResult.destination())) {
                                    destination = ppResult.destination();
                                    log.debug("[PendingMonitor] Destination '{}' resolved via pp_log for: {}",
                                            destination, pf.getFileName());
                                }
                            } catch (Exception e) {
                                log.debug("[PendingMonitor] pp_log destination lookup failed for {}: {}",
                                        pf.getFileName(), e.getMessage());
                            }
                        }

                        if (destination == null) {
                            destination = detectDestinationFromOutbox(environment, pf.getFileName());
                        }

                        if (exensioProperties.isEnabled()) {
                            // Only transition to etl_complete once — avoid spamming events on every scan cycle.
                            // Also accept the legacy "exensio_loading" value so rolling deploys are seamless.
                            if (!ETL_COMPLETE_STATUSES.contains(pf.getFileStatus())) {
                                applyFileState(pf, FileState.ETL_COMPLETE);
                                pf.setDestinationFolder(destination);
                                pendingFileRepository.save(pf);

                                String schema = exensioProperties.resolvedDbschemaForDestination(destination);
                                String msg = buildEtlProcessedMsg(pf, destination, schema, true);
                                appendEvent(pf.getSessionId(), "file_etl_completed", msg, pf.getRequester(), null);

                                sessionRepository.findById(pf.getSessionId()).ifPresent(sess -> {
                                    if (!TERMINAL_STATUSES.contains(sess.getStatus() == null ? "" : sess.getStatus().toLowerCase())) {
                                        sess.setMessage("ETL complete. Awaiting Exensio confirmation...");
                                        sessionRepository.save(sess);
                                    }
                                });

                                log.info("[PendingMonitor] ETL completed for: {} | destination={} schema={}. Awaiting Exensio.",
                                        pf.getFileName(), destination, schema);
                            }
                            // Do not add to toRemove — wait for Exensio confirmation
                        } else {
                            applyFileState(pf, FileState.COMPLETED);
                            pf.setResolvedAt(Instant.now());
                            pf.setDestinationFolder(destination);
                            pendingFileRepository.save(pf);

                            String schema = exensioProperties.resolvedDbschemaForDestination(destination);
                            String msg = buildEtlProcessedMsg(pf, destination, schema, false);
                            appendEvent(pf.getSessionId(), "file_completed", msg, pf.getRequester(), null);
                            log.info("[PendingMonitor] ETL completed for: {} (Lot: {}) | destination={}", pf.getFileName(), pf.getUserLotId(), destination);
                            toRemove.add(pf.getAbsPath());
                            sessionsToFinalize.add(pf.getSessionId());
                        }

                    } else if (foundStr.contains("/notprocessed/") || foundStr.endsWith("/notprocessed")) {
                        String errReason = null;
                        
                        // Try pp_log first if available
                        if (ppLogQueryService != null) {
                            PpLogQueryService.PpLogResult ppLogResult = ppLogQueryService.queryByLotAndEnv(
                                    pf.getUserLotId(), pf.getEnvironment(), pf.getFileName(), pf.getCreatedAt());
                            if (ppLogResult != null && ppLogResult.reason() != null && !ppLogResult.reason().isBlank()) {
                                errReason = ppLogResult.reason();
                                log.debug("[PendingMonitor] Got error reason from pp_log for {}: {}", pf.getFileName(), errReason);
                            }
                        }
                        
                        // Fall back to .err file if pp_log didn't provide a reason
                        if (errReason == null) {
                            errReason = tryReadErrReason(foundPath.toString());
                        }
                        
                        // If both pp_log and .err file failed, use generic message
                        if (errReason == null) {
                            errReason = "ETL rejected file. No detail available.";
                        }
                        
                        String msg = "ETL rejected (NotProcessed/): " + pf.getFileName() + " (Lot: " + pf.getUserLotId() + ") | Reason: " + errReason;

                        applyFileState(pf, FileState.FAILED);
                        pf.setErrorReason(errReason);
                        pf.setResolvedAt(Instant.now());
                        pendingFileRepository.save(pf);

                        appendEvent(pf.getSessionId(), "file_failed", msg, pf.getRequester(), "ETL_NOT_PROCESSED", pf.getArchiveYear(), pf.getArchiveMonth());
                        log.warn("[PendingMonitor] ETL rejected file: {}", pf.getFileName());

                        toRemove.add(pf.getAbsPath());
                        sessionsToFinalize.add(pf.getSessionId());

                    } else if (foundStr.contains("/reworkfiles/") || foundStr.endsWith("/reworkfiles")) {
                        String errReason = "File issue. Check logs for details.";
                        String msg = "ETL sent file to ReworkFiles: " + pf.getFileName()
                                + " (Lot: " + pf.getUserLotId() + ") | Reason: " + errReason;

                        applyFileState(pf, FileState.FAILED);
                        pf.setErrorReason(errReason);
                        pf.setResolvedAt(Instant.now());
                        pendingFileRepository.save(pf);

                        appendEvent(pf.getSessionId(), "file_failed", msg, pf.getRequester(), "ETL_REWORK_FILES", pf.getArchiveYear(), pf.getArchiveMonth());
                        log.warn("[PendingMonitor] ETL moved file to ReworkFiles: {}", pf.getFileName());

                        toRemove.add(pf.getAbsPath());
                        sessionsToFinalize.add(pf.getSessionId());

                    } else if (!foundPath.toString().equals(pf.getLastKnownPath())) {
                        appendEvent(pf.getSessionId(), "file_staging", "File moved to: " + foundPath, pf.getRequester(), null);
                        pf.setLastKnownPath(foundPath.toString());
                        pendingFileRepository.save(pf);
                    }
                } catch (Exception ex) {
                    log.warn("[PendingMonitor] Error scanning file '{}': {}", pf.getFileName(), ex.getMessage());
                }

                // Task 11 (R7.2): if this cycle changed the file's state or location, the session
                // made progress. Refresh its clock so the idle timeout does not fail live work.
                boolean changed = !java.util.Objects.equals(statusBefore, pf.getFileStatus())
                        || !java.util.Objects.equals(lastPathBefore, pf.getLastKnownPath());
                if (changed) {
                    touchProgress(pf.getSessionId());
                }
            }

            if (!toRemove.isEmpty()) {
                for (String key : toRemove) {
                    pendingFileRepository.deleteById(key);
                }
                pendingFileRepository.flush();
            }

            // Per-session ETL fence check: after processing all files in this scan cycle,
            // group the remaining (non-removed) pending files by session and check whether
            // each session has crossed the ETL fence (no files remain in pending/staging).
            List<ReloadPendingFileEntity> stillPending = pendingFileRepository.findAll();
            Map<String, List<ReloadPendingFileEntity>> bySession =
                    stillPending.stream()
                            .collect(java.util.stream.Collectors.groupingBy(ReloadPendingFileEntity::getSessionId));

            for (Map.Entry<String, List<ReloadPendingFileEntity>> entry : bySession.entrySet()) {
                String sessionId = entry.getKey();
                List<ReloadPendingFileEntity> sessionFiles = entry.getValue();

                if (!isEtlFenceCrossed(sessionFiles)) {
                    // Some files still in pending/staging — keep scanning next cycle
                    continue;
                }

                List<ReloadPendingFileEntity> etlComplete = sessionFiles.stream()
                        .filter(f -> ETL_COMPLETE_STATUSES.contains(f.getFileStatus()))
                        .toList();

                if (etlComplete.isEmpty()) {
                    // All files reached terminal states (failed etc.) with no etl_complete rows —
                    // skip Exensio and let the session finalize directly.
                    sessionsToFinalize.add(sessionId);
                    continue;
                }

                if (exensioProperties.isEnabled()) {
                    int pgcKey = resolvePgcKeyForSession(sessionId);
                    triggerExensioForSession(sessionId, etlComplete, sessionsToFinalize, pgcKey);
                } else {
                    // Exensio disabled: promote all etl_complete files directly to completed.
                    for (ReloadPendingFileEntity pf : etlComplete) {
                        applyFileState(pf, FileState.COMPLETED);
                        pf.setResolvedAt(Instant.now());
                        pendingFileRepository.save(pf);
                        String schema = exensioProperties.resolvedDbschemaForDestination(pf.getDestinationFolder());
                        appendEvent(pf.getSessionId(), "file_completed",
                                buildEtlProcessedMsg(pf, pf.getDestinationFolder(), schema, false),
                                pf.getRequester(), null);
                        toRemove.add(pf.getAbsPath());
                    }
                    // Delete the newly promoted rows
                    for (ReloadPendingFileEntity pf : etlComplete) {
                        pendingFileRepository.deleteById(pf.getAbsPath());
                    }
                    pendingFileRepository.flush();
                    sessionsToFinalize.add(sessionId);
                }
            }

            for (String sessionId : sessionsToFinalize) {
                finalizeSessionIfDone(sessionId);
            }

            // NOTE (Task 11): progress is refreshed at the points where a file actually changes
            // state (see touchProgress call sites), NOT merely because files still exist. Touching
            // on existence alone would let a silently-stalled session evade the idle timeout.

            checkStuckSessions();
            finalizeOrphanedCancellations();

        } catch (Exception e) {
            log.error("[PendingMonitor] Unhandled error in scanPendingFiles: {}", e.getMessage(), e);
        }
    }

    private void processExensioLoading(List<ReloadPendingFileEntity> batch, Set<String> sessionsToFinalize) {
        log.info("[PendingMonitor] Processing {} files waiting for Exensio confirmation", batch.size());
        try {
            List<BatchLookupResult.RecordUpdate> updates = exensioClient.lotWaferLookupBatch(batch);

            for (BatchLookupResult.RecordUpdate update : updates) {
                pendingFileRepository.findById(update.absPath()).ifPresent(pf -> {
                    boolean terminal = false;

                    switch (update.type()) {
                        case DONE -> {
                            applyFileState(pf, FileState.COMPLETED);
                            pf.setResolvedAt(Instant.now());
                            pf.setExensioWaferKey(update.waferKey());
                            pf.setExensioPgKey(update.pgKey());
                            String dest = pf.getDestinationFolder() != null ? " [" + pf.getDestinationFolder() + "]" : "";
                            String msg = "Loaded in Exensio" + dest + ": " + pf.getFileName()
                                    + " (Lot: " + pf.getUserLotId() + ", pgKey=" + update.pgKey() + ")";
                            appendEvent(pf.getSessionId(), "file_completed", msg, pf.getRequester(), null, pf.getArchiveYear(), pf.getArchiveMonth());
                            log.info("[PendingMonitor] Exensio confirmed: {}", pf.getFileName());
                            terminal = true;
                        }
                        case NOT_FOUND -> {
                            long elapsed = Duration.between(pf.getCreatedAt(), Instant.now()).toMinutes();
                            if (elapsed >= exensioProperties.getTimeoutMinutes()) {
                                // ETL succeeded (file is in Processed/) but Exensio hasn't picked it up
                                // within the timeout window. Mark as unverified — not failed — because
                                // the ETL work itself completed. The user should verify manually.
                                applyFileState(pf, FileState.UNVERIFIED_EXENSIO);
                                pf.setResolvedAt(Instant.now());
                                pf.setErrorReason("Not found in Exensio after " + exensioProperties.getTimeoutMinutes()
                                        + " min. ETL completed — please verify in Exensio manually.");
                                String msg = "ETL complete but not yet confirmed in Exensio: " + pf.getFileName()
                                        + " (Lot: " + pf.getUserLotId() + ")"
                                        + " | Destination: " + (pf.getDestinationFolder() != null ? pf.getDestinationFolder() : "unknown")
                                        + " | Please verify in Exensio manually.";
                                appendEvent(pf.getSessionId(), "file_unverified", msg, pf.getRequester(), "EXENSIO_NOT_FOUND", pf.getArchiveYear(), pf.getArchiveMonth());
                                log.warn("[PendingMonitor] Exensio timeout for: {} — marking unverified", pf.getFileName());
                                terminal = true;
                            }
                        }
                        case ERROR -> {
                            long elapsed = Duration.between(pf.getCreatedAt(), Instant.now()).toMinutes();
                            if (elapsed >= exensioProperties.getTimeoutMinutes()) {
                                // Exensio API is unavailable or erroring. The ETL completed
                                // successfully — don't penalise the user with a failed status.
                                // Mark unverified and ask for manual verification.
                                applyFileState(pf, FileState.UNVERIFIED_EXENSIO);
                                pf.setResolvedAt(Instant.now());
                                pf.setErrorReason("Exensio API error: " + update.errorMessage()
                                        + ". ETL completed — please verify in Exensio manually.");
                                String msg = "ETL complete but Exensio API check failed: " + pf.getFileName()
                                        + " (Lot: " + pf.getUserLotId() + ")"
                                        + " | Destination: " + (pf.getDestinationFolder() != null ? pf.getDestinationFolder() : "unknown")
                                        + " | API error: " + update.errorMessage()
                                        + " | Please verify in Exensio manually.";
                                appendEvent(pf.getSessionId(), "file_unverified", msg, pf.getRequester(), "EXENSIO_API_ERROR", pf.getArchiveYear(), pf.getArchiveMonth());
                                log.warn("[PendingMonitor] Exensio API error for: {} — marking unverified", pf.getFileName());
                                terminal = true;
                            }
                        }
                    }

                    if (terminal) {
                        pendingFileRepository.save(pf);
                        pendingFileRepository.deleteById(pf.getAbsPath());
                        sessionsToFinalize.add(pf.getSessionId());
                    }
                });
            }
            pendingFileRepository.flush();
        } catch (Exception e) {
            log.error("[PendingMonitor] Error processing Exensio loading batch: {}", e.getMessage(), e);
        }
    }

    /**
     * Fires a single Exensio batch lookup for one session after its ETL fence is crossed.
     *
     * <p>Receives only the {@code etl_complete} (or legacy {@code exensio_loading}) files
     * for this specific session. The DONE/NOT_FOUND/ERROR handling is identical to
     * {@link #processExensioLoading} — the key difference is that this method operates
     * on a single session's files rather than a cross-session accumulation.</p>
     *
     * <p>After processing, all resolved rows are deleted from the staging table and the
     * session id is added to {@code sessionsToFinalize} so the caller can finalize the
     * session in the same scan cycle.</p>
     *
     * @param sessionId        the session being confirmed
     * @param etlCompleteFiles files for this session with status {@code etl_complete} or
     *                         {@code exensio_loading}
     * @param sessionsToFinalize mutable set that collects session ids ready for finalization
     * @param pgcKey           program-group-class key derived from the session's area/testerType
     */
    void triggerExensioForSession(String sessionId,
                                  List<ReloadPendingFileEntity> etlCompleteFiles,
                                  Set<String> sessionsToFinalize,
                                  int pgcKey) {
        log.info("[PendingMonitor] Triggering Exensio batch for session={} ({} files, pgc_key={})",
                sessionId, etlCompleteFiles.size(), pgcKey);
        try {
            // Best-effort: fill in missing destinationFolder from pp_log before calling Exensio.
            // This covers files that transitioned to etl_complete before pp_log was wired in,
            // or where detectDestinationFromOutbox() returned null on the first scan cycle.
            if (ppLogQueryService != null) {
                for (ReloadPendingFileEntity pf : etlCompleteFiles) {
                    if (pf.getDestinationFolder() != null) continue;
                    try {
                        PpLogQueryService.PpLogResult ppResult = ppLogQueryService.queryByLotAndEnv(
                                pf.getUserLotId(), pf.getEnvironment(), pf.getFileName(), pf.getCreatedAt());
                        if (ppResult != null && ppResult.destination() != null
                                && !ppResult.destination().isBlank()
                                && !"NOT_PROCESSED".equals(ppResult.destination())) {
                            pf.setDestinationFolder(ppResult.destination());
                            pendingFileRepository.save(pf);
                            log.info("[PendingMonitor] Late-resolved destination='{}' via pp_log for: {}",
                                    ppResult.destination(), pf.getFileName());
                        }
                    } catch (Exception e) {
                        log.debug("[PendingMonitor] pp_log late-resolve failed for {}: {}",
                                pf.getFileName(), e.getMessage());
                    }
                }
            }

            List<BatchLookupResult.RecordUpdate> updates =
                    exensioClient.lotWaferLookupBatch(etlCompleteFiles, pgcKey);

            for (BatchLookupResult.RecordUpdate update : updates) {
                pendingFileRepository.findById(update.absPath()).ifPresent(pf -> {
                    boolean terminal = false;

                    switch (update.type()) {
                        case DONE -> {
                            applyFileState(pf, FileState.COMPLETED);
                            pf.setResolvedAt(Instant.now());
                            pf.setExensioWaferKey(update.waferKey());
                            pf.setExensioPgKey(update.pgKey());
                            if (update.schema() != null && !update.schema().isBlank()) {
                                pf.setDestinationFolder(update.schema());
                            }
                            String dest = pf.getDestinationFolder() != null
                                    ? " [" + pf.getDestinationFolder() + "]" : "";
                            String insertInfo = update.insertTime() != null
                                    ? " insertTime=" + update.insertTime() : "";
                            String schemaInfo = update.schema() != null
                                    ? " schema=" + update.schema() : "";
                            String msg = "Loaded in Exensio" + dest + ": " + pf.getFileName()
                                    + " (Lot: " + pf.getUserLotId() + ", pgKey=" + update.pgKey()
                                    + schemaInfo + insertInfo + ")";
                            appendEvent(pf.getSessionId(), "file_completed", msg, pf.getRequester(), null, pf.getArchiveYear(), pf.getArchiveMonth());
                            log.info("[PendingMonitor] Exensio confirmed (session={}): {}", sessionId, pf.getFileName());
                            terminal = true;
                        }
                        case NOT_FOUND -> {
                            long elapsed = Duration.between(pf.getCreatedAt(), Instant.now()).toMinutes();
                            if (elapsed >= exensioProperties.getTimeoutMinutes()) {
                                applyFileState(pf, FileState.UNVERIFIED_EXENSIO);
                                pf.setResolvedAt(Instant.now());
                                pf.setErrorReason("Not found in Exensio after "
                                        + exensioProperties.getTimeoutMinutes()
                                        + " min. ETL completed — please verify in Exensio manually.");
                                String msg = "ETL complete but not yet confirmed in Exensio: " + pf.getFileName()
                                        + " (Lot: " + pf.getUserLotId() + ")"
                                        + " | Destination: " + (pf.getDestinationFolder() != null
                                                ? pf.getDestinationFolder() : "unknown")
                                        + " | Please verify in Exensio manually.";
                                appendEvent(pf.getSessionId(), "file_unverified", msg, pf.getRequester(), "EXENSIO_NOT_FOUND", pf.getArchiveYear(), pf.getArchiveMonth());
                                log.warn("[PendingMonitor] Exensio timeout (session={}): {} — marking unverified",
                                        sessionId, pf.getFileName());
                                terminal = true;
                            }
                        }
                        case ERROR -> {
                            long elapsed = Duration.between(pf.getCreatedAt(), Instant.now()).toMinutes();
                            if (elapsed >= exensioProperties.getTimeoutMinutes()) {
                                applyFileState(pf, FileState.UNVERIFIED_EXENSIO);
                                pf.setResolvedAt(Instant.now());
                                pf.setErrorReason("Exensio API error: " + update.errorMessage()
                                        + ". ETL completed — please verify in Exensio manually.");
                                String msg = "ETL complete but Exensio API check failed: " + pf.getFileName()
                                        + " (Lot: " + pf.getUserLotId() + ")"
                                        + " | Destination: " + (pf.getDestinationFolder() != null
                                                ? pf.getDestinationFolder() : "unknown")
                                        + " | API error: " + update.errorMessage()
                                        + " | Please verify in Exensio manually.";
                                appendEvent(pf.getSessionId(), "file_unverified", msg, pf.getRequester(), "EXENSIO_API_ERROR", pf.getArchiveYear(), pf.getArchiveMonth());
                                log.warn("[PendingMonitor] Exensio API error (session={}): {} — marking unverified",
                                        sessionId, pf.getFileName());
                                terminal = true;
                            }
                        }
                    }

                    if (terminal) {
                        pendingFileRepository.save(pf);
                        pendingFileRepository.deleteById(pf.getAbsPath());
                        sessionsToFinalize.add(pf.getSessionId());
                    }
                });
            }
            pendingFileRepository.flush();
        } catch (Exception e) {
            log.error("[PendingMonitor] Error in triggerExensioForSession (session={}): {}",
                    sessionId, e.getMessage(), e);
        }
    }

    /**
     * Recursively searches for a file by exact name from the given root directory.
     * Same approach as the old backend's findFileRecursively().
     */
    private Optional<Path> findFileRecursively(Path rootDir, String fileName) {
        if (rootDir == null || fileName == null || !Files.exists(rootDir)) {
            return Optional.empty();
        }
        try {
            return Files.find(rootDir, Integer.MAX_VALUE,
                    (path, attrs) -> attrs.isRegularFile() && path.getFileName().toString().equals(fileName))
                    .findFirst();
        } catch (Exception e) {
            log.debug("[PendingMonitor] findFileRecursively error in '{}': {}", rootDir, e.getMessage());
            return Optional.empty();
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // PGC-key resolution
    // ──────────────────────────────────────────────────────────────────────────

    /**
     * Resolves the Exensio {@code pgc_key} for a session from its area/testerType,
     * defaulting to Final Test (2) when the session is missing or has no area.
     */
    private int resolvePgcKeyForSession(String sessionId) {
        if (sessionId == null) {
            return ExensioPgcKeyResolver.PGC_KEY_FT;
        }
        return sessionRepository.findById(sessionId)
                .map(s -> ExensioPgcKeyResolver.resolve(s.getArea(), s.getTesterType()))
                .orElse(ExensioPgcKeyResolver.PGC_KEY_FT);
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Stuck-session detection
    // ──────────────────────────────────────────────────────────────────────────

    /**
     * Finalize cancellations that no worker is going to complete (Task 9, R5.3).
     *
     * <p>A running staging worker owns its session and finalizes cancellation itself. But if the
     * request arrives when the session is already waiting for ETL — or the app restarted — nothing
     * observes it. After a grace period (so we never race a worker mid-file) the monitor treats the
     * session as stopped and transitions it to CANCELLED.
     */
    void finalizeOrphanedCancellations() {
        // Grace period: a worker checking safe points within this window finalizes first.
        Instant cutoff = Instant.now().minusSeconds(CANCELLATION_GRACE_SECONDS);
        try {
            List<ReloadSessionEntity> stale = sessionRepository.findStaleCancellationRequests(cutoff);
            for (ReloadSessionEntity session : stale) {
                String sessionId = session.getSessionId();
                log.info("[PendingMonitor] Finalizing orphaned cancellation for session {}", sessionId);

                SessionStates.apply(session, SessionState.CANCELLED, "SESSION_CANCELLED");
                session.setMessage("Session cancelled by operator");
                sessionRepository.save(session);

                List<ReloadPendingFileEntity> remaining = pendingFileRepository.findBySessionId(sessionId);
                for (ReloadPendingFileEntity pf : remaining) {
                    pendingFileRepository.deleteById(pf.getAbsPath());
                }
                if (!remaining.isEmpty()) {
                    pendingFileRepository.flush();
                }

                appendEvent(sessionId, "SESSION_CANCELLED",
                        "Session cancelled by operator (processed by monitor)", "SYSTEM", "CANCELLED");

                sseEventBroker.complete(sessionId);

                if (completionEmailService != null) {
                    completionEmailService.notifyIfTerminal(sessionId);
                }
            }
        } catch (Exception e) {
            log.error("[PendingMonitor] Error in finalizeOrphanedCancellations: {}", e.getMessage(), e);
        }
    }

    /**
     * Apply a file-state transition with graph validation (Task 11 gap closure).
     *
     * <p>Replaces raw {@code setFileStatus("...")} strings so the enum is the single source of
     * truth for the persisted values. Tolerant by design: an unrecognised legacy value, or a
     * transition the graph does not model (the monitor's rolling-deploy paths are richer than the
     * design's linear machine), is applied with a warning rather than throwing mid-scan — a failed
     * state write must never abort ETL monitoring.
     */
    private void applyFileState(ReloadPendingFileEntity pf, FileState target) {
        String before = pf.getFileStatus();
        FileState current = FileState.fromCode(before);

        if (current == null) {
            if (before != null && !before.isBlank()) {
                log.warn("[PendingMonitor] Unknown file status '{}' on {}; setting to {}",
                        before, pf.getAbsPath(), target.code());
            }
        } else if (current != target && !StateMachine.canTransition(current, target)) {
            log.warn("[PendingMonitor] Unmodelled file transition {} → {} on {}; applying anyway",
                    current.code(), target.code(), pf.getAbsPath());
        }

        pf.setFileStatus(target.code());
    }

    /**
     * Record forward progress on a session so the timeout (Task 11, R7.2) measures idleness rather
     * than total elapsed time. Called whenever the monitor observes an ETL/Exensio state change or
     * a still-in-flight file, so a legitimately long reload is never failed as "stuck".
     *
     * <p>Best-effort: a failure here must never abort a scan.
     */
    private void touchProgress(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        try {
            sessionRepository.findById(sessionId).ifPresent(sess -> {
                if (TERMINAL_STATUSES.contains(
                        sess.getStatus() == null ? "" : sess.getStatus().toLowerCase())) {
                    return; // terminal sessions have no progress to record
                }
                sess.setLastProgressAt(Instant.now());
                sessionRepository.save(sess);
            });
        } catch (Exception e) {
            log.debug("[PendingMonitor] Could not touch progress for session {}: {}", sessionId, e.getMessage());
        }
    }

    void checkStuckSessions() {
        int timeoutMin = xfcsProperties.getStuckSessionTimeoutMin();
        if (timeoutMin <= 0) return;

        Instant cutoff = Instant.now().minusSeconds((long) timeoutMin * 60);
        try {
            // Task 11 (R7.2): query on the indexed (status, last_progress_at) pair instead of
            // scanning every session and filtering in memory. COALESCE keeps pre-column rows
            // correct by falling back to created_at.
            List<ReloadSessionEntity> nonTerminal = sessionRepository.findStalledSessions(cutoff);

            for (ReloadSessionEntity session : nonTerminal) {
                String sessionId = session.getSessionId();
                Instant reference = session.getLastProgressAt() != null
                        ? session.getLastProgressAt()
                        : session.getCreatedAt();
                log.warn("[PendingMonitor] Stuck session detected: {} (last progress {})",
                        sessionId, reference);

                SessionStates.apply(session, SessionState.FAILED, "STUCK_SESSION_TIMEOUT");
                session.setMessage("Session timed out after " + timeoutMin + " minutes with no ETL resolution");
                sessionRepository.save(session);

                appendEvent(sessionId, "SESSION_TIMED_OUT",
                        "Session automatically failed: no ETL resolution within " + timeoutMin + " minutes",
                        "SYSTEM", "STUCK_SESSION_TIMEOUT");

                // Remove all pending files for this session
                List<ReloadPendingFileEntity> stuckFiles = pendingFileRepository.findBySessionId(sessionId);
                for (ReloadPendingFileEntity pf : stuckFiles) {
                    pendingFileRepository.deleteById(pf.getAbsPath());
                }
                if (!stuckFiles.isEmpty()) {
                    pendingFileRepository.flush();
                }

                sseEventBroker.complete(sessionId);

                if (completionEmailService != null) {
                    completionEmailService.notifyIfTerminal(sessionId);
                }
            }
        } catch (Exception e) {
            log.error("[PendingMonitor] Error in checkStuckSessions: {}", e.getMessage(), e);
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Session finalization
    // ──────────────────────────────────────────────────────────────────────────

    private void finalizeSessionIfDone(String sessionId) {
        sessionRepository.findById(sessionId).ifPresent(session -> {
            long remaining = pendingFileRepository.countBySessionId(sessionId);
            if (remaining == 0) {
                List<ReloadSessionEventEntity> events = eventRepository.findBySessionId(sessionId);
                boolean hasFailure    = events.stream().anyMatch(e -> "file_failed".equalsIgnoreCase(e.getEventType()));
                boolean hasCompleted  = events.stream().anyMatch(e -> "file_completed".equalsIgnoreCase(e.getEventType()));
                boolean hasUnverified = events.stream().anyMatch(e -> "file_unverified".equalsIgnoreCase(e.getEventType()));

                String finalStatus;
                String finalMessage;
                if (hasFailure && (hasCompleted || hasUnverified)) {
                    finalStatus  = "partially_failed";
                    finalMessage = "Completed with partial failures";
                } else if (hasFailure) {
                    finalStatus  = "failed";
                    finalMessage = "Completed with failures";
                } else if (hasUnverified) {
                    // ETL succeeded for all files but some could not be confirmed in Exensio.
                    // Treat as completed with a warning — not failed.
                    finalStatus  = "completed";
                    finalMessage = "ETL complete. Some files could not be verified in Exensio — please verify manually.";
                } else {
                    finalStatus  = "completed";
                    finalMessage = "All files processed successfully";
                }

                session.setMessage(finalMessage);
                SessionState finalState = SessionState.fromCode(finalStatus);
                if (finalState != null) {
                    SessionStates.apply(session, finalState, terminalReasonFor(finalState));
                } else {
                    log.warn("[PendingMonitor] Unknown final status '{}' for session {}; writing as-is",
                            finalStatus, sessionId);
                    session.setStatus(finalStatus);
                    session.setCompletedAt(Instant.now());
                }
                sessionRepository.save(session);

                appendEvent(sessionId, session.getStatus().toUpperCase(), session.getMessage(), "SYSTEM", null);
                log.info("[PendingMonitor] Session {} finalized as {}", sessionId, session.getStatus());

                sseEventBroker.complete(sessionId);

                if (completionEmailService != null) {
                    completionEmailService.notifyIfTerminal(sessionId);
                }
            }
        });
    }


    // ──────────────────────────────────────────────────────────────────────────
    // File search helpers
    // ──────────────────────────────────────────────────────────────────────────

    private String tryReadErrReason(String foundAbsolutePath) {
        try {
            Path foundPath = Path.of(foundAbsolutePath);
            String fileName = foundPath.getFileName().toString();

            Path errPath = foundPath.resolveSibling(fileName + ".err");
            if (!Files.exists(errPath) || !Files.isRegularFile(errPath)) {
                Path errPathUpper = foundPath.resolveSibling(fileName + ".ERR");
                if (Files.exists(errPathUpper) && Files.isRegularFile(errPathUpper)) {
                    return readErrText(errPathUpper);
                }
                return null;
            }
            return readErrText(errPath);
        } catch (Exception ignored) {}
        return null;
    }

    private String readErrText(Path errPath) {
        try {
            String txt = Files.readString(errPath);
            if (txt == null) return null;
            txt = txt.trim();
            if (txt.isEmpty()) return null;

            String[] lines = txt.split("\\r?\\n");
            String firstNonEmpty = null;

            // Prefer the most meaningful ETL reason line.
            for (String line : lines) {
                if (line == null) continue;
                String t = line.trim();
                if (t.isEmpty()) continue;
                if (firstNonEmpty == null) firstNonEmpty = t;

                String extracted = extractStructuredErrReason(t);
                if (extracted != null && !extracted.isBlank()) {
                    return truncateReason(extracted);
                }

                if (isLikelyHumanReason(t)) {
                    return truncateReason(t);
                }
            }

            return firstNonEmpty == null ? null : truncateReason(firstNonEmpty);
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * Parses common ETL tabular error rows like:
     * 1  9001  E  0  0  NO_WAFERID indicated inside the file
     */
    private String extractStructuredErrReason(String line) {
        if (line == null || line.isBlank()) return null;
        String compact = line.trim();

        // Ignore pure counters/headers like "2 0".
        if (compact.matches("^[0-9\\s]+$")) return null;

        // Ignore stacktrace continuation lines.
        String lower = compact.toLowerCase(Locale.ROOT);
        if (lower.startsWith("at ") || lower.contains(" called at ")) return null;

        // Attempt to capture trailing message after fixed numeric/status columns.
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("^\\d+\\s+\\d+\\s+[A-Za-z]\\s+\\d+\\s+\\d+\\s+(.+)$")
                .matcher(compact);
        if (m.find()) {
            String reason = m.group(1).trim();
            return reason.isBlank() ? null : reason;
        }

        return null;
    }

    private boolean isLikelyHumanReason(String line) {
        if (line == null || line.isBlank()) return false;
        String lower = line.toLowerCase(Locale.ROOT);

        if (line.matches("^[0-9\\s]+$")) return false;
        if (lower.startsWith("at ") || lower.contains(" called at ")) return false;

        // Typical meaningful indicators from ETL outputs.
        return lower.contains("error")
                || lower.contains("failed")
                || lower.contains("invalid")
                || lower.contains("no_")
                || lower.contains("missing")
                || lower.contains("inside the file")
                || lower.contains("reason");
    }

    private String truncateReason(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        if (trimmed.length() <= 500) return trimmed;
        return trimmed.substring(0, 500) + "...";
    }

    /**
     * Determines PRODUCTION or SANDBOX destination by looking in the --out directory
     * (from the .cfg file for this environment) for an output file whose name contains
     * the input filename stem (lot id portion before any extension).
     *
     * The ETL writes output files to:
     *   outboxPath/PRODUCTION/<outputFile>   or
     *   outboxPath/SANDBOX/<outputFile>
     *
     * We find which sub-folder has a file whose name includes the input file's stem.
     * Falls back to null if the outbox path is unknown or neither folder has a match.
     */
    private String detectDestinationFromOutbox(String environment, String inputFileName) {
        if (environment == null || inputFileName == null) return null;

        EnvFolderResolver.EnvResolutionInfo res = envFolderResolver.resolveEnvDetails(environment);
        if (res == null || res.outboxPath() == null || res.outboxPath().isBlank()) {
            log.debug("[PendingMonitor] No --out path in .cfg for env='{}', cannot detect destination", environment);
            return null;
        }

        String outbox = res.outboxPath().replace("\\", "/");
        // Strip any trailing file-extension from the input name to get the stem for matching
        // e.g. P002924307_FT_reloaded_20260620000911.LSR → P002924307_FT_reloaded_20260620000911
        String stem = inputFileName;
        int dotIdx = stem.lastIndexOf('.');
        if (dotIdx > 0) stem = stem.substring(0, dotIdx);

        for (String schema : List.of("PRODUCTION", "SANDBOX")) {
            Path schemaDir = Paths.get(outbox, schema);
            if (!Files.isDirectory(schemaDir)) continue;
            try {
                final String stemFinal = stem;
                boolean found = Files.list(schemaDir)
                        .anyMatch(p -> p.getFileName().toString().contains(stemFinal));
                if (found) {
                    log.info("[PendingMonitor] Detected destination='{}' for '{}' via outbox={}", schema, inputFileName, schemaDir);
                    return schema;
                }
            } catch (Exception e) {
                log.debug("[PendingMonitor] Error scanning outbox dir '{}': {}", schemaDir, e.getMessage());
            }
        }

        log.debug("[PendingMonitor] No output file found for '{}' in outbox PRODUCTION/SANDBOX dirs under '{}'", inputFileName, outbox);
        return null;
    }

    /**
     * Builds the event message for a file that has been ETL-processed (landed in Processed/).
     * Always includes the destination schema so the UI can display it.
     */
    private String buildEtlProcessedMsg(ReloadPendingFileEntity pf, String destination, String schema, boolean awaitingExensio) {
        StringBuilder sb = new StringBuilder();
        sb.append("ETL processed (Processed/): ").append(pf.getFileName())
          .append(" (Lot: ").append(pf.getUserLotId()).append(")");
        if (destination != null) {
            sb.append(" | Destination: ").append(destination);
        }
        if (schema != null) {
            sb.append(" | Schema: ").append(schema);
        }
        if (awaitingExensio) {
            sb.append(" | Awaiting Exensio confirmation");
        }
        return sb.toString();
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Event helpers
    // ──────────────────────────────────────────────────────────────────────────

    private void appendEvent(String sessionId, String type, String message, String actor, String errorCode) {
        appendEvent(sessionId, type, message, actor, errorCode, null, null);
    }

    private void appendEvent(String sessionId, String type, String message, String actor, String errorCode, Integer archiveYear, Integer archiveMonth) {
        try {
            ReloadSessionEventEntity entity = new ReloadSessionEventEntity();
            entity.setSessionId(sessionId);
            entity.setEventTime(Instant.now());
            entity.setEventType(type);
            entity.setMessage(message);
            entity.setActor(actor);
            entity.setErrorCode(errorCode);
            entity.setArchiveYear(archiveYear);
            entity.setArchiveMonth(archiveMonth);
            ReloadSessionEventEntity saved = eventRepository.save(entity);

            // Push to SSE subscribers
            ReloadSessionEvent dto = new ReloadSessionEvent(
                    saved.getId(), sessionId, saved.getEventTime(), type, message, actor, errorCode
            );
            sseEventBroker.publish(sessionId, dto);
        } catch (Exception ignored) {}
    }

    /** Stable terminal reason code derived from the finalized state (Task 8). */
    private static String terminalReasonFor(SessionState state) {
        if (state == null) {
            return null;
        }
        return switch (state) {
            case COMPLETED -> "ETL_COMPLETED";
            case PARTIALLY_FAILED -> "PARTIAL_FAILURE";
            case FAILED -> "ETL_FAILED";
            case CANCELLED -> "CANCELLED";
            default -> null;
        };
    }
}
