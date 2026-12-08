package com.onsemi.cim.apps.exensio.xfcsreloader.service;

import com.onsemi.cim.apps.exensio.xfcsreloader.repository.ReloadJobRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Durable job leasing (Task 12, design AD-4, R6).
 *
 * <p>Deliberately narrow: this class only owns the <em>lease protocol</em> — claim, heartbeat,
 * succeed, fail-with-backoff. The actual staging work is performed by
 * {@link ReloadExecutionService}, and the caller runs it <strong>outside</strong> a transaction
 * (R6.1), so no DB connection is held across filesystem I/O.
 *
 * <p>Every method is its own short transaction, which is what makes the lease meaningful.
 */
@Service
public class ReloadJobService {

    private static final Logger log = LoggerFactory.getLogger(ReloadJobService.class);

    /** How long a single claim is valid before another worker may steal it. */
    private final Duration leaseDuration;
    /** Backoff base for retries; grows exponentially with attempt count. */
    private final Duration retryBaseDelay;
    private final String workerId;

    private final ReloadJobRepository jobRepository;

    public ReloadJobService(ReloadJobRepository jobRepository,
                            @Value("${xfcs.job-lease-seconds:300}") long leaseSeconds,
                            @Value("${xfcs.job-retry-base-seconds:30}") long retryBaseSeconds,
                            @Value("${xfcs.job-worker-id:}") String configuredWorkerId) {
        this.jobRepository = jobRepository;
        this.leaseDuration = Duration.ofSeconds(Math.max(30, leaseSeconds));
        this.retryBaseDelay = Duration.ofSeconds(Math.max(1, retryBaseSeconds));
        // Stable-per-process id: host hint if configured, else a random suffix per instance.
        this.workerId = (configuredWorkerId == null || configuredWorkerId.isBlank())
                ? "xfcs-" + UUID.randomUUID().toString().substring(0, 8)
                : configuredWorkerId.trim();
    }

    public String workerId() {
        return workerId;
    }

    /** A job this worker has successfully leased and is responsible for. */
    public record LeasedJob(long id, String sessionId, int attemptCount, int maxAttempts, String errorCode) {}

    /**
     * Claim one due job, or return empty when the queue is drained.
     *
     * <p>Two-step on purpose: the {@code SELECT … SKIP LOCKED} returns a candidate id, then a
     * guarded {@code UPDATE} re-checks claimability and bumps the attempt counter. If the update
     * affects zero rows another worker won the race, so we report empty rather than double-run.
     */
    @Transactional
    public LeasedJob claimNext() {
        Instant now = Instant.now();
        List<Long> candidates = jobRepository.findClaimableJobId(now);
        if (candidates.isEmpty()) {
            return null;
        }
        Long id = candidates.get(0);
        Instant expiresAt = now.plus(leaseDuration);

        int updated = jobRepository.claimLease(id, workerId, expiresAt, now);
        if (updated == 0) {
            log.debug("[Job] Lost claim race for job {}", id);
            return null;
        }

        return jobRepository.findById(id)
                .map(job -> new LeasedJob(
                        job.getId(),
                        job.getSessionId(),
                        job.getAttemptCount(),
                        job.getMaxAttempts(),
                        job.getLastErrorCode()))
                .orElse(null);
    }

    /** Extend the lease while a long copy is in progress. Returns false if we no longer own it. */
    @Transactional
    public boolean heartbeat(long jobId) {
        Instant now = Instant.now();
        int updated = jobRepository.renewLease(jobId, workerId, now.plus(leaseDuration), now);
        if (updated == 0) {
            log.warn("[Job] Lease lost for job {} during heartbeat", jobId);
        }
        return updated > 0;
    }

    @Transactional
    public void markSucceeded(long jobId) {
        int updated = jobRepository.markSucceeded(jobId, workerId, Instant.now());
        if (updated == 0) {
            log.warn("[Job] Could not mark job {} succeeded (lease lost?)", jobId);
        }
    }

    /**
     * Record a failed attempt with bounded exponential backoff (R6.5) and error classification.
     *
     * <p>Non-retryable errors (bad input, policy denial) go straight to the dead-letter state so a
     * poison job does not spin forever (R6.6).
     */
    @Transactional
    public void markFailed(long jobId, Throwable error, boolean retryable) {
        Instant now = Instant.now();
        String code = classify(error);

        // Read attempt count to compute backoff; the entity is managed inside this transaction.
        int attempt = jobRepository.findById(jobId).map(j -> j.getAttemptCount()).orElse(1);
        Instant nextAttemptAt = retryable ? now.plus(backoff(attempt)) : now;

        int updated = jobRepository.markFailed(jobId, workerId, nextAttemptAt, code, now);
        if (updated == 0) {
            log.warn("[Job] Could not record failure for job {} (lease lost?)", jobId);
            return;
        }
        if (!retryable) {
            log.error("[Job] Job {} failed permanently: {}", jobId, code);
        } else {
            log.warn("[Job] Job {} failed (attempt {}), retrying after {}s: {}",
                    jobId, attempt, backoff(attempt).toSeconds(), code);
        }
    }

    /** Exponential backoff: base * 2^(attempt-1), capped at 30 minutes. */
    Duration backoff(int attempt) {
        int exponent = Math.max(0, Math.min(attempt - 1, 10));
        long seconds = retryBaseDelay.toSeconds() * (1L << exponent);
        return Duration.ofSeconds(Math.min(seconds, 1800));
    }

    /** Coarse error classification for the dead-letter decision. */
    static String classify(Throwable error) {
        if (error == null) {
            return "UNKNOWN";
        }
        String name = error.getClass().getSimpleName();
        return name.length() > 64 ? name.substring(0, 64) : name;
    }

    /** True when the error is worth retrying (transient I/O, lease contention, dependency blips). */
    static boolean isRetryable(Throwable error) {
        if (error == null) {
            return true;
        }
        if (error instanceof ArchivePathPolicy.PathPolicyDeniedException) {
            return false; // policy denial will never succeed on retry
        }
        if (error instanceof IllegalStateException) {
            return false; // configuration/programming error
        }
        return true;
    }

    /**
     * Seed a durable job for a session in the same transaction as session creation (R6.3).
     * Idempotent: if a live job already exists, nothing is inserted.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void seedJob(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        var existing = jobRepository.findFirstBySessionIdAndStateIn(
                sessionId, List.of("READY", "LEASED"));
        if (existing.isPresent()) {
            log.debug("[Job] Live job already exists for session {}", sessionId);
            return;
        }
        var job = new com.onsemi.cim.apps.exensio.xfcsreloader.entity.ReloadJobEntity();
        Instant now = Instant.now();
        job.setSessionId(sessionId);
        job.setStateEnum(com.onsemi.cim.apps.exensio.xfcsreloader.entity.ReloadJobEntity.State.READY);
        job.setAvailableAt(now);
        job.setAttemptCount(0);
        job.setMaxAttempts(5);
        job.setCreatedAt(now);
        job.setUpdatedAt(now);
        jobRepository.save(job);
        log.info("[Job] Seeded durable job for session {}", sessionId);
    }
}
