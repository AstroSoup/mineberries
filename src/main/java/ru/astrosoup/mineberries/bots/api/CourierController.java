package ru.astrosoup.mineberries.bots.api;

import java.util.List;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import ru.astrosoup.mineberries.auth.model.SessionIdentity;
import ru.astrosoup.mineberries.bots.model.BotViews.Courier;
import ru.astrosoup.mineberries.bots.service.Couriers;

/** Registers and drains couriers; bankers and supervisors are not administered by A. */
@RestController
@RequestMapping("/admin/couriers")
@Tag(name = "Couriers")
@SecurityRequirement(name = "session")
class CourierController {
    private final Couriers couriers;

    CourierController(Couriers couriers) { this.couriers = couriers; }

    @GetMapping
    @Operation(summary = "List courier state, readiness and last known position; requires courier.view")
    List<Courier> list(@AuthenticationPrincipal SessionIdentity caller,
            @RequestParam(defaultValue = "0") long afterId, @RequestParam(defaultValue = "100") int limit) {
        return couriers.list(caller, afterId, limit);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Operation(summary = "Register a courier with Service B; requires courier.create")
    long register(@AuthenticationPrincipal SessionIdentity caller, @RequestBody Registration body) {
        return couriers.add(caller, body.nickname(), body.password());
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Operation(summary = "Stop new assignments and drain accepted work; requires courier.deactivate")
    void drain(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id) { couriers.drain(caller, id); }

    /** Incoming credential, never shown after submission or included in a diagnostic string. */
    record Registration(String nickname, @Schema(accessMode = Schema.AccessMode.WRITE_ONLY, format = "password") String password) {
        @Override public String toString() { return "CourierRegistration"; }
    }
}
