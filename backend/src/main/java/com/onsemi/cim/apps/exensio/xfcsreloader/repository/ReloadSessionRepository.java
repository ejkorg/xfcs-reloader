package com.onsemi.cim.apps.exensio.xfcsreloader.repository;

import com.onsemi.cim.apps.exensio.xfcsreloader.entity.ReloadSessionEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;

public interface ReloadSessionRepository extends JpaRepository<ReloadSessionEntity, String> {
    long countByStatusIgnoreCase(String status);

    List<ReloadSessionEntity> findByRequesterIgnoreCase(String requester);

    List<ReloadSessionEntity> findTop20ByOrderByCreatedAtDesc();

    /** Count sessions whose status is NOT in the given collection (case-insensitive). */
    @Query("SELECT COUNT(s) FROM ReloadSessionEntity s WHERE LOWER(s.status) NOT IN :statuses")
    long countByStatusNotIn(@Param("statuses") Collection<String> statuses);

    /**
     * Idempotent reload creation lookup (Task 10). Returns the original session when the same
     * requester replays the same idempotency key.
     */
    List<ReloadSessionEntity> findByRequesterAndIdempotencyKey(String requester, String idempotencyKey);

    /**
     * Cancellation observation for a running worker (Task 9).
     *
     * <p>Returns a scalar projection, not the entity: the staging worker runs inside a
     * transaction, so {@code findById} would return the first-level-cache copy and never see a
     * cancel committed by another thread. A projection query always hits the database.
     */
    @Query("""
           SELECT s.status, s.cancellationRequestedAt
             FROM ReloadSessionEntity s
            WHERE s.sessionId = :sessionId
           """)
    List<Object[]> findCancellationSnapshot(@Param("sessionId") String sessionId);

    /**
     * Sessions whose cancellation was requested but never finalized — typically because no worker
     * was running when the request landed (already waiting for ETL, or the app restarted).
     * The monitor finalizes these (Task 9).
     */
    @Query("""
           SELECT s FROM ReloadSessionEntity s
            WHERE LOWER(s.status) = 'cancellation_requested'
              AND s.cancellationRequestedAt < :olderThan
           """)
    List<ReloadSessionEntity> findStaleCancellationRequests(@Param("olderThan") java.time.Instant olderThan);

    /**
     * Sessions that are non-terminal and idle past {@code cutoff} (Task 11, R7.2).
     *
     * <p>Uses {@code COALESCE(last_progress_at, created_at)} so rows written before the column
     * existed are still evaluated, and excludes {@code cancellation_requested} (handled by the
     * cancellation finalizer). Backed by {@code idx_xfcs_rs_status_last_progress}.
     */
    @Query("""
           SELECT s FROM ReloadSessionEntity s
            WHERE LOWER(s.status) NOT IN ('completed', 'failed', 'partially_failed', 'cancelled')
              AND LOWER(s.status) <> 'cancellation_requested'
              AND COALESCE(s.lastProgressAt, s.createdAt) < :cutoff
           """)
    List<ReloadSessionEntity> findStalledSessions(@Param("cutoff") java.time.Instant cutoff);
}
