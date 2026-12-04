package ru.astrosoup.mineberries.support.web;

import java.math.BigDecimal;

import lombok.Getter;
import org.springframework.http.HttpStatus;
import ru.astrosoup.mineberries.messaging.common.domain.DomainPreconditions;

/** A sanitized marketplace API error; the code is a server-defined constant, never request data. */
@Getter
public final class ApiProblem extends RuntimeException {
    private final HttpStatus status;
    private final String code;

    public ApiProblem(HttpStatus status, String code) {
        super(code);
        this.status = status;
        this.code = code;
    }

    public static ApiProblem invalid() { return new ApiProblem(HttpStatus.BAD_REQUEST, "invalid_request"); }
    public static ApiProblem forbidden() { return new ApiProblem(HttpStatus.FORBIDDEN, "access_denied"); }
    public static ApiProblem missing() { return new ApiProblem(HttpStatus.NOT_FOUND, "resource_not_found"); }
    public static ApiProblem conflict(String code) { return new ApiProblem(HttpStatus.CONFLICT, code); }

    public static String text(String value, int maxLength) {
        if (value == null || value.isBlank() || value.length() > maxLength || value.indexOf('\0') >= 0) throw invalid();
        return value;
    }

    public static int limit(int limit) {
        if (limit < 1 || limit > 100) throw invalid();
        return limit;
    }

    public static BigDecimal money(BigDecimal value) {
        try {
            return DomainPreconditions.amount(value, "amount");
        } catch (IllegalArgumentException | NullPointerException e) {
            throw invalid();
        }
    }
}
