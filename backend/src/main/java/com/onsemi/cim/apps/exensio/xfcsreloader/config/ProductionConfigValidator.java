package com.onsemi.cim.apps.exensio.xfcsreloader.config;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Fails application startup on insecure configuration in non-development profiles (design R3.7,
 * R3.8; Task 7).
 *
 * <p>Every check throws {@link IllegalStateException} with an actionable message rather than
 * silently degrading. In dev/local/test profiles the checks are skipped so local runs stay easy.
 *
 * <p>Secrets are expected from environment variables (the server-side {@code .onsemi-shared.env}
 * loaded as a systemd {@code EnvironmentFile}) — never hardcoded in {@code application*.yml}.
 */
@Component
public class ProductionConfigValidator {

    private static final Logger log = LoggerFactory.getLogger(ProductionConfigValidator.class);

    /** Values that indicate an unset/placeholder secret. */
    private static final List<String> FORBIDDEN_SECRETS = List.of(
            "dev-secret-change-me-please-32-bytes",
            "changeme",
            "change-me",
            "secret",
            "password",
            "test");

    private final Environment environment;
    private final String jwtSecret;
    private final String jwtIssuer;
    private final String allowedOrigins;
    private final boolean remoteEnabled;
    private final String mgrReadMode;
    private final String cfgReadMode;
    private final boolean remoteStrictHostKey;
    private final String remoteKnownHostsPath;
    private final int stuckSessionTimeoutMin;

    public ProductionConfigValidator(
            Environment environment,
            @Value("${reloader.jwt.secret:dev-secret-change-me-please-32-bytes}") String jwtSecret,
            @Value("${reloader.jwt.issuer:exnr}") String jwtIssuer,
            @Value("${security.allowed-origins:}") String allowedOrigins,
            @Value("${xfcs.remote-enabled:false}") boolean remoteEnabled,
            @Value("${xfcs.mgr-read-mode:LOCAL}") String mgrReadMode,
            @Value("${xfcs.cfg-read-mode:LOCAL}") String cfgReadMode,
            @Value("${xfcs.remote-strict-host-key:false}") boolean remoteStrictHostKey,
            @Value("${xfcs.remote-known-hosts-path:}") String remoteKnownHostsPath,
            @Value("${xfcs.stuck-session-timeout-min:60}") int stuckSessionTimeoutMin) {
        this.environment = environment;
        this.jwtSecret = jwtSecret;
        this.jwtIssuer = jwtIssuer;
        this.allowedOrigins = allowedOrigins;
        this.remoteEnabled = remoteEnabled;
        this.mgrReadMode = mgrReadMode;
        this.cfgReadMode = cfgReadMode;
        this.remoteStrictHostKey = remoteStrictHostKey;
        this.remoteKnownHostsPath = remoteKnownHostsPath;
        this.stuckSessionTimeoutMin = stuckSessionTimeoutMin;
    }

    @PostConstruct
    void validate() {
        String[] active = environment.getActiveProfiles();
        if (isDevelopment(active)) {
            log.info("[ConfigValidator] Development/test profile active; skipping production hardening checks.");
            return;
        }

        List<String> failures = new ArrayList<>();
        validateJwt(failures);
        validateCors(failures);
        validateSsh(failures);
        validateTimeouts(failures);

        if (!failures.isEmpty()) {
            String message = "Refusing to start with insecure production configuration:\n  - "
                    + String.join("\n  - ", failures)
                    + "\nConfigure these via the server-side .onsemi-shared.env (systemd EnvironmentFile).";
            log.error("[ConfigValidator] {}", message);
            throw new IllegalStateException(message);
        }
        log.info("[ConfigValidator] Production configuration checks passed.");
    }

    /**
     * Timeout bounds (Task 11, R4.11). The stuck-session timeout is now idle-based, so an absurdly
     * large value hides stalls forever and an absurdly small one fails healthy work.
     * {@code 0} disables detection entirely and must be an explicit production decision.
     */
    private void validateTimeouts(List<String> failures) {
        if (stuckSessionTimeoutMin < 0) {
            failures.add("xfcs.stuck-session-timeout-min must be >= 0 (0 disables detection explicitly)");
        } else if (stuckSessionTimeoutMin > 0 && stuckSessionTimeoutMin < 5) {
            failures.add("xfcs.stuck-session-timeout-min is implausibly low ("
                    + stuckSessionTimeoutMin + "); use 0 to disable or >= 5");
        } else if (stuckSessionTimeoutMin > 1440) {
            failures.add("xfcs.stuck-session-timeout-min exceeds 24h ("
                    + stuckSessionTimeoutMin + "); stalled sessions would be undetected");
        }
    }

    private void validateJwt(List<String> failures) {
        if (jwtSecret == null || jwtSecret.isBlank()) {
            failures.add("reloader.jwt.secret (RELOADER_JWT_SECRET) is not set");
            return;
        }
        String lowered = jwtSecret.trim().toLowerCase(Locale.ROOT);
        if (FORBIDDEN_SECRETS.contains(lowered)) {
            failures.add("reloader.jwt.secret is a known placeholder value; set a strong shared secret");
        }
        if (decodedLengthBytes(jwtSecret) < 32) {
            failures.add("reloader.jwt.secret must be at least 256 bits (32 bytes)");
        }
        if (jwtIssuer == null || jwtIssuer.isBlank()) {
            failures.add("reloader.jwt.issuer (RELOADER_JWT_ISSUER) is not set");
        }
    }

    private void validateCors(List<String> failures) {
        if (allowedOrigins == null || allowedOrigins.isBlank()) {
            failures.add("security.allowed-origins is empty; an explicit HTTPS allowlist is required");
            return;
        }
        List<String> origins = splitOrigins(allowedOrigins);
        if (origins.isEmpty()) {
            failures.add("security.allowed-origins is empty; an explicit HTTPS allowlist is required");
        }
        for (String origin : origins) {
            String value = origin.toLowerCase(Locale.ROOT);
            if (value.equals("*") || value.contains("*")) {
                failures.add("security.allowed-origins must not contain wildcards with credentials: " + origin);
            }
            if (value.startsWith("http://")) {
                failures.add("security.allowed-origins must use HTTPS in production: " + origin);
            }
        }
    }

    private void validateSsh(List<String> failures) {
        // SSH is used for .mgr/.cfg reads whenever either read mode is REMOTE, independently of
        // xfcs.remote-enabled (which only gates env.conf fetching). Check the real usage signal.
        boolean sshInUse = remoteEnabled
                || "REMOTE".equalsIgnoreCase(mgrReadMode)
                || "REMOTE".equalsIgnoreCase(cfgReadMode);
        if (!sshInUse) {
            return; // SSH path unused in this deployment
        }
        if (!remoteStrictHostKey) {
            failures.add("xfcs.remote-strict-host-key must be true in production when SSH is used (MITM protection)");
        }
        if (remoteKnownHostsPath == null || remoteKnownHostsPath.isBlank()) {
            failures.add("xfcs.remote-known-hosts-path must point to a readable known_hosts file");
        } else if (!Files.isReadable(Path.of(remoteKnownHostsPath))) {
            failures.add("xfcs.remote-known-hosts-path is not readable: " + remoteKnownHostsPath);
        }
    }

    // ──────────────────────────────────────────────────────────────────────────

    /** Mirrors the JwtUtil length rule: Base64-decoded if possible, else raw UTF-8 bytes. */
    static int decodedLengthBytes(String secret) {
        try {
            byte[] decoded = java.util.Base64.getDecoder().decode(secret);
            // Only trust Base64 decoding when it actually yields >= 32 bytes; otherwise the value
            // was probably a raw passphrase, not Base64.
            if (decoded.length >= 32) {
                return decoded.length;
            }
        } catch (IllegalArgumentException ignored) {
            // not Base64 — fall through to raw length
        }
        return secret.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
    }

    static List<String> splitOrigins(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null) {
            return out;
        }
        for (String token : raw.split("[,\\s]+")) {
            String trimmed = token.trim();
            if (!trimmed.isEmpty()) {
                out.add(trimmed);
            }
        }
        return out;
    }

    private static boolean isDevelopment(String[] activeProfiles) {
        if (activeProfiles == null || activeProfiles.length == 0) {
            // No profile: this is the default local run, treat as development.
            return true;
        }
        for (String profile : activeProfiles) {
            if (profile == null) {
                continue;
            }
            String value = profile.trim().toLowerCase(Locale.ROOT);
            if (value.equals("dev") || value.equals("development")
                    || value.equals("local") || value.equals("test")) {
                return true;
            }
        }
        return false;
    }
}
