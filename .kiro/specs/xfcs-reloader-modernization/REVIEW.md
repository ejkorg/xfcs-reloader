# XFCS Reloader Architecture Review

**Review date:** 2026-11-30  
**Scope:** SharePoint source under `Documents/xfcs-reloader`, with selected comparison patterns from `Documents/exnr`  
**Review posture:** Senior application architect / backend and frontend developer

## Executive conclusion

XFCS Reloader has a credible core: Spring Boot 3.2/Java 21, Angular 21, Liquibase, PostgreSQL support, EXNR-issued JWT validation, site-aware method authorization, persistent reload events, SSE delivery, audit records, and focused property/unit tests. It is already beyond a prototype.

It is **not yet production-hardened** for hostile input, concurrent operators, large histories, or multiple application instances. Three issues should block broader production rollout:

1. **P0 — arbitrary server-file read/stage:** `POST /api/xfcs/files/download` accepts client-supplied absolute paths and `ArchiveSearchService.zipSelected` reads every existing regular file without proving that it is below an authorized archive root. Reload creation likewise accepts client-supplied file paths and stages them after only an existence check. A user with a valid application role can potentially read or move files outside the intended archive boundary if they know a path.
2. **P0 — bearer token in SSE URL:** the Angular SSE client appends the EXNR access token to the query string and the server enables legacy query-token authentication by default. URLs can be captured by browser history, reverse-proxy access logs, monitoring, referrers, and diagnostics.
3. **P0 — cancellation is not concurrency-safe:** cancellation marks a session cancelled and deletes pending rows, but the already-running async staging loop does not check cancellation and can continue copying files, reinsert pending rows, and set the session back to `processing`.

The recommended modernization is **incremental, not a rewrite**: first close the security and state-consistency gaps; then establish durable job/state boundaries, bounded queries, reliable streaming, observability, and frontend feature decomposition.

## Evidence-based findings

### Strengths to preserve

- The actual backend is now an EXNR-token resource server, with role normalization and site claims rather than a local credential issuer.
- Method-level site authorization protects search, reload creation, status, events, files, cancellation, and coverage operations.
- The JWT validator rejects the development key outside explicit development/test profiles and verifies issuer, token use, subject, roles, sites, expiry, and HS256.
- Reload events are persisted before publication, enabling reconnect replay.
- The monitor and frontend already implement per-file status, cancellation, stuck-session handling, SSE fallback, dashboard counters, audit logging, and focused tests.
- Liquibase is the schema migration mechanism and should remain authoritative.

### P0 findings

| ID | Finding | Evidence | Required disposition |
|---|---|---|---|
| SEC-01 | Download API can read arbitrary regular files known to the caller. | `XfcsController.download`; `ArchiveSearchService.zipSelected` converts each supplied string with `Path.of`, checks only existence/regular-file status, and copies it into the ZIP. | Introduce a server-issued opaque selection ID or validate every canonical/real path against authorized archive roots. Reject symlinks and path escapes. |
| SEC-02 | Reload API can stage arbitrary regular files known to the caller. | `ReloadExecutionService.processSession` calls `Path.of(rawPath)` and only checks `exists`/`isRegularFile` before copying. | Apply the same canonical path policy at the command boundary; never trust a path returned by the browser. |
| SEC-03 | Access token is placed in the SSE URL; compatibility mode is enabled by default. | `frontend/sse.service.ts`; `JwtAuthenticationFilter`; `application.yml`; `SecurityConfig`. | Replace native `EventSource` with an authenticated fetch-stream client or same-origin cookie/BFF stream; disable and then delete query-token support. |
| REL-01 | Cancellation races with the async staging worker. | `ReloadSessionService.cancelSession` deletes pending rows and completes SSE; `ReloadExecutionService.processSession` has no cancellation/status check in its loop and always writes `processing` after the loop. | Add optimistic locking, `cancellation_requested_at`, safe transition rules, and checks before/after each file operation. |

### P1 findings

| ID | Finding | Impact | Recommendation |
|---|---|---|---|
| REL-02 | Long-running file I/O runs inside `@Async @Transactional`. | A database transaction/connection can remain open across directory creation, copy, decompression, move, and event work. Failure semantics are ambiguous because exceptions are mostly caught. | Use short transaction commands around state transitions; perform file I/O outside transactions; persist a durable job/lease. |
| REL-03 | A session with zero successfully staged files is still set to `processing`. | It waits for the stuck-session timeout instead of immediately reaching `failed`. | Finalize immediately when no pending rows were created; distinguish rejected, failed-to-stage, and waiting-for-ETL counts. |
| REL-04 | Stuck detection uses `createdAt`, not last progress. | A legitimately active long-running session can be timed out; a recently stalled old session is treated the same as one with continuous progress. | Persist `last_progress_at` and update it on every valid state/file transition. |
| SCALE-01 | Monitor repeatedly loads whole tables (`findAll`) and filters in memory. | Database and heap cost grows with history; multiple replicas duplicate scanning/finalization. | Query only due/nonterminal records in pages; add indexes; use ShedLock or DB leases and `SKIP LOCKED`. |
| SCALE-02 | Sessions and event APIs are unpaged; SSE replay loads the full session history then filters in memory. | Large histories produce slow responses, large allocations, and degraded reconnects. | Cursor/page APIs; repository query `session_id=? and id>? order by id limit ?`; event retention policy. |
| SCALE-03 | ZIP creation buffers the complete archive in heap. | Large downloads can exhaust heap and return an invalid 200-byte response on I/O failure. | Stream ZIP content, enforce count/size/time limits, reject duplicate entry names, return typed errors. |
| SSE-01 | SSE writes occur synchronously on the publisher thread; no heartbeat or connection cap. | A slow client can delay command/monitor work; dead connections may linger; proxies can close idle streams. | Dedicated bounded SSE dispatch pool, heartbeats, max connections, metrics, and immediate emitter removal on send failure. |
| SSE-02 | Frontend reconnect can stack timers after repeated error callbacks. | Duplicate sockets/pollers and resource leaks. | Adopt EXNR's reusable connection-state abstraction and its single-pending-retry invariant. |
| SEC-04 | SSH host-key checking defaults to false; production CORS includes HTTP origins. | MITM and origin-control risk. | Fail closed in production; require known-hosts verification and HTTPS allowlist. |
| API-01 | Errors are inconsistent and several methods swallow exceptions or return empty/unknown results. | Operators cannot distinguish not-found, forbidden, invalid input, dependency outage, and internal errors. | Central `@RestControllerAdvice`, RFC 9457 problem details, stable error codes, correlation IDs. |
| DOC-01 | Architecture docs describe local BCrypt plus SSO, but current security code is EXNR-token-only. | Misleading operations/security guidance and risky maintenance decisions. | Replace the dual-auth description with the deployed trust boundary and generate API/security docs from code/config. |

### P2 findings

- Frontend feature files are too large: the reviewed XFCS stepper is about 2,188 lines, sessions about 975, file monitor about 829, and session service/monitor backend classes exceed 1,000 lines. This raises regression cost and makes state ownership unclear.
- Only the dashboard uses `OnPush`; the other reviewed feature components do not.
- `XfcsSessionMonitorComponent` still contains a self-managed 3-second polling mode while the parent path uses SSE, leaving two status architectures.
- The access token persists in `sessionStorage`. Prefer memory-only access tokens refreshed via EXNR's HttpOnly refresh cookie; do not persist bearer tokens in Web Storage.
- Maven lacks visible quality gates such as JaCoCo thresholds, SpotBugs/PMD/Checkstyle, OWASP dependency scanning, and integration-test profiles.
- Existing tests are useful but concentrated on feature properties. Missing high-value coverage includes path confinement, authorization matrix, cancellation races, restart recovery, concurrent workers, streaming backpressure, large ZIPs, database migrations, and deployment smoke tests.

## EXNR patterns to reuse selectively

### Reuse

- **Named bounded executors** with explicit shutdown, thread names, rejection policy, and uncaught-exception handling.
- **Reusable authenticated SSE connection** with a token provider, Angular-zone re-entry, exactly one pending retry, bounded retry budget, and deterministic teardown.
- **Micrometer metrics** using low-cardinality tags.
- **ShedLock** for scheduled work in a multi-instance deployment.
- **Testcontainers**, OpenAPI, Caffeine where a bounded cache is justified, and centralized security/error handlers.

### Do not copy

- EXNR's large UI monoliths: the reviewed stepper file is roughly 6,949 lines and the API service roughly 2,202 lines. Reuse its infrastructure patterns, not its component/service size.
- Scratch harnesses with workstation-specific absolute paths. Convert the useful SSE retry cases into committed, platform-independent unit tests.

## Recommended delivery order

1. **Security hotfix:** path policy, download/reload allowlist, disable query tokens, production SSH/CORS fail-closed.
2. **State correctness:** optimistic versioning, explicit state machine, cancellation request/checks, zero-pending finalization, last-progress timeout.
3. **Durability and scale:** short transactions, durable jobs/leases, paged queries, streamed ZIPs, indexed monitor queries.
4. **SSE hardening:** authenticated fetch stream, bounded server dispatch, heartbeat, replay query, connection metrics.
5. **API/observability:** problem details, OpenAPI, Micrometer, structured audit/trace context.
6. **Frontend decomposition:** feature store/facades, smaller presentational components, one status path, OnPush/accessibility/virtualization.
7. **Quality gates and documentation:** integration/security/concurrency tests, CI thresholds, deploy/runbook/architecture refresh.

## Acceptance gate for production readiness

Production readiness should require all P0 tasks complete; no unrestricted path input; no bearer token in URLs or Web Storage; cancellation/retry/restart tests passing; database migration rollback/forward test passing; paged APIs and bounded ZIP generation; monitor singleton/lease behavior verified with two instances; security/authorization matrix tests passing; metrics and alerts available; and current architecture/runbook documentation matching deployed behavior.
