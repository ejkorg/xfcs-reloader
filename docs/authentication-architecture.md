# xfcs-reloader Authentication Architecture

> **Status:** current as of the production-hardening work. This document previously described a
> local BCrypt/dual-auth model that **no longer exists**. XFCS is an EXNR-token resource server.

## 1. Trust model in one paragraph

EXNR is the only identity provider. It authenticates the user (Azure AD via SSO), issues a
short-lived EXNR access token, and holds the HttpOnly refresh cookie. XFCS **never** authenticates
credentials and **never** issues tokens — it validates an EXNR-issued token on every request and
enforces role and site claims. There is no local user table, no password hash, and no local login
form.

```text
Browser ──(1) SSO ──────────────▶ EXNR (Azure AD)
        ◀─(2) redirect + JWT ────
        ──(3) Authorization: Bearer ──▶ XFCS
                                        └─ validates signature/alg/issuer/token_use/subject/
                                           expiry/roles/sites
```

## 2. What XFCS validates (`JwtUtil`)

A token is accepted only when **all** of the following hold:

| Claim / property | Requirement |
|---|---|
| Algorithm | HS256 |
| Signature | valid under the shared `RELOADER_JWT_SECRET` |
| `iss` | equals `reloader.jwt.issuer` (default `exnr`) |
| `token_use` | `access` |
| `sub` | present and non-blank |
| `exp` | in the future |
| `roles` | claim present |
| `sites` | claim present |

Anything else is rejected and the request proceeds unauthenticated (→ 401).

## 3. Authorization

- **Roles** are normalised (leading `ROLE_` stripped) and mapped to `ROLE_*` authorities.
  Recognised: `USER`, `REGULAR_USER`, `VIEWER`, `OPERATOR`, `ADMIN`, `SUPER_ADMIN`, `SUPERADMIN`.
- **Sites** become `SITE_<UPPER>` authorities. `SUPER_ADMIN`/`SUPERADMIN` and `ADMIN` span all
  sites; other users must hold the specific site.
- **Sessions** are authorised through `@siteAuthorization.canAccessSession(...)`, which resolves the
  session's site and reuses the same rule.
- Request matching (`SecurityConfig`):
  - `/actuator/health`, `/actuator/info`, `/error` → public
  - `/actuator/**` → ADMIN only
  - `/api/**` → any recognised role
  - everything else → public (static SPA assets)

## 4. Token storage on the client (R3)

| Rule | Where enforced |
|---|---|
| Access token is **memory-only** | `AuthService.accessToken`; `getToken()` never reads storage |
| No token in URL, query string, route, or Web Storage | `SseService` sends `Authorization:`; `setSession` writes nothing |
| Tokens from older builds are purged | `setSession`/`clearSession` call `removeItem` defensively |
| Renewal via EXNR HttpOnly refresh cookie | `refreshAccessToken()` → `POST {exnrAuthUrl}/refresh` with `withCredentials` |

A page reload therefore always re-acquires a token silently from EXNR; it never restores one from
browser storage.

## 5. Real-time stream authentication (R3.3, R8)

Native `EventSource` cannot set an `Authorization` header, which historically forced the token into
the stream URL. `SseService` now uses `fetch` + `ReadableStream`:

- sends `Authorization: Bearer <token>` — the token is **never** in the URL
- `credentials: 'omit'` — no cookie is sent on the stream; auth is header-only
- refreshes the access token **before** reconnecting
- exposes transport state (`connecting`/`live`/`reconnecting`/`degraded`/`closed`) via `stateOf()`
- one source, one retry timer, one fallback poller per session

**Legacy query-token support** still exists in `JwtAuthenticationFilter` but
`reloader.sse.legacy-query-token-enabled` now defaults to **false**. It is a removal candidate
(Task 28) once `sse_legacy_token_auth_total` stays at zero.

## 6. Production startup hardening (Task 7)

`ProductionConfigValidator` refuses to start outside dev/local/test profiles when any of these hold:

- JWT secret is missing, a known placeholder, or under 32 bytes
- JWT issuer is blank
- CORS allowlist is empty, contains a wildcard, or contains any `http://` origin
- SSH is in use (`xfcs.remote-enabled` **or** `mgr-read-mode`/`cfg-read-mode` = `REMOTE`) and
  `xfcs.remote-strict-host-key` is false, or the known-hosts file is unreadable
- `stuck-session-timeout-min` is negative, 1–4, or > 1440

Secrets come from the **server-side `.onsemi-shared.env`**, loaded via the systemd
`EnvironmentFile=`. They are never committed to `application*.yml`.

## 7. Configuration reference

| Property | Env var | Purpose |
|---|---|---|
| `reloader.jwt.secret` | `RELOADER_JWT_SECRET` | Shared EXNR/XFCS signing secret (≥32 bytes) |
| `reloader.jwt.issuer` | `RELOADER_JWT_ISSUER` | Expected `iss` (default `exnr`) |
| `reloader.sse.legacy-query-token-enabled` | `RELOADER_SSE_LEGACY_QUERY_TOKEN_ENABLED` | **false**; removal candidate |
| `security.allowed-origins` | `SECURITY_ALLOWED_ORIGINS` | HTTPS allowlist |
| `xfcs.remote-strict-host-key` | `XFCS_REMOTE_STRICT_HOST_KEY` | **true** in production |
| `xfcs.file-capability-ttl-seconds` | `XFCS_FILE_CAPABILITY_TTL_SECONDS` | Signed file-reference TTL (900s) |

## 8. What this document deliberately does not cover

- EXNR's own Azure AD registration and refresh-cookie policy — see the EXNR docs.
- The reload domain (path confinement, file capabilities, state machine, job leasing) — see
  `docs/system-architecture.md` and the service classes themselves.

## 9. Troubleshooting

| Symptom | Check |
|---|---|
| 401 on every call | `RELOADER_JWT_SECRET` differs between EXNR and XFCS; clock skew; `token_use` ≠ `access` |
| 403 on a specific environment | The token's `sites` claim lacks that site (and the user is not admin) |
| App will not start after deploy | Read the `ProductionConfigValidator` failure list — it names every offending property |
| Stream stuck in `reconnecting` | EXNR refresh failing; check `POST /exensio-reload/api/auth/refresh` |
