package com.onsemi.cim.apps.exensio.xfcsreloader.service;

import com.onsemi.cim.apps.exensio.xfcsreloader.entity.XfcsAuditLog;
import com.onsemi.cim.apps.exensio.xfcsreloader.repository.XfcsAuditLogRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

/** Best-effort operational audit logging keyed by authenticated username and reload session_id. */
@Service
public class XfcsAuditService {
    private static final Logger log = LoggerFactory.getLogger(XfcsAuditService.class);
    private final XfcsAuditLogRepository repository;

    public XfcsAuditService(XfcsAuditLogRepository repository) {
        this.repository = repository;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void record(Authentication authentication, String action, String sessionId,
                       String site, boolean success, String details) {
        try {
            XfcsAuditLog row = new XfcsAuditLog();
            row.setEventTime(Instant.now());
            row.setUsername(authentication == null ? "unknown" : authentication.getName());
            row.setAction(action);
            row.setSessionId(sessionId);
            row.setSite(site);
            row.setSuccess(success);
            row.setDetails(details == null ? null : details.substring(0, Math.min(details.length(), 4000)));
            repository.save(row);
        } catch (Exception e) {
            log.error("Failed to write XFCS audit event action={} sessionId={}", action, sessionId, e);
        }
    }
}
