package com.onsemi.cim.apps.exensio.xfcsreloader.domain;

import java.util.Locale;

/**
 * Per-file lifecycle state.
 *
 * <p><strong>Each constant's persisted/serialized code is explicit and must match the values
 * already stored in {@code xfcs_dearchiver_reload_pending_files.file_status} and consumed by the
 * SPA</strong> (see design §1a — no casing/value migration). The codes are therefore:
 * {@code pending}, {@code staging}, {@code etl_complete}, {@code exensio_loading},
 * {@code completed}, {@code unverified-exensio}, {@code failed}, {@code cancelled}.
 *
 * <p>{@code exensio_loading} is a legacy value still accepted for rolling deployments.
 * Do not rename a {@code code} without a data migration and a frontend change.
 */
public enum FileState {
    /** Default for a newly registered pending file. */
    PENDING("pending"),
    /** Worker has begun/continues staging the file into the environment inbox. */
    STAGING("staging"),
    /** ETL has produced the output file; Exensio confirmation still required. */
    ETL_COMPLETE("etl_complete"),
    /** Legacy alias kept for rows written by older builds. */
    EXENSIO_LOADING("exensio_loading"),
    /** Terminal success: ETL and Exensio both confirmed. */
    COMPLETED("completed"),
    /** Terminal: ETL succeeded but Exensio could not confirm — needs manual verification. */
    UNVERIFIED_EXENSIO("unverified-exensio"),
    /** Terminal failure (staging or ETL). Reason lives in {@code error_reason}. */
    FAILED("failed"),
    /** Terminal: operator cancelled before this file completed. */
    CANCELLED("cancelled");

    private final String code;

    FileState(String code) {
        this.code = code;
    }

    /** Stable persisted/serialized value. */
    public String code() {
        return code;
    }

    public boolean isTerminal() {
        return this == COMPLETED || this == UNVERIFIED_EXENSIO || this == FAILED || this == CANCELLED;
    }

    /**
     * True when the file has cleared ETL and is awaiting/undergoing Exensio confirmation.
     * Includes the legacy {@code exensio_loading} value.
     */
    public boolean isAwaitingExensio() {
        return this == ETL_COMPLETE || this == EXENSIO_LOADING;
    }

    /** Parse a stored/wire value; unknown values yield null. */
    public static FileState fromCode(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        for (FileState state : values()) {
            if (state.code.equals(normalized)) {
                return state;
            }
        }
        return null;
    }
}
