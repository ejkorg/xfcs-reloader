# Requirements: XFCS Reloader Production Hardening and Modernization

## 1. Introduction

This specification improves the existing XFCS Reloader without replacing its Spring Boot, Angular, Liquibase, PostgreSQL/Oracle/Snowflake, SSH, and EXNR identity foundations. The work closes urgent security and concurrency gaps, makes reload processing durable and observable, bounds resource use, and decomposes the frontend and backend into maintainable feature units.

## 2. Goals

- Confine every file read, download, copy, move, and decompression operation to an authorized archive/inbox boundary.
- Remove bearer tokens from URLs and browser storage.
- Make reload state transitions deterministic under cancellation, retry, restart, and concurrent workers.
- Support large histories and multiple application instances without full-table scans or duplicate scheduled work.
- Provide reliable, authenticated real-time updates with bounded reconnect and server resource use.
- Establish stable API contracts, operational metrics, quality gates, and current documentation.
- Improve frontend usability, accessibility, and maintainability while preserving the established workflow.

## 3. Non-goals

- Replacing EXNR as the identity provider.
- Replacing the ETL pipeline, archive layout, Oracle/Snowflake dependencies, or the Exensio contract.
- Rewriting the application into microservices.
- Copying EXNR's entire UI or domain model.

## 4. Glossary

- **Archive Root:** Configured base directory containing source archive files eligible for search/download/reload.
- **Canonical Path:** A normalized real path with symbolic links resolved.
- **Reload Job:** Durable work record that stages one reload session's files.
- **Session State:** One of `CREATED`, `STAGING`, `WAITING_ETL`, `LOADING_EXENSIO`, `CANCELLATION_REQUESTED`, `COMPLETED`, `PARTIALLY_FAILED`, `FAILED`, or `CANCELLED`.
- **Terminal State:** `COMPLETED`, `PARTIALLY_FAILED`, `FAILED`, or `CANCELLED`.
- **Last Progress:** Time of the most recent committed session or file state transition.
- **Outbox Event:** Persisted domain event published to SSE after transaction commit.
- **Path Capability:** Opaque, short-lived server-issued identifier representing one authorized archive file.

## 5. Requirements

### R1 — Authorized path confinement (P0)

**User story:** As a security owner, I need every file operation to remain within the user's authorized archive and destination roots so that application access cannot become arbitrary server filesystem access.

#### Acceptance criteria

1. WHEN archive search returns a file, THE Backend SHALL return a server-issued path capability or immutable file identifier instead of requiring the browser to resubmit a trusted absolute path.
2. WHEN download or reload is requested, THE Backend SHALL resolve each capability to a canonical path and verify that the path is below an authorized archive root for the requested site/environment.
3. THE Backend SHALL reject absolute paths, relative traversal, alternate path encodings, symlink escapes, non-regular files, device files, and files outside the authorized root with HTTP 400 or 403 and a stable error code.
4. THE Backend SHALL canonicalize both the candidate path and allowlisted root with `toRealPath` before containment comparison.
5. THE Backend SHALL revalidate authorization and path containment immediately before reading or staging a file; validation at search time alone SHALL NOT be sufficient.
6. WHEN an inbox/staging destination is resolved, THE Backend SHALL verify that it is below the configured environment root and SHALL reject unsafe or unresolved fallback destinations in production.
7. THE Backend SHALL log path-policy denials without logging secrets or full bearer tokens.
8. Property tests SHALL cover traversal, separator variants, symlinks, prefix-confusion paths, Unicode/encoding variants, nonexistent paths, and allowed descendants.

### R2 — Secure downloads and bounded resource use (P0/P1)

**User story:** As an operator, I need downloads to be safe and predictable so that a large request cannot exhaust application memory or expose unauthorized files.

#### Acceptance criteria

1. THE download endpoint SHALL accept only authorized path capabilities/file IDs.
2. THE Backend SHALL stream ZIP output to the HTTP response and SHALL NOT construct the full archive in a `ByteArrayOutputStream`.
3. THE Backend SHALL enforce configurable maximum file count, maximum total uncompressed bytes, maximum individual file bytes, and maximum execution duration.
4. IF two files have the same basename, THE Backend SHALL generate deterministic unique ZIP entries without overwriting or producing an invalid ZIP.
5. IF a file changes between selection and download, THE Backend SHALL fail that item with a stable error or use a validated immutable version; it SHALL NOT silently substitute another file.
6. I/O failures SHALL produce a typed non-2xx response when headers have not been committed and a structured terminal audit event otherwise.
7. THE response SHALL include safe content disposition, `nosniff`, and no-store caching headers.
8. Integration tests SHALL cover large streaming downloads, client disconnect, duplicate names, limit violations, and partial I/O failure.

### R3 — EXNR identity and token hardening (P0)

**User story:** As a security owner, I need XFCS to consume EXNR identity without leaking access tokens so that authentication material is not exposed in URLs, logs, or persistent browser storage.

#### Acceptance criteria

1. THE Frontend SHALL NOT place an access token in a URL, query string, route, local storage, or session storage.
2. THE Frontend SHALL keep the short-lived access token in memory and use the EXNR HttpOnly refresh cookie to acquire a token during initialization and renewal.
3. THE real-time client SHALL send `Authorization: Bearer` through an authenticated fetch-stream implementation, or the backend SHALL expose a same-origin HttpOnly-cookie/BFF stream.
4. THE Backend query-token compatibility flag SHALL default to false in every profile.
5. Query-token support SHALL be removed after one release with zero observed compatibility use; access logs SHALL redact sensitive query keys during the transition.
6. THE Backend SHALL continue to validate signature, algorithm, issuer, `token_use`, subject, expiry, roles, and sites.
7. Production startup SHALL fail if the JWT secret is missing/default/short, allowed origins include non-approved HTTP origins, or strict SSH host-key checking is disabled.
8. CORS SHALL use an explicit HTTPS allowlist; wildcard origin patterns SHALL NOT be used with credentials.
9. Authorization tests SHALL exercise every role × endpoint × site combination, including direct API calls that bypass UI guards.

### R4 — Explicit session and file state machines (P0/P1)

**User story:** As an operator, I need each reload to have one unambiguous state so that the UI, monitor, audit log, and retry behavior agree.

#### Acceptance criteria

1. THE Backend SHALL implement the session states defined in the glossary and a single transition policy.
2. THE Backend SHALL reject invalid transitions with HTTP 409 and a stable `INVALID_SESSION_TRANSITION` code.
3. THE session row SHALL contain an optimistic-lock version and `last_progress_at`.
4. EVERY committed session/file transition SHALL update `last_progress_at` and append exactly one corresponding outbox/domain event in the same transaction.
5. WHEN no file is successfully registered after staging, THE session SHALL transition immediately to `FAILED`; it SHALL NOT remain `PROCESSING` until timeout.
6. WHEN some files fail to stage and others enter the ETL flow, THE session SHALL preserve the failed count and later finalize as `PARTIALLY_FAILED` when appropriate.
7. Terminal states SHALL be immutable except through an explicit, audited administrative recovery command.
8. State-machine property tests SHALL cover all valid/invalid transitions and concurrent transition attempts.

### R5 — Cancellation, retry, and idempotency correctness (P0/P1)

**User story:** As an operator, I need cancellation and retry to be safe so that stopped jobs do not continue moving files and repeated requests do not duplicate work.

#### Acceptance criteria

1. WHEN cancellation is requested, THE Backend SHALL atomically transition the session to `CANCELLATION_REQUESTED` unless already terminal.
2. THE staging worker SHALL check cancellation before resolving destinations, before and after every file copy/decompress/move, and before registering pending work.
3. AFTER cancellation is observed, THE worker SHALL stop initiating new file operations and SHALL transition to `CANCELLED` after recording the disposition of any operation already in progress.
4. A cancelled session SHALL NOT be returned to `STAGING`, `WAITING_ETL`, or another nonterminal state by a stale worker.
5. Reload creation SHALL accept an idempotency key; replaying the same requester/site/environment/payload/key SHALL return the original session.
6. Retrying an individual file SHALL use a deterministic attempt number and SHALL NOT overwrite a previous attempt's staged file.
7. Database optimistic-lock conflicts SHALL be retried only when the transition remains valid.
8. Concurrency tests SHALL cover cancellation during copy, cancellation after move/before registration, duplicate create, two workers, and application restart.

### R6 — Durable work and transaction boundaries (P1)

**User story:** As an operator, I need reload work to survive process restart without holding database transactions open during filesystem and network I/O.

#### Acceptance criteria

1. File, SSH, Oracle, Snowflake, Exensio, and SMTP I/O SHALL execute outside database transactions.
2. Database transactions SHALL be short and limited to leasing work, committing state, file metadata, audit records, and outbox events.
3. A durable reload-job table SHALL track `READY`, `LEASED`, `SUCCEEDED`, `FAILED`, next-attempt time, lease owner, lease expiry, and attempt count.
4. Workers SHALL claim jobs atomically using a database lease/lock pattern; expired leases SHALL be recoverable after restart.
5. Retry policy SHALL use bounded exponential backoff, classify retryable/non-retryable failures, and expose the next attempt time.
6. Poison jobs SHALL move to a terminal failed/dead-letter state after the configured maximum attempts and SHALL require an audited operator action to resume.
7. Startup recovery SHALL reconcile leased jobs, pending files, and session state without full-table scanning.

### R7 — Scalable monitoring and multi-instance safety (P1)

**User story:** As a platform owner, I need monitoring to remain correct as history grows and when two instances are running.

#### Acceptance criteria

1. Pending monitoring SHALL query only due, nonterminal rows in configurable pages; it SHALL NOT call repository `findAll` in the steady-state scan.
2. Stuck-session detection SHALL compare `last_progress_at` with the timeout, not session creation time.
3. Scheduled monitor work SHALL use ShedLock or an equivalent database-backed singleton lease.
4. File/session finalization SHALL be idempotent and guarded by optimistic locking.
5. Database indexes SHALL support due pending-file scans, session-state queries, session events by `(session_id,id)`, idempotency lookup, and job leasing.
6. Sessions, events, files, and coverage APIs SHALL be paged/cursor-based with enforced maximum page sizes.
7. Event retention/archival SHALL be configurable and SHALL preserve the audit retention required by operations/compliance.
8. A two-instance integration test SHALL prove that one due item is processed/finalized once.

### R8 — Reliable authenticated real-time updates (P1)

**User story:** As an operator, I need the live session view to reconnect safely and show complete ordered events without duplicate connections.

#### Acceptance criteria

1. THE Backend SHALL replay events using a repository query `session_id = ? AND id > ? ORDER BY id LIMIT ?`; it SHALL NOT load the full event list and filter in memory.
2. THE server SHALL send heartbeat comments/events at a configurable interval shorter than proxy idle timeouts.
3. SSE writes SHALL execute on a dedicated bounded executor and SHALL NOT block session command or monitor threads.
4. THE server SHALL cap emitters per user/session and total active emitters and expose connection/replay/drop metrics.
5. A send failure SHALL remove the emitter immediately.
6. THE Frontend SHALL maintain at most one source and one pending reconnect timer per session.
7. Reconnect SHALL use bounded exponential backoff with jitter, token refresh before reconnect, and deterministic teardown.
8. Polling fallback SHALL have one owner, stop on terminal state/navigation, and expose degraded-mode UI.
9. THE UI SHALL mark `live`, `reconnecting`, `degraded`, and `offline` states accurately; it SHALL NOT set `live` before the stream opens.
10. Tests SHALL cover reconnect storms, token expiry, replay gaps, duplicate/out-of-order events, heartbeat, slow clients, terminal completion, and teardown.

### R9 — Stable API contracts and validation (P1)

**User story:** As a frontend and operations developer, I need explicit contracts and consistent errors so that failures are diagnosable and clients do not depend on implementation details.

#### Acceptance criteria

1. Controllers SHALL use validated request/response DTOs and SHALL NOT expose entity models.
2. All invalid input SHALL return RFC 9457 problem details with stable application error code, correlation ID, safe message, and field violations.
3. Not found SHALL return 404; unauthorized 401; forbidden 403; invalid transition/conflict 409; dependency outage 503; limit exceeded 413/422 as documented.
4. Exceptions SHALL NOT be silently converted to empty lists, `unknown` status, or HTTP 200 byte strings.
5. OpenAPI SHALL document endpoints, roles, site scoping, pagination, state enums, errors, and streaming behavior; production API docs SHALL be admin-only.
6. API versioning/compatibility rules SHALL be documented before changing request or response fields.

### R10 — Observability, audit, and operational controls (P1)

**User story:** As an operator, I need metrics, logs, traces, and auditable commands so that I can diagnose failures and measure service health.

#### Acceptance criteria

1. THE Backend SHALL emit Micrometer metrics for jobs, stage duration/bytes, pending lag, state transitions, retries, cancellations, stuck sessions, SSE connections/replays/drops, archive searches, download bytes, and external dependency latency/errors.
2. Metric tags SHALL be low-cardinality; session IDs, paths, lots, and usernames SHALL NOT be metric tags.
3. Logs SHALL be structured and include correlation ID, session ID, site/environment, operation, result, and error code while redacting tokens, passwords, and sensitive paths where required.
4. Audit records SHALL cover create, cancel, retry, download, cache refresh, authorization denial, administrative recovery, and configuration changes.
5. Health groups SHALL distinguish liveness from readiness and include database, required filesystem roots, SSH configuration, and optional dependency degradation.
6. Alerts SHALL cover pending-lag threshold, stuck sessions, job retry exhaustion, SSE failure rate, path-policy denials, and dependency outages.

### R11 — Backend modularity and maintainability (P2)

**User story:** As a developer, I need cohesive modules and small services so that changes can be tested without modifying thousand-line classes.

#### Acceptance criteria

1. `XfcsController` SHALL be split into archive, reload-command, reload-query/stream, environment, dashboard, and admin controllers.
2. `ReloadSessionService` SHALL be split into command/state, query/projection, file-status projection, and analytics services.
3. `ReloadPendingMonitor` SHALL delegate scanning, outcome resolution, Exensio coordination, timeout detection, and finalization to independently testable collaborators.
4. `ArchivePathPolicy` SHALL be the only component allowed to authorize archive paths.
5. Cross-cutting concerns SHALL use dedicated components for problem details, metrics, audit, and outbox publication.
6. Architecture tests SHALL enforce dependency direction and prohibit controller/repository and frontend component/direct-HTTP shortcuts outside approved facades.

### R12 — Frontend architecture, UX, and accessibility (P2)

**User story:** As an operator, I need a responsive, accessible workflow with one source of truth so that reload work is understandable and safe.

#### Acceptance criteria

1. XFCS SHALL use one feature store/facade for session state, live events, file status, selection, and commands.
2. Feature components SHALL be decomposed into container and presentational components; no new component SHALL exceed the agreed complexity/line threshold without an architecture exception.
3. The session monitor SHALL use one live-status path; its legacy self-managed 3-second polling mode SHALL be removed after SSE fallback is centralized.
4. Reviewed feature components SHALL adopt `OnPush`/signals and deterministic teardown (`DestroyRef`/`takeUntilDestroyed`).
5. Large sessions/events/results SHALL use pagination or virtual scrolling.
6. Destructive actions SHALL require clear confirmation, preserve keyboard focus, and announce success/failure through accessible live regions.
7. Status SHALL never be communicated by color alone; controls SHALL meet WCAG 2.2 AA keyboard, contrast, label, focus, and reduced-motion requirements.
8. The UI SHALL display actionable typed errors and correlation IDs rather than generic failure messages.

### R13 — Test, CI, deployment, and documentation gates (P1/P2)

**User story:** As a maintainer, I need automated evidence that security, concurrency, migrations, and deployments remain correct.

#### Acceptance criteria

1. Backend CI SHALL run unit/property tests, Testcontainers integration tests, migration tests, architecture rules, static analysis, dependency vulnerability scanning, and JaCoCo thresholds.
2. Frontend CI SHALL run type checking, linting, unit/property tests, component tests, accessibility checks, and production build budget checks.
3. End-to-end tests SHALL cover login/refresh, authorized and forbidden sites, search, download, reload, cancellation, SSE reconnect, restart recovery, and large history.
4. Security regression tests SHALL include arbitrary paths, symlinks, query-token rejection, authorization matrix, CORS, SSH host verification, and log redaction.
5. Deployment SHALL use external secrets, explicit production profile, HTTPS, readiness checks, graceful shutdown, migration precheck, and rollback instructions.
6. Architecture/security/runbook documents SHALL describe the actual EXNR-only resource-server model and SHALL be reviewed whenever the trust boundary or session state machine changes.
7. Release SHALL be blocked if any P0 acceptance criterion, migration verification, or rollback smoke test fails.
