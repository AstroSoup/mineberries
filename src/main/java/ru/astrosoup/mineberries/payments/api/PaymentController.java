package ru.astrosoup.mineberries.payments.api;

import java.util.List;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import ru.astrosoup.mineberries.auth.model.SessionIdentity;
import ru.astrosoup.mineberries.payments.model.FinancialOperation;
import ru.astrosoup.mineberries.payments.service.Payments;

/** Financial views for players and operators; arbitrary transfers are not public commands. */
@RestController
@Tag(name = "Payments")
@SecurityRequirement(name = "session")
class PaymentController {
    private final Payments payments;

    PaymentController(Payments payments) { this.payments = payments; }

    @GetMapping("/orders/{id}/payment")
    @Operation(summary = "Read payment operations for an order you participate in")
    List<FinancialOperation.View> own(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id) {
        return payments.orderPayments(caller, id, false);
    }

    @GetMapping("/admin/orders/{id}/payment")
    @Operation(summary = "Read order payment operations; requires payment.view_all")
    List<FinancialOperation.View> admin(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id) {
        return payments.orderPayments(caller, id, true);
    }

    @GetMapping("/account/payouts")
    @Operation(summary = "List my outgoing-to-player transfers, newest operation ID first")
    List<FinancialOperation.View> payouts(@AuthenticationPrincipal SessionIdentity caller,
            @RequestParam(defaultValue = "9223372036854775807") long beforeId, @RequestParam(defaultValue = "20") int limit) {
        return payments.payouts(caller, beforeId, limit);
    }
}
