package com.onsemi.cim.apps.exensio.xfcsreloader.web;

import com.onsemi.cim.apps.exensio.xfcsreloader.config.XfcsProperties;
import com.onsemi.cim.apps.exensio.xfcsreloader.repository.ReloadPendingFileRepository;
import com.onsemi.cim.apps.exensio.xfcsreloader.repository.ReloadSessionRepository;
import com.onsemi.cim.apps.exensio.xfcsreloader.service.ArchiveSearchService;
import com.onsemi.cim.apps.exensio.xfcsreloader.service.EnvConfigService;
import com.onsemi.cim.apps.exensio.xfcsreloader.service.EnvFolderResolver;
import com.onsemi.cim.apps.exensio.xfcsreloader.service.ExensioPreCheckService;
import com.onsemi.cim.apps.exensio.xfcsreloader.service.FileCapabilityService;
import com.onsemi.cim.apps.exensio.xfcsreloader.service.ReloadSessionService;
import com.onsemi.cim.apps.exensio.xfcsreloader.service.SecureDownloadService;
import com.onsemi.cim.apps.exensio.xfcsreloader.service.SseEventBroker;
import com.onsemi.cim.apps.exensio.xfcsreloader.service.XfcsAuditService;
import com.onsemi.cim.apps.exensio.xfcsreloader.config.SiteAuthorizationService;
import com.onsemi.cim.apps.exensio.xfcsreloader.web.dto.*;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@RestController
@RequestMapping("/api/xfcs")
public class XfcsController {

    private static final Logger log = LoggerFactory.getLogger(XfcsController.class);

    private final EnvConfigService envConfigService;
    private final ReloadSessionService reloadSessionService;
    private final ArchiveSearchService archiveSearchService;
    private final XfcsProperties xfcsProperties;
    private final EnvFolderResolver envFolderResolver;
    private final SseEventBroker sseEventBroker;
    private final ReloadSessionRepository reloadSessionRepository;
    private final ReloadPendingFileRepository reloadPendingFileRepository;
    private final ExensioPreCheckService exensioPreCheckService;
    private final SiteAuthorizationService siteAuthorization;
    private final XfcsAuditService auditService;
    private final FileCapabilityService fileCapabilityService;
    private final SecureDownloadService secureDownloadService;

    public XfcsController(EnvConfigService envConfigService,
                          ReloadSessionService reloadSessionService,
                          ArchiveSearchService archiveSearchService,
                          XfcsProperties xfcsProperties,
                          EnvFolderResolver envFolderResolver,
                          SseEventBroker sseEventBroker,
                          ReloadSessionRepository reloadSessionRepository,
                          ReloadPendingFileRepository reloadPendingFileRepository,
                          ExensioPreCheckService exensioPreCheckService,
                          SiteAuthorizationService siteAuthorization,
                          XfcsAuditService auditService,
                          FileCapabilityService fileCapabilityService,
                          SecureDownloadService secureDownloadService) {
        this.envConfigService = envConfigService;
        this.reloadSessionService = reloadSessionService;
        this.archiveSearchService = archiveSearchService;
        this.xfcsProperties = xfcsProperties;
        this.envFolderResolver = envFolderResolver;
        this.sseEventBroker = sseEventBroker;
        this.reloadSessionRepository = reloadSessionRepository;
        this.reloadPendingFileRepository = reloadPendingFileRepository;
        this.exensioPreCheckService = exensioPreCheckService;
        this.siteAuthorization = siteAuthorization;
        this.auditService = auditService;
        this.fileCapabilityService = fileCapabilityService;
        this.secureDownloadService = secureDownloadService;
    }

    @GetMapping("/ping")
    public Map<String, Object> ping() {
        return Map.of("ok", true, "ts", Instant.now().toString());
    }

    @GetMapping("/envs")
    public List<EnvYearRange> envs(Authentication authentication) {
        assertFeatureEnabled();
        return authorizedEnvs(authentication, envConfigService.loadEnvs());
    }

    /**
     * Resolves which environments match the given site/area/testerType combination.
     * All three params are optional — omit to see all. Returns matching EnvYearRange records.
     */
    @GetMapping("/envs/resolve")
    public List<EnvYearRange> resolveEnvs(
            @RequestParam(required = false) String site,
            @RequestParam(required = false) String area,
            @RequestParam(required = false) String testerType,
            Authentication authentication) {
        assertFeatureEnabled();
        if (site != null && !site.isBlank() && !siteAuthorization.canAccess(authentication, site)) {
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN, "Site not authorized by EXNR");
        }
        return authorizedEnvs(authentication, envConfigService.loadEnvs()).stream()
                .filter(e -> (site == null || site.isBlank() || site.equalsIgnoreCase(e.siteName()))
                          && (area == null || area.isBlank() || area.equalsIgnoreCase(e.areaCode()))
                          && (testerType == null || testerType.isBlank() || testerType.equalsIgnoreCase(e.testerType())))
                .toList();
    }

    @GetMapping("/cache/info")
    public EnvConfCacheInfo cacheInfo() {
        assertFeatureEnabled();
        return envConfigService.getCacheInfo();
    }

    @PostMapping("/cache/refresh")
    @PreAuthorize("hasAnyRole('ADMIN','SUPER_ADMIN','SUPERADMIN')")
    public EnvConfCacheInfo refreshCache(Authentication authentication) {
        assertFeatureEnabled();
        EnvConfCacheInfo info = envConfigService.refreshNow();
        auditService.record(authentication, "CACHE_REFRESH", null, null, true, "Environment cache refreshed");
        return info;
    }

    @PostMapping("/test")
    public Map<String, String> testPost(@RequestBody Map<String, Object> body) {
        log.info("[Xfcs] /test POST ENTERED body={}", body);
        return Map.of("status", "ok");
    }

    @PostMapping("/archive/search")
    @PreAuthorize("@siteAuthorization.canAccess(authentication, #criteria.site())")
    public SearchResponse search(@RequestBody SearchCriteria criteria, Authentication authentication) {
        assertFeatureEnabled();
        log.info("[Xfcs] /archive/search called with criteria: {}", criteria);
        List<SearchResult> results = archiveSearchService.search(criteria);
        log.info("[Xfcs] /archive/search returned {} results", results.size());
        int maxResults = xfcsProperties.getSearchMaxResults();
        int displayLimit = xfcsProperties.getSearchDisplayLimit();
        return SearchResponse.of(results, results.size(), maxResults, displayLimit);
    }

    @PostMapping("/lots/exensio-precheck")
    public ExensioPreCheckResponse exensioPreCheck(@RequestBody ExensioPreCheckRequest request, Authentication authentication) {
        assertFeatureEnabled();
        assertEnvironmentAuthorized(authentication, request.environment());
        return exensioPreCheckService.check(request);
    }

    @GetMapping("/archive/find-lots")
    public List<ArchiveLotDetail> findLots(@RequestParam("environment") String environment,
                                           @RequestParam(value = "lot", required = false) String lot,
                                           @RequestParam(value = "wafer", required = false) String wafer,
                                           Authentication authentication) {
        assertFeatureEnabled();
        assertEnvironmentAuthorized(authentication, environment);
        return archiveSearchService.findLots(environment, lot, wafer);
    }

    @PostMapping("/files/download")
    @PreAuthorize("isAuthenticated()")
    public void download(@RequestBody DownloadFilesRequest request,
                         Authentication authentication,
                         jakarta.servlet.http.HttpServletResponse response) {
        assertFeatureEnabled();

        // Phase 1: resolve + authorize + measure, all BEFORE committing the response so a denial
        // or limit breach becomes a typed HTTP error rather than a truncated 200 body.
        List<String> resolvedPaths = resolveDownloadPaths(request, authentication);
        SecureDownloadService.PreparedDownload prepared;
        try {
            prepared = secureDownloadService.prepare(resolvedPaths);
        } catch (SecureDownloadService.DownloadLimitExceededException limit) {
            auditService.record(authentication, "DOWNLOAD_REJECTED", null, null, false,
                    "limit=" + limit.limit());
            throw SecureDownloadService.toResponseStatus(limit);
        }

        // Phase 2: commit headers and stream.
        response.setStatus(HttpStatus.OK.value());
        response.setContentType(MediaType.APPLICATION_OCTET_STREAM_VALUE);
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION,
                ContentDisposition.attachment().filename(prepared.suggestedFilename()).build().toString());
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        // Signal the compatibility window for legacy absolute-path requests (Task 28 removal).
        if (request.paths() != null && !request.paths().isEmpty()) {
            response.setHeader("Deprecation", "true");
            response.setHeader("Warning", "299 - \"paths is deprecated; use fileIds\"");
        }

        try {
            SecureDownloadService.StreamResult result =
                    secureDownloadService.stream(prepared, response.getOutputStream());
            auditService.record(authentication, "DOWNLOAD", null, null,
                    result.failedEntries() == 0,
                    "result=" + result.resultLabel()
                            + " entries=" + result.entriesAdded()
                            + " failed=" + result.failedEntries()
                            + " bytes=" + result.bytesWritten());
        } catch (IOException ioFailure) {
            // Headers are already sent; record the terminal outcome, never fabricate a 200 body.
            log.warn("[Download] Stream aborted (client disconnect or I/O failure): {}", ioFailure.getMessage());
            auditService.record(authentication, "DOWNLOAD", null, null, false, "aborted");
        }
    }

    @PostMapping("/reload")
    @PreAuthorize("@siteAuthorization.canAccess(authentication, #request.site())")
    public ReloadSession createReload(@RequestBody ReloadRequest request,
                                      @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
                                      Authentication authentication) {
        assertFeatureEnabled();
        String requester = authentication.getName().trim().toLowerCase(Locale.ROOT);
        // Resolve signed capabilities to authorized absolute paths before dispatch. Legacy raw
        // paths remain subject to ArchivePathPolicy inside ReloadExecutionService at stage time.
        List<ReloadRequest.ReloadFileItem> files = resolveReloadFiles(request, authentication);

        // Does this key already exist? If so, this is a replay: return the original session and
        // do NOT dispatch processing again (that would duplicate work) — R5.5.
        boolean replay = idempotencyKey != null && !idempotencyKey.isBlank()
                && !reloadSessionService.findExistingIdempotentSession(requester, idempotencyKey).isEmpty();

        String id = reloadSessionService.create(request, requester, idempotencyKey);

        if (!replay) {
            // Dispatch async processing AFTER the create() transaction commits,
            // so the async thread can find the session entity in the DB.
            reloadSessionService.dispatchProcessing(id, requester, files);
            auditService.record(authentication, "RELOAD_CREATED", id, request.site(), true,
                    "environment=" + request.environment());
        } else {
            auditService.record(authentication, "RELOAD_REPLAYED", id, request.site(), true,
                    "idempotent replay");
        }
        return new ReloadSession(id);
    }

    @GetMapping("/reload/{sessionId}")
    @PreAuthorize("@siteAuthorization.canAccessSession(authentication, #sessionId)")
    public ReloadStatus status(@PathVariable String sessionId) {
        assertFeatureEnabled();
        return reloadSessionService.getStatus(sessionId);
    }

    @GetMapping("/reload/{sessionId}/events")
    @PreAuthorize("@siteAuthorization.canAccessSession(authentication, #sessionId)")
    public List<ReloadSessionEvent> events(@PathVariable String sessionId) {
        assertFeatureEnabled();
        return reloadSessionService.getEvents(sessionId);
    }

    @GetMapping(value = "/reload/{sessionId}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @PreAuthorize("@siteAuthorization.canAccessSession(authentication, #sessionId)")
    public SseEmitter streamSession(@PathVariable String sessionId,
                                    @RequestParam(required = false) Long lastEventId) {
        assertFeatureEnabled();
        return sseEventBroker.subscribe(sessionId, lastEventId != null ? lastEventId : 0L);
    }

    @GetMapping("/reload/{sessionId}/files")
    @PreAuthorize("@siteAuthorization.canAccessSession(authentication, #sessionId)")
    public List<FileStatusDto> sessionFiles(@PathVariable String sessionId) {
        assertFeatureEnabled();
        return reloadSessionService.getSessionFiles(sessionId);
    }

    @PostMapping("/reload/{sessionId}/cancel")
    @PreAuthorize("@siteAuthorization.canAccessSession(authentication, #sessionId)")
    public ResponseEntity<?> cancelSession(@PathVariable String sessionId, Authentication authentication) {
        assertFeatureEnabled();
        String site = reloadSessionRepository.findById(sessionId).map(e -> e.getSite()).orElse(null);
        try {
            ReloadStatus status = reloadSessionService.cancelSession(sessionId);
            auditService.record(authentication, "RELOAD_CANCELLED", sessionId, site, true, null);
            return ResponseEntity.ok(status);
        } catch (ReloadSessionService.SessionAlreadyTerminalException e) {
            auditService.record(authentication, "RELOAD_CANCEL_REJECTED", sessionId, site, false, "Session already terminal");
            return ResponseEntity.status(org.springframework.http.HttpStatus.CONFLICT)
                    .body(Map.of("error", "SESSION_ALREADY_TERMINAL"));
        }
    }

    @GetMapping("/envs/{environment}/info")
    public Map<String, Object> envInfo(@PathVariable("environment") String environment, Authentication authentication) {
        assertFeatureEnabled();
        assertEnvironmentAuthorized(authentication, environment);
        List<EnvYearRange> envs = envConfigService.loadEnvs();
        EnvYearRange env = envs.stream()
                .filter(e -> e.environment() != null && e.environment().equalsIgnoreCase(environment))
                .findFirst()
                .orElse(null);

        // Resolve real inbox and cfg path via .mgr → .cfg chain
        EnvFolderResolver.EnvResolutionInfo resolution = envFolderResolver.resolveEnvDetails(environment);

        String cfgPath;
        String inboxPath;
        String stagingPath;

        if (resolution != null && resolution.inboxPath() != null) {
            cfgPath    = resolution.cfgFilePath();
            inboxPath  = resolution.inboxPath();
            stagingPath = Path.of(inboxPath).resolve(xfcsProperties.getStagingFolder()).toString();
        } else {
            // Fallback: unable to resolve via .mgr; show best-guess paths
            var cacheInfo = envConfigService.getCacheInfo();
            cfgPath  = "REMOTE".equalsIgnoreCase(cacheInfo.lastSource())
                    ? xfcsProperties.getRemoteEnvConfPath()
                    : xfcsProperties.getEnvConfPath();
            inboxPath   = Path.of(xfcsProperties.getDataRoot(), environment).toString();
            stagingPath = Path.of(inboxPath, xfcsProperties.getStagingFolder()).toString();
        }

        // Count files currently in the staging (dearchive) folder
        long count = 0;
        try {
            Path staging = Path.of(stagingPath);
            if (Files.exists(staging)) {
                try (var s = Files.walk(staging, 1)) {
                    count = s.filter(Files::isRegularFile).count();
                }
            }
        } catch (Exception ignored) {
            count = 0;
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("environment", environment);
        out.put("cfgPath", cfgPath);
        out.put("inboxPath", inboxPath);
        out.put("stagingPath", stagingPath);
        out.put("fileCount", (int) Math.min(count, Integer.MAX_VALUE));
        out.put("active", env != null && env.active());
        out.put("resolvedViaMgr", resolution != null);
        if (resolution != null) {
            out.put("rawInboxPath", resolution.rawInboxPath());
            out.put("outboxPath", resolution.outboxPath());
            out.put("locationCode", resolution.locationCode());
            out.put("logPath", resolution.logPath());
        }
        return out;
    }

    @GetMapping("/sessions")
    public List<ReloadStatus> sessions(Authentication authentication) {
        assertFeatureEnabled();
        if (siteAuthorization.isAdmin(authentication)) {
            return reloadSessionService.all();
        } else {
            String requester = authentication == null ? "unknown" : authentication.getName();
            return reloadSessionService.byRequester(requester);
        }
    }

    @GetMapping("/dashboard")
    public DashboardData dashboard() {
        assertFeatureEnabled();
        List<String> terminalStatuses = List.of("completed", "failed", "partially_failed", "cancelled");

        int total = (int) reloadSessionRepository.count();
        int completed = (int) reloadSessionRepository.countByStatusIgnoreCase("completed");
        int failed = (int) reloadSessionRepository.countByStatusIgnoreCase("failed");
        int activeSessions = (int) reloadSessionRepository.countByStatusNotIn(terminalStatuses);
        int pendingFiles = (int) reloadPendingFileRepository.count();
        int stuckTimeoutMin = xfcsProperties.getStuckSessionTimeoutMin();

        List<String> recentLots = reloadSessionService.getRecentLots(10);

        return new DashboardData(
                Instant.now().toString(),
                total,
                completed,
                failed,
                recentLots,
                activeSessions,
                pendingFiles,
                stuckTimeoutMin
        );
    }

    @GetMapping("/reload/coverage")
    @PreAuthorize("hasAnyRole('ADMIN','USER','SUPER_ADMIN')")
    public List<?> getFileCoverage(
            @RequestParam(required = false) String environment,
            @RequestParam(defaultValue = "day") String granularity,
            @RequestParam(required = false) String dateFrom,
            @RequestParam(required = false) String dateTo,
            Authentication authentication) {
        assertFeatureEnabled();
        if (environment == null || environment.isBlank()) {
            if (!siteAuthorization.isAdmin(authentication)) {
                throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN, "Choose an authorized environment");
            }
        } else {
            assertEnvironmentAuthorized(authentication, environment);
        }
        return reloadSessionService.getFileCoverage(environment, granularity, dateFrom, dateTo);
    }


    private List<EnvYearRange> authorizedEnvs(Authentication authentication, List<EnvYearRange> envs) {
        if (siteAuthorization.isAdmin(authentication)) return envs;
        return envs.stream().filter(env -> siteAuthorization.canAccess(authentication, env.siteName())).toList();
    }

    private void assertEnvironmentAuthorized(Authentication authentication, String environment) {
        EnvYearRange env = envConfigService.loadEnvs().stream()
                .filter(e -> e.environment() != null && e.environment().equalsIgnoreCase(environment))
                .findFirst()
                .orElseThrow(() -> new org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.NOT_FOUND, "Environment not found"));
        if (!siteAuthorization.canAccess(authentication, env.siteName())) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.FORBIDDEN, "Site not authorized by EXNR");
        }
    }

    /**
     * Resolve a download request to a list of absolute archive paths.
     *
     * <p>Preferred input is {@code fileIds} (signed capabilities). Each capability is verified,
     * expiry-checked, site-authorized, and re-confined by {@link ArchivePathPolicy}. The deprecated
     * {@code paths} field is still accepted for the compatibility window but is subject to the same
     * path policy at zip time, so it can never escape the archive root.
     */
    private List<String> resolveDownloadPaths(DownloadFilesRequest request, Authentication authentication) {
        List<String> resolved = new ArrayList<>();
        if (request == null) {
            return resolved;
        }
        if (request.fileIds() != null) {
            for (String fileId : request.fileIds()) {
                if (fileId == null || fileId.isBlank()) {
                    continue;
                }
                FileCapabilityService.Capability capability = verifyCapability(fileId, authentication);
                resolved.add(fileCapabilityService.resolveToAbsolute(capability));
            }
        }
        // Deprecated compatibility adapter: each legacy path is re-authorized by the policy inside
        // SecureDownloadService.prepare before any I/O, so it can never escape the archive root.
        // Usage is counted so the field can be removed once the metric reaches zero (Task 28).
        if (request.paths() != null && !request.paths().isEmpty()) {
            secureDownloadService.recordLegacyPathUsage("download");
            resolved.addAll(request.paths());
        }
        return resolved;
    }

    /**
     * Verify a capability and enforce that its site is one the caller may access. Rejects expired,
     * tampered, or foreign-site capabilities as forbidden.
     */
    private FileCapabilityService.Capability verifyCapability(String fileId, Authentication authentication) {
        FileCapabilityService.Capability capability;
        try {
            capability = fileCapabilityService.verify(fileId);
        } catch (FileCapabilityService.InvalidCapabilityException ex) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.FORBIDDEN, "Invalid or expired file reference");
        }
        String site = capability.site();
        if (site != null && !site.isBlank() && !siteAuthorization.canAccess(authentication, site)) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.FORBIDDEN, "Site not authorized by EXNR");
        }
        return capability;
    }

    /**
     * Resolve reload file items to authorized absolute paths.
     *
     * <p>Items carrying a {@code fileId} are trusted only through capability verification; the
     * resulting absolute path is what gets staged. Items with only a legacy {@code path} are passed
     * through unchanged — {@link ReloadExecutionService} still runs them through
     * {@link ArchivePathPolicy} before any I/O, so they cannot escape the archive root.
     */
    private List<ReloadRequest.ReloadFileItem> resolveReloadFiles(ReloadRequest request, Authentication authentication) {
        List<ReloadRequest.ReloadFileItem> out = new ArrayList<>();
        if (request == null) {
            return out;
        }
        if (request.files() != null) {
            for (ReloadRequest.ReloadFileItem item : request.files()) {
                if (item == null) {
                    continue;
                }
                if (item.fileId() != null && !item.fileId().isBlank()) {
                    FileCapabilityService.Capability capability = verifyCapability(item.fileId(), authentication);
                    out.add(new ReloadRequest.ReloadFileItem(
                            item.fileId(),
                            fileCapabilityService.resolveToAbsolute(capability),
                            item.userLotId()));
                } else {
                    // Legacy path-only item: policy-checked at stage time; count for removal (Task 28).
                    secureDownloadService.recordLegacyPathUsage("reload");
                    out.add(item);
                }
            }
        }
        // Deprecated filePaths list: convert to items so the executor stages them (policy-checked).
        if ((out.isEmpty()) && request.filePaths() != null && !request.filePaths().isEmpty()) {
            secureDownloadService.recordLegacyPathUsage("reload");
            for (String path : request.filePaths()) {
                if (path != null && !path.isBlank()) {
                    out.add(new ReloadRequest.ReloadFileItem(null, path, null));
                }
            }
        }
        return out;
    }

    private void assertFeatureEnabled() {
        if (!xfcsProperties.isFeatureEnabled()) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                    "XFCS feature is disabled"
            );
        }
    }
}
