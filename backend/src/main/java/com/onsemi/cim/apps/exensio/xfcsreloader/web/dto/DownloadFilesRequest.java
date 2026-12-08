package com.onsemi.cim.apps.exensio.xfcsreloader.web.dto;

import java.util.List;

/**
 * Download request.
 *
 * <p>{@code fileIds} are signed capabilities returned by archive search and are the only field
 * trusted for file access. {@code paths} is retained only as a deprecated compatibility adapter
 * during migration; any path supplied through it is validated by {@code ArchivePathPolicy} before
 * I/O.
 */
public record DownloadFilesRequest(List<String> fileIds, List<String> paths) {
}
