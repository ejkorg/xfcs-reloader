package com.onsemi.cim.apps.exensio.xfcsreloader.web.dto;

/**
 * Archive search result.
 *
 * <p>{@code fileId} is an opaque, short-lived, signed capability that the browser submits for
 * download/reload. It is the only field trusted for file access (design R1.1).
 *
 * <p>{@code path} is retained display-only for backward compatibility with existing clients and
 * is emitted with a deprecation header during the migration window. It must never be treated as
 * authoritative and is validated by {@code ArchivePathPolicy} if ever resubmitted.
 */
public record SearchResult(
        String fileId,
        String path,
        String lotId,
        String filename,
        Integer year,
        Integer month,
        Long sizeBytes
) {
}
