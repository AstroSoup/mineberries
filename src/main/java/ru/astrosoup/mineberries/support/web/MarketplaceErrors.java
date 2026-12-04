package ru.astrosoup.mineberries.support.web;

import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.MissingRequestValueException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/** Converts marketplace errors to problem details without logging payloads, SQL or exception messages. */
@Slf4j
@RestControllerAdvice(basePackages = {
        "ru.astrosoup.mineberries.users.api", "ru.astrosoup.mineberries.delivery.api",
        "ru.astrosoup.mineberries.warehouse.api", "ru.astrosoup.mineberries.payments.api",
        "ru.astrosoup.mineberries.bots.api", "ru.astrosoup.mineberries.moderation.api"
})
class MarketplaceErrors {
    @ExceptionHandler(ApiProblem.class)
    ProblemDetail expected(ApiProblem failure) {
        var problem = ProblemDetail.forStatus(failure.getStatus());
        problem.setProperty("code", failure.getCode());
        return problem;
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class,
            MissingRequestValueException.class})
    ProblemDetail invalid() { return expected(ApiProblem.invalid()); }

    @ExceptionHandler(DataIntegrityViolationException.class)
    ProblemDetail conflict() { return expected(ApiProblem.conflict("resource_conflict")); }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    ProblemDetail unexpected() {
        log.error("Marketplace database operation failed");
        return expected(new ApiProblem(HttpStatus.INTERNAL_SERVER_ERROR, "internal_error"));
    }
}
