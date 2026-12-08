package com.onsemi.cim.apps.exensio.xfcsreloader.service;

import com.onsemi.cim.apps.exensio.xfcsreloader.domain.SessionState;
import com.onsemi.cim.apps.exensio.xfcsreloader.domain.SessionStates;
import com.onsemi.cim.apps.exensio.xfcsreloader.domain.StateMachine;
import com.onsemi.cim.apps.exensio.xfcsreloader.entity.ReloadPendingFileEntity;
import com.onsemi.cim.apps.exensio.xfcsreloader.entity.ReloadSessionEntity;
import com.onsemi.cim.apps.exensio.xfcsreloader.entity.ReloadSessionEventEntity;
import com.onsemi.cim.apps.exensio.xfcsreloader.repository.ReloadPendingFileRepository;
import com.onsemi.cim.apps.exensio.xfcsreloader.repository.ReloadSessionEventRepository;
import com.onsemi.cim.apps.exensio.xfcsreloader.repository.ReloadSessionRepository;
import com.onsemi.cim.apps.exensio.xfcsreloader.web.dto.ReloadRequest;
import com.onsemi.cim.apps.exensio.xfcsreloader.web.dto.ReloadSessionEvent;import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.*;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.zip.GZIPInputStream;

/**
 * Handles asynchronous reload processing (staging only).
 *
 * <p>For each reload session:
 * <ol>
 *   <li>Resolves the destination inbox via {@link EnvFolderResolver}</li>
 *   <li>Creates a staging subfolder ({@code inbox/dearchive/})</li>
 *   <li>Copies the source archive file to the staging folder</li>
 *   <li>If the file is .gz, decompresses it in place</li>
 *   <li>Renames the file: strips MD5 hash, adds {@code _reloaded_yyyyMMddHHmmss} suffix</li>
 *   <li>Moves the file from staging to the inbox root (where ETL picks it up)</li>
 *   <li>Registers the file as pending for background ETL completion monitoring</li>
 * </ol>
 *
 * <p>All subsequent ETL monitoring is handled exclusively by {@link ReloadPendingMonitor}.
 */
@Service
public class ReloadExecutionService {

    private static final Logger log = LoggerFactory.getLogger(ReloadExecutionService.class);
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    private final ReloadSessionRepository sessionRepository;
    private final ReloadSessionEventRepository eventRepository;
    private final ReloadPendingFileRepository pendingFileRepository;
    private final EnvFolderResolver envFolderResolver;
    private final SseEventBroker sseEventBroker;
    private final ArchivePathPolicy pathPolicy;

    public ReloadExecutionService(ReloadSessionRepository sessionRepository,
                                  ReloadSessionEventRepository eventRepository,
                                  ReloadPendingFileRepository pendingFileRepository,
                                  EnvFolderResolver envFolderResolver,
                                  SseEventBroker sseEventBroker,
                                  ArchivePathPolicy pathPolicy) {
        this.sessionRepository = sessionRepository;
        this.eventRepository = eventRepository;
        this.pendingFileRepository = pendingFileRepository;
        this.envFolderResolver = envFolderResolver;
        this.sseEventBroker = sseEventBroker;
        this.pathPolicy = pathPolicy;
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Async reload processing
    // ──────────────────────────────────────────────────────────────────────────

    /**
     * Stage a session's files.
     *
     * <p>Task 13 (R6.1): deliberately <strong>NOT</strong> {@code @Transactional}. Holding one
     * transaction across directory creation, file copies, decompression, moves and event writes
     * pinned a DB connection for the whole operation and made failure semantics ambiguous. Each
     * repository call now commits in its own short transaction, so no connection is held during
     * I/O. The lease (Task 12) is what provides durability, not the surrounding transaction.
     */
    @Async("reloadTaskExecutor")
    public void processSession(String sessionId, String actor, List<ReloadRequest.ReloadFileItem> files) {
        Optional<ReloadSessionEntity> sessionOpt = sessionRepository.findById(sessionId);
        if (sessionOpt.isEmpty()) {
            log.warn("[Reload] Session not found: {}", sessionId);
            return;
        }
        ReloadSessionEntity session = sessionOpt.get();
        String environment = session.getEnvironment();

        persistSession(session, SessionState.PROCESSING, "Processing started", null, true, null);
        appendEvent(sessionId, "SESSION_STARTED", "Reload processing started for env: " + environment, actor, null);

        // Resolve inbox and staging folders via .mgr → .cfg chain
        Path inboxDir   = envFolderResolver.resolveInboxFolder(environment);
        Path stagingDir = envFolderResolver.resolveStagingFolder(environment);

        appendEvent(sessionId, "RESOLUTION_INFO",
                "inboxRoot=" + inboxDir + " | staging=" + stagingDir, actor, null);

        // Warn if we're using the dataRoot fallback — this means the environment
        // is not configured in the .mgr file and ETL may not be watching this path.
        EnvFolderResolver.EnvResolutionInfo resolution = envFolderResolver.resolveEnvDetails(environment);
        if (resolution == null) {
            // In production an unresolved environment inbox is unsafe: files would be placed
            // outside a directory ETL observes. Fail the session instead of falling back.
            if (pathPolicy.isProduction()) {
                log.error("[Reload] Environment '{}' did not resolve via .mgr; refusing fallback destination in production.",
                        environment);
                appendEvent(sessionId, "SESSION_FAILED",
                        "Environment '" + environment + "' is not configured for reload destinations",
                        actor, "ENV_NOT_RESOLVED");
                persistSession(session, SessionState.FAILED,
                        "Environment destination could not be resolved", "ENV_NOT_RESOLVED", false, null);
                sseEventBroker.complete(sessionId);
                return;
            }
            log.warn("[Reload] WARNING: Environment '{}' not found in .mgr file. " +
                    "Using dataRoot fallback: {}. ETL may not be watching this path. " +
                    "Add this environment to the .mgr file to enable proper monitoring.",
                    environment, inboxDir);
            appendEvent(sessionId, "RESOLUTION_WARNING",
                    "WARNING: Environment '" + environment + "' not found in .mgr file. " +
                    "File placed at fallback path: " + inboxDir + ". " +
                    "ETL monitoring may not work correctly. " +
                    "Please add this environment to the .mgr file.",
                    actor, "ENV_NOT_IN_MGR");
        }

        // Verify the resolved destinations are canonical before writing anything.
        // A resolved inbox comes from trusted .cfg config; a fallback must stay under dataRoot.
        try {
            boolean resolved = resolution != null && resolution.inboxPath() != null
                    && !resolution.inboxPath().isBlank();
            inboxDir = resolved
                    ? pathPolicy.requireCanonicalDestination(inboxDir)
                    : pathPolicy.authorizeInboxDestination(inboxDir);
            stagingDir = resolved
                    ? pathPolicy.requireCanonicalDestination(stagingDir)
                    : pathPolicy.authorizeInboxDestination(stagingDir);
        } catch (ArchivePathPolicy.PathPolicyDeniedException denied) {
            log.error("[Reload] Destination path policy denied for session {}: {} ({})",
                    sessionId, denied.code(), denied.getMessage());
            appendEvent(sessionId, "SESSION_FAILED",
                    "Resolved destination is not authorized", actor, denied.code());
            persistSession(session, SessionState.FAILED,
                    "Destination outside authorized root", "DESTINATION_NOT_AUTHORIZED", false, null);
            sseEventBroker.complete(sessionId);
            return;
        }

        try {
            Files.createDirectories(stagingDir);
        } catch (IOException e) {
            log.error("[Reload] Cannot create staging dir: {}", stagingDir, e);
            appendEvent(sessionId, "SESSION_FAILED", "Cannot create staging directory: " + stagingDir, actor, "STAGING_DIR_ERROR");
            persistSession(session, SessionState.FAILED,
                    "Failed to create staging directory", "STAGING_DIR_ERROR", false, null);
            sseEventBroker.complete(sessionId);
            return;
        }

        int failed = 0;
        int completed = 0;
        List<ReloadRequest.ReloadFileItem> inputs = files == null ? List.of() : files;
        boolean ftTmtContext = isFtTmtContext(session.getEnvironment(), session.getArea(), session.getTesterType());
        Map<String, String> pairedReloadSuffixByBase = ftTmtContext
            ? buildPairedReloadSuffixMap(inputs)
            : Map.of();

        for (ReloadRequest.ReloadFileItem item : inputs) {
            // Safe point 1 (R5.2): do not start a new file if cancellation was requested.
            if (isCancellationRequested(sessionId)) {
                log.info("[Reload] Cancellation observed before starting next file in session {}", sessionId);
                finishCancelled(sessionId, actor, completed, failed, inputs.size());
                return;
            }

            String rawPath = item.path();
            String userLotId = item.userLotId();
            if (rawPath == null || rawPath.isBlank()) continue;

            // Authorize the untrusted browser path against the archive root before any I/O.
            // Site/environment authorization already happened at the controller boundary; here we
            // enforce the confinement boundary (must be a regular file beneath an authorized root).
            Path sourcePath;
            try {
                sourcePath = pathPolicy.authorizeArchiveFile(rawPath).path();
            } catch (ArchivePathPolicy.PathPolicyDeniedException denied) {
                failed++;
                log.warn("[Reload] Path policy denied source for session {}: {} ({})",
                        sessionId, denied.code(), denied.getMessage());
                appendEvent(sessionId, "FILE_FAILED", "Source file is not available",
                        actor, denied.code());
                continue;
            }

            appendEvent(sessionId, "FILE_STARTED", "Processing: " + sourcePath.getFileName() + " (Lot: " + userLotId + ")", actor, null);

            if (!Files.exists(sourcePath) || !Files.isRegularFile(sourcePath)) {
                failed++;
                appendEvent(sessionId, "FILE_FAILED", "Source file not found: " + rawPath, actor, "FILE_NOT_FOUND");
                continue;
            }

            // Safe point 2 (R5.2): re-check immediately before the copy/move begins.
            if (isCancellationRequested(sessionId)) {
                log.info("[Reload] Cancellation observed before staging {} in session {}",
                        sourcePath.getFileName(), sessionId);
                finishCancelled(sessionId, actor, completed, failed, inputs.size());
                return;
            }

            try {
                String pairSuffixOverride = resolvePairedSuffixOverride(sourcePath, ftTmtContext, pairedReloadSuffixByBase);
                Integer archiveYear = extractYear(sourcePath);
                Integer archiveMonth = extractMonth(sourcePath);
                String resultFileName = stageFile(sourcePath, stagingDir, inboxDir, sessionId, actor, environment, userLotId, pairSuffixOverride, archiveYear, archiveMonth);
                if (resultFileName != null) {
                    completed++;
                    appendEvent(sessionId, "FILE_COMPLETED", "Staged to inbox: " + resultFileName, actor, null);
                } else {
                    failed++;
                    appendEvent(sessionId, "FILE_FAILED", "Staging failed for: " + sourcePath.getFileName(), actor, "STAGE_FAILED");
                }
            } catch (CancellationInterruptedException cancel) {
                // Safe point 3 (R5.3): cancellation was observed mid-file. The operation that was
                // already in progress has been recorded; stop initiating any further work.
                appendEvent(sessionId, "FILE_CANCELLED",
                        "Staging cancelled: " + sourcePath.getFileName(), actor, "CANCELLED");
                finishCancelled(sessionId, actor, completed, failed, inputs.size());
                return;
            } catch (Exception ex) {
                failed++;
                log.error("[Reload] Exception staging file: {}", rawPath, ex);
                appendEvent(sessionId, "FILE_FAILED", "Error staging: " + sourcePath.getFileName() + " — " + ex.getMessage(), actor, "PROCESSING_ERROR");
            }

            // Safe point 4 (R5.2): stop before starting the next file.
            if (isCancellationRequested(sessionId)) {
                finishCancelled(sessionId, actor, completed, failed, inputs.size());
                return;
            }
        }

        // ── Finalization (Task 10, R4.5/R4.6) ────────────────────────────────────
        // Zero successfully registered files must fail IMMEDIATELY. Previously this stayed
        // PROCESSING and only died at the stuck-session timeout.
        if (completed == 0) {
            String reason = inputs.isEmpty() ? "NO_FILES_SUBMITTED" : "STAGING_FAILED";
            String message = inputs.isEmpty()
                    ? "No files were submitted for reload"
                    : "No files could be staged (" + failed + " of " + inputs.size() + " failed)";
            persistSession(session, SessionState.FAILED, message, reason, false, null);

            appendEvent(sessionId, "SESSION_FAILED", message, actor, reason);
            sseEventBroker.complete(sessionId);
            return;
        }

        // At least one file was registered. If some failed, preserve the counts; the monitor
        // finalizes the session as PARTIALLY_FAILED once ETL resolves the successful files.
        String finalMessage = failed > 0
                ? "Staged " + completed + " of " + inputs.size() + " files (" + failed + " failed). Waiting for ETL..."
                : "Staging completed (" + completed + " files). Waiting for ETL...";
        persistSession(session, SessionState.PROCESSING, finalMessage, null, false, completed);

        appendEvent(sessionId, "BATCH_STAGED",
                "Staged " + completed + " of " + inputs.size() + " files. Monitoring for ETL completion.",
                actor, failed > 0 ? "PARTIAL_OR_FAILED" : null);
    }

    /**
     * Persist a session state change from the (now non-transactional, detached) staging loop.
     *
     * <p>Task 13 consequence: the entity was read at the start of the method and its {@code @Version}
     * may be stale by the time we write — a concurrent cancellation bumps it. Rather than let that
     * surface as an {@code OptimisticLockException} that aborts an otherwise-fine reload, re-read
     * the row and re-apply only the fields this method owns. This keeps the write intention-specific
     * and never clobbers a cancellation.
     */
    private void persistSession(ReloadSessionEntity detached, SessionState target,
                                String message, String reasonCode, boolean setStarted,
                                Integer fileCount) {
        ReloadSessionEntity fresh = sessionRepository.findById(detached.getSessionId()).orElse(null);
        if (fresh == null) {
            log.warn("[Reload] Session {} vanished before state could be persisted", detached.getSessionId());
            return;
        }

        // Respect a cancellation that landed while we were doing I/O.
        if (SessionStates.isCancellationRequested(fresh)
                && target != SessionState.CANCELLED && target != SessionState.FAILED) {
            log.info("[Reload] Skipping {} write for session {}; cancellation already requested",
                    target.code(), detached.getSessionId());
            return;
        }

        try {
            SessionStates.apply(fresh, target, reasonCode);
        } catch (StateMachine.InvalidTransitionException e) {
            log.warn("[Reload] Ignoring stale transition for session {}: {}",
                    detached.getSessionId(), e.getMessage());
            return;
        }
        if (message != null) {
            fresh.setMessage(message);
        }
        if (setStarted && fresh.getStartedAt() == null) {
            fresh.setStartedAt(Instant.now());
        }
        if (fileCount != null) {
            fresh.setFileCount(fileCount);
        }

        try {
            sessionRepository.save(fresh);
        } catch (org.springframework.dao.OptimisticLockingFailureException e) {
            // Lost a race with a concurrent writer (usually cancellation). Do not retry blindly:
            // cancellation owns the terminal outcome, so log and stop rather than fight it.
            log.warn("[Reload] Concurrent modification of session {} while staging; leaving state to the other writer",
                    detached.getSessionId());
        }
        // Keep the caller's view roughly in sync for subsequent reads within this method.
        detached.setStatus(fresh.getStatus());
        detached.setLastProgressAt(fresh.getLastProgressAt());
    }

    /**
     * Choose a staging path that does not already exist (Task 10, R5.6).
     *
     * <p>Appends {@code (1)}, {@code (2)}, ... before the extension until a free name is found, so
     * a retry never overwrites a file staged by a previous attempt.
     */
    static Path uniqueStagingPath(Path stagingDir, String fileName) {
        Path candidate = stagingDir.resolve(fileName);
        if (!Files.exists(candidate)) {
            return candidate;
        }
        int dot = fileName.lastIndexOf('.');
        String stem = dot > 0 ? fileName.substring(0, dot) : fileName;
        String ext = dot > 0 ? fileName.substring(dot) : "";
        for (int i = 1; i < 10_000; i++) {
            Path next = stagingDir.resolve(stem + "(" + i + ")" + ext);
            if (!Files.exists(next)) {
                return next;
            }
        }
        // Pathological case: fall back to a timestamped name.
        return stagingDir.resolve(stem + "_" + System.nanoTime() + ext);
    }

    /** Thrown inside the staging loop when a cancellation is observed mid-operation. */
    private static final class CancellationInterruptedException extends RuntimeException {
        CancellationInterruptedException() {
            super(null, null, false, false);
        }
    }

    /**
     * Read the authoritative cancellation state from the database, bypassing the first-level cache.
     *
     * <p>{@code processSession} is transactional, so {@code findById} would return the cached entity
     * and never observe a cancel committed by the request thread. The projection query always hits
     * the database.
     */
    private boolean isCancellationRequested(String sessionId) {
        try {
            return SessionStates.isCancellationRequested(
                    sessionRepository.findCancellationSnapshot(sessionId));
        } catch (Exception e) {
            // Never let a monitoring read abort staging; fail open to "not cancelled".
            log.warn("[Reload] Cancellation check failed for session {}: {}", sessionId, e.getMessage());
            return false;
        }
    }

    /**
     * Record the disposition of the in-flight operation and transition to CANCELLED (R5.3).
     * Called from the worker after it stops initiating new work.
     */
    private void finishCancelled(String sessionId, String actor, int completed, int failed, int total) {
        try {
            ReloadSessionEntity current = sessionRepository.findById(sessionId).orElse(null);
            if (current == null) {
                return;
            }
            SessionStates.apply(current, SessionState.CANCELLED, "SESSION_CANCELLED");
            current.setMessage("Cancelled after staging " + completed + " of " + total + " file(s)");
            sessionRepository.save(current);

            appendEvent(sessionId, "SESSION_CANCELLED",
                    "Session cancelled. Staged " + completed + " file(s), failed " + failed
                            + " of " + total + ". Unstarted files were not staged.",
                    actor, "CANCELLED");

            // The worker owns this session until it returns, so clearing pending rows now is safe.
            pendingFileRepository.deleteBySessionId(sessionId);
            pendingFileRepository.flush();
        } catch (Exception e) {
            log.error("[Reload] Failed to finalize cancellation for session {}: {}", sessionId, e.getMessage(), e);
        } finally {
            sseEventBroker.complete(sessionId);
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // File staging logic
    // ──────────────────────────────────────────────────────────────────────────

    private String stageFile(Path source, Path stagingDir, Path inboxDir,
                              String sessionId, String actor, String environment, String userLotId,
                              String suffixOverride, Integer archiveYear, Integer archiveMonth) throws IOException {
        String originalName = source.getFileName().toString();

        // 1. Copy source → staging.
        // R5.6: never overwrite a previous attempt's staged file. Use a collision-safe name so a
        // retry (or a same-named file from another lot) does not clobber an in-flight staging copy.
        Path stagingCopy = uniqueStagingPath(stagingDir, originalName);
        // No REPLACE_EXISTING: if another writer created the name between the check and the copy,
        // this throws rather than silently overwriting (R5.6).
        Files.copy(source, stagingCopy);
        log.debug("[Reload] Copied {} → {}", source, stagingCopy);
        appendEvent(sessionId, "FILE_STAGED", "Copied to staging: " + stagingCopy, actor, null);

        Path currentFile = stagingCopy;

        // Safe point 3a (R5.2/R5.3): the copy we started has completed, so its disposition is
        // recorded. We may stop here and leave the staged copy in place — do not move it to the
        // ETL inbox, because that would hand work to downstream after cancellation.
        if (isCancellationRequested(sessionId)) {
            appendEvent(sessionId, "FILE_DISPOSITION",
                    "Cancelled after copy; staged copy left at " + stagingCopy.getFileName()
                            + " and not delivered to the inbox", actor, "CANCELLED_AFTER_COPY");
            throw new CancellationInterruptedException();
        }

        // 2. Decompress .gz if needed
        if (originalName.toLowerCase().endsWith(".gz")) {
            String decompressedName = originalName.substring(0, originalName.length() - 3);
            Path decompressedPath = stagingDir.resolve(decompressedName);
            try (InputStream raw = Files.newInputStream(currentFile);
                 GZIPInputStream gz = new GZIPInputStream(raw)) {
                Files.copy(gz, decompressedPath, StandardCopyOption.REPLACE_EXISTING);
            }
            Files.deleteIfExists(currentFile);
            currentFile = decompressedPath;
            log.debug("[Reload] Decompressed → {}", currentFile);
            appendEvent(sessionId, "FILE_DECOMPRESSED", "Decompressed to: " + currentFile.getFileName(), actor, null);
        }

        // Safe point 3b: re-check before the irreversible move into the ETL-monitored inbox.
        if (isCancellationRequested(sessionId)) {
            throw new CancellationInterruptedException();
        }

        // 3. Transform filename: strip _MD5-<hash>, add _reloaded_yyyyMMddHHmmss
        String transformedName = transformFilename(currentFile.getFileName().toString(), suffixOverride);
        Path renamedInStaging = stagingDir.resolve(transformedName);
        Files.move(currentFile, renamedInStaging, StandardCopyOption.REPLACE_EXISTING);
        currentFile = renamedInStaging;
        log.debug("[Reload] Renamed → {}", transformedName);

        // 4. Move from staging to inbox root
        Path finalTarget = inboxDir.resolve(transformedName);
        Files.move(currentFile, finalTarget, StandardCopyOption.REPLACE_EXISTING);
        log.info("[Reload] Placed in inbox: {}", finalTarget);
        appendEvent(sessionId, "file_copied_to_env", "Placed in inbox: " + finalTarget, actor, null);

        // 5. Register as pending for ETL completion monitor
        registerPending(finalTarget, inboxDir, sessionId, actor, environment, transformedName, originalName, userLotId, archiveYear, archiveMonth);

        return transformedName;
    }

    /**
     * Transforms a filename:
     * - Remove .gz suffix (if still present)
     * - Remove _MD5-[32 hex chars]
     * - Remove any existing _reloaded_yyyyMMddHHmmss pattern
     * - Insert _reloaded_yyyyMMddHHmmss before the last extension
     */
    static String transformFilename(String name) {
        return transformFilename(name, null);
    }

    static String transformFilename(String name, String suffixOverride) {
        String clean = name.replaceAll("\\.gz$", "");
        clean = clean.replaceAll("_MD5-[0-9a-fA-F]{32}", "");
        clean = clean.replaceAll("_reloaded_\\d{14}", "");

        String suffix = (suffixOverride == null || suffixOverride.isBlank())
                ? "_reloaded_" + LocalDateTime.now().format(TS_FMT)
                : suffixOverride;
        int lastDot = clean.lastIndexOf('.');
        if (lastDot > 0) {
            return clean.substring(0, lastDot) + suffix + clean.substring(lastDot);
        }
        return clean + suffix;
    }

    private Map<String, String> buildPairedReloadSuffixMap(List<ReloadRequest.ReloadFileItem> inputs) {
        Map<String, String> out = new HashMap<>();
        for (ReloadRequest.ReloadFileItem item : inputs) {
            if (item == null || item.path() == null || item.path().isBlank()) continue;
            Path sourcePath;
            try {
                sourcePath = Path.of(item.path());
            } catch (Exception ignored) {
                continue;
            }
            if (!isSpdLsrPairCandidate(sourcePath)) continue;

            String pairKey = buildPairKey(sourcePath.getFileName().toString());
            if (pairKey == null || pairKey.isBlank()) continue;

            out.computeIfAbsent(pairKey, k -> "_reloaded_" + LocalDateTime.now().format(TS_FMT));
        }
        return out;
    }

    private String resolvePairedSuffixOverride(Path sourcePath,
                                               boolean ftTmtContext,
                                               Map<String, String> pairedReloadSuffixByBase) {
        if (!ftTmtContext || sourcePath == null || pairedReloadSuffixByBase == null || pairedReloadSuffixByBase.isEmpty()) {
            return null;
        }
        if (!isSpdLsrPairCandidate(sourcePath)) return null;
        String pairKey = buildPairKey(sourcePath.getFileName().toString());
        if (pairKey == null || pairKey.isBlank()) return null;
        return pairedReloadSuffixByBase.get(pairKey);
    }

    private boolean isFtTmtContext(String environment, String area, String testerType) {
        String env = environment == null ? "" : environment.toLowerCase(Locale.ROOT);
        String areaNorm = area == null ? "" : area.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        String tester = testerType == null ? "" : testerType.toLowerCase(Locale.ROOT);

        boolean envHasFtAndTmt = env.contains("ft") && env.contains("tmt");
        boolean areaIsFinalTest = areaNorm.contains("finaltest") || areaNorm.contains("finalt");
        boolean areaFtAndTesterTmt = areaNorm.contains("ft") && tester.contains("tmt");

        return envHasFtAndTmt || areaIsFinalTest || areaFtAndTesterTmt;
    }

    private boolean isSpdLsrPairCandidate(Path sourcePath) {
        if (sourcePath == null) return false;

        String fileName = sourcePath.getFileName() == null ? "" : sourcePath.getFileName().toString();
        String lower = fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".gz")) {
            lower = lower.substring(0, lower.length() - 3);
        }
        return lower.endsWith(".lsr") || lower.endsWith(".spd");
    }

    private String buildPairKey(String fileName) {
        if (fileName == null || fileName.isBlank()) return null;
        String clean = fileName;
        if (clean.toLowerCase(Locale.ROOT).endsWith(".gz")) {
            clean = clean.substring(0, clean.length() - 3);
        }
        clean = clean.replaceAll("_MD5-[0-9a-fA-F]{32}", "");
        clean = clean.replaceAll("_reloaded_\\d{14}", "");

        int lastDot = clean.lastIndexOf('.');
        if (lastDot <= 0) return null;
        String ext = clean.substring(lastDot + 1).toLowerCase(Locale.ROOT);
        if (!"lsr".equals(ext) && !"spd".equals(ext)) return null;

        return clean.substring(0, lastDot).toLowerCase(Locale.ROOT);
    }

    /**
     * Registers a file in the pending_files table so ReloadPendingMonitor
     * can track its ETL progress (Processed/ vs NotProcessed/).
     */
    @Transactional
    public void registerPending(Path absPath, Path inboxRoot, String sessionId, String actor,
                                 String environment, String fileName, String originalFileName, String userLotId,
                                 Integer archiveYear, Integer archiveMonth) {
        try {
            ReloadPendingFileEntity pending = new ReloadPendingFileEntity();
            pending.setAbsPath(absPath.toString());
            pending.setSessionId(sessionId);
            pending.setRequester(actor);
            pending.setEnvironment(environment);
            pending.setFileName(fileName);
            pending.setOriginalFileName(originalFileName);
            pending.setInboxRoot(inboxRoot.toString());
            pending.setCreatedAt(Instant.now());
            pending.setUserLotId(userLotId);
            pending.setArchiveYear(archiveYear);
            pending.setArchiveMonth(archiveMonth);
            // file_status defaults to 'pending' via entity field initializer
            pendingFileRepository.saveAndFlush(pending);
            log.info("[Reload] Registered pending file: sessionId={} env={} file={} absPath={} archiveYear={} archiveMonth={}",
                    sessionId, environment, fileName, absPath, archiveYear, archiveMonth);
        } catch (Exception e) {
            log.warn("[Reload] Failed to register pending file {} (sessionId={}, env={}): {}",
                    absPath, sessionId, environment, e.getMessage(), e);
        }
    }

    private static Integer extractYear(Path path) {
        if (path == null) return null;
        for (Path part : path) {
            String v = part.toString();
            if (v.matches("20\\d{2}")) {
                return Integer.parseInt(v);
            }
        }
        return null;
    }

    private static Integer extractMonth(Path path) {
        if (path == null) return null;
        for (Path part : path) {
            String v = part.toString().toLowerCase(Locale.ROOT);
            if (v.matches("0?[1-9]|1[0-2]")) {
                return Integer.parseInt(v);
            }
            switch (v) {
                case "jan": case "january": return 1;
                case "feb": case "february": return 2;
                case "mar": case "march": return 3;
                case "apr": case "april": return 4;
                case "may": return 5;
                case "jun": case "june": return 6;
                case "jul": case "july": return 7;
                case "aug": case "august": return 8;
                case "sep": case "september": return 9;
                case "oct": case "october": return 10;
                case "nov": case "november": return 11;
                case "dec": case "december": return 12;
            }
        }
        return null;
    }


    // ──────────────────────────────────────────────────────────────────────────
    // Helpers
    // ──────────────────────────────────────────────────────────────────────────

    private void appendEvent(String sessionId, String type, String message, String actor, String errorCode) {
        try {
            ReloadSessionEventEntity entity = new ReloadSessionEventEntity();
            entity.setSessionId(sessionId);
            entity.setEventTime(Instant.now());
            entity.setEventType(type);
            entity.setMessage(message);
            entity.setActor(actor);
            entity.setErrorCode(errorCode);
            ReloadSessionEventEntity saved = eventRepository.save(entity);

            // Push to SSE subscribers
            ReloadSessionEvent dto = new ReloadSessionEvent(
                    saved.getId(), sessionId, saved.getEventTime(), type, message, actor, errorCode
            );
            sseEventBroker.publish(sessionId, dto);
        } catch (Exception e) {
            log.warn("[Reload] Failed to append event type={}: {}", type, e.getMessage());
        }
    }
}
