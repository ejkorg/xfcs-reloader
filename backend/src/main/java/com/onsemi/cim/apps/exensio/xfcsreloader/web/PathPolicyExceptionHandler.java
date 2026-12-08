package com.onsemi.cim.apps.exensio.xfcsreloader.web;

import com.onsemi.cim.apps.exensio.xfcsreloader.service.ArchivePathPolicy;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.net.URI;

/**
 * Maps {@link ArchivePathPolicy.PathPolicyDeniedException} to a stable RFC 9457 response.
 *
 * <p>R1 requires path-policy denials to surface as HTTP 400/403 with a stable error code rather
 * than a generic 500 or a misleading 200. This is a narrowly scoped slice of the centralized
 * problem-details work (Task 2); the full advice layer remains a separate task.
 *
 * <p>Responses never echo the requested path or any token; the {@code detail} is generic and the
 * {@code code} is the low-cardinality policy reason.
 */
@RestControllerAdvice
public class PathPolicyExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(PathPolicyExceptionHandler.class);
    private static final String PROBLEM_BASE = "https://xfcs-reloader.onsemi/problems/";

    @ExceptionHandler(ArchivePathPolicy.PathPolicyDeniedException.class)
    public ResponseEntity<ProblemDetail> handlePathPolicyDenied(
            ArchivePathPolicy.PathPolicyDeniedException ex,
            HttpServletRequest request) {

        // Log the denial with the reason code only — never the raw path or identifiers.
        log.warn("[PathPolicy] denial reason={} uri={}", ex.code(), request.getRequestURI());

        HttpStatus status = statusFor(ex.reason());
        ProblemDetail problem = ProblemDetail.forStatus(status);
        problem.setType(URI.create(PROBLEM_BASE + ex.code().toLowerCase().replace('_', '-')));
        problem.setTitle("File is not available");
        problem.setDetail(safeDetail(ex.reason()));
        problem.setProperty("code", ex.code());
        problem.setProperty("instance", request.getRequestURI());
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }

    private static HttpStatus statusFor(ArchivePathPolicy.Reason reason) {
        return switch (reason) {
            case INVALID_PATH -> HttpStatus.BAD_REQUEST;
            case PATH_NOT_FOUND -> HttpStatus.NOT_FOUND;
            // All authorization / confinement failures are forbidden, never 500.
            case PATH_OUTSIDE_ARCHIVE,
                 NOT_REGULAR_FILE,
                 SYMLINK_NOT_ALLOWED,
                 ENVIRONMENT_MISMATCH,
                 DESTINATION_OUTSIDE_INBOX,
                 DESTINATION_UNRESOLVED -> HttpStatus.FORBIDDEN;
            case PATH_UNREADABLE, ROOT_UNRESOLVED -> HttpStatus.SERVICE_UNAVAILABLE;
        };
    }

    private static String safeDetail(ArchivePathPolicy.Reason reason) {
        return switch (reason) {
            case INVALID_PATH -> "The requested path is not valid.";
            case PATH_NOT_FOUND -> "The requested file does not exist.";
            case PATH_OUTSIDE_ARCHIVE, DESTINATION_OUTSIDE_INBOX ->
                    "The selected file is not within an authorized archive root.";
            case NOT_REGULAR_FILE -> "The selected item is not a regular file.";
            case SYMLINK_NOT_ALLOWED -> "Symbolic links are not permitted.";
            case ENVIRONMENT_MISMATCH -> "The selected file does not belong to the requested environment.";
            case DESTINATION_UNRESOLVED -> "The destination could not be resolved safely.";
            case PATH_UNREADABLE, ROOT_UNRESOLVED -> "File storage is temporarily unavailable.";
        };
    }
}
