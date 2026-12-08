package com.onsemi.cim.apps.exensio.xfcsreloader.web.dto;

import java.util.List;

public record ReloadRequest(
        String environment,
        String site,
        String area,
        String testerType,
        String requester,
        /** Deprecated: legacy absolute-path list. Validated by ArchivePathPolicy if used. */
        List<String> filePaths,
        List<ReloadFileItem> files
) {
    /**
     * A single reload file.
     *
     * @param fileId   signed capability from archive search — the trusted reference (R1.1)
     * @param path     deprecated absolute path; validated by ArchivePathPolicy when fileId is absent
     * @param userLotId user-supplied lot id for display/notification
     */
    public record ReloadFileItem(String fileId, String path, String userLotId) {}
}
