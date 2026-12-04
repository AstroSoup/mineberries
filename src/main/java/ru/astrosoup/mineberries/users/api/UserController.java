package ru.astrosoup.mineberries.users.api;

import java.io.IOException;
import java.util.List;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import ru.astrosoup.mineberries.auth.model.SessionIdentity;
import ru.astrosoup.mineberries.auth.service.AccountAvatar;
import ru.astrosoup.mineberries.users.model.UserViews;
import ru.astrosoup.mineberries.users.service.Users;

/** Provides profile, notification, block, and delegated role resources. */
@RestController
@RequestMapping(produces = MediaType.APPLICATION_JSON_VALUE)
@Tag(name = "Users and permissions")
@SecurityRequirement(name = "session")
class UserController {
    private final Users users;

    UserController(Users users) { this.users = users; }

    @GetMapping("/account/profile")
    @Operation(summary = "Read the current user's profile")
    UserViews.Profile profile(@AuthenticationPrincipal SessionIdentity caller) { return users.me(caller); }

    @GetMapping("/account/buyers/{nickname}")
    @Operation(summary = "Find an eligible buyer by exact nickname for an offer; requires order.p2p")
    UserViews.Buyer buyer(@AuthenticationPrincipal SessionIdentity caller, @PathVariable String nickname) {
        return users.buyer(caller, nickname);
    }

    @GetMapping("/account/notifications")
    @Operation(summary = "Read the current user's notifications, newest ID first")
    List<UserViews.Notification> notifications(@AuthenticationPrincipal SessionIdentity caller,
            @RequestParam(defaultValue = "9223372036854775807") long beforeId, @RequestParam(defaultValue = "20") int limit) {
        return users.notifications(caller, beforeId, limit);
    }

    @PutMapping("/account/notifications/{id}/read")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Mark one owned notification as read")
    void read(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id) { users.readNotification(caller, id); }

    @GetMapping("/admin/users")
    @Operation(summary = "Find users by nickname; requires user.view")
    List<UserViews.Profile> list(@AuthenticationPrincipal SessionIdentity caller,
            @RequestParam(defaultValue = "") String nickname, @RequestParam(defaultValue = "0") long afterId,
            @RequestParam(defaultValue = "20") int limit) {
        return users.list(caller, nickname, afterId, limit);
    }

    @GetMapping("/admin/users/{id}")
    @Operation(summary = "Read a selected account; requires user.view")
    UserViews.Profile user(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id) { return users.view(caller, id); }

    @PatchMapping("/admin/users/{id}")
    @Operation(summary = "Change a nickname or reset a password without player OTP; requires user.edit")
    UserViews.Profile edit(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id, @RequestBody Edit body) {
        return users.edit(caller, id, body.nickname(), body.password());
    }

    @PutMapping(value = "/admin/users/{id}/picture", consumes = {"image/png", "image/jpeg"})
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Replace a profile picture; requires user.edit")
    void picture(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id,
                 HttpServletRequest request) throws IOException {
        var type = MediaType.parseMediaType(request.getContentType());
        users.picture(caller, id, type.getType() + "/" + type.getSubtype(),
                request.getInputStream().readNBytes(AccountAvatar.MAX_BYTES + 1));
    }

    @DeleteMapping("/admin/users/{id}/picture")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Remove a profile picture; requires user.edit")
    void removePicture(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id) {
        users.picture(caller, id, null, null);
    }

    @PutMapping("/admin/users/{id}/block")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Block an account with a recorded reason; requires user.block")
    void block(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id, @RequestBody Reason body) {
        users.block(caller, id, body.reason());
    }

    @DeleteMapping("/admin/users/{id}/block")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Lift an active block; requires user.unblock")
    void unblock(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id) { users.unblock(caller, id); }

    @GetMapping("/admin/users/{id}/roles")
    @Operation(summary = "List assigned roles for a user; requires role.view")
    List<UserViews.Role> userRoles(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id) {
        return users.userRoles(caller, id);
    }

    @PutMapping("/admin/users/{id}/roles/{role}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Grant a role; requires role.assign")
    void grant(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id, @PathVariable long role) {
        users.userRole(caller, id, role, true);
    }

    @DeleteMapping("/admin/users/{id}/roles/{role}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Revoke a role; requires role.assign")
    void revoke(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id, @PathVariable long role) {
        users.userRole(caller, id, role, false);
    }

    @GetMapping("/admin/roles")
    @Operation(summary = "List roles and their permissions; requires role.view")
    List<UserViews.Role> roles(@AuthenticationPrincipal SessionIdentity caller) { return users.roles(caller); }

    @GetMapping("/admin/permissions")
    @Operation(summary = "List recognized permissions; requires role.view")
    List<String> permissions(@AuthenticationPrincipal SessionIdentity caller) { return users.permissions(caller); }

    @PostMapping("/admin/roles")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Create a custom role; requires role.manage")
    UserViews.Role create(@AuthenticationPrincipal SessionIdentity caller, @RequestBody RoleRequest role) {
        return users.createRole(caller, role.name(), role.description());
    }

    @PatchMapping("/admin/roles/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Edit a custom role's description; requires role.manage")
    void describe(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id, @RequestBody RoleRequest role) {
        users.updateRole(caller, id, role.description(), false);
    }

    @DeleteMapping("/admin/roles/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Delete a custom role; requires role.manage")
    void delete(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id) {
        users.updateRole(caller, id, null, true);
    }

    @PutMapping("/admin/roles/{id}/permissions/{code}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Grant a permission to a custom role; requires permission.assign")
    void assign(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id, @PathVariable String code) {
        users.rolePermission(caller, id, code, true);
    }

    @DeleteMapping("/admin/roles/{id}/permissions/{code}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Remove a permission from a custom role; requires permission.assign")
    void unassign(@AuthenticationPrincipal SessionIdentity caller, @PathVariable long id, @PathVariable String code) {
        users.rolePermission(caller, id, code, false);
    }

    /** Administrator's requested credential changes; never log this body. */
    record Edit(String nickname, @Schema(accessMode = Schema.AccessMode.WRITE_ONLY, format = "password") String password) {
        @Override public String toString() { return "AdministratorEdit"; }
    }

    /** Account block reason supplied by an authorized administrator. */
    record Reason(String reason) {}

    /** Name and description of a role owned by the access catalog. */
    record RoleRequest(String name, String description) {}
}
