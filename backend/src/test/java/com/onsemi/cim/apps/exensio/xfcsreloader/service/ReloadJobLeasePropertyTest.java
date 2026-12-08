package com.onsemi.cim.apps.exensio.xfcsreloader.service;

import com.onsemi.cim.apps.exensio.xfcsreloader.repository.ReloadJobRepository;
import net.jqwik.api.*;
import net.jqwik.api.constraints.IntRange;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Task 12: lease backoff, error classification, and retryability.
 *
 * The claim protocol itself (SKIP LOCKED, lease expiry, two-instance safety) requires a real
 * PostgreSQL and is explicitly NOT covered here.
 */
class ReloadJobLeasePropertyTest {

    private static ReloadJobService service() {
        return new ReloadJobService(Mockito.mock(ReloadJobRepository.class), 300, 30, "test-worker");
    }

    @Property(tries = 100)
    void backoffIsMonotonicallyNonDecreasingUntilTheCap(
            @ForAll @IntRange(min = 1, max = 20) int attempt
    ) {
        ReloadJobService svc = service();
        Duration current = svc.backoff(attempt);
        Duration next = svc.backoff(attempt + 1);
        assertThat(next).isGreaterThanOrEqualTo(current);
    }

    @Property(tries = 100)
    void backoffIsAlwaysBounded(
            @ForAll @IntRange(min = 1, max = 10_000) int attempt
    ) {
        // Must never overflow or grow unbounded — a capped retry window is required by R6.5.
        assertThat(service().backoff(attempt)).isLessThanOrEqualTo(Duration.ofMinutes(30));
    }

    @Property(tries = 50)
    void backoffIsAlwaysPositive(
            @ForAll @IntRange(min = 1, max = 50) int attempt
    ) {
        assertThat(service().backoff(attempt).toSeconds()).isGreaterThan(0);
    }

    @Test
    void backoffStartsAtTheConfiguredBase() {
        assertThat(service().backoff(1)).isEqualTo(Duration.ofSeconds(30));
        assertThat(service().backoff(2)).isEqualTo(Duration.ofSeconds(60));
        assertThat(service().backoff(3)).isEqualTo(Duration.ofSeconds(120));
    }

    @Test
    void policyDenialIsNotRetryable() {
        // A denial will never succeed on retry: it must go straight to dead-letter (R6.6).
        assertThat(ReloadJobService.isRetryable(
                new ArchivePathPolicy.PathPolicyDeniedException(
                        ArchivePathPolicy.Reason.PATH_OUTSIDE_ARCHIVE, "x")))
                .isFalse();
    }

    @Test
    void illegalStateIsNotRetryable() {
        assertThat(ReloadJobService.isRetryable(new IllegalStateException("bad config"))).isFalse();
    }

    @Test
    void ioFailureIsRetryable() {
        assertThat(ReloadJobService.isRetryable(new java.io.IOException("disk"))).isTrue();
    }

    @Test
    void nullErrorIsTreatedAsRetryable() {
        assertThat(ReloadJobService.isRetryable(null)).isTrue();
    }

    @Property(tries = 50)
    void errorCodeIsAlwaysBoundedToTheColumnWidth(
            @ForAll("errors") Throwable error
    ) {
        String code = ReloadJobService.classify(error);
        assertThat(code).isNotNull();
        assertThat(code.length()).isLessThanOrEqualTo(64);
    }

    @Provide
    Arbitrary<Throwable> errors() {
        return Arbitraries.of(
                new RuntimeException(),
                new IllegalStateException(),
                new java.io.IOException(),
                new java.util.concurrent.TimeoutException(),
                new ArchivePathPolicy.PathPolicyDeniedException(
                        ArchivePathPolicy.Reason.PATH_NOT_FOUND, "x"));
    }
}
