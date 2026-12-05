package ru.astrosoup.mineberries.delivery.service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.function.ToLongFunction;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.astrosoup.mineberries.auth.model.SessionIdentity;
import ru.astrosoup.mineberries.auth.persistence.AccountRepository;
import ru.astrosoup.mineberries.delivery.model.OrderViews;
import ru.astrosoup.mineberries.delivery.persistence.OrderReadRepository;

/** Applies permission and participant checks before serving bounded, read-only order queries. */
@Service
@Transactional(readOnly = true)
public class OrderReads {
    public static final String DEFAULT_LIMIT = "20";
    private static final int MAX_LIMIT = 100;

    private final OrderReadRepository orders;
    private final AccountRepository accounts;

    OrderReads(OrderReadRepository orders, AccountRepository accounts) {
        this.orders = orders;
        this.accounts = accounts;
    }

    /** The permission and row scope associated with each REST namespace. */
    public enum Audience {
        PARTICIPANT("order.view_own"),
        ADMIN("orders.view_all");

        private final String permission;

        Audience(String permission) {
            this.permission = permission;
        }
    }

    public OrderViews.Page<OrderViews.Summary> list(SessionIdentity caller, Audience audience, Long userId,
                                                    OrderViews.Status status, Long beforeId, int limit) {
        return list(caller, audience, userId, status, beforeId, limit, null, null);
    }

    public OrderViews.Page<OrderViews.Summary> list(SessionIdentity caller, Audience audience, Long userId,
                                                    OrderViews.Status status, Long beforeId, int limit, Instant from, Instant to) {
        var participant = scope(caller, audience, userId);
        requirePositive(beforeId);
        requireLimit(limit);
        if ((from == null) != (to == null) || from != null && (!from.isBefore(to) || from.isBefore(Instant.EPOCH)
                || to.isAfter(Instant.parse("2200-01-01T00:00:00Z")) ||
                Duration.between(from, to).compareTo(Duration.ofDays(31)) > 0)) {
            throw new OrderReadProblem(HttpStatus.BAD_REQUEST, "invalid_order_query");
        }
        return page(orders.list(participant, status, beforeId, limit + 1, utc(from), utc(to)), limit, OrderViews.Summary::orderId);
    }

    private static LocalDateTime utc(Instant value) {
        return value == null ? null : LocalDateTime.ofInstant(value, ZoneOffset.UTC);
    }

    public OrderViews.Detail detail(SessionIdentity caller, Audience audience, long orderId) {
        var participant = scope(caller, audience, null);
        requirePositive(orderId);
        return orders.detail(orderId, participant).orElseThrow(OrderReadProblem::notFound);
    }

    public OrderViews.Page<OrderViews.StatusChange> history(SessionIdentity caller, Audience audience, long orderId,
                                                           Long afterId, int limit) {
        var participant = scope(caller, audience, null);
        requirePositive(orderId);
        requirePositive(afterId);
        requireLimit(limit);
        var changes = orders.history(orderId, participant, afterId, limit + 1).orElseThrow(OrderReadProblem::notFound);
        return page(changes, limit, OrderViews.StatusChange::historyId);
    }

    private Long scope(SessionIdentity caller, Audience audience, Long userId) {
        if (caller == null) throw new OrderReadProblem(HttpStatus.UNAUTHORIZED, "authentication_required");
        if (!accounts.permitted(caller.userId(), audience.permission)) {
            throw new OrderReadProblem(HttpStatus.FORBIDDEN, "access_denied");
        }
        if (audience == Audience.PARTICIPANT) return caller.userId();
        requirePositive(userId);
        return userId;
    }

    private static void requireLimit(int limit) {
        if (limit < 1 || limit > MAX_LIMIT) throw new OrderReadProblem(HttpStatus.BAD_REQUEST, "invalid_order_query");
    }

    private static void requirePositive(Long id) {
        if (id != null && id < 1) throw new OrderReadProblem(HttpStatus.BAD_REQUEST, "invalid_order_query");
    }

    private static <T> OrderViews.Page<T> page(List<T> rows, int limit, ToLongFunction<T> id) {
        if (rows.size() <= limit) return new OrderViews.Page<>(rows, null);
        var items = List.copyOf(rows.subList(0, limit));
        return new OrderViews.Page<>(items, id.applyAsLong(items.getLast()));
    }
}
