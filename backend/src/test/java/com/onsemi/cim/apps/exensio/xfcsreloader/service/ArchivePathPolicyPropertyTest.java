package com.onsemi.cim.apps.exensio.xfcsreloader.service;

import com.onsemi.cim.apps.exensio.xfcsreloader.config.XfcsProperties;
import net.jqwik.api.*;
import net.jqwik.api.constraints.AlphaChars;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.StringLength;
import net.jqwik.api.lifecycle.AfterTry;
import net.jqwik.api.lifecycle.BeforeTry;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Property tests for {@link ArchivePathPolicy}.
 *
 * Covers R1 acceptance criterion 8: traversal, separator/prefix confusion, symlinks,
 * encoding/Unicode, nonexistent files, and allowed descendants.
 */
class ArchivePathPolicyPropertyTest {

    private Path temp;

    @BeforeTry
    void setUp() throws IOException {
        temp = Files.createTempDirectory("xfcs-path-policy-");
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
                    // best-effort cleanup
                }
            });
        }
    }

    private ArchivePathPolicy policyFor(Path archivesRoot, Path dataRoot) {
        XfcsProperties props = new XfcsProperties();
        props.setArchivesRoot(archivesRoot.toString());
        props.setDataRoot(dataRoot.toString());
        return ArchivePathPolicy.forProfiles(props, "test");
    }

    private static Path writeFile(Path dir, String name, int size) throws IOException {
        byte[] content = new byte[size];
        for (int i = 0; i < size; i++) {
            content[i] = (byte) (i % 251);
        }
        Files.createDirectories(dir);
        Path file = dir.resolve(name);
        Files.write(file, content);
        return file;
    }

    // ── Allowed descendants ────────────────────────────────────────────────────

    @Property(tries = 40)
    void anyFileUnderArchiveRootIsAuthorized(
            @ForAll @AlphaChars @StringLength(min = 1, max = 12) String lot,
            @ForAll @IntRange(min = 0, max = 5000) int size
    ) throws IOException {
        Path root = temp.resolve("archives");
        Path envDir = root.resolve("edbsz").resolve("szsort_wmap_sep").resolve("2026").resolve("Mar");
        Path file = writeFile(envDir, lot + ".spd", size);

        ArchivePathPolicy policy = policyFor(root, temp.resolve("data"));
        ArchivePathPolicy.AuthorizedFile result = policy.authorizeArchiveFile(file.toString());

        assertThat(result.path()).isEqualTo(file.toRealPath());
        assertThat(result.size()).isEqualTo((long) size);
    }

    @Property(tries = 30)
    void relativePathResolvesUnderArchiveRoot(
            @ForAll @AlphaChars @StringLength(min = 1, max = 10) String name
    ) throws IOException {
        Path root = temp.resolve("archives");
        writeFile(root.resolve("2026"), name + ".txt", 3);

        ArchivePathPolicy policy = policyFor(root, temp.resolve("data"));
        ArchivePathPolicy.AuthorizedFile result = policy.authorizeArchiveFile("2026/" + name + ".txt");

        assertThat(result.path()).startsWith(root.toRealPath());
    }

    // ── Traversal / escape ─────────────────────────────────────────────────────

    @Property(tries = 30)
    void traversalOutsideRootIsRejected(
            @ForAll @AlphaChars @StringLength(min = 1, max = 10) String folder
    ) {
        ArchivePathPolicy policy = policyFor(temp.resolve("archives"), temp.resolve("data"));
        assertDenied(policy, "../" + folder + "/secret.txt", ArchivePathPolicy.Reason.PATH_OUTSIDE_ARCHIVE);
    }

    @Property(tries = 15)
    void absolutePathOutsideRootIsRejected() throws IOException {
        Path outside = writeFile(temp.resolve("elsewhere"), "secret.txt", 1);
        ArchivePathPolicy policy = policyFor(temp.resolve("archives"), temp.resolve("data"));
        assertDenied(policy, outside.toString(), ArchivePathPolicy.Reason.PATH_OUTSIDE_ARCHIVE);
    }

    @Property(tries = 20)
    void prefixConfusionSiblingDirectoryIsRejected(
            @ForAll @AlphaChars @StringLength(min = 1, max = 8) String suffix
    ) throws IOException {
        Path root = temp.resolve("archives");
        Files.createDirectories(root);
        // Sibling whose name shares the root prefix: "archives" vs "archivesXYZ"
        Path evil = temp.resolve("archives" + suffix);
        Path secret = writeFile(evil, "secret.txt", 1);

        ArchivePathPolicy policy = policyFor(root, temp.resolve("data"));
        assertDenied(policy, secret.toString(), ArchivePathPolicy.Reason.PATH_OUTSIDE_ARCHIVE);
    }

    // ── Invalid input ──────────────────────────────────────────────────────────

    @Property(tries = 10)
    void blankPathIsRejected() {
        ArchivePathPolicy policy = policyFor(temp.resolve("archives"), temp.resolve("data"));
        assertDenied(policy, "", ArchivePathPolicy.Reason.INVALID_PATH);
        assertDenied(policy, "   ", ArchivePathPolicy.Reason.INVALID_PATH);
    }

    @Property(tries = 10)
    void nulBytePathIsRejected() {
        ArchivePathPolicy policy = policyFor(temp.resolve("archives"), temp.resolve("data"));
        assertDenied(policy, "2026/Mar/a\u0000b.spd", ArchivePathPolicy.Reason.INVALID_PATH);
    }

    @Property(tries = 20)
    void nonexistentFileInsideRootIsRejected(
            @ForAll @AlphaChars @StringLength(min = 1, max = 10) String name
    ) {
        Path root = temp.resolve("archives");
        ArchivePathPolicy policy = policyFor(root, temp.resolve("data"));
        assertDenied(policy, root.resolve("2026").resolve(name + ".missing").toString(),
                ArchivePathPolicy.Reason.PATH_NOT_FOUND);
    }

    // ── Non-regular files ──────────────────────────────────────────────────────

    @Property(tries = 10)
    void directoryIsNotAuthorized() throws IOException {
        Path root = temp.resolve("archives");
        Path dir = root.resolve("2026").resolve("Mar");
        Files.createDirectories(dir);
        ArchivePathPolicy policy = policyFor(root, temp.resolve("data"));

        assertDenied(policy, dir.toString(), ArchivePathPolicy.Reason.NOT_REGULAR_FILE);
    }

    // ── Symlinks (skipped when the OS denies symlink creation) ─────────────────

    @Property(tries = 10)
    void symlinkToOutsideFileIsRejected() throws IOException {
        Path root = temp.resolve("archives");
        Path secret = writeFile(temp.resolve("elsewhere"), "secret.txt", 1);
        Files.createDirectories(root.resolve("2026"));
        Path link = root.resolve("2026").resolve("link.spd");
        try {
            Files.createSymbolicLink(link, secret);
        } catch (IOException | UnsupportedOperationException e) {
            return; // Windows without symlink privilege: skip this try
        }
        ArchivePathPolicy policy = policyFor(root, temp.resolve("data"));

        assertThatThrownBy(() -> policy.authorizeArchiveFile(link.toString()))
                .isInstanceOf(ArchivePathPolicy.PathPolicyDeniedException.class)
                .satisfies(ex -> assertThat(((ArchivePathPolicy.PathPolicyDeniedException) ex).reason())
                        .isIn(ArchivePathPolicy.Reason.SYMLINK_NOT_ALLOWED,
                                ArchivePathPolicy.Reason.PATH_OUTSIDE_ARCHIVE));
    }

    @Property(tries = 10)
    void symlinkInsideRootStillRejected() throws IOException {
        Path root = temp.resolve("archives");
        Path target = writeFile(root.resolve("2026"), "real.spd", 1);
        Path link = root.resolve("2026").resolve("alias.spd");
        try {
            Files.createSymbolicLink(link, target);
        } catch (IOException | UnsupportedOperationException e) {
            return; // skip when symlinks are unavailable
        }
        ArchivePathPolicy policy = policyFor(root, temp.resolve("data"));

        assertThatThrownBy(() -> policy.authorizeArchiveFile(link.toString()))
                .isInstanceOf(ArchivePathPolicy.PathPolicyDeniedException.class)
                .satisfies(ex -> assertThat(((ArchivePathPolicy.PathPolicyDeniedException) ex).reason())
                        .isEqualTo(ArchivePathPolicy.Reason.SYMLINK_NOT_ALLOWED));
    }

    // ── Environment segment matching ───────────────────────────────────────────

    @Property(tries = 15)
    void environmentMismatchIsRejected(
            @ForAll @AlphaChars @StringLength(min = 1, max = 8) String actualEnv
    ) throws IOException {
        Path root = temp.resolve("archives");
        Path file = writeFile(root.resolve("edbsz").resolve(actualEnv).resolve("2026"), "x.spd", 1);
        ArchivePathPolicy policy = policyFor(root, temp.resolve("data"));

        assertThatThrownBy(() -> policy.authorizeArchiveFile(file.toString(), "some_other_env"))
                .isInstanceOf(ArchivePathPolicy.PathPolicyDeniedException.class)
                .satisfies(ex -> assertThat(((ArchivePathPolicy.PathPolicyDeniedException) ex).reason())
                        .isEqualTo(ArchivePathPolicy.Reason.ENVIRONMENT_MISMATCH));
    }

    @Property(tries = 15)
    void matchingEnvironmentIsAccepted() throws IOException {
        Path root = temp.resolve("archives");
        Path file = writeFile(root.resolve("edbsz").resolve("szsort_wmap_sep").resolve("2026"), "x.spd", 1);
        ArchivePathPolicy policy = policyFor(root, temp.resolve("data"));

        ArchivePathPolicy.AuthorizedFile result =
                policy.authorizeArchiveFile(file.toString(), "szsort_wmap_sep");
        assertThat(result.path()).isEqualTo(file.toRealPath());
    }

    // ── Destination authorization ──────────────────────────────────────────────

    @Property(tries = 15)
    void destinationInsideInboxRootIsAccepted() throws IOException {
        Path inbox = temp.resolve("inbox");
        Files.createDirectories(inbox);
        Path destination = inbox.resolve("dearchive").resolve("file.spd");
        ArchivePathPolicy policy = policyFor(temp.resolve("archives"), temp.resolve("data"));

        Path resolved = policy.authorizeDestination(destination, inbox);
        assertThat(resolved.startsWith(inbox.toRealPath())).isTrue();
    }

    @Property(tries = 15)
    void destinationOutsideInboxRootIsRejected() throws IOException {
        Path inbox = temp.resolve("inbox");
        Files.createDirectories(inbox);
        Path outside = temp.resolve("other").resolve("file.spd");
        ArchivePathPolicy policy = policyFor(temp.resolve("archives"), temp.resolve("data"));

        assertThatThrownBy(() -> policy.authorizeDestination(outside, inbox))
                .isInstanceOf(ArchivePathPolicy.PathPolicyDeniedException.class)
                .satisfies(ex -> assertThat(((ArchivePathPolicy.PathPolicyDeniedException) ex).reason())
                        .isEqualTo(ArchivePathPolicy.Reason.DESTINATION_OUTSIDE_INBOX));
    }

    // ── Production fail-closed ─────────────────────────────────────────────────

    @Property(tries = 5)
    void productionStartupFailsWhenRootMissing(
            @ForAll @AlphaChars @StringLength(min = 1, max = 8) String missing
    ) {
        XfcsProperties props = new XfcsProperties();
        props.setArchivesRoot(temp.resolve("does-not-exist-" + missing).toString());
        props.setDataRoot(temp.resolve("data").toString());

        assertThatThrownBy(() -> ArchivePathPolicy.forProfiles(props, "prod"))
                .isInstanceOf(IllegalStateException.class);
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    private static void assertDenied(ArchivePathPolicy policy, String path, ArchivePathPolicy.Reason reason) {
        assertThatThrownBy(() -> policy.authorizeArchiveFile(path))
                .isInstanceOf(ArchivePathPolicy.PathPolicyDeniedException.class)
                .satisfies(ex -> assertThat(((ArchivePathPolicy.PathPolicyDeniedException) ex).reason())
                        .as("reason for path: %s", path)
                        .isEqualTo(reason));
    }
}
