package com.onsemi.cim.apps.exensio.xfcsreloader.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.time.Instant;
import java.util.UUID;

/**
 * Database-backed singleton lease for scheduled work (Task 14, R7.3).
 *
 * <p>Equivalent to ShedLock but dependency-free: the row is claimed with
 * {@code INSERT … ON CONFLICT DO UPDATE … WHERE locked_until < now}, so exactly one application
 * instance runs a given scheduled task per interval even behind a load balancer.
 *
 * <p>If the lease cannot be acquired the caller must skip its run — that is the whole point.
 */
@Service
public class SchedulerLockService {

    private static final Logger log = LoggerFactory.getLogger(SchedulerLockService.class);

    private final String lockOwner;

    @PersistenceContext
    private EntityManager entityManager;

    public SchedulerLockService(@Value("${xfcs.job-worker-id:}") String configuredId) {
        this.lockOwner = (configuredId == null || configuredId.isBlank())
                ? "sched-" + UUID.randomUUID().toString().substring(0, 8)
                : configuredId.trim();
    }

    /**
     * Attempt to take (or extend when already expired) a named lock.
     *
     * <p>Returns true only when this caller now holds the lease. Uses PostgreSQL
     * {@code ON CONFLICT} so it is a single atomic statement — two instances racing cannot both win.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean tryLock(String lockName, long leaseSeconds) {
        Instant now = Instant.now();
        Instant until = now.plusSeconds(Math.max(10, leaseSeconds));
        try {
            int rows = entityManager.createNativeQuery("""
                    INSERT INTO xfcs_scheduler_lock (lock_name, locked_until, locked_by)
                    VALUES (:name, :until, :owner)
                    ON CONFLICT (lock_name) DO UPDATE
                       SET locked_until = EXCLUDED.locked_until,
                           locked_by = EXCLUDED.locked_by
                     WHERE xfcs_scheduler_lock.locked_until < :now
                    """)
                    .setParameter("name", lockName)
                    .setParameter("until", until)
                    .setParameter("owner", lockOwner)
                    .setParameter("now", now)
                    .executeUpdate();
            if (rows > 0) {
                return true;
            }
            log.debug("[SchedulerLock] '{}' is held by another instance", lockName);
            return false;
        } catch (Exception e) {
            // Table missing (pre-migration) or a transient DB error: fail closed so we never
            // double-run scheduled work across instances.
            log.warn("[SchedulerLock] Could not acquire '{}': {}", lockName, e.getMessage());
            return false;
        }
    }

    /** Release the lease so the next instance can run immediately (best-effort). */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void unlock(String lockName) {
        try {
            entityManager.createNativeQuery("""
                    UPDATE xfcs_scheduler_lock
                       SET locked_until = :now
                     WHERE lock_name = :name AND locked_by = :owner
                    """)
                    .setParameter("now", Instant.now())
                    .setParameter("name", lockName)
                    .setParameter("owner", lockOwner)
                    .executeUpdate();
        } catch (Exception e) {
            log.debug("[SchedulerLock] Could not release '{}': {}", lockName, e.getMessage());
        }
    }

    public String owner() {
        return lockOwner;
    }
}
