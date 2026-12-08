package com.onsemi.cim.apps.exensio.xfcsreloader.domain;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * The single authority for legal session/file transitions (design AD-3, R4.1).
 *
 * <p>Only this class decides whether a transition is allowed. Terminal states are immutable
 * (R4.7): the only escape is an explicit, audited administrative recovery, which is modelled as a
 * separate {@link #adminRecover} entry point rather than a normal transition.
 */
public final class StateMachine {

    private static final Map<SessionState, Set<SessionState>> SESSION_TRANSITIONS =
            new EnumMap<>(SessionState.class);

    static {
        SESSION_TRANSITIONS.put(SessionState.CREATED,
                EnumSet.of(SessionState.STAGING, SessionState.FAILED, SessionState.CANCELLATION_REQUESTED));
        SESSION_TRANSITIONS.put(SessionState.STAGING,
                EnumSet.of(SessionState.WAITING_ETL, SessionState.PARTIALLY_FAILED, SessionState.FAILED,
                        SessionState.CANCELLATION_REQUESTED));
        // Legacy PROCESSING covers both staging and waiting-for-ETL in the current implementation,
        // so it may exit to either ETL state as well as the terminal/cancellation states.
        SESSION_TRANSITIONS.put(SessionState.PROCESSING,
                EnumSet.of(SessionState.WAITING_ETL, SessionState.LOADING_EXENSIO,
                        SessionState.COMPLETED, SessionState.PARTIALLY_FAILED, SessionState.FAILED,
                        SessionState.CANCELLATION_REQUESTED));
        SESSION_TRANSITIONS.put(SessionState.WAITING_ETL,
                EnumSet.of(SessionState.LOADING_EXENSIO, SessionState.COMPLETED,
                        SessionState.PARTIALLY_FAILED, SessionState.FAILED,
                        SessionState.CANCELLATION_REQUESTED));
        SESSION_TRANSITIONS.put(SessionState.LOADING_EXENSIO,
                EnumSet.of(SessionState.COMPLETED, SessionState.PARTIALLY_FAILED,
                        SessionState.FAILED, SessionState.CANCELLATION_REQUESTED));
        SESSION_TRANSITIONS.put(SessionState.CANCELLATION_REQUESTED,
                EnumSet.of(SessionState.CANCELLED));
        // Terminal states have no normal outgoing transitions.
        SESSION_TRANSITIONS.put(SessionState.COMPLETED, EnumSet.noneOf(SessionState.class));
        SESSION_TRANSITIONS.put(SessionState.PARTIALLY_FAILED, EnumSet.noneOf(SessionState.class));
        SESSION_TRANSITIONS.put(SessionState.FAILED, EnumSet.noneOf(SessionState.class));
        SESSION_TRANSITIONS.put(SessionState.CANCELLED, EnumSet.noneOf(SessionState.class));
    }

    private static final Map<FileState, Set<FileState>> FILE_TRANSITIONS =
            new EnumMap<>(FileState.class);

    static {
        FILE_TRANSITIONS.put(FileState.PENDING,
                EnumSet.of(FileState.STAGING, FileState.FAILED, FileState.CANCELLED));
        FILE_TRANSITIONS.put(FileState.STAGING,
                EnumSet.of(FileState.ETL_COMPLETE, FileState.FAILED, FileState.CANCELLED));
        // ETL complete → Exensio confirmation (legacy alias may appear on old rows).
        FILE_TRANSITIONS.put(FileState.ETL_COMPLETE,
                EnumSet.of(FileState.EXENSIO_LOADING, FileState.COMPLETED,
                        FileState.UNVERIFIED_EXENSIO, FileState.FAILED));
        FILE_TRANSITIONS.put(FileState.EXENSIO_LOADING,
                EnumSet.of(FileState.COMPLETED, FileState.UNVERIFIED_EXENSIO, FileState.FAILED));
        // Terminal file states.
        FILE_TRANSITIONS.put(FileState.COMPLETED, EnumSet.noneOf(FileState.class));
        FILE_TRANSITIONS.put(FileState.UNVERIFIED_EXENSIO, EnumSet.noneOf(FileState.class));
        FILE_TRANSITIONS.put(FileState.FAILED, EnumSet.noneOf(FileState.class));
        FILE_TRANSITIONS.put(FileState.CANCELLED, EnumSet.noneOf(FileState.class));
    }

    private StateMachine() {
    }

    /** Thrown when a transition is not permitted (maps to HTTP 409 INVALID_SESSION_TRANSITION). */
    public static class InvalidTransitionException extends RuntimeException {
        public InvalidTransitionException(String message) {
            super(message);
        }
    }

    public static boolean canTransition(SessionState from, SessionState to) {
        if (from == null || to == null) {
            return false;
        }
        Set<SessionState> allowed = SESSION_TRANSITIONS.get(from);
        return allowed != null && allowed.contains(to);
    }

    /** Validate a session transition or throw. */
    public static void assertSessionTransition(SessionState from, SessionState to) {
        if (!canTransition(from, to)) {
            throw new InvalidTransitionException(
                    "Cannot transition session from " + from.code() + " to " + to.code());
        }
    }

    public static boolean canTransition(FileState from, FileState to) {
        if (from == null || to == null) {
            return false;
        }
        Set<FileState> allowed = FILE_TRANSITIONS.get(from);
        return allowed != null && allowed.contains(to);
    }

    /** Validate a file transition or throw. */
    public static void assertFileTransition(FileState from, FileState to) {
        if (!canTransition(from, to)) {
            throw new InvalidTransitionException(
                    "Cannot transition file from " + from.code() + " to " + to.code());
        }
    }

    /**
     * Explicit, audited administrative recovery from a terminal state. Callers must record an audit
     * event; this method only encodes the permitted target so recovery is not a free-form write.
     */
    public static boolean isAdminRecoveryAllowed(SessionState from, SessionState to) {
        if (!from.isTerminal()) {
            return false;
        }
        return to == SessionState.WAITING_ETL || to == SessionState.STAGING;
    }

    /** Every legal target from a session state (used by property tests). */
    public static Set<SessionState> allowedFrom(SessionState from) {
        Set<SessionState> allowed = SESSION_TRANSITIONS.get(from);
        return allowed == null ? Set.of() : Set.copyOf(allowed);
    }

    /** Every legal target from a file state (used by property tests). */
    public static Set<FileState> allowedFrom(FileState from) {
        Set<FileState> allowed = FILE_TRANSITIONS.get(from);
        return allowed == null ? Set.of() : Set.copyOf(allowed);
    }
}
