package com.onsemi.cim.apps.exensio.xfcsreloader.config;

import com.onsemi.cim.apps.exensio.xfcsreloader.entity.ReloadSessionEntity;
import com.onsemi.cim.apps.exensio.xfcsreloader.repository.ReloadSessionRepository;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Method-security helper for EXNR site claims and case-insensitive session ownership. */
@Component("siteAuthorization")
public class SiteAuthorizationService {
    private static final Set<String> ADMIN_ROLES = Set.of("ADMIN", "SUPER_ADMIN", "SUPERADMIN");
    private final ReloadSessionRepository sessionRepository;

    public SiteAuthorizationService(ReloadSessionRepository sessionRepository) {
        this.sessionRepository = sessionRepository;
    }

    /** EXNR has no narrower admin-site rule: admins and either super-admin spelling span all sites. */
    public boolean canAccess(Authentication authentication, String site) {
        if (!isAuthenticated(authentication)) return false;
        if (isAdmin(authentication)) return true;
        if (site == null || site.isBlank()) return false;
        String wanted = site.trim();
        return sites(authentication).stream().anyMatch(s -> "*".equals(s) || s.equalsIgnoreCase(wanted));
    }

    public boolean canAccessSession(Authentication authentication, String sessionId) {
        if (!isAuthenticated(authentication) || sessionId == null || sessionId.isBlank()) return false;
        return sessionRepository.findById(sessionId)
                .map(ReloadSessionEntity::getSite)
                .map(site -> canAccess(authentication, site))
                .orElse(false);
    }

    public boolean isSessionOwner(Authentication authentication, String sessionId) {
        if (!isAuthenticated(authentication) || sessionId == null || sessionId.isBlank()) return false;
        return sessionRepository.findById(sessionId)
                .map(ReloadSessionEntity::getRequester)
                .filter(java.util.Objects::nonNull)
                .map(owner -> owner.equalsIgnoreCase(authentication.getName()))
                .orElse(false);
    }

    public boolean isAdmin(Authentication authentication) {
        return isAuthenticated(authentication) && authentication.getAuthorities().stream()
                .map(a -> normalizeRole(a.getAuthority()))
                .anyMatch(ADMIN_ROLES::contains);
    }

    public List<String> sites(Authentication authentication) {
        if (authentication != null && authentication.getDetails() instanceof ExnrTokenDetails details) {
            return details.sites();
        }
        return List.of();
    }

    private String normalizeRole(String role) {
        String normalized = role == null ? "" : role.trim().toUpperCase(Locale.ROOT);
        return normalized.startsWith("ROLE_") ? normalized.substring(5) : normalized;
    }

    private boolean isAuthenticated(Authentication authentication) {
        return authentication != null && authentication.isAuthenticated();
    }
}
