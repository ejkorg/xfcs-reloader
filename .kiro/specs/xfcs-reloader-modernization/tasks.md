# Implementation Plan: XFCS Reloader Production Hardening and Modernization

## Task conventions

- `[P0]` blocks production expansion.
- Every task includes tests and documentation needed to meet its exit criteria.
- Requirements are referenced as `R#`.
- Checkpoints require clean backend/frontend CI and a reviewed operational result.

### Environment constraints (2026-12-07)

The development environment has **no CI and no runnable toolchains** — Maven, Node, Java, Git, Python, and Perl are unavailable. Only pure file edits are executable here.

- Tasks whose verification requires building, migrating, or running tests are **authoring-only** in this environment: write the code/config/changesets and mark the verification step as **deferred**. Do not claim a task complete on the basis of an unrun build.
- **Task 1 (CI baseline) is deferred entirely** until a host with the toolchain is available. Do not attempt to author CI configuration against an unknown CI product.
- **Application DB is PostgreSQL**; Oracle remains only for the production `refdb.pp_log` read path. See `design.md` §1a.
- **Secrets come from `.onsemi-shared.env`** on the deployment host (systemd `EnvironmentFile=`, EXNR pattern). Never add secrets to `application*.yml` or the repo.
- **Status values stay lowercase**; introduce typed enums without changing stored or wire casing. See `design.md` §1a.

## Phase 0 — Baseline and safety controls

### 1. Establish reproducible CI baseline `[P0]` — DEFERRED

- **Blocked in this environment:** no CI product is configured in the repo and no toolchain is runnable here.
- When a suitable host exists: record Java, Maven, Node, npm, PostgreSQL, and proxy versions; add backend/frontend build/test commands to CI; add a production Angular build and Spring Boot startup smoke test with sanitized configuration.
- Capture current test count and runtime; do not claim coverage until JaCoCo/Karma coverage is measured.
- Add a temporary release rule preventing deployment when the security hotfix suite fails.
- **Requirements:** R13
- **Exit:** clean baseline pipeline with immutable build artifacts and no local-workstation paths.

### 2. Add centralized problem details and correlation IDs `[P1]`

- Create `@RestControllerAdvice` producing RFC 9457 responses.
- Map validation, not found, forbidden, path policy, conflict, dependency outage, and limit errors.
- Add correlation ID filter and structured log context.
- Replace `unknown`, empty-list, swallowed-exception, and `download failed` HTTP-200 behavior at touched endpoints.
- **Requirements:** R9, R10
- **Exit:** contract tests assert status, code, and correlation ID.

## Phase 1 — P0 security hotfix

### 3. Implement `ArchivePathPolicy` `[P0]` — DONE (verification deferred)

- Canonicalize configured roots at startup. ✅ `ArchivePathPolicy` canonicalizes `archives-root`/`data-root`; production fails closed when either is unresolvable.
- Implement candidate canonicalization, regular-file checks, symlink rejection, root containment, site/environment authorization, and safe diagnostics. ✅ `authorizeArchiveFile` (lexical containment → symlink-segment scan → `toRealPath` → post-resolution containment → regular-file check → optional env segment). Destination helpers: `authorizeDestination`, `authorizeInboxDestination`, `requireCanonicalDestination`.
- Add property tests for traversal, separator/prefix confusion, symlinks, encoding/Unicode, nonexistent files, and valid descendants. ✅ `ArchivePathPolicyPropertyTest` (jqwik).
- Fail production startup when archive/inbox roots cannot be canonicalized. ✅ constructor throws `IllegalStateException` outside dev/local/test profiles.
- Wire the policy immediately before I/O. ✅ `ArchiveSearchService.zipSelected` and `ReloadExecutionService.processSession` now authorize every path before copying; denials surface via `PathPolicyExceptionHandler` as 400/403/404 problem+json with a stable `code`.
- **Deviation:** reload staging authorizes *confinement only* (root containment + regular file); the environment-segment check is a separate opt-in and is not applied there, because production archive layouts are not guaranteed to include the env as a path segment and site/env authz already runs at the controller.
- **Behavior change to confirm:** a single unauthorized path now aborts the whole download with a typed error instead of being silently skipped (fail-closed per R1.3). Per-item degrade/continue belongs to Task 5 (`SecureDownloadService`).
- **Verification deferred:** property tests authored but not executed (no Maven/JDK here).
- **Requirements:** R1
- **Exit:** no archive file can be read/staged without passing the policy immediately before I/O.

### 4. Replace browser-trusted paths with file capabilities `[P0]` — DONE (verification deferred)

- Add capability table or signed capability service with TTL and immutable file metadata. ✅ `FileCapabilityService`: HMAC-SHA256 signed, URL-safe Base64 token carrying `v1|site|env|size|mtime|expiry|relativePath`. TTL configurable via `xfcs.file-capability-ttl-seconds` (default 900s). Key is domain-separated (HMAC-derived) from the JWT secret so the two can never be confused. Stateless → multi-instance safe, no migration.
- Change archive-search DTO to return `fileId`; retain absolute path only as server-side metadata and optionally a sanitized display path. ✅ `SearchResult` gains `fileId` (first field); `path` retained and documented display-only/deprecated. Capability issued in both search code paths (`searchDir`, `searchWithFindCommand`).
- Change download/reload DTOs to accept file IDs. ✅ `DownloadFilesRequest(fileIds, paths)` and `ReloadFileItem(fileId, path, userLotId)`. Controller resolves `fileIds` → absolute path via verify + `ArchivePathPolicy`; enforces capability site against the caller.
- Add a temporary compatibility adapter that validates legacy paths with `ArchivePathPolicy` and emits a deprecation metric/header. ✅ Legacy `paths`/`path`/`filePaths` are accepted but routed through `ArchivePathPolicy` (no escape possible); deprecated-path use is counted via `xfcs_legacy_path_usage_total{endpoint}` and download responses carry `Deprecation`/`Warning` headers for the removal window (Task 28).
- Frontend sends `fileId` and falls back to `path` only when the capability is absent. ✅ `xfcs-stepper` and `xfcs.component` updated for download and reload; models updated.
- **Verification deferred:** property tests (`FileCapabilityPropertyTest`) authored but not executed.
- **Note:** pre-existing `/files/download` had no `@PreAuthorize`; it now requires an authenticated principal and site-checks every capability. Per-site authorization is enforced on the capability path; legacy raw paths are still only confinement-checked.
- **Requirements:** R1, R2, R9
- **Exit:** new frontend sends no trusted absolute path; legacy unsafe paths are rejected.

### 5. Secure and stream downloads `[P0]` — DONE (verification deferred)

- Move download logic into `SecureDownloadService`. ✅ New service with a two-phase `prepare` (authorize + measure, before headers) / `stream` (write ZIP) design; buffered `ArchiveSearchService.zipSelected` removed.
- Prevalidate all file capabilities and authorization. ✅ `prepare` re-runs `ArchivePathPolicy.authorizeArchiveFile` on every path immediately before streaming (R1.5), dedupes canonical duplicates, and enforces count/per-file/total limits before any byte is written. Endpoint is `@PreAuthorize("isAuthenticated()")` and site-checks every capability.
- Stream ZIP output; enforce configured file count, individual/total byte, and duration limits. ✅ `ZipOutputStream` straight to `HttpServletResponse` (no `ByteArrayOutputStream`); limits via `xfcs.download-max-files|file-bytes|total-bytes|duration-seconds`; the duration deadline is checked between 64 KiB chunks (bounds even a single large slow copy); `DownloadLimitExceededException` → HTTP 413.
- Generate deterministic unique entry names and handle client disconnect. ✅ `uniqueEntryName` (deterministic, `(n)` suffixes on collision, strips path separators) + fixed entry timestamps; mid-stream `IOException` is recorded as an aborted audit event, never a fabricated 200 body.
- Add audit and metrics without sensitive paths. ✅ Audit `DOWNLOAD`/`DOWNLOAD_REJECTED` with result/entries/failed/bytes (no paths). Micrometer `xfcs_download_entries_total` / `xfcs_download_bytes_total` / `xfcs_download_duration_seconds` tagged only by `result` (low-cardinality, AD-11); `xfcs_legacy_path_usage_total{endpoint}` counts deprecated-path traffic. Tests assert no path/user/session/lot tags leak.
- Headers: `application/octet-stream`, safe `Content-Disposition`, `X-Content-Type-Options: nosniff`, `Cache-Control: no-store` (R2.7). Legacy-path requests also get `Deprecation: true` + `Warning: 299` for the removal window.
- **Verification deferred:** `SecureDownloadPropertyTest` (streaming, limits, duplicate names, determinism, denial-before-I/O, metrics, cardinality) authored but not executed.
- **Frontend:** group-download counts fixed to use `fileIds`/`legacyPaths` (previously referenced a removed `paths` local).
- **Requirements:** R1, R2, R10
- **Exit:** security and large-stream integration tests pass with bounded heap.

### 6. Remove access tokens from SSE URLs and Web Storage `[P0]` — DONE (verification deferred)

- Port the EXNR reusable stream-state concepts into a shared XFCS `SseConnection` using authenticated fetch streaming. ✅ `sse.service.ts` rewritten on `fetch` + `ReadableStream`: sends `Authorization: Bearer`, parses SSE frames (`id`/`data`, CRLF, comment heartbeats, multi-line data), isolates malformed frames, one source + one retry timer + one poller per session, bounded back-off with ±20% jitter, `NgZone.run` re-entry, `AbortController` teardown. Exposes `StreamState` (`connecting|live|reconnecting|degraded|closed`) via `stateOf()`; `live` is only set after `response.ok`.
- Add memory-only token handling; initialize/renew through the EXNR HttpOnly refresh cookie. ✅ `AuthService` no longer reads/writes `sessionStorage`; `initializeSession()` always refreshes from EXNR; `getToken()` is memory-only; `setSession`/`clearSession` proactively **remove** any token left by older builds.
- Stop writing `accessToken` to session/local storage. ✅ Verified: only `removeItem` calls remain.
- Set legacy query-token mode default to false; redact sensitive query parameters at proxy/app logs. ✅ `RELOADER_SSE_LEGACY_QUERY_TOKEN_ENABLED` default flipped to `false`; backend logback pattern redacts `token|authorization|access_token`; NGINX `log_format xfcs_redacted` replaces any query string containing `token` with `[redacted]` (normal query strings preserved); SSE proxy location now disables buffering and raises read timeout.
- Add migration telemetry and a dated removal task. ✅ Existing `sse_legacy_token_auth_total` counter/log retained; removal tracked in Task 28.
- **Verification deferred:** `sse.service.spec.ts` extended with frame-parsing properties + jitter bounds; not executed (no Node toolchain here).
- **Note:** `credentials: 'omit'` on the stream — auth is header-only, never a cookie, so no cross-site credential leakage. The refresh cookie is only used by `AuthService` against the EXNR endpoint.
- **Requirements:** R3, R8
- **Exit:** browser/network/proxy logs contain no bearer token; stream reconnect survives access-token renewal.

### 7. Harden production configuration `[P0/P1]` — DONE (verification deferred)

- Add typed production configuration validator. ✅ `ProductionConfigValidator` (`@PostConstruct`) fails startup with an actionable list of every insecure setting; skips all checks under dev/local/test profiles.
- Require strong JWT secret, approved issuer, HTTPS CORS allowlist, strict SSH host-key verification, readable known-hosts file, and external secret values. ✅ Rejects known-placeholder/`<32-byte` secrets, blank issuer, wildcard origins, any `http://` origin, and (when SSH is actually used — `remote-enabled` **or** `mgr/cfg-read-mode=REMOTE`) `remote-strict-host-key=false` or an unreadable known_hosts path.
- Source all secrets from the server-side `.onsemi-shared.env` loaded via the systemd `EnvironmentFile=` (EXNR pattern). `application-onsemi-postgresql.yml` must reference `${VAR:}` only — remove any hardcoded credentials present in `application-onsemi-oracle.yml` today. ✅ Removed the hardcoded Oracle datasource password and `refdb.pplog` password from `application-onsemi-oracle.yml`; both now `${XFCS_ORACLE_PASSWORD}` / `${PPLOG_DB_PASSWORD}`. Verified no remaining hardcoded secrets in any profile.
- Separate local/dev defaults from production profile; retire the `onsemi-oracle` profile as the app-datasource profile. ✅ Production CORS in `application-onsemi-postgresql.yml` is HTTPS-only via `${SECURITY_ALLOWED_ORIGINS}`; `remote-strict-host-key` defaults `true` in the Oracle profile; `SecurityConfig` legacy-token default aligned to `false`.
- Restrict actuator exposure and verify API docs are admin-only. ✅ Actuator exposure was already `health,info` with `/actuator/**` gated to ADMIN; unchanged and confirmed.
- **Verification deferred:** `ProductionConfigValidatorTest` (weak/short secret, HTTP/wildcard origin, SSH host-key when `mgr-read-mode=REMOTE`, unreadable known_hosts, valid config passes, dev skip) authored but not executed.
- **Note:** `onsemi-oracle` profile still exists for the legacy Oracle *datasource* path; Task 28 removes it. It no longer contains secrets.
- **Requirements:** R3, R10, R13
- **Exit:** production startup fails closed for every insecure configuration test case.

### Checkpoint A — Security gate

- Run arbitrary-path, symlink, authorization matrix, CORS, query-token rejection, secret validation, SSH trust, streaming download, and log-redaction tests.
- Conduct focused threat-model review.
- **Exit:** all P0 security acceptance criteria pass.

## Phase 2 — State and concurrency correctness

### 8. Introduce session/file state enums and transition policy `[P0/P1]`

- Add `SessionState` / `FileState` enums and central transition methods. Constants are uppercase in Java; persisted and serialized values are **lowercase** (`@Enumerated(STRING)` with a lowercase-mapped value, or an explicit `code()` accessor). Do **not** change stored or wire casing.
- Add `@Version`, `last_progress_at`, cancellation timestamp, terminal reason, and idempotency fields through a PostgreSQL Liquibase changeset.
- Backfill `version`/`last_progress_at` from existing rows; **no status-value backfill** (casing is unchanged). Add constraints/indexes after verification.
- Replace free-form state writes in services with transition commands.
- **Verification deferred:** property tests must be authored but cannot be run in this environment.
- **Requirements:** R4
- **Exit:** property tests cover transition graph and terminal immutability.

### 9. Make cancellation race-safe `[P0]`

- Change cancel command to `CANCELLATION_REQUESTED`.
- Check cancellation/version before destination resolution, before/after each file operation, and before pending registration.
- Prevent stale workers from restoring nonterminal state.
- Define disposition of a file already moved to inbox and expose it to the operator.
- Add concurrency tests for every cancellation window.
- **Requirements:** R4, R5
- **Exit:** cancellation cannot create new pending rows or return the session to processing after request commit.

### 10. Fix staging finalization and idempotency `[P1]`

- Immediately fail sessions with zero successfully registered files.
- Preserve stage failures when some files proceed to ETL.
- Require/accept idempotency key and return the original session for duplicate create.
- Add attempt numbers and collision-safe staged filenames; do not overwrite prior attempts.
- **Requirements:** R4, R5
- **Exit:** duplicate create/copy, same-second filenames, zero-success, and partial-stage tests pass.

### 11. Change timeout semantics to last progress `[P1]`

- Update `last_progress_at` on all valid session/file transitions.
- Replace `createdAt` timeout query with indexed `status + last_progress_at` query.
- Add explicit disabled/production bounds for timeout configuration.
- **Requirements:** R4, R7
- **Exit:** active long jobs are not timed out; truly idle jobs are finalized once.

### Checkpoint B — State gate

- Run transition, cancellation, idempotency, timeout, optimistic-lock, and restart-adjacent tests.
- Compare session/file/event counts before and after migration in a copy of production-like data.

## Phase 3 — Durable jobs and scalable monitoring

### 12. Add durable reload-job leasing `[P1]`

- Create job table/state/lease indexes and a PostgreSQL repository claim query using `FOR UPDATE SKIP LOCKED` (PostgreSQL supports this natively — no Oracle workaround needed).
- Create job in the same transaction as session/files/audit/outbox.
- Implement bounded attempts, error classification, backoff/jitter, lease expiry, and administrative resume.
- Add graceful shutdown and lease release/expiry behavior.
- **Requirements:** R5, R6
- **Exit:** worker restart and two-worker tests process each job/file once.

### 13. Split I/O from database transactions `[P1]`

- Remove long `@Transactional` scope from async staging.
- Add short transactional application commands for claim, progress, result, retry, and terminal state.
- Keep filesystem/SSH/Exensio operations outside transactions.
- Verify database pool use under large-file load.
- **Requirements:** R6, R10
- **Exit:** no DB transaction spans file/network I/O; pool saturation load test passes.

### 14. Replace monitor full-table scans with due-page queries `[P1]`

- Add `next_scan_at`, state-specific backoff, and partial indexes tailored to PostgreSQL.
- Claim due pending rows in pages using `FOR UPDATE SKIP LOCKED`.
- Replace session `findAll` timeout scan with indexed query.
- Use ShedLock for scheduler singleton and idempotent row/session finalization.
- **Requirements:** R7
- **Exit:** two-instance test shows one scan/finalization; query plan uses required indexes.

### 15. Add transactional outbox `[P1]`

- Insert events/outbox with state transitions.
- Publish only after commit; add retry metadata and ordered reading.
- Reconcile old direct `eventRepository.save + sse.publish` call sites.
- Define multi-instance wake-up via PostgreSQL `LISTEN/NOTIFY` (now viable — PostgreSQL is the app DB) while retaining DB replay as truth.
- **Requirements:** R4, R6, R8, R10
- **Exit:** rollback publishes nothing; committed events are eventually delivered once to projections and at least once to transport with client deduplication.

### 16. Page all history/query endpoints `[P1]`

- Add cursor/page DTOs and maximum limits for sessions, files, events, search, and coverage.
- Replace full event replay filtering with `id > afterId order by id limit` repository query.
- Add retention/archival policy and migration for event indexes.
- **Requirements:** R7, R8, R9
- **Exit:** million-row performance test remains bounded and stable.

### Checkpoint C — Durability/scale gate

- Run restart, lease expiry, multi-instance, large history, query-plan, and DB-pool tests.
- Verify no steady-state repository `findAll` remains in worker/monitor/query paths.

## Phase 4 — Streaming, APIs, and observability

### 17. Harden server SSE lifecycle `[P1]`

- Add bounded `sseDispatchExecutor`, heartbeat scheduler, emitter caps, and immediate dead-emitter removal.
- Add replay batch limit and continuation behavior.
- Emit connection/replay/send/drop/heartbeat metrics.
- Confirm NGINX buffering and idle-timeout configuration.
- **Requirements:** R8, R10
- **Exit:** slow-client and proxy-idle tests do not block command/monitor threads.

### 18. Consolidate client stream and fallback state `[P1]`

- Implement one stream state machine: `connecting/live/reconnecting/degraded/offline/closed`.
- Guarantee one source, one retry timer, one fallback poller.
- Refresh token before reconnect, add jitter, stop on terminal/navigation.
- Remove self-managed 3-second polling from `XfcsSessionMonitorComponent`.
- Convert the useful EXNR retry harness cases into portable committed tests.
- **Requirements:** R3, R8, R12
- **Exit:** reconnect-storm tests show no duplicate sockets/timers; UI state matches transport state.

### 19. Introduce versioned API and OpenAPI `[P1]`

- Add `/api/v1/xfcs` contracts and adapters for legacy endpoints.
- Add Bean Validation, enums, typed pagination, idempotency header, and problem details.
- Generate OpenAPI and protect docs as admin-only.
- Add deprecation headers/metrics and removal dates.
- **Requirements:** R9
- **Exit:** contract tests and generated client compile; legacy compatibility tests pass.

### 20. Add metrics, health, logs, and alerts `[P1]`

- Add Micrometer meters defined in the design.
- Separate liveness/readiness and optional-dependency degradation.
- Add structured logs/audit context and redaction tests.
- Build dashboards and alert rules for pending lag, retry exhaustion, stuck sessions, SSE failure, dependency outage, and path denials.
- **Requirements:** R10
- **Exit:** operational drill can identify and trace one failed reload without database ad hoc queries.

### Checkpoint D — Operational gate

- Run proxy/SSE, token renewal, typed-error, metrics-cardinality, log-redaction, health, and alert tests.
- Perform restart and graceful-shutdown drill.

## Phase 5 — Backend and frontend decomposition

### 21. Split backend controllers and services `[P2]`

- Create archive, reload command, reload query/stream, environment, dashboard, and admin controllers.
- Decompose `ReloadSessionService` and `ReloadPendingMonitor` by design responsibility.
- Add architecture tests enforcing dependency direction.
- Remove direct controller-repository access.
- **Requirements:** R11
- **Exit:** each module has focused tests and no behavior regression.

### 22. Introduce XFCS feature stores/facades `[P2]`

- Add archive-search and reload-session stores.
- Move HTTP/stream orchestration out of components.
- Centralize selection, activity dedup/order, status, files, commands, loading, and errors.
- Use typed models and eliminate avoidable `any`.
- **Requirements:** R12
- **Exit:** components contain presentation behavior rather than transport/workflow orchestration.

### 23. Decompose stepper, sessions, and file monitor `[P2]`

- Extract step-specific components and pure parsing/selection utilities.
- Split sessions table, session details, charts, file rows, and activity feed.
- Adopt `OnPush`, signals, deterministic teardown, track functions, and virtual scroll.
- Establish component complexity/line budget in CI.
- **Requirements:** R12
- **Exit:** target components meet the agreed budget and have component tests.

### 24. Complete accessibility and safe-operation UX `[P2]`

- Keyboard/focus test all dialogs and tables.
- Add text/icon state cues, accessible live regions, reduced-motion support, contrast fixes, and typed error/correlation display.
- Improve cancellation/retry confirmations with irreversible-effect explanation.
- **Requirements:** R12
- **Exit:** automated accessibility checks pass and manual keyboard review has no blocker.

## Phase 6 — Quality and documentation

### 25. Add backend quality gates `[P1/P2]`

- Add JaCoCo thresholds, SpotBugs/PMD/Checkstyle (or agreed equivalents), OWASP dependency check, Testcontainers profile, and architecture tests.
- Add migration forward-compatibility test and production-profile startup test.
- **Requirements:** R13
- **Exit:** gates block regressions with documented exception process.

### 26. Add frontend quality gates `[P2]`

- Add lint/type-check, coverage threshold, property tests, component tests, accessibility checks, and bundle budgets.
- Replace workstation-specific scratch harness paths.
- **Requirements:** R13
- **Exit:** clean reproducible CI on supported runners.

### 27. Refresh architecture, security, and runbooks `[P1]`

- Remove stale local-BCrypt/dual-auth claims; document EXNR-only resource-server trust.
- Document state machines, path capabilities, jobs/leases, outbox/SSE, configuration matrix, metrics/alerts, data retention, recovery, and rollback.
- Add operator runbooks for stuck session, failed job, dependency outage, token/SSO issue, and migration rollback.
- **Requirements:** R3, R4, R10, R13
- **Exit:** documents match deployed code/config and pass owner review.

### 28. Remove legacy compatibility `[P1]`

- Verify zero use of absolute-path request fields, query-token SSE, unpaged endpoints, and legacy polling for the agreed observation period.
- Delete flags/adapters/deprecated DTO fields and stale migrations/docs.
- Retire the `onsemi-oracle` app-datasource profile and its hardcoded credentials. Keep `ojdbc11` **only** for the `refdb.pp_log` read path (`PpLogQueryService`); remove any Oracle-specific schema/migration artifacts for the application DB.
- **Requirements:** R1, R3, R8, R9, R13
- **Exit:** no bearer token in URLs/storage; no trusted browser path; no duplicate polling architecture; Oracle is used only for `pp_log`.

## Final production-readiness checkpoint

- All P0 acceptance criteria and security tests pass.
- State/cancellation/retry/restart and two-instance tests pass.
- Migration and rollback smoke tests pass on production-like data.
- Large download/history/load tests remain within agreed CPU, heap, DB-pool, and latency budgets.
- Dashboards/alerts/runbooks are verified through an operational drill.
- Architecture and security owners approve the final threat model and residual risks.
