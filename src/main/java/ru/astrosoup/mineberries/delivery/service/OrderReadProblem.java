package ru.astrosoup.mineberries.delivery.service;

import lombok.Getter;
import org.springframework.http.HttpStatus;

/** A safe, client-facing failure from an order query. */
@Getter
public final class OrderReadProblem extends RuntimeException {
    private final HttpStatus status;
    private final String code;

    OrderReadProblem(HttpStatus status, String code) {
        super(code);
        this.status = status;
        this.code = code;
    }

    static OrderReadProblem notFound() {
        return new OrderReadProblem(HttpStatus.NOT_FOUND, "order_not_found");
    }
}
