package com.onsemi.cim.apps.exensio.xfcsreloader.repository;

import com.onsemi.cim.apps.exensio.xfcsreloader.entity.ReloadJobEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Durable reload-job repository (Task 12, design AD-4, R6.4).
 *
 * <p>Claims use PostgreSQL {@code FOR UPDATE SKIP LOCKED} so two instances, or two threads, can
 * drain the queue concurrently without ever claiming the same job twice.
 */
public interface ReloadJobRepository extends JpaRepository<ReloadJobEntity, Long> {

    /**
     * Claim one due job atomically.
     *
     * <p>{@code SKIP LOCKED} means a concurrent claimant simply moves on to the next row instead of
     * blocking, so this is safe for multiple application instances. A job is claimable when it is
     * {@code READY} and due, or {@code LEASED} with an expired lease (worker died).
     *
     * <p>Returned ids are already locked by this transaction; the caller then updates the lease.
     */
    @Query(value = """
            SELECT j.id
              FROM xfcs_reload_job j
             WHERE (j.state = 'READY' AND j.available_at <= :now)
                OR (j.state = 'LEASED' AND j.lease_expires_at IS NOT NULL AND j.lease_expires_at < :now)
             ORDER BY j.available_at, j.id
             LIMIT 1
             FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<Long> findClaimableJobId(@Param("now") Instant now);

    /** Apply the lease after a successful claim. Returns the updated row count (1 = we own it). */
    @Modifying
    @Query(value = """
            UPDATE xfcs_reload_job
               SET state = 'LEASED',
                   lease_owner = :owner,
                   lease_expires_at = :expiresAt,
                   attempt_count = attempt_count + 1,
                   updated_at = :now,
                   version = version + 1
             WHERE id = :id
               AND ((state = 'READY' AND available_at <= :now)
                 OR (state = 'LEASED' AND lease_expires_at IS NOT NULL AND lease_expires_at < :now))
            """, nativeQuery = true)
    int claimLease(@Param("id") Long id,
                   @Param("owner") String owner,
                   @Param("expiresAt") Instant expiresAt,
                   @Param("now") Instant now);

    @Modifying
    @Query(value = """
            UPDATE xfcs_reload_job
               SET state = 'SUCCEEDED', lease_owner = NULL, lease_expires_at = NULL,
                   updated_at = :now, version = version + 1
             WHERE id = :id AND lease_owner = :owner
            """, nativeQuery = true)
    int markSucceeded(@Param("id") Long id, @Param("owner") String owner, @Param("now") Instant now);

    /**
     * Record a failed attempt. Either re-queues with backoff, or moves to the dead-letter
     * {@code FAILED} state once {@code max_attempts} is exhausted (R6.6).
     */
    @Modifying
    @Query(value = """
            UPDATE xfcs_reload_job
               SET state = CASE WHEN attempt_count >= max_attempts THEN 'FAILED' ELSE 'READY' END,
                   available_at = :nextAttemptAt,
                   last_error_code = :errorCode,
                   lease_owner = NULL,
                   lease_expires_at = NULL,
                   updated_at = :now,
                   version = version + 1
             WHERE id = :id AND lease_owner = :owner
            """, nativeQuery = true)
    int markFailed(@Param("id") Long id,
                   @Param("owner") String owner,
                   @Param("nextAttemptAt") Instant nextAttemptAt,
                   @Param("errorCode") String errorCode,
                   @Param("now") Instant now);

    /** Extend a lease for a long copy (design AD-4 heartbeat). */
    @Modifying
    @Query(value = """
            UPDATE xfcs_reload_job
               SET lease_expires_at = :expiresAt, updated_at = :now, version = version + 1
             WHERE id = :id AND lease_owner = :owner AND state = 'LEASED'
            """, nativeQuery = true)
    int renewLease(@Param("id") Long id,
                   @Param("owner") String owner,
                   @Param("expiresAt") Instant expiresAt,
                   @Param("now") Instant now);

    List<ReloadJobEntity> findBySessionId(String sessionId);

    Optional<ReloadJobEntity> findFirstBySessionIdAndStateIn(String sessionId, List<String> states);
}
