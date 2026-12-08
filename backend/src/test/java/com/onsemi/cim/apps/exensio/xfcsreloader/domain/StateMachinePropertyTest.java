package com.onsemi.cim.apps.exensio.xfcsreloader.domain;

import net.jqwik.api.*;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Task 8 property tests: the transition graph and terminal immutability (R4.1, R4.7, R4.8).
 */
class StateMachinePropertyTest {

    @Property(tries = 200)
    void anyPermittedTransitionIsAccepted(
            @ForAll("sessionStates") SessionState from,
            @ForAll("sessionStates") SessionState to
    ) {
        boolean permitted = StateMachine.allowedFrom(from).contains(to);
        if (permitted) {
            StateMachine.assertSessionTransition(from, to); // must not throw
        } else {
            assertThatThrownBy(() -> StateMachine.assertSessionTransition(from, to))
                    .isInstanceOf(StateMachine.InvalidTransitionException.class);
        }
    }

    @Property(tries = 100)
    void terminalSessionStatesHaveNoNormalOutgoingTransitions(
            @ForAll("sessionStates") SessionState from
    ) {
        if (!from.isTerminal()) {
            return;
        }
        assertThat(StateMachine.allowedFrom(from)).isEmpty();
        for (SessionState to : SessionState.values()) {
            assertThat(StateMachine.canTransition(from, to)).isFalse();
        }
    }

    @Property(tries = 100)
    void onlyTerminalSessionStatesAreImmutable(
            @ForAll("sessionStates") SessionState from
    ) {
        boolean hasAnyExit = !StateMachine.allowedFrom(from).isEmpty();
        assertThat(from.isTerminal()).isEqualTo(!hasAnyExit);
    }

    @Property(tries = 200)
    void fileTransitionsObeyTheGraph(
            @ForAll("fileStates") FileState from,
            @ForAll("fileStates") FileState to
    ) {
        boolean permitted = StateMachine.allowedFrom(from).contains(to);
        assertThat(StateMachine.canTransition(from, to)).isEqualTo(permitted);
    }

    @Property(tries = 100)
    void allSessionTransitionsAreWithinTheDeclaredStateSet(
            @ForAll("sessionStates") SessionState from
    ) {
        assertThat(StateMachine.allowedFrom(from))
                .isSubsetOf(Set.of(SessionState.values()));
    }

    @Property(tries = 200)
    void nullTransitionsAreAlwaysRejected(
            @ForAll("sessionStates") SessionState state
    ) {
        assertThat(StateMachine.canTransition((SessionState) null, state)).isFalse();
        assertThat(StateMachine.canTransition(state, (SessionState) null)).isFalse();
    }

    @Property(tries = 100)
    void codesRoundTripThroughLowerCase(
            @ForAll("sessionStates") SessionState state
    ) {
        String code = state.code();
        assertThat(code).isEqualTo(code.toLowerCase());
        assertThat(SessionState.fromCode(code)).isEqualTo(state);
        assertThat(SessionState.fromCode(code.toUpperCase())).isEqualTo(state);
    }

    @Property(tries = 100)
    void fileCodesRoundTrip(
            @ForAll("fileStates") FileState state
    ) {
        assertThat(FileState.fromCode(state.code())).isEqualTo(state);
    }

    /**
     * Regression guard for the Task 11 gap: the persisted codes must match what the database and
     * SPA already use. If someone "tidies" an enum constant name, this fails loudly instead of
     * silently orphaning every existing row.
     */
    @Test
    void fileCodesMatchPersistedValues() {
        assertThat(FileState.PENDING.code()).isEqualTo("pending");
        assertThat(FileState.STAGING.code()).isEqualTo("staging");
        assertThat(FileState.ETL_COMPLETE.code()).isEqualTo("etl_complete");
        assertThat(FileState.EXENSIO_LOADING.code()).isEqualTo("exensio_loading");
        assertThat(FileState.COMPLETED.code()).isEqualTo("completed");
        assertThat(FileState.UNVERIFIED_EXENSIO.code()).isEqualTo("unverified-exensio");
        assertThat(FileState.FAILED.code()).isEqualTo("failed");
        assertThat(FileState.CANCELLED.code()).isEqualTo("cancelled");
    }

    @Test
    void sessionCodesMatchPersistedValues() {
        assertThat(SessionState.CREATED.code()).isEqualTo("created");
        assertThat(SessionState.PROCESSING.code()).isEqualTo("processing");
        assertThat(SessionState.CANCELLATION_REQUESTED.code()).isEqualTo("cancellation_requested");
        assertThat(SessionState.PARTIALLY_FAILED.code()).isEqualTo("partially_failed");
        assertThat(SessionState.CANCELLED.code()).isEqualTo("cancelled");
    }

    @Test
    void legacyExensioLoadingIsTreatedAsAwaitingConfirmation() {
        assertThat(FileState.fromCode("exensio_loading")).isEqualTo(FileState.EXENSIO_LOADING);
        assertThat(FileState.EXENSIO_LOADING.isAwaitingExensio()).isTrue();
        assertThat(FileState.ETL_COMPLETE.isAwaitingExensio()).isTrue();
        assertThat(FileState.STAGING.isAwaitingExensio()).isFalse();
    }

    @Property(tries = 50)
    void fileStateIsTerminalExactlyWhenItHasNoExits(
            @ForAll("fileStates") FileState from
    ) {
        assertThat(from.isTerminal()).isEqualTo(StateMachine.allowedFrom(from).isEmpty());
    }

    @Property(tries = 100)
    void adminRecoveryOnlyAppliesFromTerminalStates(
            @ForAll("sessionStates") SessionState from,
            @ForAll("sessionStates") SessionState to
    ) {
        boolean allowed = StateMachine.isAdminRecoveryAllowed(from, to);
        if (allowed) {
            assertThat(from.isTerminal()).isTrue();
            assertThat(to).isIn(SessionState.WAITING_ETL, SessionState.STAGING);
        }
    }

    @Provide
    Arbitrary<SessionState> sessionStates() {
        return Arbitraries.of(SessionState.values());
    }

    @Provide
    Arbitrary<FileState> fileStates() {
        return Arbitraries.of(FileState.values());
    }
}
