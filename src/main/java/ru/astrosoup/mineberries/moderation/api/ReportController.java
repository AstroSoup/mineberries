package ru.astrosoup.mineberries.moderation.api;

import java.time.Instant;
import java.util.List;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import ru.astrosoup.mineberries.auth.model.SessionIdentity;
import ru.astrosoup.mineberries.moderation.model.ModerationViews.*;
import ru.astrosoup.mineberries.moderation.service.Reports;

/** Administrative reports and durable notifications over REST. */
@RestController
@RequestMapping("/admin")
@Tag(name = "Operations")
@SecurityRequirement(name = "session")
class ReportController {
    private static final String TOP = "9223372036854775807";
    private final Reports reports;

    ReportController(Reports reports) { this.reports = reports; }

    @GetMapping("/incidents")
    @Operation(summary = "Page incident records in [from,to); requires incident.view")
    List<Incident> incidents(@AuthenticationPrincipal SessionIdentity caller, @RequestParam Instant from, @RequestParam Instant to,
            @RequestParam(defaultValue = TOP) long beforeId, @RequestParam(defaultValue = "20") int limit,
            @RequestParam(defaultValue = "false") boolean open) { return reports.incidents(caller, from, to, beforeId, limit, open); }

    @PutMapping("/incidents/{id}/resolution")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Record an incident review; does not execute a transfer or change custody")
    void close(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id, @RequestBody Resolution body) {
        reports.resolve(caller, id, body.reason());
    }

    @GetMapping("/logs")
    @Operation(summary = "Page audit entries in [from,to); requires logs.view")
    List<Audit> logs(@AuthenticationPrincipal SessionIdentity caller, @RequestParam Instant from, @RequestParam Instant to,
            @RequestParam(required = false) Long orderId, @RequestParam(defaultValue = TOP) long beforeId,
            @RequestParam(defaultValue = "20") int limit) { return reports.logs(caller, from, to, beforeId, limit, orderId); }

    @GetMapping("/notifications")
    @Operation(summary = "Page the caller's administrative notifications")
    List<Notice> inbox(@AuthenticationPrincipal SessionIdentity caller, @RequestParam(defaultValue = TOP) long beforeId,
            @RequestParam(defaultValue = "20") int limit) { return reports.inbox(caller, beforeId, limit); }

    @PutMapping("/notifications/{id}/read")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Mark one owned administrative notification as read")
    void mark(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id) { reports.markRead(caller, id); }

    /** Reason for marking an operational exception reviewed. */
    record Resolution(String reason) {}
}
