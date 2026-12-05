package ru.astrosoup.mineberries.moderation.api;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.List;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import ru.astrosoup.mineberries.auth.model.SessionIdentity;
import ru.astrosoup.mineberries.auth.service.AccountAvatar;
import ru.astrosoup.mineberries.moderation.model.ModerationViews.*;
import ru.astrosoup.mineberries.moderation.service.Disputes;
import ru.astrosoup.mineberries.support.web.ApiProblem;

/** Player claims and administrator adjudication over privately scoped case resources. */
@RestController
@Tag(name = "Disputes")
@SecurityRequirement(name = "session")
class ModerationController {
    private static final String TOP = "9223372036854775807";
    private final Disputes disputes;

    ModerationController(Disputes disputes) { this.disputes = disputes; }

    @PostMapping("/orders/{order}/disputes")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Open a claim about a delivery you participate in")
    Dispute open(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long order, @RequestBody Open body) {
        return disputes.open(caller, order, body.type(), body.description());
    }

    @GetMapping("/orders/{order}/disputes")
    @Operation(summary = "List claims and system cases for a participating order")
    List<Dispute> own(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long order,
            @RequestParam(defaultValue = TOP) long beforeId, @RequestParam(defaultValue = "20") int limit) {
        return disputes.list(caller, order, null, beforeId, limit, false);
    }

    @GetMapping("/admin/disputes")
    @Operation(summary = "List administrative cases by state and optional order; requires dispute.view_all")
    List<Dispute> all(@AuthenticationPrincipal SessionIdentity caller, @RequestParam(required = false) Long order,
            @RequestParam(required = false) Status status, @RequestParam(defaultValue = TOP) long beforeId,
            @RequestParam(defaultValue = "20") int limit) {
        return disputes.list(caller, order, status, beforeId, limit, true);
    }

    @GetMapping("/disputes/{id}")
    @Operation(summary = "Read a case as a participant or an authorized administrator")
    Dispute read(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id) { return disputes.read(caller, id); }

    @PutMapping("/admin/disputes/{id}/assignment")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Take an unassigned case; requires dispute.take")
    void take(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id) { disputes.take(caller, id); }

    @PostMapping("/admin/disputes/{id}/decision")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Resolve or reject an assigned case, optionally authorizing a compensation")
    void decide(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id, @RequestBody Decision body) {
        if (body.approved() == null) throw ApiProblem.invalid();
        disputes.decide(caller, id, body.approved(), body.reason(), body.recipientId(), body.amount());
    }

    @PutMapping("/admin/orders/{id}/loss-compensation")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Authorize one compensation directly from a verified full-loss order")
    void compensateLoss(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id, @RequestBody Award body) {
        disputes.compensateLoss(caller, id, body.recipientId(), body.amount(), body.reason());
    }

    @GetMapping("/disputes/{id}/evidence")
    @Operation(summary = "List private screenshot metadata")
    List<Evidence> evidence(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id) { return disputes.evidence(caller, id); }

    @PostMapping(value = "/disputes/{id}/evidence", consumes = {"image/png", "image/jpeg"})
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Attach a normalized screenshot to a case you opened")
    long upload(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id, HttpServletRequest request) throws IOException {
        var type = MediaType.parseMediaType(request.getContentType());
        return disputes.attach(caller, id, type.getType() + "/" + type.getSubtype(),
                request.getInputStream().readNBytes(AccountAvatar.MAX_BYTES + 1));
    }

    @GetMapping(value = "/disputes/{id}/evidence/{file}", produces = {"image/png", "image/jpeg"})
    @Operation(summary = "Read a privately scoped screenshot; never cached")
    ResponseEntity<byte[]> image(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id, @PathVariable long file) {
        var image = disputes.image(caller, id, file);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.parseMediaType(image.contentType()))
                .header("X-Content-Type-Options", "nosniff").body(image.content());
    }

    /** Player-provided claim and supporting description. */
    record Open(Claim type, String description) {}
    /** Reasoned decision by the assigned operator; an award must be explicit. */
    record Decision(Boolean approved, String reason, Long recipientId, BigDecimal amount) {}
    record Award(long recipientId, BigDecimal amount, String reason) {}
}
