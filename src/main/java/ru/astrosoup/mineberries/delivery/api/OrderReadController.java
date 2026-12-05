package ru.astrosoup.mineberries.delivery.api;

import java.time.Instant;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import ru.astrosoup.mineberries.auth.model.SessionIdentity;
import ru.astrosoup.mineberries.delivery.model.OrderViews;
import ru.astrosoup.mineberries.delivery.service.OrderReads;

import static ru.astrosoup.mineberries.delivery.service.OrderReads.Audience.ADMIN;
import static ru.astrosoup.mineberries.delivery.service.OrderReads.Audience.PARTICIPANT;
import static ru.astrosoup.mineberries.delivery.service.OrderReads.DEFAULT_LIMIT;

/** REST reads of existing orders for participants or for authorized administrative users. */
@RestController
@RequestMapping(produces = MediaType.APPLICATION_JSON_VALUE)
@Tag(name = "Delivery orders")
@SecurityRequirement(name = "session")
@ApiResponse(responseCode = "400", description = "Invalid order ID, filter, cursor, or page size")
@ApiResponse(responseCode = "401", description = "No live session")
@ApiResponse(responseCode = "403", description = "Missing the required order-read permission")
class OrderReadController {
    private final OrderReads reads;

    OrderReadController(OrderReads reads) {
        this.reads = reads;
    }

    @GetMapping("/orders")
    @Operation(summary = "List my orders", description = "Requires order.view_own. Newest order IDs first; pass"
            + " nextCursor as beforeId to fetch the next page. Includes orders where you are either participant.")
    @ApiResponse(responseCode = "200", description = "Page of own orders", useReturnTypeSchema = true)
    OrderViews.Page<OrderViews.Summary> ownOrders(@AuthenticationPrincipal SessionIdentity caller,
            @RequestParam(required = false) OrderViews.Status status, @RequestParam(required = false) Long beforeId,
            @Parameter(description = "Page size, 1–100") @RequestParam(defaultValue = DEFAULT_LIMIT) int limit) {
        return reads.list(caller, PARTICIPANT, null, status, beforeId, limit);
    }

    @GetMapping("/orders/{orderId}")
    @Operation(summary = "Read my order", description = "Requires order.view_own and order participation.")
    @ApiResponse(responseCode = "200", description = "Order and its line snapshots", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "404", description = "Order not found or not visible to the caller")
    OrderViews.Detail ownOrder(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long orderId) {
        return reads.detail(caller, PARTICIPANT, orderId);
    }

    @GetMapping("/orders/{orderId}/history")
    @Operation(summary = "Read my order's status history", description = "Requires order.view_own and order participation."
            + " Oldest history IDs first; pass nextCursor as afterId to fetch the next page.")
    @ApiResponse(responseCode = "200", description = "Page of recorded transitions", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "404", description = "Order not found or not visible to the caller")
    OrderViews.Page<OrderViews.StatusChange> ownHistory(@AuthenticationPrincipal SessionIdentity caller,
            @PathVariable long orderId, @RequestParam(required = false) Long afterId,
            @Parameter(description = "Page size, 1–100") @RequestParam(defaultValue = DEFAULT_LIMIT) int limit) {
        return reads.history(caller, PARTICIPANT, orderId, afterId, limit);
    }

    @GetMapping("/admin/orders")
    @Operation(summary = "List orders for administration", description = "Requires orders.view_all. Optional userId"
            + " matches either participant. Pass nextCursor as beforeId to fetch the next page.")
    @ApiResponse(responseCode = "200", description = "Page of matching orders", useReturnTypeSchema = true)
    OrderViews.Page<OrderViews.Summary> adminOrders(@AuthenticationPrincipal SessionIdentity caller,
            @RequestParam(required = false) Long userId, @RequestParam(required = false) OrderViews.Status status,
            @RequestParam(required = false) Long beforeId,
            @Parameter(description = "Page size, 1–100") @RequestParam(defaultValue = DEFAULT_LIMIT) int limit,
            @RequestParam(required = false) Instant from, @RequestParam(required = false) Instant to) {
        return reads.list(caller, ADMIN, userId, status, beforeId, limit, from, to);
    }

    @GetMapping("/admin/orders/{orderId}")
    @Operation(summary = "Read an order for administration", description = "Requires orders.view_all.")
    @ApiResponse(responseCode = "200", description = "Order and its line snapshots", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "404", description = "Order not found")
    OrderViews.Detail adminOrder(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long orderId) {
        return reads.detail(caller, ADMIN, orderId);
    }

    @GetMapping("/admin/orders/{orderId}/history")
    @Operation(summary = "Read status history for administration", description = "Requires orders.view_all."
            + " Pass nextCursor as afterId to fetch the next page.")
    @ApiResponse(responseCode = "200", description = "Page of recorded transitions", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "404", description = "Order not found")
    OrderViews.Page<OrderViews.StatusChange> adminHistory(@AuthenticationPrincipal SessionIdentity caller,
            @PathVariable long orderId, @RequestParam(required = false) Long afterId,
            @Parameter(description = "Page size, 1–100") @RequestParam(defaultValue = DEFAULT_LIMIT) int limit) {
        return reads.history(caller, ADMIN, orderId, afterId, limit);
    }
}
