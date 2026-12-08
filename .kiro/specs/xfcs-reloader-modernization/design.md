# Design: XFCS Reloader Production Hardening and Modernization

## 1. Design summary

Retain the current Spring Boot/Angular application and introduce explicit security, state, work-queue, streaming, and feature boundaries. The application remains one deployable backend and one SPA, but internally follows a modular monolith design.

The key design change is to stop treating a browser-supplied absolute path and an in-memory async method as the unit of work. The browser submits opaque file selections; the backend creates a durable reload job; short transactions move state; workers perform bounded I/O outside transactions; events are persisted transactionally and delivered through a hardened stream.

## 1a. Environment decisions (2026-12-07)

These supersede earlier assumptions in this document.

- **Application database = PostgreSQL.** Oracle is retired as the application datastore. `ojdbc11` remains in the build **solely** for the production `refdb.pp_log` read path (`PpLogQueryService`, which opens its own dedicated `HikariDataSource`). Oracle is not a Liquibase target and not the `@Primary` datasource.
- **Secrets come from server-side `.onsemi-shared.env`** on the deployment host (systemd `EnvironmentFile=`, same pattern as EXNR). No secrets in `application*.yml` or the repo; `application-onsemi-postgresql.yml` references `${EXNR_PASSWORD:}` etc. only.
- **Development environment has no CI and no runnable toolchains** (Maven, Node, Java, Python, Git, Perl are unavailable). Only pure file edits are executable here; builds, migrations, tests, and CI wiring are deferred to an environment that has them.
- **Status wire/storage casing:** use a typed Java enum (`SessionState`, `FileState`) with uppercase constant names, but persist and expose **lowercase** values (`created`, `processing`, `completed`, …). This is a deliberate amendment to AD-3: it delivers the single-transition-policy goal with **no data migration** and **no frontend change** (the SPA and existing rows already use lowercase).

## 2. Current context

### Current strengths

- Java 21 / Spring Boot 3.2 and Angular 21.
- EXNR access-token validation with role/site claims.
- Site-aware `@PreAuthorize` checks on core reload operations.
- Liquibase, persistent session/file/event tables, SSE replay, audit records, and focused property tests.

### Current constraints

- Archive and destination files live on server/remote filesystems and downstream ETL observes specific inbox folders.
- Some reads use SSH and some dependencies are optional by environment.
- Operations need live progress plus durable history.
- The deployment may currently be single-instance, but design must not silently become incorrect when a second instance is added.

## 3. Architecture decisions

### AD-1 — Modular monolith, not microservices

Keep one backend deployment. Split code into packages/modules with explicit dependencies:

```text
xfcs/
  archive/       search, file capabilities, path policy, streamed download
  reload/
    command/     create, cancel, retry, administrative recovery
    domain/      state machines, policies, domain events
    worker/      durable job leasing and filesystem operations
    monitor/     ETL outcome scan, timeout, finalization
    query/       paged sessions/events/files/coverage projections
    stream/      SSE subscription, replay, heartbeat, dispatch
  environment/   environment and folder resolution
  identity/      EXNR principal/role/site mapping
  audit/         immutable operator audit
  platform/      problem details, metrics, outbox, clock, IDs
```

Controllers depend on application services; application services depend on domain and ports; adapters implement repositories/filesystems/SSH/Exensio. Controllers do not access repositories directly.

### AD-2 — Opaque file capabilities

Archive search returns:

```json
{
  "fileId": "af_...",
  "displayName": "...",
  "lotId": "...",
  "size": 12345,
  "modifiedAt": "...",
  "site": "...",
  "environment": "..."
}
```

`fileId` maps server-side to a canonical path, site/environment, size, mtime, and expiry. Implementation options:

1. Preferred: database-backed `archive_file_selection` with random 128-bit ID and short TTL.
2. Acceptable initial hotfix: signed/encrypted capability containing canonical relative path, root ID, site/environment, size, mtime, expiry, and nonce.

**Choice made: option 2 (`FileCapabilityService`).** Option 1 would mean a database write per search result on the hot path (up to 5000 per search). The signed capability is stateless, multi-instance safe, and needs no migration. It carries the same fields listed above (site, environment, size, mtime, expiry) plus a version tag, signed with an HMAC key **derived from but distinct from** the JWT secret so the two cannot be confused. The canonical path is deliberately *not* trusted from the token: only a root-relative path is carried, which `ArchivePathPolicy` re-resolves and re-confines immediately before I/O. Trade-off: revocation is not possible before TTL expiry (default 900s); option 1 would revoke immediately.

The browser never becomes authoritative for an absolute path.

`ArchivePathPolicy` performs the final check:

1. Resolve configured root with `toRealPath()`.
2. Resolve candidate with `toRealPath(NOFOLLOW_LINKS)` and verify regular file.
3. Reject if candidate is symlink or if any path segment escapes the root.
4. Require `candidate.startsWith(root)` after canonical resolution.
5. Require capability site/environment to match the authenticated principal and request.
6. Recheck size/mtime or immutable version.

Destination paths are resolved from trusted environment configuration, canonicalized, and checked against an environment-specific inbox allowlist.

### AD-3 — Explicit state machines

#### Session transitions

```text
CREATED -> STAGING -> WAITING_ETL -> LOADING_EXENSIO -> COMPLETED
    |          |            |               |
    |          +-----------> PARTIALLY_FAILED
    +----------------------> FAILED
any nonterminal -> CANCELLATION_REQUESTED -> CANCELLED
```

**As built, `PROCESSING` is also a state.** The current worker writes `processing` for both the
staging and waiting-for-ETL phases, and the SPA already renders it. Rather than invalidate live
rows, `SessionState` keeps `PROCESSING` and allows it to exit to `WAITING_ETL`,
`LOADING_EXENSIO`, `COMPLETED`, `PARTIALLY_FAILED`, `FAILED`, or `CANCELLATION_REQUESTED`. The
`STAGING`/`WAITING_ETL` split in the sketch above is the target once the worker distinguishes the
two phases.

Only the domain policy can transition state. Terminal states are immutable.

#### File transitions

The original design sketched a linear machine with invented constant names. **As built**, the enum
uses the codes that already exist in `xfcs_dearchiver_reload_pending_files.file_status` and in the
SPA, because renaming them would orphan every existing row:

```text
PENDING   ("pending")   -> STAGING   ("staging")
STAGING                 -> ETL_COMPLETE ("etl_complete")  |  FAILED ("failed")  |  CANCELLED ("cancelled")
ETL_COMPLETE            -> EXENSIO_LOADING ("exensio_loading", legacy) 
                        |  COMPLETED ("completed")
                        |  UNVERIFIED_EXENSIO ("unverified-exensio")
                        |  FAILED ("failed")
EXENSIO_LOADING         -> COMPLETED | UNVERIFIED_EXENSIO | FAILED
terminal: COMPLETED, UNVERIFIED_EXENSIO, FAILED, CANCELLED
```

The finer `STAGED` / `ETL_PROCESSING` intermediates from the sketch are **not persisted** — the
monitor goes `staging → etl_complete` directly. Modelling them would need new writes in the
ETL-detection paths.

Persist enum values as stable **lowercase** strings (`created`, `processing`, `completed`, `failed`, `cancelled`, `partially_failed`, `cancellation_requested`, …) to match existing rows and the SPA contract. Rationale and the amendment to the uppercase wording: see §1a.

**Implementation note:** check constraints on the status columns were **not** added. They would require a value audit of existing rows first, and a constraint that rejects an in-flight legacy value would break a live reload. Enum validation is enforced in application code (`StateMachine`/`SessionStates`) instead; a DB constraint can follow once the value set is confirmed clean.

**Casing decision (Q3):** typed enum + lowercase wire/storage. This is the lower-risk option — no data backfill, no SPA literal changes, no dual-read window. The uppercase suggestion in the original AD-3 text is superseded.

#### Concurrency fields

Add to session:

- `version BIGINT NOT NULL` (`@Version`)
- `last_progress_at TIMESTAMP NOT NULL`
- `cancellation_requested_at TIMESTAMP NULL`
- `idempotency_key VARCHAR(...) NULL`
- `terminal_reason_code VARCHAR(...) NULL`

Add unique index `(requester, idempotency_key)` where the key is not null.

### AD-4 — Durable job leasing and short transactions

Add `xfcs_reload_job`:

```text
id, session_id, state, available_at, lease_owner, lease_expires_at,
attempt_count, max_attempts, last_error_code, created_at, updated_at, version
```

Flow:

1. **Create transaction:** validate principal/site/capabilities; insert session, file rows, ready job, audit, outbox events; commit.
2. **Claim transaction:** worker claims one due job using `FOR UPDATE SKIP LOCKED`, writes lease owner/expiry; commit.
3. **I/O:** worker checks cancellation, copies/decompresses/moves one file outside a DB transaction.
4. **Commit transaction:** worker verifies session version/state, records result, updates last progress, emits outbox event; commit.
5. Repeat per file. Final transition to `WAITING_ETL` occurs only when at least one pending file exists. Otherwise fail immediately.

A lease heartbeat is allowed for long file copies. An expired lease is recoverable. Retries use bounded exponential backoff with jitter and error classification.

### AD-5 — Cancellation as a request, not immediate cleanup

`POST /reload/{id}/cancel` performs one short transaction:

- validate authorization and nonterminal state;
- transition to `CANCELLATION_REQUESTED`;
- set timestamp, audit, outbox event.

Worker/monitor checks cancellation at safe points. It does not delete a file while an operation is in progress. After the current operation has a recorded disposition, it marks remaining unstarted files cancelled, removes/leaves downstream pending rows according to the documented safety policy, then transitions to `CANCELLED`.

A stale worker cannot overwrite cancellation because every update includes expected state/version.

### AD-6 — Database-backed monitor with singleton scheduling

Use a paged due query such as:

```sql
select ...
from xfcs_dearchiver_reload_pending_files
where next_scan_at <= :now
  and file_status in (...nonterminal...)
order by next_scan_at, created_at
limit :batchSize
for update skip locked;
```

Use ShedLock for the scheduler trigger and row leases for defensive idempotency. Update `next_scan_at` with state-specific backoff. Timeout uses `session.last_progress_at`.

**Implementation note (as built):** ShedLock was **not** added as a dependency. It was replaced by `SchedulerLockService`, a dependency-free equivalent using a single `xfcs_scheduler_lock` row claimed atomically with `INSERT … ON CONFLICT DO UPDATE … WHERE locked_until < now`, failing closed when the table is absent — the same singleton guarantee, without an unverifiable new artifact. Also note `next_scan_at` is **written by nothing yet**: rows are always due (null ⇒ due now), so paging bounds batch size but not scan frequency. A backoff writer remains open.

Required indexes:

- pending files `(file_status, next_scan_at)`
- pending files `(session_id)`
- sessions `(status, last_progress_at)`
- sessions `(requester, created_at desc)`
- events `(session_id, id)`
- jobs `(state, available_at, lease_expires_at)`
- unique idempotency index

### AD-7 — Transactional outbox and reliable projection

Every state change inserts an event/outbox row in the same transaction. A publisher reads unpublished outbox rows in order and:

- delivers to local SSE subscribers;
- increments metrics;
- marks published or records retry metadata.

For a single instance, this prevents the database/event race. For multiple instances, choose one of:

- PostgreSQL `LISTEN/NOTIFY` as a wake-up plus database event replay as source of truth; or
- a supported enterprise broker.

The stream always supports replay from database, so missed live notifications do not lose events.

### AD-8 — Authenticated fetch streaming

Replace native `EventSource` with `SseConnection` implemented over `fetch`/`ReadableStream` so the client can send `Authorization: Bearer` and refresh the token before reconnect. Reuse the proven EXNR concepts:

- `tokenProvider(forceRefresh)`
- one source + one pending retry timer
- bounded retries with jitter
- Angular `NgZone.run`
- deterministic `close` and `dispose`
- parsed named events and malformed-frame isolation

The XFCS access token is memory-only. Startup calls EXNR refresh using the HttpOnly cookie, then loads `/identity/me`.

Server stream design:

- query replay by `(session_id, id > lastId)` with max batch;
- send `id`, named event, JSON data;
- heartbeat every 15–30 seconds;
- dedicated bounded dispatch executor;
- remove emitter immediately on failure;
- caps per principal/session and global;
- five-minute transport timeout may be retained only with client reconnect and heartbeat tested.

### AD-9 — Streamed, bounded ZIP downloads

Use `StreamingResponseBody` or write directly to `HttpServletResponse`:

- validate all capabilities before committing headers;
- enforce count and byte limits;
- track bytes while streaming;
- generate unique safe entries (`001-name`, directory grouping, or deterministic suffix);
- stop promptly on client disconnect;
- audit requested/approved/completed/failed counts and total bytes;
- never return an HTTP 200 body containing `download failed`.

### AD-10 — Paged query API and problem details

Proposed endpoints:

```text
POST /api/v1/xfcs/archive/search
POST /api/v1/xfcs/downloads
POST /api/v1/xfcs/reloads                 Idempotency-Key required/recommended
POST /api/v1/xfcs/reloads/{id}/cancel
POST /api/v1/xfcs/reloads/{id}/files/{fileId}/retry
GET  /api/v1/xfcs/reloads?cursor=&limit=&status=&from=&to=
GET  /api/v1/xfcs/reloads/{id}
GET  /api/v1/xfcs/reloads/{id}/files?cursor=&limit=
GET  /api/v1/xfcs/reloads/{id}/events?afterId=&limit=
GET  /api/v1/xfcs/reloads/{id}/stream?afterId=
```

During migration, existing endpoints remain as adapters and emit deprecation headers.

Use RFC 9457 problem details:

```json
{
  "type": "https://.../problems/path-outside-archive",
  "title": "File is not available",
  "status": 403,
  "code": "PATH_OUTSIDE_ARCHIVE",
  "correlationId": "...",
  "detail": "The selected file is not within an authorized archive root."
}
```

### AD-11 — Observability and audit

Adopt Micrometer and structured logs. Low-cardinality metrics:

- `xfcs_reload_jobs_total{result}`
- `xfcs_reload_stage_duration_seconds`
- `xfcs_reload_stage_bytes_total`
- `xfcs_pending_files{state}`
- `xfcs_pending_lag_seconds`
- `xfcs_session_transitions_total{from,to}`
- `xfcs_sse_connections{state}`
- `xfcs_sse_replays_total`, `xfcs_sse_send_failures_total`
- `xfcs_archive_search_duration_seconds{result}`
- `xfcs_download_bytes_total{result}`
- `xfcs_path_policy_denials_total{reason}`
- dependency timers/errors for SSH, Oracle, Snowflake, Exensio, SMTP

Do not use username, session ID, lot, path, or error text as tags.

Audit contains actor, action, session, site/environment, result, safe reason code, correlation ID, timestamp. Sensitive paths may be hashed/truncated according to operational policy.

### AD-12 — Backend executor model

Adopt EXNR-style named pools, but keep the set minimal:

- `reloadWorkerExecutor`: bounded worker count/queue, explicit rejection/backpressure, graceful shutdown.
- `sseDispatchExecutor`: small bounded pool for writes.
- `externalIoExecutor`: bounded pool for SSH/remote checks if parallelized.
- `taskScheduler`: multi-threaded Spring scheduler with named daemon threads.

Every pool has metrics, thread names, wait-on-shutdown, termination timeout, and uncaught exception handling. Avoid `ForkJoinPool.commonPool()` and ad hoc `newFixedThreadPool` inside services.

### AD-13 — Frontend feature decomposition

Proposed structure:

```text
app/xfcs/
  data-access/
    xfcs-api.client.ts
    xfcs-stream.client.ts
    xfcs.models.ts
  state/
    reload-session.store.ts
    archive-search.store.ts
  pages/
    xfcs-workbench.page.ts
    sessions.page.ts
  components/
    search-form/
    result-table/
    reload-stepper/
      selection-step/
      precheck-step/
      review-step/
      progress-step/
    session-monitor/
    session-files/
    activity-feed/
    dashboard-kpis/
  dialogs/
  utils/
```

Containers call stores/facades. Presentational components receive typed inputs and emit commands. Use signals/computed state, `OnPush`, `takeUntilDestroyed`, virtual scroll, route-level lazy loading, and explicit loading/empty/error/degraded states.

Do not copy EXNR's multi-thousand-line stepper or API service. Reuse its infrastructure abstractions only.

### AD-14 — Accessibility and UX safety

- Confirmation dialog names session/environment and explains what cancellation can/cannot undo.
- Status badges include text/icon, not color alone.
- Live updates use throttled `aria-live` summaries, not one announcement per event.
- Focus returns to the invoking control after dialogs.
- Tables support keyboard navigation and responsive card fallback.
- Reduced-motion disables pulse/shimmer animations.
- Correlation ID and retry guidance appear on typed errors.

## 4. Data migration

Liquibase targets **PostgreSQL only** (see §1a). Oracle is not a migration target.

1. Add new columns nullable, backfill `last_progress_at`/`version`, then enforce constraints. **No status-value backfill is needed** — enum values are stored lowercase and already match existing rows (§1a).
2. Create job/outbox/capability tables and indexes.
3. Deploy code that dual-writes legacy event fields and new state/outbox fields.
4. Backfill nonterminal sessions into durable jobs only after reconciliation.
5. Switch workers/monitor to new queries behind feature flags.
6. Remove old polling/query-token/absolute-path request fields after usage reaches zero.

Use PostgreSQL idioms for the schema (see AD-4/AD-6): `BIGSERIAL`/identity, `TIMESTAMPTZ`, `JSONB` where structured payloads are stored, partial unique indexes (`... WHERE idempotency_key IS NOT NULL`), `FOR UPDATE SKIP LOCKED`, and `LISTEN/NOTIFY` for outbox wake-up.

**Implementation note:** identity, partial unique indexes, and `FOR UPDATE SKIP LOCKED` were used as described. `LISTEN/NOTIFY` was **not** implemented — it belongs to the transactional outbox (Task 15), which is not done, so there is no outbox to wake a publisher for.

Liquibase changesets must be forward-only in production; rollback is application rollback plus compatible schema, not destructive down-migration.

## 5. Security model

Trust boundaries:

- EXNR authenticates and issues access/refresh tokens.
- XFCS validates access tokens and enforces roles/sites.
- Browser input is untrusted, including file paths and requester fields.
- Archive and inbox configuration is trusted only after canonical path validation.
- Remote SSH host identity is trusted only through strict known-host verification.

Controls:

- capability-based file selection;
- server-derived requester (`authentication.getName()`);
- site/environment checks on every command/query;
- memory-only access token;
- no secrets/tokens in URLs/logs;
- production profile validation;
- bounded upload/download/search/stream resources;
- audit and anomaly metrics.

## 6. Testing strategy

### Backend

- Unit/property: path policy, state machines, retry classifier, ZIP entry naming, error mapping.
- Testcontainers: Liquibase, repositories, leases, optimistic locking, outbox order, pagination.
- Filesystem integration: temp roots, symlinks, traversal, concurrent change, large files, cancellation.
- Multi-instance: two app contexts claim/monitor one job once.
- Security: role/site matrix, token claims, query-token rejection, CORS.
- Streaming: replay, heartbeat, slow/broken emitter, connection cap.

### Frontend

- Store/facade tests for commands and derived state.
- Stream state-machine tests copied from EXNR's useful retry cases but made portable.
- Component tests for confirmation, degraded mode, typed errors, accessibility.
- Property tests for event dedup/order and selection invariants.
- E2E with mocked dependencies and one deploy-smoke against integrated environment.

## 7. Rollout

1. **Hotfix release:** canonical path policy; secure command DTO; disable query tokens where feasible; production SSH/CORS checks; critical tests.
2. **State release:** version/last progress/cancellation request/idempotency; immediate zero-pending failure.
3. **Durability release:** job lease/outbox; short transactions; singleton monitor and paged queries.
4. **Streaming/API release:** fetch SSE, heartbeat/dispatch, paged v1 APIs, problem details/OpenAPI.
5. **Frontend release:** stores/facades and incremental component extraction.
6. **Cleanup release:** remove legacy paths, self-managed polling, query-token support, stale docs, and deprecated API fields.

Every stage is feature-flagged and backward-compatible with the previous deploy until verification is complete.

## 8. Risks and mitigations

| Risk | Mitigation |
|---|---|
| Capability migration breaks existing bookmarks/selections | Short-lived compatibility adapter; search results include both ID and deprecated display-only path. |
| Durable job migration duplicates active work | Pause dispatch, reconcile sessions/pending rows, seed jobs idempotently, verify counts, then enable workers. |
| Fetch streaming behaves differently through NGINX | Integration test with production proxy settings; disable buffering; heartbeat below idle timeout. |
| More explicit failures initially increase visible errors | Typed errors and dashboards make existing hidden failures observable; roll out alerts gradually. |
| Frontend decomposition delays feature work | Extract by seam (stream client, store, session monitor, stepper steps) while preserving routes/contracts. |
