package ru.astrosoup.mineberries.delivery.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import ru.astrosoup.mineberries.auth.model.SessionIdentity;
import ru.astrosoup.mineberries.bots.model.BotViews.Tracking;
import ru.astrosoup.mineberries.delivery.model.OrderCommands.Create;
import ru.astrosoup.mineberries.delivery.model.OrderCommands.Created;
import ru.astrosoup.mineberries.delivery.model.OrderCommands.Logistics;
import ru.astrosoup.mineberries.delivery.service.OrderPlacement;
import ru.astrosoup.mineberries.delivery.service.OrderWorkflow;
import ru.astrosoup.mineberries.support.web.ApiProblem;

/** Provides participant mutations and read-only tracking backed by durable order and custody state. */
@RestController
@Tag(name = "Delivery workflow")
@SecurityRequirement(name = "session")
class OrderCommandController {
    private final OrderPlacement placement;
    private final OrderWorkflow workflow;

    OrderCommandController(OrderPlacement placement, OrderWorkflow workflow) {
        this.placement = placement;
        this.workflow = workflow;
    }

    @PostMapping("/orders")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Place a warehouse order or create a player offer; requires a caller-scoped idempotency key")
    Created create(@AuthenticationPrincipal SessionIdentity caller, @RequestHeader("Idempotency-Key") String key, @RequestBody Create body) {
        return placement.create(caller, key, body);
    }

    @PutMapping("/orders/{id}/offer")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Accept or refuse a player-to-player quote as the named buyer")
    void offer(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id, @RequestBody Offer body) {
        if (body.accept() == null) throw ApiProblem.invalid();
        workflow.decideOffer(caller, id, body.accept());
    }

    @PostMapping("/orders/{id}/cancel")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Operation(summary = "Request cooperative cancellation; an acknowledgement is not proof of return")
    void cancel(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id) { workflow.cancel(caller, id); }

    @PutMapping("/orders/{id}/receipt")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Confirm receipt after verified player-to-player delivery as the buyer")
    void receipt(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id) { workflow.receipt(caller, id, false, null); }

    @PutMapping("/admin/orders/{id}/force-completion")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Record an audited completion after verified delivery without an open dispute")
    void force(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id, @RequestBody Justification body) {
        workflow.receipt(caller, id, true, body.reason());
    }

    @GetMapping("/orders/{id}/tracking")
    @Operation(summary = "Read order-scoped courier observations and confirmed drop-off as a participant")
    Tracking tracking(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id) { return workflow.tracking(caller, id, false); }

    @GetMapping("/admin/orders/{id}/tracking")
    @Operation(summary = "Read order-scoped tracking; requires orders.view_all")
    Tracking adminTracking(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id) { return workflow.tracking(caller, id, true); }

    @GetMapping("/admin/orders/{id}/logistics")
    @Operation(summary = "Inspect durable courier and authorized warehouse evidence; requires orders.view_all")
    Logistics logistics(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id) { return workflow.logistics(caller, id); }

    @PostMapping("/admin/orders/{id}/parcel/release")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Operation(summary = "Ask the supervisor to verify a cleared intake remainder; does not create another purchase")
    void releaseIntake(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id) {
        workflow.verifyClearedIntake(caller, id);
    }

    /** Buyer decision; omission is not an implicit refusal. */
    record Offer(Boolean accept) {}
    /** Required justification stored privately with the triggered status transition. */
    record Justification(String reason) {}
}
