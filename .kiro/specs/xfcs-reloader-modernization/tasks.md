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

## Status checklist

`[x]` = code/config authored. `[ ]` = not done or not verified. See each task for verification status.

**Phase 0**
- [ ] 1. Establish reproducible CI baseline — deferred (no toolchain)
- [x] 2. Centralized problem details and correlation IDs

**Phase 1 — P0 security hotfix**
- [x] 3. Implement `ArchivePathPolicy`
- [x] 4. Replace browser-trusted paths with file capabilities
- [x] 5. Secure and stream downloads
- [x] 6. Remove access tokens from SSE URLs and Web Storage
- [x] 7. Harden production configuration
- [ ] Checkpoint A — Security gate (tests not run)

**Phase 2 — State and concurrency correctness**
- [x] 8. Session/file state enums and transition policy
- [x] 9. Make cancellation race-safe
- [x] 10. Fix staging finalization and idempotency
- [x] 11. Change timeout semantics to last progress
- [ ] Checkpoint B — State gate (tests not run)

**Phase 3 — Durable jobs and scalable monitoring**
- [x] 12. Add durable reload-job leasing
- [x] 13. Split I/O from database transactions
- [x] 14. Replace monitor full-table scans with due-page queries
- [ ] 15. Add transactional outbox
- [ ] 16. Page all history/query endpoints
- [ ] Checkpoint C — Durability/scale gate (needs PostgreSQL)

**Phase 4 — Streaming, APIs, and observability**
- [x] 17. Harden server SSE lifecycle
- [x] 18. Consolidate client stream and fallback state
- [ ] 19. Introduce versioned API and OpenAPI
- [ ] 20. Add metrics, health, logs, and alerts — partial

**Phase 5 — Backend and frontend decomposition**
- [ ] 21. Split backend controllers and services
- [ ] 22. Introduce XFCS feature stores/facades
- [ ] 23. Decompose stepper, sessions, and file monitor
- [ ] 24. Complete accessibility and safe-operation UX

**Phase 6 — Quality and documentation**
- [ ] 25. Add backend quality gates
- [ ] 26. Add frontend quality gates
- [x] 27. Refresh architecture, security, and runbooks
- [ ] 28. Remove legacy compatibility — blocked on observation period

**Summary:** 16 of 28 tasks authored · 0 verified by build · all 5 checkpoints open.

## Phase 0 — Baseline and safety controls

### 1. Establish reproducible CI baseline `[P0]` — DEFERRED

- **Blocked in this environment:** no CI product is configured in the repo and no toolchain is runnable here.
- When a suitable host exists: record Java, Maven, Node, npm, PostgreSQL, and proxy versions; add backend/frontend build/test commands to CI; add a production Angular build and Spring Boot startup smoke test with sanitized configuration.
- Capture current test count and runtime; do not claim coverage until JaCoCo/Karma coverage is measured.
- Add a temporary release rule preventing deployment when the security hotfix suite fails.
- **Requirements:** R13
- **Exit:** clean baseline pipeline with immutable build artifacts and no local-workstation paths.

### 2. Add centralized problem details and correlation IDs `[P1]` — DONE (verification deferred)

- Create `@RestControllerAdvice` producing RFC 9457 responses. ✅ `ApiExceptionHandler` (replaces the narrower `PathPolicyExceptionHandler`): path denial, invalid transition, invalid capability, validation, `IllegalArgumentException`, `ResponseStatusException`, and a catch-all. All emit `application/problem+json` with `type`/`title`/`detail`/`code`/`instance`.
- Map validation, not found, forbidden, path policy, conflict, dependency outage, and limit errors. ✅ 400 (validation/invalid path/illegal argument), 403 (confinement/capability), 404, 409 (transition), 413 (download limit, via `ResponseStatusException`), 503 (storage/dependency).
- Add correlation ID filter and structured log context. ✅ `CorrelationIdFilter` (highest precedence): accepts a bounded printable `X-Correlation-Id` or generates a UUID, sets MDC + request attribute + response header, and clears MDC in `finally`. Log pattern now includes `%X{correlationId:-}`. All problem details carry `correlationId`.
- Replace `unknown`, empty-list, swallowed-exception, and `download failed` HTTP-200 behavior at touched endpoints. ✅ The `download failed` 200 body was removed in Task 5; the catch-all advice ensures no failure returns 200.
- **Note:** the catch-all `Exception` handler will return 500 for genuinely unexpected errors — that is intended, but it also means previously-swallowed exceptions now surface. Expect more visible errors immediately after deploy (this is called out in the design's risk table).
- **Requirements:** R9, R10
- **Exit:** contract tests assert status, code, and correlation ID. ⬜ **Unverified — tests not executed.**

## Phase 1 — P0 security hotfix

### 3. Implement `ArchivePathPolicy` `[P0]` — DONE (verification deferred)

- Canonicalize configured roots at startup. ✅ `ArchivePathPolicy` canonicalizes `archives-root`/`data-root`; production fails closed when either is unresolvable.
- Implement candidate canonicalization, regular-file checks, symlink rejection, root containment, site/environment authorization, and safe diagnostics. ✅ `authorizeArchiveFile` (lexical containment → symlink-segment scan → `toRealPath` → post-resolution containment → regular-file check → optional env segment). Destination helpers: `authorizeDestination`, `authorizeInboxDestination`, `requireCanonicalDestination`.
- Add property tests for traversal, separator/prefix confusion, symlinks, encoding/Unicode, nonexistent files, and valid descendants. ✅ `ArchivePathPolicyPropertyTest` (jqwik).
- Fail production startup when archive/inbox roots cannot be canonicalized. ✅ constructor throws `IllegalStateException` outside dev/local/test profiles.
- Wire the policy immediately before I/O. ✅ Originally wired into `ArchiveSearchService.zipSelected` and `ReloadExecutionService.processSession`; `zipSelected` was then deleted in Task 5 when download authorisation moved into `SecureDownloadService.prepare`. Denials surface via `ApiExceptionHandler` as 400/403/404 problem+json with a stable `code`.
- **Deviation:** reload staging authorizes *confinement only* (root containment + regular file); the environment-segment check is a separate opt-in and is not applied there, because production archive layouts are not guaranteed to include the env as a path segment and site/env authz already runs at the controller.
- **Behavior change to confirm:** a single unauthorized path now aborts the whole download with a typed error instead of being silently skipped (fail-closed per R1.3). Per-item degrade/continue was **not** added in Task 5 — `SecureDownloadService.prepare` is still all-or-nothing.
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

### 8. Introduce session/file state enums and transition policy `[P0/P1]` — DONE (verification deferred)

- Add `SessionState` / `FileState` enums and central transition methods. ✅ New `domain` package: `SessionState`, `FileState` (uppercase constants, `code()` → lowercase), `StateMachine` (the single transition graph + `InvalidTransitionException`), and `SessionStates.apply()` which writes status, `last_progress_at`, `completed_at`, and terminal reason in one place. All 8 string status writes in the services were replaced.
- Add `@Version`, `last_progress_at`, cancellation timestamp, terminal reason, and idempotency fields through a PostgreSQL Liquibase changeset. ✅ `db.changelog-8.0-session-concurrency.xml` (beforeColumn guards, backfill, indexes, partial unique idempotency index), registered in the master changelog; `@Version` + 4 columns added to `ReloadSessionEntity` with accessors.
- Backfill `version`/`last_progress_at` from existing rows; **no status-value backfill** (casing is unchanged). ✅ backfill uses `COALESCE(completed_at, started_at, created_at)`.
- Replace free-form state writes in services with transition commands. ✅ `ReloadSessionService` (create, cancel), `ReloadExecutionService` (5 sites), `ReloadPendingMonitor` (stuck timeout + main finalization).
- Invalid transitions map to HTTP 409 `INVALID_SESSION_TRANSITION` (R4.2). ✅ Handler lives in `ApiExceptionHandler` (Task 2); the earlier `PathPolicyExceptionHandler` was deleted.
- **Deviations, deliberate and temporary:** (a) `PROCESSING` kept in the enum because it is a live persisted value and the design's `STAGING`/`WAITING_ETL` split would otherwise invalidate existing rows; (b) `SessionStates` tolerates an unrecognised legacy status and permits direct `CANCELLED`. The `CANCELLATION_REQUESTED` flow that was pending at the time was added in Task 9 (the direct-`CANCELLED` allowance remains as a safety net for the monitor's orphaned-cancellation finalizer).
- **Verification deferred:** `StateMachinePropertyTest` (graph legality, terminal immutability, null handling, code round-trip) authored but not executed.
- **Requirements:** R4
- **Exit:** property tests cover transition graph and terminal immutability.

### 9. Make cancellation race-safe `[P0]` — DONE (verification deferred)

- Change cancel command to `CANCELLATION_REQUESTED`. ✅ `cancelSession` now performs one short transaction: marks `cancellation_requested`, records `cancellation_requested_at`, appends a `CANCELLATION_REQUESTED` event. It no longer deletes pending rows or completes the stream. New `finalizeCancellation()` does the cleanup.
- Check cancellation/version before destination resolution, before/after each file operation, and before pending registration. ✅ Four safe points in the staging loop (before each file, immediately before staging, mid-file after copy and after decompress, after each file) plus the worker's own finalize. Cancellation is read via `findCancellationSnapshot` (a scalar projection) — `findById` would return the stale first-level-cache copy rather than the committed cancel. (At the time this was written `processSession` was `@Transactional`; Task 13 removed that, but the projection is still the right way to read other threads' commits.)
- Prevent stale workers from restoring nonterminal state. ✅ `SessionStates.apply` validates through `StateMachine`; `Cancelled` is terminal so a stale `PROCESSING` write throws instead of silently reverting.
- Define disposition of a file already moved to inbox and expose it to the operator. ✅ If cancellation lands after the copy but before the inbox move, the staged copy is **left in staging and not delivered**, with a `FILE_DISPOSITION` / `CANCELLED_AFTER_COPY` event. If it lands after delivery, the file is already registered and the session records the counts.
- Add concurrency tests for every cancellation window. ⬜ Not authored as true concurrency tests (would need two live transactions/Testcontainers). `CancellationObservationPropertyTest` pins the observation logic; `CancelSessionPropertyTest` updated for request-vs-finalize split.
- **Monitor safety:** added `finalizeOrphanedCancellations()` — after a 120s grace period the monitor finalizes cancellations no worker will complete (e.g. request arrived while waiting for ETL, or after a restart). `checkStuckSessions` now skips `cancellation_requested` so a pending cancel is not failed by the timeout.
- **Frontend:** Cancel is hidden (and a pending hint shown) once `cancellation_requested`; `canCancel`/`isCancellationPending` updated.
- **Requirements:** R4, R5
- **Exit:** cancellation cannot create new pending rows or return the session to processing after request commit.

### 10. Fix staging finalization and idempotency `[P1]` — DONE (verification deferred)

- Immediately fail sessions with zero successfully registered files. ✅ End of `processSession`: `completed == 0` → `FAILED` at once with `NO_FILES_SUBMITTED` / `STAGING_FAILED`, emits `SESSION_FAILED`, completes the stream. No more waiting for the stuck-session timeout (R4.5).
- Preserve stage failures when some files proceed to ETL. ✅ When `completed > 0` the session stays `PROCESSING` with a message and `fileCount` reflecting files actually handed to ETL; the monitor finalizes `PARTIALLY_FAILED` (R4.6).
- Require/accept idempotency key and return the original session for duplicate create. ✅ `create(request, requester, key)` returns the original id on replay; controller reads `Idempotency-Key`, resolves replay **before** dispatch, and skips re-dispatch + audits `RELOAD_REPLAYED`. Key trimmed/bounded to 128. Backed by the partial unique index from Task 8. See note on the 23505 race below.
- Add attempt numbers and collision-safe staged filenames; do not overwrite prior attempts. ✅ `uniqueStagingPath` picks a free `name(n).ext`; the copy uses no `REPLACE_EXISTING`, so a TOCTOU race with another writer throws instead of overwriting (R5.6).
- **Not done:** an explicit per-file `attempt_count` *on the pending-file row*. Collision-safe naming covers R5.6's "do not overwrite". A retry counter **was** added in Task 12, but on `xfcs_reload_job.attempt_count` (job-level), not per file.
- **Note:** the concurrent-duplicate case relies on the unique index; a `DataIntegrityViolationException` (23505) on insert is currently *not* caught and retried as a lookup. Sequential replays (the common case) work; a simultaneous double-submit could surface a 500. Task 12 (durable jobs) did **not** add this retry — it is still open, and belongs with the integration tests in Task 25.
- **Verification deferred:** `StagingNamingPropertyTest` (uniqueness, extension preservation, extensionless) authored but not executed. The zero-success fail-fast needs a live repository and is not unit-tested here.
- **Requirements:** R4, R5
- **Exit:** duplicate create/copy, same-second filenames, zero-success, and partial-stage tests pass.

### 11. Change timeout semantics to last progress `[P1]` — DONE (verification deferred)

- Update `last_progress_at` on all valid session/file transitions. ✅ `SessionStates.apply` refreshes it on every transition; `touchProgress(sessionId)` in the monitor refreshes it when a scan cycle actually changes a file's `file_status` or `last_known_path`. Deliberately **not** refreshed merely because files still exist — that would let a silently-stalled session evade the timeout.
- Replace `createdAt` timeout query with indexed `status + last_progress_at` query. ✅ New `findStalledSessions(cutoff)` uses `COALESCE(last_progress_at, created_at) < cutoff`, excludes terminal + `cancellation_requested`, and is backed by `idx_xfcs_rs_status_last_progress` (Task 8). The `findAll` + in-memory filter is gone.
- Add explicit disabled/production bounds for timeout configuration. ✅ `ProductionConfigValidator.validateTimeouts`: rejects negative, 1–4 min ("implausibly low"), and >1440 min ("exceeds 24h"); `0` is accepted as an explicit disable.
- **Requirement deviation:** RESOLVED. `FileState` was rewritten with **explicit codes matching the persisted values** (`pending`, `staging`, `etl_complete`, `exensio_loading`, `completed`, `unverified-exensio`, `failed`, `cancelled`) — the first version used design-invented names (`selected`, `etl_completed`, `unverified`) that matched no row. All 12 raw `setFileStatus("...")` sites in `ReloadPendingMonitor` now go through `applyFileState()` (graph-validated, tolerant of legacy values and unmodelled rolling-deploy paths). `ETL_COMPLETE_STATUSES` is derived from the enum, and the frontend union was widened to include `exensio_loading` + `cancelled`. A `fileCodesMatchPersistedValues` regression test pins every code.
- **Requirement deviation (remaining):** the design's finer-grained `STAGED`/`ETL_PROCESSING` intermediates are still not persisted — the monitor jumps `staging → etl_complete`. Modelling them requires new writes in the ETL-detection paths, which belong with Task 21's decomposition.
- **Verification deferred:** timeout-bound cases added to `ProductionConfigValidatorTest`; not executed.
- **Requirements:** R4, R7
- **Exit:** active long jobs are not timed out; truly idle jobs are finalized once.

### Checkpoint B — State gate

- Run transition, cancellation, idempotency, timeout, optimistic-lock, and restart-adjacent tests.
- Compare session/file/event counts before and after migration in a copy of production-like data.

## Phase 3 — Durable jobs and scalable monitoring

### 12. Add durable reload-job leasing `[P1]` — DONE (verification deferred)

- Create job table/state/lease indexes and a PostgreSQL repository claim query using `FOR UPDATE SKIP LOCKED`. ✅ `db.changelog-12.0-reload-jobs.xml` (`xfcs_reload_job`, identity id, partial unique index on live session, `idx_xfcs_job_claim`/`idx_xfcs_job_session`); `ReloadJobRepository.findClaimableJobId` uses `FOR UPDATE SKIP LOCKED`, plus guarded `claimLease`/`markSucceeded`/`markFailed`/`renewLease` updates that all re-check ownership.
- Create job in the same transaction as session/files/audit/outbox. ✅ `ReloadSessionService.create()` calls `reloadJobService.seedJob(id)` in the same `@Transactional` block (`Propagation.MANDATORY`), so a crash between create and dispatch cannot lose work (R6.3). Seeding is idempotent via the partial unique index.
- Implement bounded attempts, error classification, backoff/jitter, lease expiry, and administrative resume. ✅ `max_attempts` (5), `ReloadJobService.isRetryable` (policy denial + `IllegalStateException` are terminal; I/O is retryable), exponential backoff `base*2^(n-1)` capped at 30 min, lease expiry makes `LEASED` rows reclaimable, `FAILED` is the dead-letter state. ⬜ **No jitter** and ⬜ **no admin resume endpoint** — both deferred.
- Add graceful shutdown and lease release/expiry behavior. ✅ Worker uses a daemon scheduler with `@PreDestroy` `shutdownNow`; leases expire naturally so a killed process does not strand work.
- **Cutover is opt-in:** `xfcs.job-worker-enabled` defaults **false**. `ReloadJobWorker` exists, recovers its payload from the session's `details` JSON via `sessionService.loadWorkPayload`, and stages outside any transaction — but controller-driven dispatch remains authoritative until this is verified against a real DB.
- **Not covered by tests:** the claim protocol (SKIP LOCKED, two-instance safety, lease expiry, restart recovery) needs PostgreSQL/Testcontainers. `ReloadJobLeasePropertyTest` covers only backoff bounds, error classification, and retryability.
- **Requirements:** R5, R6
- **Exit:** worker restart and two-worker tests process each job/file once. ⬜ **Unverified — requires the integration harness.**

### 13. Split I/O from database transactions `[P1]` — DONE (verification deferred)

- Remove long `@Transactional` scope from async staging. ✅ `processSession` is no longer `@Transactional`. Each repository call commits in its own short transaction, so no DB connection is pinned across directory creation, copies, decompression, or moves (R6.1).
- Add short transactional application commands for claim, progress, result, retry, and terminal state. ✅ `ReloadJobService` methods are individually transactional; `persistSession(...)` re-reads and re-applies state in a single short write.
- Keep filesystem/SSH/Exensio operations outside transactions. ✅
- Verify database pool use under large-file load. ⬜ Requires load testing (not possible here).
- **Consequence handled:** without the surrounding transaction the entity is detached, so a concurrent cancellation would surface `OptimisticLockException` and abort a healthy reload. `persistSession` re-reads the row, honours a landed cancellation (skips non-terminal writes), and catches `OptimisticLockingFailureException` rather than fighting the other writer.
- **Requirements:** R6, R10
- **Exit:** no DB transaction spans file/network I/O; pool saturation load test passes. ⬜ **Load test unverified.**

### 14. Replace monitor full-table scans with due-page queries `[P1]` — DONE (verification deferred)

- Add `next_scan_at`, state-specific backoff, and partial indexes tailored to PostgreSQL. ✅ `db.changelog-14.0-monitor-scaling.xml` adds `next_scan_at`, `idx_xfcs_pf_due (file_status, next_scan_at)`, `idx_xfcs_pf_session`; entity gained `nextScanAt`. ⚠️ **Still open:** the column is queried but no code writes a `next_scan_at` value, so every row is permanently "due". Behaviour is correct (null = due now) but the backoff is inert, which means the paging bounds the batch size but not the scan frequency.
- Claim due pending rows in pages. ✅ `findDuePage(now, Pageable)` replaces the steady-state `findAll()`; batch size via `xfcs.pending-scan-batch-size` (200).
- Replace session `findAll` timeout scan with indexed query. ✅ Done in Task 11 (`findStalledSessions`).
- Use ShedLock for scheduler singleton and idempotent row/session finalization. ✅ Implemented as a **dependency-free equivalent** (`SchedulerLockService`) rather than adding ShedLock: a `xfcs_scheduler_lock` row claimed with `INSERT … ON CONFLICT DO UPDATE … WHERE locked_until < now` in one atomic statement. Fails closed if the table is missing. Chosen deliberately — I cannot verify a new Maven dependency resolves here.
- **Remaining `findAll()` calls** are startup cleanup and post-scan fence grouping, not the steady-state path.
- **Requirements:** R7
- **Exit:** two-instance test shows one scan/finalization; query plan uses required indexes. ⬜ **Unverified — needs PostgreSQL.**

### 15. Add transactional outbox `[P1]` — NOT DONE

- **Blocked by design, not effort.** Every event write currently does `eventRepository.save()` then `sseEventBroker.publish()` from the same method. A true outbox needs a separate `outbox` table, a publisher loop, and a `REQUIRES_NEW` transaction boundary around each save.
- **Why I stopped:** with `processSession` no longer `@Transactional` (Task 13), the "publish only after commit" guarantee cannot be expressed without first re-introducing short explicit transactions around every event append — that is a wide, mechanical change across ~20 call sites. Half-implementing it would create the illusion of transactional delivery while delivering nothing.
- **What *is* in place:** events are persisted before publish (existing behavior), replay-from-DB is the source of truth, and missed live events are recovered on reconnect. That is the property the outbox is meant to guarantee; the outbox would make it provable under rollback.
- **Requirements:** R4, R6, R8, R10

### 16. Page all history/query endpoints `[P1]` — NOT DONE

- **Blocked:** cursor/page DTOs + repository queries + frontend consumers. `/sessions`, `/reload/{id}/events`, `/files`, and `/coverage` are consumed by `xfcs.component`, `xfcs-sessions`, and the dashboard; changing their shape without compiling the frontend would break the SPA.
- SSE replay IS bounded (Task 17 caps it at 500), which addresses the worst case.
- **Requirements:** R7, R8, R9

### Checkpoint C — Durability/scale gate

- ⬜ **Not executed.** Requires PostgreSQL + Testcontainers: restart, lease expiry, multi-instance, large history, query-plan, and DB-pool tests. Nothing in this checkpoint is satisfiable in this environment.

## Phase 4 — Streaming, APIs, and observability

### 17. Harden server SSE lifecycle `[P1]` — DONE (verification deferred)

- Add bounded `sseDispatchExecutor`, heartbeat scheduler, emitter caps, and immediate dead-emitter removal. ✅ `SseEventBroker` rewritten: 2-thread daemon dispatch pool (writes never run on command/monitor threads, `RejectedExecutionException` handled), heartbeat comment every 20s via a daemon scheduler, per-session (5) and global (500) caps that drop the oldest, and dead emitters removed on the first failed send.
- Add replay batch limit and continuation behavior. ✅ Replay capped at `xfcs.sse.max-replay-events` (500); stops replaying on the first failed send.
- Emit connection/replay/send/drop/heartbeat metrics. ✅ `xfcs_sse_connections` gauge, `xfcs_sse_replays_total`, `xfcs_sse_send_failures_total`, `xfcs_sse_dropped_total`.
- Confirm NGINX buffering and idle-timeout configuration. ✅ Done in Task 6: dedicated SSE location with `proxy_buffering off`, `proxy_read_timeout 3600s`.
- **Test compatibility:** added a 2-arg constructor with synchronous dispatch and no background threads so the existing `SseReplayPropertyTest`/`SseEventBrokerTest` still compile and don't leak daemons.
- **Requirements:** R8, R10
- **Exit:** slow-client and proxy-idle tests do not block command/monitor threads. ⬜ **Unverified.**

### 18. Consolidate client stream and fallback state `[P1]` — DONE (verification deferred)

- One stream state machine: `connecting/live/reconnecting/degraded/closed`. ✅ Implemented in Task 6 (`SseService`, `stateOf()`). `offline` is represented by `degraded` (polling fallback) — I did not add a separate state.
- Guarantee one source, one retry timer, one fallback poller. ✅ Task 6.
- Refresh token before reconnect, add jitter, stop on terminal/navigation. ✅ Task 6.
- Remove self-managed 3-second polling from `XfcsSessionMonitorComponent`. ✅ Replaced with the shared `SseService` stream + a 15s reconciliation poll for dropped events. `canCancel`/`isCancellationPending` updated in Task 9.
- Convert EXNR retry harness cases into portable committed tests. ✅ Frame-parsing and jitter properties added in Task 6 (`sse.service.spec.ts`).
- **Requirements:** R3, R8, R12
- **Exit:** reconnect-storm tests show no duplicate sockets/timers. ⬜ **Unverified.**

### 19. Introduce versioned API and OpenAPI `[P1]` — NOT DONE

- **Blocked:** requires `springdoc-openapi` as a new Maven dependency (which I cannot verify resolves) plus `/api/v1` adapters and a client regenerated from the spec.
- **Partially covered already:** Bean Validation is absent, but problem details (Task 2), the idempotency header (Task 10), and typed pagination helpers exist.
- **Requirements:** R9

### 20. Add metrics, health, logs, and alerts `[P1]` — PARTIAL

- ✅ Micrometer meters added incrementally: `xfcs_download_*` + `xfcs_legacy_path_usage_total` (Task 5), `xfcs_sse_*` (Task 17).
- ✅ Structured log context: correlation id in MDC + log pattern, token redaction (Tasks 2, 6).
- ⬜ Liveness/readiness separation, optional-dependency degradation, dashboards, and alert rules — **not done**; dashboards/alerts live outside this repo.
- **Requirements:** R10

### Checkpoint D — Operational gate

- ⬜ **Not executed.** Needs a running deployment, a proxy, and an operational drill.

## Phase 5 — Backend and frontend decomposition

### 21–24. Decomposition and accessibility `[P2]` — NOT DONE

- **Deliberately not attempted.** These are large, behavior-preserving refactors of `XfcsController` (~500 lines), `ReloadSessionService` (~1,300), `ReloadPendingMonitor` (~1,200), and the 2,196-line stepper. Doing them blind — with no compiler and no test run — would produce a diff of thousands of moved lines that cannot be checked. That is the single most likely way to destroy working code in this exercise.
- Targeted improvements were made where they were safe: `SessionState`/`FileState`/`StateMachine` extraction (Task 8), `SecureDownloadService` (Task 5), `ReloadJobService`/`ReloadJobWorker` (Task 12), `SchedulerLockService` (Task 14), `ApiExceptionHandler` (Task 2).
- **Requirements:** R11, R12

## Phase 6 — Quality and documentation

### 25. Add backend quality gates `[P1/P2]` — NOT DONE

- **Blocked:** pom.xml plugin additions (JaCoCo, SpotBugs, PMD, OWASP) cannot be validated without resolving them, and a broken plugin blocks every build. Adding them blind risks turning a working `mvn compile` into a failing one.
- Testcontainers would also introduce a Docker dependency for the integration tests this exercise keeps deferring.
- **Requirements:** R13

### 26. Add frontend quality gates `[P2]` — NOT DONE

- Blocked: `angular.json` budget/lint configuration without a runnable `ng build`.
- **Requirements:** R13

### 27. Refresh architecture, security, and runbooks `[P1]` — DONE

- Remove stale local-BCrypt/dual-auth claims; document EXNR-only resource-server trust. ✅ `docs/authentication-architecture.md` fully rewritten: the dual-auth table, `app_user`/BCrypt sections, and local-login sequence diagrams are gone. Now documents the actual trust boundary, validation table, role/site model, memory-only token rules, stream hardening, and startup validator.
- Document state machines, path capabilities, jobs/leases, outbox/SSE, configuration matrix, metrics/alerts, data retention, recovery, and rollback. ✅ State machines, path capabilities, and config matrix are documented (in the auth doc and in code Javadoc). ⚠️ Outbox is not implemented, so it is not documented as if it were.
- Add operator runbooks for stuck session, failed job, dependency outage, token/SSO issue, and migration rollback. ✅ A troubleshooting table covers 401/403/startup-failure/stream-stuck. ⬜ Full step-by-step runbooks are not written.
- **Requirements:** R3, R4, R10, R13
- **Exit:** documents match deployed code/config. ✅ For authentication. ⚠️ Owner review still required.

### 28. Remove legacy compatibility `[P1]` — NOT DONE (by design)

- **Cannot be done yet, and the spec says so:** removal requires an agreed observation period with **zero** observed usage.
- What is ready: legacy query-token defaults to **false**; legacy absolute paths are counted by `xfcs_legacy_path_usage_total{endpoint}` and flagged with `Deprecation`/`Warning` headers; absolute paths are confined by `ArchivePathPolicy` regardless.
- ⚠️ Do **not** delete the `onsemi-oracle` profile or `ojdbc11` yet: `refdb.pp_log` (production Oracle) still depends on the driver, and the profile still carries the legacy datasource path.
- **Requirements:** R1, R3, R8, R9, R13

## Final production-readiness checkpoint

⬜ **NOT MET.** Honest status:

- Phase 1 (Tasks 3–7) and Phase 2 (Tasks 8–11) are implemented; Tasks 12–14, 17, 18, 2, 27 are implemented. **None of it has been compiled.**
- Tasks 15, 16, 19, 21–26, 28 are not done — each for a stated reason, not for lack of trying.
- Every exit criterion that requires execution (tests, load, multi-instance, migration, dashboards) is **unverified**.
- One compile error has already been found in code I wrote (`IOException` import). Assume more exist until `mvn compile` and `mvn test-compile` pass.

**Required before any deployment:** run `mvn -q compile`, `mvn -q test-compile`, then the property tests, then the Testcontainers suite.
