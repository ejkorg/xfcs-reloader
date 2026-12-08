package com.onsemi.cim.apps.exensio.xfcsreloader.domain;

import java.util.Locale;

/**
 * Session lifecycle state (design AD-3).
 *
 * <p>Constants are uppercase in Java, but persist and serialize as lowercase
 * ({@link #code()}) to match existing rows and the SPA contract — see design §1a.
 * Do not change the codes without a data migration and a frontend change.
 */
public enum SessionState {
    CREATED,
    /**
     * Legacy in-flight staging state already persisted by the current worker and read by the SPA.
     * Kept so existing rows stay valid; the design's STAGING/WAITING_ETL split is a later migration.
     */
    PROCESSING,
    STAGING,
    WAITING_ETL,
    LOADING_EXENSIO,
    CANCELLATION_REQUESTED,
    COMPLETED,
    PARTIALLY_FAILED,
    FAILED,
    CANCELLED;

    /** Stable lowercase value used for persistence and the wire format. */
    public String code() {
        return name().toLowerCase(Locale.ROOT);
    }

    public boolean isTerminal() {
        return this == COMPLETED || this == PARTIALLY_FAILED || this == FAILED || this == CANCELLED;
    }

    /** Parse a stored/wire value case-insensitively; unknown values yield null. */
    public static SessionState fromCode(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String normalized = value.trim().toUpperCase(Locale.ROOT);
        for (SessionState state : values()) {
            if (state.name().equals(normalized)) {
                return state;
            }
        }
        return null;
    }
}
