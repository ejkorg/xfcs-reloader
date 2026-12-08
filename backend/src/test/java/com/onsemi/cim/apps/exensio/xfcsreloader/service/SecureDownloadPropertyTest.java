package com.onsemi.cim.apps.exensio.xfcsreloader.service;

import com.onsemi.cim.apps.exensio.xfcsreloader.config.XfcsProperties;
import net.jqwik.api.*;
import net.jqwik.api.constraints.AlphaChars;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.StringLength;
import net.jqwik.api.lifecycle.AfterTry;
import net.jqwik.api.lifecycle.BeforeTry;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Property tests for {@link SecureDownloadService} (Task 5, R2).
 *
 * Covers streaming output, bounded limits, deterministic unique entry names, and policy denial
 * before any byte is written.
 */
class SecureDownloadPropertyTest {

    private Path temp;
    private Path archives;

    @BeforeTry
    void setUp() throws IOException {
        temp = Files.createTempDirectory("xfcs-download-");
        archives = temp.resolve("archives");
        Files.createDirectories(archives);
    }

    @AfterTry
    void tearDown() throws IOException {
        if (temp == null || !Files.exists(temp)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(temp)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // best effort
                }
            });
        }
    }

    private SecureDownloadService service() {
        XfcsProperties props = new XfcsProperties();
        props.setArchivesRoot(archives.toString());
        props.setDataRoot(temp.resolve("data").toString());
        ArchivePathPolicy policy = ArchivePathPolicy.forProfiles(props, "test");
        return new SecureDownloadService(props, policy, new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
    }

    private Path writeFile(String relative, int size) throws IOException {
        Path file = archives.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.write(file, new byte[size]);
        return file;
    }

    private static List<String> entryNames(byte[] zip) throws IOException {
        List<String> names = new ArrayList<>();
        try (ZipInputStream zis = new ZipInputStream(new java.io.ByteArrayInputStream(zip), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                names.add(entry.getName());
            }
        }
        return names;
    }

    // ── Streaming / well-formed ZIP ────────────────────────────────────────────

    @Property(tries = 30)
    void streamProducesValidZipOfSelectedFiles(
            @ForAll @IntRange(min = 0, max = 4000) int sizeA,
            @ForAll @IntRange(min = 0, max = 4000) int sizeB
    ) throws IOException {
        Path a = writeFile("2026/Mar/a.spd", sizeA);
        Path b = writeFile("2026/Mar/b.spd", sizeB);

        SecureDownloadService svc = service();
        var prepared = svc.prepare(List.of(a.toString(), b.toString()));

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        var result = svc.stream(prepared, out);

        assertThat(result.entriesAdded()).isEqualTo(2);
        assertThat(result.bytesWritten()).isEqualTo((long) sizeA + sizeB);
        assertThat(entryNames(out.toByteArray())).containsExactlyInAnyOrder("a.spd", "b.spd");
    }

    @Property(tries = 10)
    void emptySelectionYieldsReadmeOnly() throws IOException {
        SecureDownloadService svc = service();
        var prepared = svc.prepare(List.of());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        var result = svc.stream(prepared, out);

        assertThat(result.entriesAdded()).isEqualTo(1);
        assertThat(entryNames(out.toByteArray())).containsExactly("README.txt");
    }

    // ── Duplicate entry names ──────────────────────────────────────────────────

    @Property(tries = 20)
    void duplicateBasenamesProduceUniqueEntries(
            @ForAll @AlphaChars @StringLength(min = 1, max = 6) String dirA,
            @ForAll @AlphaChars @StringLength(min = 1, max = 6) String dirB
    ) throws IOException {
        // Force distinct directories so the basenames collide.
        Assume.that(!dirA.equalsIgnoreCase(dirB));
        Path a = writeFile(dirA + "/same.spd", 10);
        Path b = writeFile(dirB + "/same.spd", 20);

        SecureDownloadService svc = service();
        var prepared = svc.prepare(List.of(a.toString(), b.toString()));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        svc.stream(prepared, out);

        List<String> names = entryNames(out.toByteArray());
        assertThat(names).hasSize(2);
        assertThat(new LinkedHashSet<>(names)).hasSize(2); // all unique
        assertThat(names).allMatch(n -> n.startsWith("same"));
    }

    @Property(tries = 40)
    void entryNameGenerationIsDeterministicAndCollisionFree(
            @ForAll @AlphaChars @StringLength(min = 1, max = 8) String base,
            @ForAll @IntRange(min = 1, max = 6) int count
    ) {
        Set<String> used = new LinkedHashSet<>();
        List<String> names = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            names.add(SecureDownloadService.uniqueEntryName(base + ".spd", used));
        }
        // Deterministic for the same inputs.
        Set<String> used2 = new LinkedHashSet<>();
        List<String> names2 = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            names2.add(SecureDownloadService.uniqueEntryName(base + ".spd", used2));
        }
        assertThat(names).isEqualTo(names2);
        // Never overwrite: all names distinct.
        assertThat(new LinkedHashSet<>(names)).hasSize(count);
    }

    @Property(tries = 20)
    void entryNamesStripPathSeparators(
            @ForAll @AlphaChars @StringLength(min = 1, max = 6) String stem
    ) {
        Set<String> used = new LinkedHashSet<>();
        String name = SecureDownloadService.uniqueEntryName("../" + stem + "/evil.spd", used);
        assertThat(name).doesNotContain("/").doesNotContain("\\");
    }

    // ── Limits ─────────────────────────────────────────────────────────────────

    @Property(tries = 10)
    void fileCountLimitIsEnforced(@ForAll @IntRange(min = 2, max = 6) int extra) throws IOException {
        XfcsProperties props = new XfcsProperties();
        props.setArchivesRoot(archives.toString());
        props.setDataRoot(temp.resolve("data").toString());
        props.setDownloadMaxFiles(2);
        ArchivePathPolicy policy = ArchivePathPolicy.forProfiles(props, "test");
        SecureDownloadService svc = new SecureDownloadService(props, policy,
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());

        List<String> paths = new ArrayList<>();
        for (int i = 0; i <= extra; i++) {
            paths.add(writeFile("2026/f" + i + ".spd", 1).toString());
        }

        assertThatThrownBy(() -> svc.prepare(paths))
                .isInstanceOf(SecureDownloadService.DownloadLimitExceededException.class);
    }

    @Property(tries = 10)
    void perFileSizeLimitIsEnforced(@ForAll @IntRange(min = 100, max = 5000) int size) throws IOException {
        XfcsProperties props = new XfcsProperties();
        props.setArchivesRoot(archives.toString());
        props.setDataRoot(temp.resolve("data").toString());
        props.setDownloadMaxFileBytes(50);
        ArchivePathPolicy policy = ArchivePathPolicy.forProfiles(props, "test");
        SecureDownloadService svc = new SecureDownloadService(props, policy,
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());

        Path big = writeFile("2026/big.spd", size);
        assertThatThrownBy(() -> svc.prepare(List.of(big.toString())))
                .isInstanceOf(SecureDownloadService.DownloadLimitExceededException.class);
    }

    @Property(tries = 10)
    void totalSizeLimitIsEnforced() throws IOException {
        XfcsProperties props = new XfcsProperties();
        props.setArchivesRoot(archives.toString());
        props.setDataRoot(temp.resolve("data").toString());
        props.setDownloadMaxFileBytes(0);        // per-file unlimited
        props.setDownloadMaxTotalBytes(100);
        ArchivePathPolicy policy = ArchivePathPolicy.forProfiles(props, "test");
        SecureDownloadService svc = new SecureDownloadService(props, policy,
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());

        Path a = writeFile("2026/a.spd", 80);
        Path b = writeFile("2026/b.spd", 80);
        assertThatThrownBy(() -> svc.prepare(List.of(a.toString(), b.toString())))
                .isInstanceOf(SecureDownloadService.DownloadLimitExceededException.class);
    }

    // ── Authorization before I/O ───────────────────────────────────────────────

    @Property(tries = 15)
    void pathOutsideArchiveRootIsDeniedBeforeStreaming(
            @ForAll @AlphaChars @StringLength(min = 1, max = 6) String name
    ) throws IOException {
        Path outside = temp.resolve("elsewhere").resolve(name + ".spd");
        Files.createDirectories(outside.getParent());
        Files.write(outside, new byte[]{1, 2, 3});

        SecureDownloadService svc = service();
        assertThatThrownBy(() -> svc.prepare(List.of(outside.toString())))
                .isInstanceOf(ArchivePathPolicy.PathPolicyDeniedException.class);
    }

    @Property(tries = 15)
    void duplicateSelectionsAreDeduplicated(@ForAll @IntRange(min = 2, max = 8) int repeats) throws IOException {
        Path file = writeFile("2026/one.spd", 25);
        List<String> paths = new ArrayList<>();
        for (int i = 0; i < repeats; i++) {
            paths.add(file.toString());
        }
        SecureDownloadService svc = service();
        var prepared = svc.prepare(paths);
        assertThat(prepared.files()).hasSize(1);
        assertThat(prepared.totalBytes()).isEqualTo(25);
    }

    // ── Metrics (Task 5 gap closure) ───────────────────────────────────────────

    @Property(tries = 10)
    void successfulStreamRecordsLowCardinalityMetrics(@ForAll @IntRange(min = 1, max = 3000) int size)
            throws IOException {
        Path file = writeFile("2026/m.spd", size);
        io.micrometer.core.instrument.simple.SimpleMeterRegistry meters =
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        XfcsProperties props = new XfcsProperties();
        props.setArchivesRoot(archives.toString());
        props.setDataRoot(temp.resolve("data").toString());
        ArchivePathPolicy policy = ArchivePathPolicy.forProfiles(props, "test");
        SecureDownloadService svc = new SecureDownloadService(props, policy, meters);

        var prepared = svc.prepare(List.of(file.toString()));
        svc.stream(prepared, new ByteArrayOutputStream());

        assertThat(meters.find("xfcs_download_bytes_total").tag("result", "ok").counter())
                .isNotNull();
        assertThat(meters.find("xfcs_download_bytes_total").tag("result", "ok").counter().count())
                .isEqualTo((double) size);
        assertThat(meters.find("xfcs_download_entries_total").tag("result", "ok").counter().count())
                .isEqualTo(1.0);
        assertThat(meters.find("xfcs_download_duration_seconds").tag("result", "ok").timer())
                .isNotNull();

        // Cardinality guard: no path or user tags leak into the meters.
        meters.getMeters().forEach(m -> assertThat(m.getId().getTagKeys())
                .doesNotContain("path", "user", "sessionId", "lot"));
    }

    @Property(tries = 5)
    void legacyPathUsageIsCounted() {
        io.micrometer.core.instrument.simple.SimpleMeterRegistry meters =
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        XfcsProperties props = new XfcsProperties();
        props.setArchivesRoot(archives.toString());
        props.setDataRoot(temp.resolve("data").toString());
        ArchivePathPolicy policy = ArchivePathPolicy.forProfiles(props, "test");
        SecureDownloadService svc = new SecureDownloadService(props, policy, meters);

        svc.recordLegacyPathUsage("download");
        svc.recordLegacyPathUsage("download");
        svc.recordLegacyPathUsage("reload");

        assertThat(meters.get("xfcs_legacy_path_usage_total").tag("endpoint", "download").counter().count())
                .isEqualTo(2.0);
        assertThat(meters.get("xfcs_legacy_path_usage_total").tag("endpoint", "reload").counter().count())
                .isEqualTo(1.0);
    }
}
