package com.onsemi.cim.apps.exensio.xfcsreloader.service;

import com.onsemi.cim.apps.exensio.xfcsreloader.config.XfcsProperties;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;

/**
 * Issues and verifies opaque, short-lived file capabilities.
 *
 * <p>A capability is a signed token that lets the browser refer to an archive file without ever
 * supplying (or being trusted with) an absolute server path. It is described in design AD-2 as
 * the "signed/encrypted capability" option, chosen over a database-backed selection table to
 * avoid a row write per search result on the search hot path.
 *
 * <p>Token layout (URL-safe Base64 of {@code payload.signature}):
 * <pre>
 *   payload = v1|site|environment|size|mtimeMillis|expiryEpochSec|relativePath
 *   signature = HMAC-SHA256(payload)
 * </pre>
 *
 * <p>Verification is deterministic and multi-instance safe: the same shared secret verifies
 * tokens issued by any instance. Expiry is enforced on verification. The canonical path is
 * <em>not</em> trusted from the token — the token only carries a root-relative path, which is
 * re-resolved and re-validated by {@link ArchivePathPolicy} immediately before I/O.
 */
@Service
public class FileCapabilityService {

    private static final Logger log = LoggerFactory.getLogger(FileCapabilityService.class);
    private static final String VERSION = "v1";
    private static final String ALGORITHM = "HmacSHA256";
    private static final char SEP = '|';

    private final XfcsProperties props;
    private final String secret;
    private final long ttlSeconds;
    private final Clock clock;

    @Autowired
    public FileCapabilityService(
            XfcsProperties props,
            @Value("${reloader.jwt.secret:dev-secret-change-me-please-32-bytes}") String secret,
            @Value("${xfcs.file-capability-ttl-seconds:900}") long ttlSeconds) {
        this(props, secret, ttlSeconds, Clock.systemUTC());
    }

    /** Focused-test constructor. */
    public FileCapabilityService(XfcsProperties props, String secret, long ttlSeconds, Clock clock) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("File capability secret must be configured");
        }
        this.props = props;
        // Derive a domain-separated key so capability signatures can never be confused with
        // JWT signatures even though both are configured from the same shared secret.
        this.secret = deriveKey(secret);
        this.ttlSeconds = ttlSeconds > 0 ? ttlSeconds : 900;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    private static String deriveKey(String baseSecret) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(baseSecret.getBytes(StandardCharsets.UTF_8), ALGORITHM));
            byte[] derived = mac.doFinal("xfcs-file-capability-v1".getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(derived);
        } catch (Exception e) {
            throw new IllegalStateException("Unable to derive file capability key", e);
        }
    }

    @PostConstruct
    void logConfiguration() {
        log.info("[FileCapability] Signed capabilities enabled (ttlSeconds={})", ttlSeconds);
    }

    /** Thrown when a capability is malformed, tampered with, or expired. */
    public static class InvalidCapabilityException extends RuntimeException {
        public InvalidCapabilityException(String message) {
            super(message);
        }
    }

    /**
     * Issue a capability for an archive file.
     *
     * @param canonicalPath absolute canonical path of the file (as returned by the path policy)
     * @param site          site the caller is authorized for (echoed into the token for audit)
     * @param environment   environment the file belongs to
     * @param size          file size at issuance (verified again at use)
     * @param lastModified  file mtime at issuance (verified again at use)
     */
    public String issue(String canonicalPath, String site, String environment, long size, long lastModified) {
        if (canonicalPath == null || canonicalPath.isBlank()) {
            throw new IllegalArgumentException("canonicalPath is required");
        }
        String relative = toRootRelative(canonicalPath);
        long expiry = clock.instant().getEpochSecond() + ttlSeconds;
        String payload = String.join(String.valueOf(SEP),
                VERSION,
                sanitize(site),
                sanitize(environment),
                Long.toString(size),
                Long.toString(lastModified),
                Long.toString(expiry),
                relative);
        String token = payload + SEP + sign(payload);
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(token.getBytes(StandardCharsets.UTF_8));
    }

    /** A decoded, signature-verified capability. */
    public record Capability(
            String site,
            String environment,
            long size,
            long lastModified,
            Instant expiresAt,
            /** Root-relative path; never an absolute path supplied by the browser. */
            String relativePath
    ) {}

    /** Verify signature and expiry, returning the decoded capability. */
    public Capability verify(String token) {
        if (token == null || token.isBlank()) {
            throw new InvalidCapabilityException("missing capability");
        }
        String decoded;
        try {
            decoded = new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new InvalidCapabilityException("malformed capability encoding");
        }

        int lastSep = decoded.lastIndexOf(SEP);
        if (lastSep <= 0) {
            throw new InvalidCapabilityException("malformed capability");
        }
        String payload = decoded.substring(0, lastSep);
        String signature = decoded.substring(lastSep + 1);

        if (!constantTimeEquals(sign(payload), signature)) {
            throw new InvalidCapabilityException("invalid capability signature");
        }

        // Split on the literal separator (Pattern.quote — '|' is regex alternation otherwise).
        // Limit of 7 keeps any '|' inside the relative path in the final field; lenient split
        // would reject a valid token whose filename legitimately contains the separator.
        String[] parts = payload.split(java.util.regex.Pattern.quote(String.valueOf(SEP)), 7);
        if (parts.length != 7 || !VERSION.equals(parts[0])) {
            throw new InvalidCapabilityException("unsupported capability version");
        }

        long size;
        long lastModified;
        long expiry;
        try {
            size = Long.parseLong(parts[3]);
            lastModified = Long.parseLong(parts[4]);
            expiry = Long.parseLong(parts[5]);
        } catch (NumberFormatException e) {
            throw new InvalidCapabilityException("malformed capability numeric fields");
        }

        Instant expiresAt = Instant.ofEpochSecond(expiry);
        if (!clock.instant().isBefore(expiresAt)) {
            throw new InvalidCapabilityException("capability expired");
        }

        String relative = parts[6];
        assertNoTraversal(relative);

        return new Capability(parts[1], parts[2], size, lastModified, expiresAt, relative);
    }

    /**
     * Resolve a verified capability to a canonical absolute path. The relative path from the token
     * is joined to the archive root and must remain inside it after normalization. The result is
     * still subject to {@link ArchivePathPolicy} before any I/O.
     */
    public String resolveToAbsolute(Capability capability) {
        String root = props.getArchivesRoot();
        if (root == null || root.isBlank()) {
            throw new InvalidCapabilityException("archive root not configured");
        }
        String joined = root.endsWith("/") || root.endsWith("\\")
                ? root + capability.relativePath()
                : root + "/" + capability.relativePath();
        return joined;
    }

    // ──────────────────────────────────────────────────────────────────────────

    private String toRootRelative(String canonicalPath) {
        String root = props.getArchivesRoot();
        if (root == null || root.isBlank()) {
            throw new IllegalStateException("archive root not configured");
        }
        String normalizedRoot = root.replace('\\', '/');
        while (normalizedRoot.endsWith("/")) {
            normalizedRoot = normalizedRoot.substring(0, normalizedRoot.length() - 1);
        }
        String normalizedPath = canonicalPath.replace('\\', '/');
        if (!normalizedPath.equals(normalizedRoot) && !normalizedPath.startsWith(normalizedRoot + "/")) {
            throw new IllegalArgumentException("path is not within the archive root");
        }
        String relative = normalizedPath.length() == normalizedRoot.length()
                ? ""
                : normalizedPath.substring(normalizedRoot.length() + 1);
        if (relative.isBlank()) {
            throw new IllegalArgumentException("cannot issue a capability for the archive root itself");
        }
        return relative;
    }

    private static void assertNoTraversal(String relative) {
        if (relative.startsWith("/") || relative.startsWith("\\")) {
            throw new InvalidCapabilityException("capability path must be relative");
        }
        for (String segment : relative.split("[/\\\\]")) {
            if ("..".equals(segment)) {
                throw new InvalidCapabilityException("capability path contains traversal");
            }
        }
    }

    private static String sanitize(String value) {
        if (value == null) {
            return "";
        }
        // Strip the separator so it cannot break the payload framing.
        return value.replace(SEP, '_').trim();
    }

    private String sign(String payload) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), ALGORITHM));
            byte[] digest = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (Exception e) {
            throw new IllegalStateException("Unable to sign file capability", e);
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        // Signatures are Base64 (case-sensitive) — compare the exact bytes in constant time.
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8));
    }
}
