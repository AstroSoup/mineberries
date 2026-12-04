package ru.astrosoup.mineberries.warehouse.api;

import java.util.List;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import ru.astrosoup.mineberries.auth.model.SessionIdentity;
import ru.astrosoup.mineberries.messaging.common.domain.WorldPoint;
import ru.astrosoup.mineberries.support.web.ApiProblem;
import ru.astrosoup.mineberries.warehouse.model.WarehouseViews.*;
import ru.astrosoup.mineberries.warehouse.service.Warehouses;

/** Protected warehouse management, ledger corrections, and physical inventory reports. */
@RestController
@RequestMapping("/admin/warehouses")
@Tag(name = "Warehouses")
@SecurityRequirement(name = "session")
class WarehouseController {
    private final Warehouses warehouses;

    WarehouseController(Warehouses warehouses) { this.warehouses = warehouses; }

    @GetMapping
    @Operation(summary = "List warehouse sites and used stack slots; requires warehouse.view")
    List<Site> list(@AuthenticationPrincipal SessionIdentity caller) { return warehouses.list(caller); }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Register a warehouse; requires warehouse.manage")
    Site create(@AuthenticationPrincipal SessionIdentity caller, @RequestBody Create body) {
        return warehouses.create(caller, body.name(), body.point(), body.capacity());
    }

    @PutMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Change capacity or availability of a site; requires warehouse.manage")
    void update(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id, @RequestBody Change body) {
        if (body.active() == null) throw ApiProblem.invalid();
        warehouses.update(caller, id, body.name(), body.capacity(), body.active());
    }

    @GetMapping("/{id}/stock")
    @Operation(summary = "Inspect accounting stock and reservations; requires stock.view")
    List<Stock> stock(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id) { return warehouses.stock(caller, id); }

    @PutMapping("/{id}/stock/{item}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Correct a counted stock balance with a reason; requires stock.edit")
    void adjust(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id, @PathVariable long item,
                @RequestBody Correction body) {
        if (body.quantity() == null) throw ApiProblem.invalid();
        warehouses.adjust(caller, id, item, body.quantity(), body.reason());
    }

    @PutMapping("/{id}/quarantine")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Record physically counted quarantine slots; does not increase sellable stock")
    void quarantine(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id, @RequestBody Quarantine body) {
        warehouses.adjustQuarantine(caller, id, body.slots(), body.reason());
    }

    @GetMapping("/{id}/inventory")
    @Operation(summary = "List recent inventory checks and observed reports; requires inventory.view")
    List<Inventory> inventory(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id,
            @RequestParam(defaultValue = "20") int limit) { return warehouses.inventories(caller, id, limit); }

    @GetMapping("/{id}/inventory/{check}/discrepancies")
    @Operation(summary = "Inspect accounting differences for a check at this warehouse; requires inventory.view")
    List<Discrepancy> differences(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id, @PathVariable long check,
            @RequestParam(defaultValue = "0") int offset, @RequestParam(defaultValue = "20") int limit) {
        return warehouses.inventoryDifferences(caller, id, check, offset, limit);
    }

    @PostMapping("/{id}/inventory")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Operation(summary = "Request or reuse a physical inventory check; requires inventory.run")
    long start(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id) { return warehouses.inventory(caller, id); }

    /** Physical warehouse identity and total storage capacity in stack slots. */
    record Create(String name, WorldPoint point, int capacity) {}
    /** Warehouse metadata; coordinates cannot be changed while reusing the site identity. */
    record Change(String name, int capacity, Boolean active) {}
    /** Absolute correction, not an increment that could be replayed. */
    record Correction(Integer quantity, String reason) {}

    /** Absolute quarantine space measured by an authorized operator. */
    record Quarantine(Long slots, String reason) {}
}
