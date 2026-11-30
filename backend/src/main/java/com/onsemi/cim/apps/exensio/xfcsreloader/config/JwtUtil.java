package com.onsemi.cim.apps.exensio.xfcsreloader.config;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jws;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Validation-only view of EXNR access tokens. This component never issues tokens. */
@Component
public class JwtUtil {
    static final String DEFAULT_SECRET = "dev-secret-change-me-please-32-bytes";
    private final SecretKey key;
    private final String trustedIssuer;

    @Autowired
    public JwtUtil(
            @Value("${reloader.jwt.secret:dev-secret-change-me-please-32-bytes}") String secret,
            @Value("${reloader.jwt.issuer:exnr}") String trustedIssuer,
            @Value("${spring.profiles.active:}") String activeProfiles) {
        this(secret, trustedIssuer, activeProfiles, true);
    }

    /** Focused-test constructor; treats the caller as an explicit test environment. */
    public JwtUtil(String secret, String trustedIssuer) {
        this(secret, trustedIssuer, "test", true);
    }

    private JwtUtil(String secret, String trustedIssuer, String activeProfiles, boolean ignored) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("RELOADER_JWT_SECRET must be configured and shared with EXNR");
        }
        if (DEFAULT_SECRET.equals(secret) && !isDevelopmentProfile(activeProfiles)) {
            throw new IllegalStateException(
                    "Default JWT secret is forbidden outside dev/local/test. Configure the same strong RELOADER_JWT_SECRET on EXNR and XFCS.");
        }

        byte[] bytes;
        try {
            bytes = java.util.Base64.getDecoder().decode(secret);
            if (bytes.length < 32) bytes = secret.getBytes(StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            bytes = secret.getBytes(StandardCharsets.UTF_8);
        }
        if (bytes.length < 32) {
            throw new IllegalStateException("RELOADER_JWT_SECRET must contain at least 256 bits (32 bytes)");
        }
        if (trustedIssuer == null || trustedIssuer.isBlank()) {
            throw new IllegalStateException("reloader.jwt.issuer must not be blank");
        }
        this.key = Keys.hmacShaKeyFor(bytes);
        this.trustedIssuer = trustedIssuer;
    }

    public boolean validateToken(String token) {
        try {
            Jws<Claims> parsed = parse(token);
            Claims claims = parsed.getBody();
            return SignatureAlgorithm.HS256.getValue().equals(parsed.getHeader().getAlgorithm())
                    && trustedIssuer.equals(claims.getIssuer())
                    && "access".equals(claims.get("token_use", String.class))
                    && claims.getSubject() != null
                    && !claims.getSubject().isBlank()
                    && claims.containsKey("roles")
                    && claims.containsKey("sites")
                    && (claims.getExpiration() == null || claims.getExpiration().after(new Date()));
        } catch (Exception e) {
            return false;
        }
    }

    public String extractUsername(String token) {
        try { return parse(token).getBody().getSubject(); }
        catch (Exception e) { return null; }
    }

    public List<String> extractRoles(String token) { return extractStringList(token, "roles"); }
    public List<String> extractSites(String token) { return extractStringList(token, "sites"); }

    public Map<String, Object> getTokenClaims(String token) {
        try { return new LinkedHashMap<>(parse(token).getBody()); }
        catch (Exception e) { return Map.of(); }
    }

    private List<String> extractStringList(String token, String claim) {
        try {
            Object value = parse(token).getBody().get(claim);
            if (value instanceof List<?> list) return list.stream().map(String::valueOf).toList();
            if (value instanceof String text && !text.isBlank()) return List.of(text);
            return List.of();
        } catch (Exception e) {
            return List.of();
        }
    }

    private Jws<Claims> parse(String token) {
        return Jwts.parserBuilder().setSigningKey(key).build().parseClaimsJws(token);
    }

    private static boolean isDevelopmentProfile(String activeProfiles) {
        if (activeProfiles == null || activeProfiles.isBlank()) return false;
        for (String profile : activeProfiles.split("[,;\\s]+")) {
            String value = profile.trim().toLowerCase(Locale.ROOT);
            if (value.equals("dev") || value.equals("development") || value.equals("local") || value.equals("test")) {
                return true;
            }
        }
        return false;
    }
}
