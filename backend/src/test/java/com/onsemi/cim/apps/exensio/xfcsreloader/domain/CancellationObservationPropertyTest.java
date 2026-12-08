package com.onsemi.cim.apps.exensio.xfcsreloader.domain;

import net.jqwik.api.*;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Task 9: cancellation observation from a fresh database snapshot (R5.2, R5.3).
 *
 * The staging worker is transactional, so it must read cancellation state through a scalar
 * projection rather than the cached entity. These tests pin that interpretation logic.
 */
class CancellationObservationPropertyTest {

    private static List<Object[]> snapshot(Object status, Object requestedAt) {
        List<Object[]> rows = new ArrayList<>();
        rows.add(new Object[]{status, requestedAt});
        return rows;
    }

    @Test
    void emptySnapshotMeansNotCancelled() {
        assertThat(SessionStates.isCancellationRequested((List<Object[]>) null)).isFalse();
        assertThat(SessionStates.isCancellationRequested(new ArrayList<>())).isFalse();
    }

    @Test
    void nullTimestampWithNormalStatusIsNotCancelled() {
        assertThat(SessionStates.isCancellationRequested(snapshot("processing", null))).isFalse();
    }

    @Test
    void anyRequestedTimestampMeansCancelled() {
        // Even with a stale status string, a committed request timestamp is authoritative.
        assertThat(SessionStates.isCancellationRequested(snapshot("processing", Instant.now()))).isTrue();
    }

    @Test
    void cancellationRequestedStatusMeansCancelled() {
        assertThat(SessionStates.isCancellationRequested(snapshot("cancellation_requested", null))).isTrue();
        assertThat(SessionStates.isCancellationRequested(snapshot("CANCELLATION_REQUESTED", null))).isTrue();
    }

    @Test
    void cancelledStatusMeansCancelled() {
        assertThat(SessionStates.isCancellationRequested(snapshot("cancelled", null))).isTrue();
    }

    @Property(tries = 100)
    void anyTerminalStatusOtherThanCancelledIsNotTreatedAsACancelRequest(
            @ForAll("nonCancelTerminal") String status
    ) {
        assertThat(SessionStates.isCancellationRequested(snapshot(status, null))).isFalse();
    }

    @Property(tries = 100)
    void nonNullTimestampAlwaysMeansCancelled(
            @ForAll("requestedAt") Instant requestedAt,
            @ForAll("nonCancelTerminal") String status
    ) {
        assertThat(SessionStates.isCancellationRequested(snapshot(status, requestedAt))).isTrue();
    }

    @Test
    void nullStatusWithNoTimestampIsNotCancelled() {
        assertThat(SessionStates.isCancellationRequested(snapshot(null, null))).isFalse();
    }

    @Test
    void malformedRowIsNotCancelled() {
        List<Object[]> rows = new ArrayList<>();
        rows.add(new Object[]{"processing"}); // too few columns
        assertThat(SessionStates.isCancellationRequested(rows)).isFalse();

        rows.clear();
        rows.add(null);
        assertThat(SessionStates.isCancellationRequested(rows)).isFalse();
    }

    @Provide
    Arbitrary<String> nonCancelTerminal() {
        return Arbitraries.of("completed", "failed", "partially_failed", "created", "processing");
    }

    @Provide
    Arbitrary<Instant> requestedAt() {
        return Arbitraries.longs().between(0, 2_000_000_000L).map(Instant::ofEpochSecond);
    }
}
