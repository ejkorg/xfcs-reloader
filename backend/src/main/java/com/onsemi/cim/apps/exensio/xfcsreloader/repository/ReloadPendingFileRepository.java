package com.onsemi.cim.apps.exensio.xfcsreloader.repository;

import com.onsemi.cim.apps.exensio.xfcsreloader.entity.ReloadPendingFileEntity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;

@Repository
public interface ReloadPendingFileRepository extends JpaRepository<ReloadPendingFileEntity, String> {

    /**
     * Paged due scan (Task 14, R7.1): only non-terminal rows whose {@code next_scan_at} has passed.
     *
     * <p>Replaces {@code findAll()} in the steady-state monitor. {@code COALESCE} treats a null
     * {@code next_scan_at} (rows written before the column) as due now. The caller supplies a
     * {@link Pageable} to bound the batch.
     */
    @Query("""
           SELECT p FROM ReloadPendingFileEntity p
            WHERE p.fileStatus NOT IN ('completed', 'failed', 'unverified-exensio', 'cancelled')
              AND (p.nextScanAt IS NULL OR p.nextScanAt <= :now)
            ORDER BY p.createdAt
           """)
    List<ReloadPendingFileEntity> findDuePage(@Param("now") Instant now, Pageable pageable);

    /** Find all pending files for a given session. */
    List<ReloadPendingFileEntity> findBySessionId(String sessionId);

    /** Find all pending files for a given environment. */
    List<ReloadPendingFileEntity> findByEnvironment(String environment);

    /** Delete all pending files for a given session. */
    void deleteBySessionId(String sessionId);

    /** Count remaining pending files for a session. */
    long countBySessionId(String sessionId);

    /** Find pending files by file status (e.g. "exensio_loading") */
    List<ReloadPendingFileEntity> findByFileStatus(String fileStatus);

    /** Find all pending files for a session that have one of the given statuses. */
    List<ReloadPendingFileEntity> findBySessionIdAndFileStatusIn(String sessionId, Collection<String> statuses);
}
