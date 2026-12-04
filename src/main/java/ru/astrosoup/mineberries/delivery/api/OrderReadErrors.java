package ru.astrosoup.mineberries.delivery.api;

import lombok.extern.slf4j.Slf4j;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import ru.astrosoup.mineberries.delivery.service.OrderReadProblem;

/** Emits order-read problem details without reflecting invalid inputs, SQL, or exception messages. */
@RestControllerAdvice(assignableTypes = OrderReadController.class)
@Order(0)
@Slf4j
class OrderReadErrors {
    @ExceptionHandler(OrderReadProblem.class)
    ProblemDetail expected(OrderReadProblem failure) {
        return problem(failure.getStatus(), failure.getCode());
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ProblemDetail invalidParameter() {
        return problem(HttpStatus.BAD_REQUEST, "invalid_order_query");
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    ProblemDetail unavailable() {
        log.error("Could not read delivery orders from storage");
        return problem(HttpStatus.INTERNAL_SERVER_ERROR, "internal_error");
    }

    private static ProblemDetail problem(HttpStatus status, String code) {
        var detail = ProblemDetail.forStatus(status);
        detail.setProperty("code", code);
        return detail;
    }
}
