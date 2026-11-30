package com.onsemi.cim.apps.exensio.xfcsreloader.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.util.matcher.AntPathRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/** Validates EXNR access tokens and maps normalized role and site claims. */
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(JwtAuthenticationFilter.class);
    private static final Set<String> EXNR_ROLES = Set.of(
            "USER", "REGULAR_USER", "VIEWER", "OPERATOR", "ADMIN", "SUPER_ADMIN", "SUPERADMIN");
    private static final List<RequestMatcher> LEGACY_QUERY_TOKEN_PATHS = List.of(
            new AntPathRequestMatcher("/api/xfcs/reload/*/stream", "GET"));
    private static final AtomicLong LEGACY_QUERY_TOKEN_AUTH_TOTAL = new AtomicLong();

    private final JwtUtil jwtUtil;
    private final boolean legacyQueryTokenEnabled;

    public JwtAuthenticationFilter(JwtUtil jwtUtil, boolean legacyQueryTokenEnabled) {
        this.jwtUtil = jwtUtil;
        this.legacyQueryTokenEnabled = legacyQueryTokenEnabled;
    }

    /** Compatibility constructor for focused tests; production wiring supplies the flag explicitly. */
    public JwtAuthenticationFilter(JwtUtil jwtUtil) {
        this(jwtUtil, false);
    }

    public static long legacyQueryTokenAuthTotal() {
        return LEGACY_QUERY_TOKEN_AUTH_TOTAL.get();
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String token = null;
        boolean fromQuery = false;
        String header = request.getHeader("Authorization");
        if (header != null && header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            token = header.substring(7).trim();
        }
        if ((token == null || token.isBlank()) && legacyQueryTokenEnabled && isLegacySsePath(request)) {
            String queryToken = request.getParameter("token");
            if (queryToken != null && !queryToken.isBlank()) {
                token = queryToken.trim();
                fromQuery = true;
            }
        }

        if (token != null && !token.isBlank()) {
            if (jwtUtil.validateToken(token)) {
                String username = jwtUtil.extractUsername(token);
                List<String> rawRoles = jwtUtil.extractRoles(token);
                List<String> sites = jwtUtil.extractSites(token);

                LinkedHashSet<SimpleGrantedAuthority> authorities = new LinkedHashSet<>();
                rawRoles.stream().filter(java.util.Objects::nonNull)
                        .map(this::normalizeRole)
                        .filter(EXNR_ROLES::contains)
                        .map(role -> new SimpleGrantedAuthority("ROLE_" + role))
                        .forEach(authorities::add);
                sites.stream().filter(java.util.Objects::nonNull).map(String::trim).filter(s -> !s.isBlank())
                        .map(site -> new SimpleGrantedAuthority("SITE_" + site.toUpperCase(Locale.ROOT)))
                        .forEach(authorities::add);

                UsernamePasswordAuthenticationToken authentication =
                        new UsernamePasswordAuthenticationToken(username, token, List.copyOf(authorities));
                authentication.setDetails(new ExnrTokenDetails(
                        rawRoles.stream().map(this::normalizeRole).filter(EXNR_ROLES::contains).toList(), sites));
                SecurityContextHolder.getContext().setAuthentication(authentication);
                if (fromQuery) {
                    long count = LEGACY_QUERY_TOKEN_AUTH_TOTAL.incrementAndGet();
                    log.info("sse_legacy_token_auth_total={} user='{}' path='{}'", count, username, request.getRequestURI());
                }
            } else {
                log.warn("Rejected invalid EXNR access token for {} {}", request.getMethod(), request.getRequestURI());
            }
        }
        filterChain.doFilter(request, response);
    }

    private String normalizeRole(String role) {
        String normalized = role.trim().toUpperCase(Locale.ROOT);
        return normalized.startsWith("ROLE_") ? normalized.substring(5) : normalized;
    }

    private boolean isLegacySsePath(HttpServletRequest request) {
        return LEGACY_QUERY_TOKEN_PATHS.stream().anyMatch(matcher -> matcher.matches(request));
    }
}
