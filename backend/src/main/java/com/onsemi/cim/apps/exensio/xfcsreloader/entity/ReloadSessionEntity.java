package com.onsemi.cim.apps.exensio.xfcsreloader.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

@Entity
@Table(name = "xfcs_dearchiver_reload_sessions")
public class ReloadSessionEntity {

    @Id
    @Column(name = "session_id", length = 64, nullable = false)
    private String sessionId;

    @Column(name = "requester")
    private String requester;

    @Column(name = "environment")
    private String environment;

    @Column(name = "site")
    private String site;

    @Column(name = "area")
    private String area;

    @Column(name = "tester_type")
    private String testerType;

    @Column(name = "status")
    private String status;

    @Column(name = "message", length = 4000)
    private String message;

    @Column(name = "file_count")
    private Integer fileCount;

    @Column(name = "total_bytes")
    private Long totalBytes;

    @Lob
    @Column(name = "details")
    private String details;

    @Column(name = "created_at")
    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    private Instant createdAt;

    @Column(name = "started_at")
    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    private Instant startedAt;

    @Column(name = "completed_at")
    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    private Instant completedAt;

    /** Optimistic-lock version (design AD-3). Hibernate increments on each update. */
    @jakarta.persistence.Version
    @Column(name = "version", nullable = false)
    private Long version = 0L;

    /** Time of the most recent committed transition; drives stuck-session detection (Task 11). */
    @Column(name = "last_progress_at")
    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    private Instant lastProgressAt;

    /** Set when cancellation is requested; the worker observes it at safe points (Task 9). */
    @Column(name = "cancellation_requested_at")
    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    private Instant cancellationRequestedAt;

    /** Stable reason code for a terminal outcome (e.g. STAGE_FAILED, ENV_NOT_RESOLVED). */
    @Column(name = "terminal_reason_code", length = 64)
    private String terminalReasonCode;

    /** Optional client-supplied key making reload creation idempotent (Task 10). */
    @Column(name = "idempotency_key", length = 128)
    private String idempotencyKey;

    public String getSessionId() {
        return sessionId;
    }

    public void setSessionId(String sessionId) {
        this.sessionId = sessionId;
    }

    public String getRequester() {
        return requester;
    }

    public void setRequester(String requester) {
        this.requester = requester;
    }

    public String getEnvironment() {
        return environment;
    }

    public void setEnvironment(String environment) {
        this.environment = environment;
    }

    public String getSite() {
        return site;
    }

    public void setSite(String site) {
        this.site = site;
    }

    public String getArea() {
        return area;
    }

    public void setArea(String area) {
        this.area = area;
    }

    public String getTesterType() {
        return testerType;
    }

    public void setTesterType(String testerType) {
        this.testerType = testerType;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getMessage() {
        return message;
    }

    public void setMessage(String message) {
        this.message = message;
    }

    public Integer getFileCount() {
        return fileCount;
    }

    public void setFileCount(Integer fileCount) {
        this.fileCount = fileCount;
    }

    public Long getTotalBytes() {
        return totalBytes;
    }

    public void setTotalBytes(Long totalBytes) {
        this.totalBytes = totalBytes;
    }

    public String getDetails() {
        return details;
    }

    public void setDetails(String details) {
        this.details = details;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public void setStartedAt(Instant startedAt) {
        this.startedAt = startedAt;
    }

    public Instant getCompletedAt() {
        return completedAt;
    }

    public void setCompletedAt(Instant completedAt) {
        this.completedAt = completedAt;
    }

    public Long getVersion() {
        return version;
    }

    public void setVersion(Long version) {
        this.version = version;
    }

    public Instant getLastProgressAt() {
        return lastProgressAt;
    }

    public void setLastProgressAt(Instant lastProgressAt) {
        this.lastProgressAt = lastProgressAt;
    }

    public Instant getCancellationRequestedAt() {
        return cancellationRequestedAt;
    }

    public void setCancellationRequestedAt(Instant cancellationRequestedAt) {
        this.cancellationRequestedAt = cancellationRequestedAt;
    }

    public String getTerminalReasonCode() {
        return terminalReasonCode;
    }

    public void setTerminalReasonCode(String terminalReasonCode) {
        this.terminalReasonCode = terminalReasonCode;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public void setIdempotencyKey(String idempotencyKey) {
        this.idempotencyKey = idempotencyKey;
    }
}
