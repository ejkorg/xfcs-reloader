package com.onsemi.cim.apps.exensio.xfcsreloader.service;

import com.onsemi.cim.apps.exensio.xfcsreloader.config.XfcsProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Streams a bounded ZIP of authorized archive files to the HTTP response.
 *
 * <p>Implements R2: prevalidate every capability before committing headers, stream (never buffer
 * the whole archive in heap), enforce count/individual/total/duration limits, produce deterministic
 * unique entry names, and stop promptly on client disconnect.
 *
 * <p>Two-phase design:
 * <ol>
 *   <li>{@link #prepare} runs <em>before</em> the response is committed. Any denial here surfaces
 *       as a typed HTTP error (403/413) rather than a truncated 200 body.</li>
 *   <li>{@link #stream} writes the ZIP to the response. Mid-stream I/O failures can only be
 *       recorded (headers already sent) — they never fabricate a "download failed" 200 body.</li>
 * </ol>
 *
 * <p>Metrics are low-cardinality (design AD-11): only a {@code result} tag, never paths or users.
 */
@Service
public class SecureDownloadService {

    private static final Logger log = LoggerFactory.getLogger(SecureDownloadService.class);

    /** Thrown when a requested download exceeds a configured limit (HTTP 413). */
    public static class DownloadLimitExceededException extends RuntimeException {
        private final long limit;

        public DownloadLimitExceededException(String message, long limit) {
            super(message);
            this.limit = limit;
        }

        public long limit() {
            return limit;
        }
    }

    /** Result of prevalidation, ready for streaming. */
    public record PreparedDownload(List<Path> files, long totalBytes, String suggestedFilename) {}

    private final XfcsProperties props;
    private final ArchivePathPolicy pathPolicy;
    private final MeterRegistry meters;

    @Autowired
    public SecureDownloadService(XfcsProperties props, ArchivePathPolicy pathPolicy,
                                 MeterRegistry meters) {
        this.props = props;
        this.pathPolicy = pathPolicy;
        this.meters = meters;
    }

    /**
     * Authorize and measure every requested path. All policy and limit checks happen here, before
     * the caller commits the response, so failures map to clean HTTP status codes.
     *
     * @param rawPaths absolute paths already resolved from capabilities (or legacy, both untrusted
     *                 at this point — every one is re-authorized here)
     * @throws ArchivePathPolicy.PathPolicyDeniedException on confinement failure (→ 403)
     * @throws DownloadLimitExceededException on count/byte limit breach (→ 413)
     */
    public PreparedDownload prepare(List<String> rawPaths) {
        if (rawPaths == null || rawPaths.isEmpty()) {
            return new PreparedDownload(List.of(), 0L, "xfcs-files.zip");
        }

        int maxFiles = Math.max(1, props.getDownloadMaxFiles());
        long maxFileBytes = props.getDownloadMaxFileBytes();
        long maxTotalBytes = props.getDownloadMaxTotalBytes();

        // Deduplicate identical requests (same canonical path requested twice).
        Set<String> seen = new HashSet<>();
        List<Path> authorized = new ArrayList<>();
        long totalBytes = 0L;

        for (String raw : rawPaths) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            // Re-authorize immediately before use: search-time validation is not sufficient (R1.5).
            ArchivePathPolicy.AuthorizedFile file = pathPolicy.authorizeArchiveFile(raw);

            String canonical = file.path().toString();
            if (!seen.add(canonical)) {
                continue; // duplicate selection
            }

            if (authorized.size() >= maxFiles) {
                throw new DownloadLimitExceededException(
                        "Requested more than " + maxFiles + " files", maxFiles);
            }
            if (maxFileBytes > 0 && file.size() > maxFileBytes) {
                throw new DownloadLimitExceededException(
                        "A selected file exceeds the per-file size limit", maxFileBytes);
            }
            totalBytes += file.size();
            if (maxTotalBytes > 0 && totalBytes > maxTotalBytes) {
                throw new DownloadLimitExceededException(
                        "Requested download exceeds the total size limit", maxTotalBytes);
            }
            authorized.add(file.path());
        }

        return new PreparedDownload(List.copyOf(authorized), totalBytes, "xfcs-files.zip");
    }

    /**
     * Stream the prepared files as a ZIP to the supplied output stream.
     *
     * <p>Uses fixed timestamps and deterministic, collision-free entry names so the same selection
     * always yields the same archive. Stops when the client disconnects (write throws) or the
     * configured duration is exceeded — the deadline is checked between 64 KiB chunks, so even a
     * single very large slow copy is bounded, not only at file boundaries.
     *
     * @return bytes written and entries added, for audit/metrics
     */
    public StreamResult stream(PreparedDownload prepared, OutputStream out) throws IOException {
        long startedNanos = System.nanoTime();
        long maxDurationNanos = props.getDownloadMaxDurationSeconds() > 0
                ? props.getDownloadMaxDurationSeconds() * 1_000_000_000L
                : Long.MAX_VALUE;
        long deadlineNanos = maxDurationNanos == Long.MAX_VALUE
                ? Long.MAX_VALUE
                : startedNanos + maxDurationNanos;

        long bytesWritten = 0L;
        int entriesAdded = 0;
        int failedEntries = 0;
        Set<String> usedNames = new LinkedHashSet<>();
        byte[] buffer = new byte[64 * 1024];

        // Fixed timestamp keeps entries deterministic across requests.
        long fixedTime = 0L;

        try (ZipOutputStream zos = new ZipOutputStream(out, java.nio.charset.StandardCharsets.UTF_8)) {
            for (Path file : prepared.files()) {
                assertWithinDeadline(deadlineNanos);

                String entryName = uniqueEntryName(file.getFileName().toString(), usedNames);
                ZipEntry entry = new ZipEntry(entryName);
                entry.setTime(fixedTime);
                try {
                    zos.putNextEntry(entry);
                    bytesWritten += copy(file, zos, buffer, deadlineNanos);
                    zos.closeEntry();
                    entriesAdded++;
                } catch (IOException copyFailure) {
                    // A mid-stream failure cannot be turned into an HTTP error (headers sent).
                    // Skip this entry if we can, otherwise the write error is fatal (client gone).
                    failedEntries++;
                    log.warn("[Download] Failed to stream entry {}: {}", entryName, copyFailure.getMessage());
                    try {
                        zos.closeEntry();
                    } catch (IOException ignored) {
                        // zip stream is likely broken; the outer write will surface it
                    }
                }
            }

            if (entriesAdded == 0 && failedEntries == 0) {
                ZipEntry entry = new ZipEntry("README.txt");
                entry.setTime(fixedTime);
                zos.putNextEntry(entry);
                byte[] message = "No matching files were available for download."
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                zos.write(message);
                bytesWritten += message.length;
                zos.closeEntry();
                entriesAdded++;
            }

            zos.finish();
        }

        StreamResult result = new StreamResult(entriesAdded, failedEntries, bytesWritten,
                System.nanoTime() - startedNanos);
        recordMetrics(result);
        return result;
    }

    /** Outcome of a streamed download, recorded for audit and metrics without sensitive paths. */
    public record StreamResult(int entriesAdded, int failedEntries, long bytesWritten, long durationNanos) {
        public String resultLabel() {
            if (failedEntries > 0 && entriesAdded > 0) return "partial";
            if (failedEntries > 0) return "failed";
            return "ok";
        }
    }

    /** Record use of the deprecated absolute-path request field (migration telemetry, Task 19). */
    public void recordLegacyPathUsage(String endpoint) {
        Counter.builder("xfcs_legacy_path_usage_total")
                .description("Requests still using deprecated absolute-path fields")
                .tag("endpoint", endpoint == null ? "unknown" : endpoint)
                .register(meters)
                .increment();
    }

    // ──────────────────────────────────────────────────────────────────────────

    private void recordMetrics(StreamResult result) {
        String resultTag = result.resultLabel();
        Counter.builder("xfcs_download_entries_total")
                .description("ZIP entries written to downloads")
                .tag("result", resultTag)
                .register(meters)
                .increment(result.entriesAdded());
        Counter.builder("xfcs_download_bytes_total")
                .description("Uncompressed bytes streamed in downloads")
                .tag("result", resultTag)
                .register(meters)
                .increment(result.bytesWritten());
        Timer.builder("xfcs_download_duration_seconds")
                .description("Wall-clock time spent streaming downloads")
                .tag("result", resultTag)
                .register(meters)
                .record(Duration.ofNanos(result.durationNanos()));
    }

    private static void assertWithinDeadline(long deadlineNanos) throws IOException {
        if (deadlineNanos != Long.MAX_VALUE && System.nanoTime() > deadlineNanos) {
            throw new IOException("Download exceeded the configured duration limit");
        }
    }

    private static long copy(Path source, OutputStream out, byte[] buffer, long deadlineNanos)
            throws IOException {
        long total = 0L;
        try (var in = Files.newInputStream(source)) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                // Bound the copy itself, not just per-file boundaries.
                assertWithinDeadline(deadlineNanos);
                out.write(buffer, 0, read);
                total += read;
            }
        }
        return total;
    }

    /**
     * Deterministic, collision-free entry name. Two files with the same basename are suffixed
     * {@code (1)}, {@code (2)}, ... in selection order so no entry is overwritten and the ZIP stays
     * valid (R2.4).
     */
    static String uniqueEntryName(String baseName, Set<String> used) {
        String candidate = (baseName == null || baseName.isBlank()) ? "file" : baseName;
        // ZIP entry names must not contain path separators from a malicious filename.
        candidate = candidate.replace('\\', '_').replace('/', '_');
        if (used.add(candidate)) {
            return candidate;
        }
        int dot = candidate.lastIndexOf('.');
        String stem = dot > 0 ? candidate.substring(0, dot) : candidate;
        String ext = dot > 0 ? candidate.substring(dot) : "";
        int counter = 1;
        String next;
        do {
            next = stem + "(" + counter + ")" + ext;
            counter++;
        } while (!used.add(next));
        return next;
    }

    /** Map a limit breach to HTTP 413 with a stable code. */
    public static ResponseStatusException toResponseStatus(DownloadLimitExceededException ex) {
        return new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,
                "DOWNLOAD_LIMIT_EXCEEDED: " + ex.getMessage());
    }
}
