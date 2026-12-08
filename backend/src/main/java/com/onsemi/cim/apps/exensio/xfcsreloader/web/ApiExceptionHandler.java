package com.onsemi.cim.apps.exensio.xfcsreloader.web;

import com.onsemi.cim.apps.exensio.xfcsreloader.domain.StateMachine;
import com.onsemi.cim.apps.exensio.xfcsreloader.service.ArchivePathPolicy;
import com.onsemi.cim.apps.exensio.xfcsreloader.service.FileCapabilityService;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

import java.net.URI;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Centralized RFC 9457 problem-details mapping (Task 2, R9.2–R9.4).
 *
 * <p>Every handler returns a stable {@code code}, a correlation id, and a safe message — never a
 * raw exception string, a path, or a token. No controller should ever answer a failure with HTTP
 * 200 or an empty list.
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);
    private static final String PROBLEM_BASE = "https://xfcs-reloader.onsemi/problems/";

    // ── Path confinement ───────────────────────────────────────────────────────

    @ExceptionHandler(ArchivePathPolicy.PathPolicyDeniedException.class)
    public ResponseEntity<ProblemDetail> handlePathPolicyDenied(
            ArchivePathPolicy.PathPolicyDeniedException ex, HttpServletRequest request) {

        log.warn("[PathPolicy] denial reason={} uri={}", ex.code(), request.getRequestURI());
        HttpStatus status = statusFor(ex.reason());
        return problem(status, ex.code(),
                "File is not available", safeDetail(ex.reason()), request);
    }

    // ── State machine ──────────────────────────────────────────────────────────

    @ExceptionHandler(StateMachine.InvalidTransitionException.class)
    public ResponseEntity<ProblemDetail> handleInvalidTransition(
            StateMachine.InvalidTransitionException ex, HttpServletRequest request) {
        log.warn("[StateMachine] invalid transition uri={}", request.getRequestURI());
        return problem(HttpStatus.CONFLICT, "INVALID_SESSION_TRANSITION",
                "Invalid session transition", ex.getMessage(), request);
    }

    // ── File capability ────────────────────────────────────────────────────────

    @ExceptionHandler(FileCapabilityService.InvalidCapabilityException.class)
    public ResponseEntity<ProblemDetail> handleInvalidCapability(
            FileCapabilityService.InvalidCapabilityException ex, HttpServletRequest request) {
        log.warn("[FileCapability] rejected uri={}", request.getRequestURI());
        return problem(HttpStatus.FORBIDDEN, "INVALID_FILE_REFERENCE",
                "Invalid or expired file reference",
                "The file selection is no longer valid. Please search again.", request);
    }

    // ── Validation ─────────────────────────────────────────────────────────────

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ProblemDetail> handleValidation(
            MethodArgumentNotValidException ex, HttpServletRequest request) {
        List<String> violations = ex.getBindingResult().getFieldErrors().stream()
                .map(f -> f.getField() + ": " + f.getDefaultMessage())
                .collect(Collectors.toList());
        ProblemDetail problem = baseProblem(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                "Request validation failed", request);
        problem.setProperty("violations", violations);
        return respond(HttpStatus.BAD_REQUEST, problem);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ProblemDetail> handleIllegalArgument(
            IllegalArgumentException ex, HttpServletRequest request) {
        // Deliberately generic detail: IllegalArgumentException messages can leak internals.
        log.warn("[Api] illegal argument uri={}: {}", request.getRequestURI(), ex.getMessage());
        return problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                "Invalid request", "The request could not be processed.", request);
    }

    // ── Spring's own status exceptions (not-found / forbidden / etc.) ──────────

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<ProblemDetail> handleResponseStatus(
            ResponseStatusException ex, HttpServletRequest request) {
        HttpStatus status = HttpStatus.resolve(ex.getStatusCode().value());
        if (status == null) {
            status = HttpStatus.INTERNAL_SERVER_ERROR;
        }
        String code = ex.getReason() != null && ex.getReason().contains(":")
                ? ex.getReason().substring(0, ex.getReason().indexOf(':')).trim()
                : status.name();
        return problem(status, code, status.getReasonPhrase(),
                ex.getReason() != null ? ex.getReason() : status.getReasonPhrase(), request);
    }

    // ── Catch-all ──────────────────────────────────────────────────────────────

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ProblemDetail> handleUnexpected(Exception ex, HttpServletRequest request) {
        // Log the detail server-side; never return it to the client.
        log.error("[Api] unhandled error uri={}", request.getRequestURI(), ex);
        return problem(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR",
                "Internal error", "An unexpected error occurred. Quote the correlation id.", request);
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    private ResponseEntity<ProblemDetail> problem(HttpStatus status, String code, String title,
                                                  String detail, HttpServletRequest request) {
        ProblemDetail problem = baseProblem(status, code, title, request);
        problem.setDetail(detail);
        return respond(status, problem);
    }

    private ProblemDetail baseProblem(HttpStatus status, String code, String title,
                                      HttpServletRequest request) {
        ProblemDetail problem = ProblemDetail.forStatus(status);
        problem.setType(URI.create(PROBLEM_BASE + code.toLowerCase().replace('_', '-')));
        problem.setTitle(title);
        problem.setProperty("code", code);
        problem.setProperty("instance", request.getRequestURI());
        Object correlationId = request.getAttribute(CorrelationIdFilter.ATTRIBUTE);
        if (correlationId != null) {
            problem.setProperty("correlationId", correlationId.toString());
        }
        return problem;
    }

    private static ResponseEntity<ProblemDetail> respond(HttpStatus status, ProblemDetail problem) {
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }

    private static HttpStatus statusFor(ArchivePathPolicy.Reason reason) {
        return switch (reason) {
            case INVALID_PATH -> HttpStatus.BAD_REQUEST;
            case PATH_NOT_FOUND -> HttpStatus.NOT_FOUND;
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
