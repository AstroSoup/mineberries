package ru.astrosoup.mineberries.warehouse.api;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.List;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import ru.astrosoup.mineberries.auth.model.SessionIdentity;
import ru.astrosoup.mineberries.auth.service.AccountAvatar;
import ru.astrosoup.mineberries.support.web.ApiProblem;
import ru.astrosoup.mineberries.warehouse.model.WarehouseViews.*;
import ru.astrosoup.mineberries.warehouse.service.Catalog;

/** Publishes catalog cards and enforces a separate permission for each kind of catalog mutation. */
@RestController
@Tag(name = "Catalog")
class CatalogController {
    private final Catalog catalog;

    CatalogController(Catalog catalog) { this.catalog = catalog; }

    @GetMapping("/catalog/items")
    @Operation(summary = "Browse active sellable catalog cards (name search, category tree, name or price sort)")
    List<PublicItem> items(@RequestParam(defaultValue = "") String query, @RequestParam(defaultValue = "0") long category,
            @RequestParam(defaultValue = "name") String sort, @RequestParam(defaultValue = "0") int offset,
            @RequestParam(defaultValue = "20") int limit) {
        return catalog.browse(query, category, sort, offset, limit);
    }

    @GetMapping("/catalog/items/{id}")
    @Operation(summary = "Read an active catalog card")
    PublicItem item(@PathVariable long id) { return catalog.card(id).publicView(); }

    @GetMapping("/catalog/categories")
    @Operation(summary = "Read the category tree")
    List<Category> categories() { return catalog.categories(); }

    @GetMapping(value = "/catalog/items/{id}/image", produces = {"image/png", "image/jpeg"})
    @Operation(summary = "Read the normalized image for an active catalog card")
    ResponseEntity<byte[]> image(@PathVariable long id) {
        var image = catalog.image(id);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(image.contentType()))
                .header("X-Content-Type-Options", "nosniff").body(image.content());
    }

    @PostMapping("/admin/catalog/categories")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Create a category; requires category.manage", security = @SecurityRequirement(name = "session"))
    long addCategory(@AuthenticationPrincipal SessionIdentity caller, @RequestBody CategoryRequest body) {
        return catalog.addCategory(caller, body.name(), body.parentId());
    }

    @PatchMapping("/admin/catalog/categories/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Rename a category; requires category.manage", security = @SecurityRequirement(name = "session"))
    void renameCategory(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id, @RequestBody CategoryRequest body) {
        catalog.editCategory(caller, id, body.name(), false);
    }

    @DeleteMapping("/admin/catalog/categories/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Delete an unused leaf category; requires category.manage", security = @SecurityRequirement(name = "session"))
    void deleteCategory(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id) {
        catalog.editCategory(caller, id, null, true);
    }

    @PostMapping("/admin/catalog/items")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Create a catalog card; requires item.create", security = @SecurityRequirement(name = "session"))
    Item add(@AuthenticationPrincipal SessionIdentity caller, @RequestBody CreateItem body) {
        return catalog.add(caller, body.categoryId(), body.name(), body.material(), body.sellPrice(), body.buyoutPrice(), body.stackSize());
    }

    @PatchMapping("/admin/catalog/items/{id}")
    @Operation(summary = "Edit a card; price edits also require item.price.edit", security = @SecurityRequirement(name = "session"))
    Item edit(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id, @RequestBody EditItem body) {
        return catalog.edit(caller, id, body.categoryId(), body.name(), body.sellPrice(), body.buyoutPrice());
    }

    @PutMapping("/admin/catalog/items/{id}/active")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Change card visibility; requires item.deactivate", security = @SecurityRequirement(name = "session"))
    void active(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id, @RequestBody Visibility body) {
        if (body.active() == null) throw ApiProblem.invalid();
        catalog.active(caller, id, body.active());
    }

    @PutMapping(value = "/admin/catalog/items/{id}/image", consumes = {"image/png", "image/jpeg"})
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Replace a catalog image; requires item.edit", security = @SecurityRequirement(name = "session"))
    void upload(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id, HttpServletRequest request) throws IOException {
        var type = MediaType.parseMediaType(request.getContentType());
        catalog.image(caller, id, type.getType() + "/" + type.getSubtype(),
                request.getInputStream().readNBytes(AccountAvatar.MAX_BYTES + 1));
    }

    @DeleteMapping("/admin/catalog/items/{id}/image")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Remove a catalog image; requires item.edit", security = @SecurityRequirement(name = "session"))
    void deleteImage(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id) { catalog.image(caller, id, null, null); }

    /** The name is unique within its parent on creation. */
    record CategoryRequest(String name, Long parentId) {}
    /** Fields required for a new material. */
    record CreateItem(long categoryId, String name, String material, BigDecimal sellPrice, BigDecimal buyoutPrice, int stackSize) {}
    /** Catalog metadata; omitted prices remain unchanged. */
    record EditItem(long categoryId, String name, BigDecimal sellPrice, BigDecimal buyoutPrice) {}
    /** Visibility change without deleting historical references. */
    record Visibility(Boolean active) {}
}
