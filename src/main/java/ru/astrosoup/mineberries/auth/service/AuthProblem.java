package ru.astrosoup.mineberries.auth.service;

import java.util.List;

import org.springframework.http.HttpStatus;

/** Expected auth failure with an HTTP status, a stable public error code, and an optional retry delay. */
public class AuthProblem extends RuntimeException {
    private final HttpStatus status;
    private final String code;
    private final Long retryAfterSeconds;

    public AuthProblem(HttpStatus status, String code) {
        this(status, code, null);
    }

    AuthProblem(HttpStatus status, String code, Long retryAfterSeconds) {
        super(code);
        this.status = status;
        this.code = code;
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public HttpStatus status() { return status; }
    public String code() { return code; }
    public Long retryAfterSeconds() { return retryAfterSeconds; }

    public static AuthProblem invalidRequest() {
        return new AuthProblem(HttpStatus.BAD_REQUEST, "invalid_request");
    }

    static AuthProblem unauthenticated() {
        return new AuthProblem(HttpStatus.UNAUTHORIZED, "authentication_required");
    }

    static AuthProblem forbidden() {
        return new AuthProblem(HttpStatus.FORBIDDEN, "access_denied");
    }

    static AuthProblem notFound() {
        return new AuthProblem(HttpStatus.NOT_FOUND, "not_found");
    }

    /** Blocks deletion and exposes obligation categories without underlying business records. */
    public static final class UnresolvedObligations extends AuthProblem {
        private final List<String> obligations;

        UnresolvedObligations(List<String> obligations) {
            super(HttpStatus.CONFLICT, "unresolved_obligations");
            this.obligations = List.copyOf(obligations);
        }

        public List<String> obligations() { return obligations; }
    }

    /** A well-formed incorrect submission must commit the attempt counter. */
    static final class IncorrectCode extends AuthProblem {
        IncorrectCode() {
            super(HttpStatus.BAD_REQUEST, "incorrect_code");
        }
    }
}
