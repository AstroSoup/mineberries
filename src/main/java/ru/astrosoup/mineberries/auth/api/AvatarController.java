package ru.astrosoup.mineberries.auth.api;

import java.io.IOException;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import ru.astrosoup.mineberries.auth.model.SessionIdentity;
import ru.astrosoup.mineberries.auth.service.AccountAvatar;

/** Exposes read, replace, and remove operations for the signed-in account's picture. */
@RestController
@RequestMapping("/account/avatar")
@Tag(name = "Own account")
class AvatarController {
    private final AccountAvatar avatars;

    AvatarController(AccountAvatar avatars) {
        this.avatars = avatars;
    }

    @GetMapping(produces = {"image/png", "image/jpeg"})
    @Operation(summary = "Read your profile picture", security = @SecurityRequirement(name = "session"))
    @ApiResponse(responseCode = "200", description = "Profile picture", content = {
            @Content(mediaType = "image/png", schema = @Schema(type = "string", format = "binary")),
            @Content(mediaType = "image/jpeg", schema = @Schema(type = "string", format = "binary"))
    })
    @ApiResponse(responseCode = "404", description = "No profile picture")
    ResponseEntity<byte[]> get(@AuthenticationPrincipal SessionIdentity session) {
        var avatar = avatars.get(session);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(avatar.contentType())).body(avatar.content());
    }

    @PutMapping(consumes = {"image/png", "image/jpeg"})
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Replace your profile picture without OTP",
            description = "Send raw PNG or JPEG bytes, at most 2 MiB and 1024 pixels per side.",
            requestBody = @RequestBody(required = true, content = {
                    @Content(mediaType = "image/png", schema = @Schema(type = "string", format = "binary")),
                    @Content(mediaType = "image/jpeg", schema = @Schema(type = "string", format = "binary"))
            }))
    @ApiResponse(responseCode = "400", description = "Malformed image or unsupported dimensions")
    @ApiResponse(responseCode = "413", description = "Image exceeds the size limit")
    @ApiResponse(responseCode = "415", description = "Expected PNG or JPEG")
    void put(@AuthenticationPrincipal SessionIdentity session, HttpServletRequest request) throws IOException {
        var type = MediaType.parseMediaType(request.getContentType());
        avatars.put(session, type.getType() + "/" + type.getSubtype(),
                request.getInputStream().readNBytes(AccountAvatar.MAX_BYTES + 1));
    }

    @DeleteMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Remove your profile picture without OTP")
    void delete(@AuthenticationPrincipal SessionIdentity session) {
        avatars.delete(session);
    }
}
