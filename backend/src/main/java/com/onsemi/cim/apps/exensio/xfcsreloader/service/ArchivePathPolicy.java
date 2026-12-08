package com.onsemi.cim.apps.exensio.xfcsreloader.service;

import com.onsemi.cim.apps.exensio.xfcsreloader.config.XfcsProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;

/**
 * Single authority for archive/inbox path authorization.
 *
 * <p>Every file read, download, copy, move, or decompression must pass through one of the
 * {@code authorize*} methods immediately before performing I/O. The browser never supplies a
 * trusted absolute path; the policy canonicalizes the candidate and verifies that it resolves
 * within an authorized root.
 *
 * <p>Confines operations using these rules (see design R1):
 * <ol>
 *   <li>Reject blank paths, NUL bytes, and unparseable paths.</li>
 *   <li>Reject lexical escapes and paths outside the authorized root.</li>
 *   <li>Reject symlinks (final element and any intermediate segment).</li>
 *   <li>Reject non-regular files and unreadable paths.</li>
 *   <li>Verify the resolved real path is still below the root after symlink resolution.</li>
 *   <li>Optionally verify the resolved path contains the requested environment segment.</li>
 * </ol>
 *
 * <p>In production the configured roots must canonicalize at startup or the application fails
 * closed. In non-production profiles a missing root is tolerated, but the policy then denies all
 * archive access rather than falling back to an unsafe default.
 */
@Service
public class ArchivePathPolicy {

    private static final Logger log = LoggerFactory.getLogger(ArchivePathPolicy.class);

    /** Stable, low-cardinality denial reasons used in typed errors and metrics. */
    public enum Reason {
        INVALID_PATH,
        PATH_NOT_FOUND,
        PATH_UNREADABLE,
        PATH_OUTSIDE_ARCHIVE,
        NOT_REGULAR_FILE,
        SYMLINK_NOT_ALLOWED,
        ENVIRONMENT_MISMATCH,
        DESTINATION_OUTSIDE_INBOX,
        DESTINATION_UNRESOLVED,
        ROOT_UNRESOLVED
    }

    /** Thrown when a path fails the policy. Message is safe to surface; never contains secrets. */
    public static class PathPolicyDeniedException extends RuntimeException {
        private final Reason reason;

        public PathPolicyDeniedException(Reason reason, String detail) {
            super(reason.name() + (detail == null || detail.isBlank() ? "" : ": " + detail));
            this.reason = reason;
        }

        public Reason reason() {
            return reason;
        }

        /** Stable error code for API problem details. */
        public String code() {
            return reason.name();
        }
    }

    /** A canonical, authorized regular file with immutable metadata captured at authorization time. */
    public record AuthorizedFile(Path path, long size, long lastModifiedMillis) {}

    private final boolean production;

    private final Path archiveRootLexical;
    private final Path archiveRootReal;
    private final Path dataRootLexical;
    private final Path dataRootReal;

    @Autowired
    public ArchivePathPolicy(XfcsProperties props, Environment environment) {
        this(props, environment == null ? new String[0] : environment.getActiveProfiles());
    }

    public ArchivePathPolicy(XfcsProperties props, String[] activeProfiles) {
        this.production = !isDevelopmentProfile(activeProfiles);

        this.archiveRootLexical = safeAbsolute(props.getArchivesRoot());
        this.archiveRootReal = realOrNull(archiveRootLexical);
        this.dataRootLexical = safeAbsolute(props.getDataRoot());
        this.dataRootReal = realOrNull(dataRootLexical);

        if (production) {
            if (archiveRootReal == null) {
                throw new IllegalStateException(
                        "xfcs.archives-root cannot be canonicalized; refusing to start in production: "
                                + props.getArchivesRoot());
            }
            if (dataRootReal == null) {
                throw new IllegalStateException(
                        "xfcs.data-root cannot be canonicalized; refusing to start in production: "
                                + props.getDataRoot());
            }
        } else {
            if (archiveRootReal == null) {
                log.warn("[PathPolicy] archives-root is not canonicalizable ({}); archive access will be denied until fixed.",
                        props.getArchivesRoot());
            }
            if (dataRootReal == null) {
                log.warn("[PathPolicy] data-root is not canonicalizable ({}); destination access will be denied until fixed.",
                        props.getDataRoot());
            }
        }
    }

    /** Focused-test factory that bypasses Spring wiring. */
    public static ArchivePathPolicy forProfiles(XfcsProperties props, String... activeProfiles) {
        return new ArchivePathPolicy(props, activeProfiles);
    }

    public boolean isProduction() {
        return production;
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Archive source authorization
    // ──────────────────────────────────────────────────────────────────────────

    public AuthorizedFile authorizeArchiveFile(String rawPath) {
        return authorizeArchiveFile(rawPath, null);
    }

    /**
     * Authorize an archive source path for reading/downloading/staging.
     *
     * @param rawPath            untrusted path supplied by the caller
     * @param expectedEnvironment optional environment that the path must belong to (segment match)
     * @throws PathPolicyDeniedException when the path is not an authorized regular archive file
     */
    public AuthorizedFile authorizeArchiveFile(String rawPath, String expectedEnvironment) {
        if (rawPath == null || rawPath.isBlank()) {
            throw new PathPolicyDeniedException(Reason.INVALID_PATH, "blank path");
        }
        if (rawPath.indexOf('\0') >= 0) {
            throw new PathPolicyDeniedException(Reason.INVALID_PATH, "nul byte");
        }
        if (archiveRootReal == null && archiveRootLexical == null) {
            throw new PathPolicyDeniedException(Reason.ROOT_UNRESOLVED, "archive root not configured");
        }

        Path input;
        try {
            input = Path.of(rawPath);
        } catch (InvalidPathException e) {
            throw new PathPolicyDeniedException(Reason.INVALID_PATH, "unparseable path");
        }

        Path rootBase = archiveRootLexical != null ? archiveRootLexical
                : (archiveRootReal != null ? archiveRootReal : null);
        Path candidate = (input.isAbsolute() ? input : rootBase.resolve(input)).normalize();

        // Lexical containment (fast reject of ".." traversal and prefix confusion).
        Path containBase;
        if (archiveRootReal != null && candidate.startsWith(archiveRootReal)) {
            containBase = archiveRootReal;
        } else if (archiveRootLexical != null && candidate.startsWith(archiveRootLexical)) {
            containBase = archiveRootLexical;
        } else {
            throw new PathPolicyDeniedException(Reason.PATH_OUTSIDE_ARCHIVE, "outside archive root");
        }

        // Reject symlink segments between the root and the candidate.
        assertNoSymlinkSegments(containBase, candidate);

        Path real;
        try {
            real = candidate.toRealPath();
        } catch (NoSuchFileException e) {
            throw new PathPolicyDeniedException(Reason.PATH_NOT_FOUND, "file not found");
        } catch (IOException | SecurityException e) {
            throw new PathPolicyDeniedException(Reason.PATH_UNREADABLE, "path not readable");
        }

        // Re-verify containment after resolving symlinks (defends against symlink escapes).
        Path expectedRoot = archiveRootReal != null ? archiveRootReal : archiveRootLexical;
        if (expectedRoot != null && !real.startsWith(expectedRoot)) {
            throw new PathPolicyDeniedException(Reason.PATH_OUTSIDE_ARCHIVE, "symlink escape");
        }
        if (Files.isSymbolicLink(candidate)) {
            throw new PathPolicyDeniedException(Reason.SYMLINK_NOT_ALLOWED, "candidate is a symlink");
        }
        if (!Files.isRegularFile(real)) {
            throw new PathPolicyDeniedException(Reason.NOT_REGULAR_FILE, "not a regular file");
        }
        if (expectedEnvironment != null && !expectedEnvironment.isBlank()) {
            assertEnvironmentSegment(real, expectedEnvironment);
        }

        try {
            long size = Files.size(real);
            long mtime = Files.getLastModifiedTime(real).toMillis();
            return new AuthorizedFile(real, size, mtime);
        } catch (IOException e) {
            throw new PathPolicyDeniedException(Reason.PATH_UNREADABLE, "metadata unreadable");
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Destination (inbox / staging) authorization
    // ──────────────────────────────────────────────────────────────────────────

    /**
     * Authorize that {@code destination} resolves below {@code environmentRoot} (the resolved,
     * trusted environment inbox). Both paths may not exist yet; the nearest existing ancestor is
     * canonicalized so a not-yet-created destination is validated against its real parent.
     */
    public Path authorizeDestination(Path destination, Path environmentRoot) {
        if (destination == null) {
            throw new PathPolicyDeniedException(Reason.DESTINATION_UNRESOLVED, "null destination");
        }
        if (environmentRoot == null) {
            throw new PathPolicyDeniedException(Reason.DESTINATION_UNRESOLVED, "null environment root");
        }
        Path rootReal = canonicalizePotential(environmentRoot);
        Path destReal = canonicalizePotential(destination);
        if (!destReal.startsWith(rootReal)) {
            throw new PathPolicyDeniedException(Reason.DESTINATION_OUTSIDE_INBOX, "destination outside inbox");
        }
        return destReal;
    }

    /**
     * Canonicalize a destination that came from trusted configuration (e.g. a resolved
     * environment inbox from the .cfg chain). Such paths are not attacker-controlled, so they
     * are not forced under the data root — that would reject legitimate production layouts.
     * The policy still requires an absolute, canonicalizable path so no ambiguous fallback or
     * relative path is ever written to.
     */
    public Path requireCanonicalDestination(Path destination) {
        if (destination == null) {
            throw new PathPolicyDeniedException(Reason.DESTINATION_UNRESOLVED, "null destination");
        }
        if (!destination.isAbsolute()) {
            throw new PathPolicyDeniedException(Reason.DESTINATION_UNRESOLVED, "relative destination");
        }
        return canonicalizePotential(destination);
    }

    /**
     * Authorize a destination against the configured data root. Used where no resolved environment
     * inbox is available. Denies in production if the data root is not canonicalizable.
     */
    public Path authorizeInboxDestination(Path destination) {
        if (destination == null) {
            throw new PathPolicyDeniedException(Reason.DESTINATION_UNRESOLVED, "null destination");
        }
        Path root = dataRootReal != null ? dataRootReal : dataRootLexical;
        if (root == null) {
            throw new PathPolicyDeniedException(Reason.ROOT_UNRESOLVED, "data root not configured");
        }
        Path destReal = canonicalizePotential(destination);
        if (!destReal.startsWith(root)) {
            throw new PathPolicyDeniedException(Reason.DESTINATION_OUTSIDE_INBOX, "destination outside data root");
        }
        return destReal;
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Internal helpers
    // ──────────────────────────────────────────────────────────────────────────

    private void assertNoSymlinkSegments(Path base, Path candidate) {
        Path relative;
        try {
            relative = base.relativize(candidate);
        } catch (IllegalArgumentException e) {
            throw new PathPolicyDeniedException(Reason.PATH_OUTSIDE_ARCHIVE, "not relativizable");
        }
        Path cursor = base;
        for (Path segment : relative) {
            cursor = cursor.resolve(segment);
            if (Files.isSymbolicLink(cursor)) {
                throw new PathPolicyDeniedException(Reason.SYMLINK_NOT_ALLOWED, "symlink in path");
            }
        }
    }

    private void assertEnvironmentSegment(Path realPath, String environment) {
        String expected = environment.trim();
        for (Path segment : realPath) {
            if (segment.toString().equalsIgnoreCase(expected)) {
                return;
            }
        }
        throw new PathPolicyDeniedException(Reason.ENVIRONMENT_MISMATCH, "environment mismatch");
    }

    /**
     * Canonicalizes a path that may not exist yet by resolving the nearest existing ancestor to its
     * real path and re-appending the non-existent tail segments.
     */
    private Path canonicalizePotential(Path path) {
        Path absolute = path.toAbsolutePath().normalize();
        Path existing = absolute;
        Deque<Path> tail = new ArrayDeque<>();
        while (existing != null && !Files.exists(existing)) {
            Path name = existing.getFileName();
            if (name != null) {
                tail.push(name);
            }
            existing = existing.getParent();
        }
        if (existing == null) {
            throw new PathPolicyDeniedException(Reason.DESTINATION_UNRESOLVED, "no existing ancestor");
        }
        Path resolved;
        try {
            resolved = existing.toRealPath();
        } catch (IOException | SecurityException e) {
            throw new PathPolicyDeniedException(Reason.PATH_UNREADABLE, "ancestor not readable");
        }
        while (!tail.isEmpty()) {
            resolved = resolved.resolve(tail.pop());
        }
        return resolved.normalize();
    }

    private static Path safeAbsolute(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Path.of(value).toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
            return null;
        }
    }

    private static Path realOrNull(Path path) {
        if (path == null) {
            return null;
        }
        try {
            return path.toRealPath();
        } catch (IOException | SecurityException e) {
            return null;
        }
    }

    private static boolean isDevelopmentProfile(String[] activeProfiles) {
        if (activeProfiles == null || activeProfiles.length == 0) {
            return false;
        }
        for (String profile : activeProfiles) {
            if (profile == null) {
                continue;
            }
            String value = profile.trim().toLowerCase(Locale.ROOT);
            if (value.equals("dev") || value.equals("development")
                    || value.equals("local") || value.equals("test")) {
                return true;
            }
        }
        return false;
    }
}
