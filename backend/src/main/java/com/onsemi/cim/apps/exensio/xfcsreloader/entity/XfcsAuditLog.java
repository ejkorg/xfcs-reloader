package com.onsemi.cim.apps.exensio.xfcsreloader.entity;

import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

@Entity
@Table(name = "xfcs_audit_log")
public class XfcsAuditLog {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(name = "event_time", nullable = false)
    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    private Instant eventTime;
    @Column(name = "username", nullable = false, length = 255)
    private String username;
    @Column(name = "action", nullable = false, length = 128)
    private String action;
    @Column(name = "session_id", length = 64)
    private String sessionId;
    @Column(name = "site", length = 255)
    private String site;
    @Column(name = "success", nullable = false)
    private boolean success;
    @Column(name = "details", length = 4000)
    private String details;

    public Long getId() { return id; }
    public Instant getEventTime() { return eventTime; }
    public void setEventTime(Instant eventTime) { this.eventTime = eventTime; }
    public String getUsername() { return username; }
    public void setUsername(String username) { this.username = username; }
    public String getAction() { return action; }
    public void setAction(String action) { this.action = action; }
    public String getSessionId() { return sessionId; }
    public void setSessionId(String sessionId) { this.sessionId = sessionId; }
    public String getSite() { return site; }
    public void setSite(String site) { this.site = site; }
    public boolean isSuccess() { return success; }
    public void setSuccess(boolean success) { this.success = success; }
    public String getDetails() { return details; }
    public void setDetails(String details) { this.details = details; }
}
