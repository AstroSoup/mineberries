package ru.astrosoup.mineberries.auth.api;

import java.sql.SQLException;

import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import ru.astrosoup.mineberries.auth.service.AuthProblem;

/** Converts auth failures to HTTP problem details without exposing credentials or exception payloads. */
@RestControllerAdvice(assignableTypes = {AuthController.class, AvatarController.class})
@Slf4j
class AuthErrorHandler {

    @ExceptionHandler(AuthProblem.class)
    ResponseEntity<ProblemDetail> authProblem(AuthProblem failure) {
        var response = ResponseEntity.status(failure.status()).contentType(MediaType.APPLICATION_PROBLEM_JSON);
        if (failure.retryAfterSeconds() != null) {
            response.header(HttpHeaders.RETRY_AFTER, failure.retryAfterSeconds().toString());
        }
        var problem = ProblemDetail.forStatus(failure.status());
        problem.setProperty("code", failure.code());
        if (failure instanceof AuthProblem.UnresolvedObligations blocked) {
            problem.setDetail("Resolve the listed obligations before deleting your account.");
            problem.setProperty("obligations", blocked.obligations());
        }
        return response.body(problem);
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<ProblemDetail> invalidRequest() {
        return authProblem(AuthProblem.invalidRequest());
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    ResponseEntity<ProblemDetail> unsupportedContent() {
        return authProblem(new AuthProblem(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "unsupported_media_type"));
    }

    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
    ResponseEntity<Void> unacceptableContent() {
        return ResponseEntity.status(HttpStatus.NOT_ACCEPTABLE).build();
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    ResponseEntity<ProblemDetail> integrityViolation(DataIntegrityViolationException failure, HttpServletRequest request) {
        if (failure instanceof DuplicateKeyException
                || failure.getMostSpecificCause() instanceof SQLException sql && "23505".equals(sql.getSQLState())) {
            return authProblem(new AuthProblem(HttpStatus.CONFLICT, "resource_conflict"));
        }
        return unexpected(request);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ProblemDetail> unexpected(HttpServletRequest request) {
        // Driver, parser, and transaction errors can contain credential values.
        log.error("Account request failed: method={}", request.getMethod());
        return authProblem(new AuthProblem(HttpStatus.INTERNAL_SERVER_ERROR, "internal_error"));
    }
}
