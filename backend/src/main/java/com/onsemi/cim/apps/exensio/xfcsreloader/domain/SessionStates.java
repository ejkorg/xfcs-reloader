package com.onsemi.cim.apps.exensio.xfcsreloader.domain;

import com.onsemi.cim.apps.exensio.xfcsreloader.entity.ReloadSessionEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;

/**
 * Applies state transitions to a {@link ReloadSessionEntity} with validation and progress tracking.
 *
 * <p>Static so existing service constructors (and their tests) do not change. All writes go through
 * {@link StateMachine} so there is exactly one transition policy (R4.1).
 *
 * <p>Rollout tolerances, both documented as temporary:
 * <ul>
 *   <li>An unrecognised/legacy persisted status is accepted rather than crashing a live session.</li>
 *   <li>Direct {@code CANCELLED} is permitted until Task 9 introduces the
 *       {@code CANCELLATION_REQUESTED} flow.</li>
 * </ul>
 */
public final class SessionStates {

    private static final Logger log = LoggerFactory.getLogger(SessionStates.class);

    private SessionStates() {
    }

    /**
     * Transition the session to {@code target}, updating {@code last_progress_at} in every case.
     *
     * @param reasonCode optional terminal reason code (e.g. {@code ENV_NOT_RESOLVED})
     * @return true when the status changed
     */
    public static boolean apply(ReloadSessionEntity session, SessionState target, String reasonCode) {
        if (session == null || target == null) {
            return false;
        }
        SessionState current = SessionState.fromCode(session.getStatus());
        Instant now = Instant.now();

        if (current == target) {
            // Idempotent re-assert: refresh progress so a live long job is not seen as stuck.
            session.setLastProgressAt(now);
            return false;
        }

        if (current == null) {
            log.warn("[State] Unrecognised persisted status '{}' on session {}; accepting transition to {}",
                    session.getStatus(), session.getSessionId(), target.code());
        } else if (!StateMachine.canTransition(current, target)
                && !isPermittedCancellation(current, target)) {
            throw new StateMachine.InvalidTransitionException(
                    "Cannot transition session " + session.getSessionId()
                            + " from " + current.code() + " to " + target.code());
        }

        session.setStatus(target.code());
        session.setLastProgressAt(now);
        if (target.isTerminal()) {
            if (session.getCompletedAt() == null) {
                session.setCompletedAt(now);
            }
            if (reasonCode != null && !reasonCode.isBlank()) {
                session.setTerminalReasonCode(reasonCode);
            }
        }
        if (target == SessionState.CANCELLATION_REQUESTED && session.getCancellationRequestedAt() == null) {
            session.setCancellationRequestedAt(now);
        }
        return true;
    }

    /**
     * Temporary allowance (removed by Task 9): the current implementation cancels directly.
     * Any non-terminal state may go straight to CANCELLED.
     */
    private static boolean isPermittedCancellation(SessionState current, SessionState target) {
        return target == SessionState.CANCELLED && current != null && !current.isTerminal();
    }

    /** True when the session has a cancellation request recorded and must stop initiating work. */
    public static boolean isCancellationRequested(ReloadSessionEntity session) {
        if (session == null) {
            return false;
        }
        if (session.getCancellationRequestedAt() != null) {
            return true;
        }
        return SessionState.fromCode(session.getStatus()) == SessionState.CANCELLATION_REQUESTED;
    }

    /**
     * Interpret a {@code (status, cancellationRequestedAt)} snapshot read fresh from the database
     * (Task 9). Returns true when the worker must stop initiating new work.
     *
     * @param snapshot the single row from {@code findCancellationSnapshot}, or null when missing
     */
    public static boolean isCancellationRequested(java.util.List<Object[]> snapshot) {
        if (snapshot == null || snapshot.isEmpty()) {
            return false;
        }
        Object[] row = snapshot.get(0);
        if (row == null || row.length < 2) {
            return false;
        }
        // A committed cancellation request is authoritative regardless of stale status text.
        if (row[1] != null) {
            return true;
        }
        SessionState state = SessionState.fromCode(row[0] == null ? null : row[0].toString());
        return state == SessionState.CANCELLATION_REQUESTED
                || state == SessionState.CANCELLED;
    }
}
