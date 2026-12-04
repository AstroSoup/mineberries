package ru.astrosoup.mineberries.auth.api;

import java.time.Duration;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import ru.astrosoup.mineberries.auth.config.AuthSettings;
import ru.astrosoup.mineberries.auth.model.ChallengeAction;
import ru.astrosoup.mineberries.auth.model.SessionIdentity;
import ru.astrosoup.mineberries.auth.service.AuthProblem;
import ru.astrosoup.mineberries.auth.service.Challenges;
import ru.astrosoup.mineberries.auth.service.Sessions;
import tools.jackson.databind.JsonNode;

import static ru.astrosoup.mineberries.auth.security.AuthCookies.CSRF_COOKIE;
import static ru.astrosoup.mineberries.auth.security.AuthCookies.SESSION_COOKIE;
import static ru.astrosoup.mineberries.auth.security.AuthCookies.cookie;
import static ru.astrosoup.mineberries.auth.security.AuthCookies.setSessionCookie;

/** Exposes CSRF initialization, password sessions, and OTP challenge resources. */
@RestController
@RequestMapping("/auth")
@Tag(name = "Authentication")
class AuthController {
    private final Sessions sessions;
    private final Challenges challenges;
    private final AuthSettings settings;
    private final CookieCsrfTokenRepository csrfTokens;

    AuthController(Sessions sessions, Challenges challenges, AuthSettings settings, CookieCsrfTokenRepository csrfTokens) {
        this.sessions = sessions;
        this.challenges = challenges;
        this.settings = settings;
        this.csrfTokens = csrfTokens;
    }

    @GetMapping("/csrf")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Initialize the same-origin CSRF cookie",
            description = "Echo its value in X-CSRF-Token on writes; no token is returned in a response body.")
    @ApiResponse(responseCode = "204", description = "CSRF cookie available",
            headers = @Header(name = HttpHeaders.SET_COOKIE, description = "Issued when no CSRF cookie exists"))
    void csrf(@Parameter(hidden = true) CsrfToken token) {
        token.getToken(); // Force issuance of the deferred cookie.
    }

    @PostMapping(value = "/session", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Log in with the platform password; no OTP is sent",
            security = @SecurityRequirement(name = "csrf"))
    @ApiResponse(responseCode = "201", description = "Session created", useReturnTypeSchema = true,
            headers = @Header(name = HttpHeaders.SET_COOKIE, description = "Host-only session cookie"))
    @ApiResponse(responseCode = "400", description = "Malformed request")
    @ApiResponse(responseCode = "401", description = "Invalid credentials or unavailable account")
    @ApiResponse(responseCode = "403", description = "Missing or invalid CSRF token")
    Sessions.SessionView login(@RequestBody Login request, HttpServletRequest servletRequest, HttpServletResponse response) {
        var issued = sessions.login(request.nickname(), request.password(), cookie(servletRequest, SESSION_COOKIE));
        setSessionCookie(response, issued.token(), settings.sessionLifetime());
        csrfTokens.saveToken(null, servletRequest, response);
        return issued.view();
    }

    @GetMapping(value = "/session", produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Inspect the current session", security = @SecurityRequirement(name = "session"))
    @ApiResponse(responseCode = "401", description = "No live session")
    Sessions.SessionView session(@AuthenticationPrincipal SessionIdentity identity) {
        return sessions.inspect(identity);
    }

    @DeleteMapping("/session")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Revoke the current session and clear its cookie",
            security = @SecurityRequirement(name = "csrf"))
    @ApiResponse(responseCode = "204", description = "Session cookie cleared")
    @ApiResponse(responseCode = "403", description = "Missing or invalid CSRF token")
    void logout(HttpServletRequest request, HttpServletResponse response) {
        sessions.logout(cookie(request, SESSION_COOKIE));
        clearCookies(request, response);
    }

    @PostMapping(value = "/challenges", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Start an account verification challenge with a two-minute code",
            description = "Registration requires an anonymous browser; other actions require a live session and"
                    + " the relevant self-service permission. CHANGE_NICKNAME proves the current identity first."
                    + " Provide nickname and password for REGISTER, nickname only for CHANGE_NICKNAME,"
                    + " password only for CHANGE_PASSWORD, or neither for DELETE_ACCOUNT."
                    + " DELETE_ACCOUNT is blocked while the account has unresolved obligations.",
            security = @SecurityRequirement(name = "csrf"))
    @ApiResponse(responseCode = "201", description = "Challenge created", useReturnTypeSchema = true,
            headers = @Header(name = HttpHeaders.LOCATION, description = "Challenge resource URI"))
    @ApiResponse(responseCode = "400", description = "Invalid action or change fields")
    @ApiResponse(responseCode = "401", description = "A live session is required for this action")
    @ApiResponse(responseCode = "403", description = "Missing permission or invalid CSRF token")
    @ApiResponse(responseCode = "409", description = "Nickname unavailable, already signed in for registration,"
            + " or unresolved deletion obligations (listed in obligations)")
    @ApiResponse(responseCode = "429", description = "Recipient cooldown",
            headers = @Header(name = HttpHeaders.RETRY_AFTER, schema = @Schema(type = "integer", minimum = "1")))
    Challenges.ChallengeView create(@RequestBody CreateChallenge request, @AuthenticationPrincipal SessionIdentity identity,
                                    HttpServletRequest servletRequest, HttpServletResponse response) {
        var challenge = challenges.create(request.action(), request.nickname(), request.password(), identity,
                cookie(servletRequest, CSRF_COOKIE));
        response.setHeader(HttpHeaders.LOCATION, "/auth/challenges/" + challenge.id());
        return challenge;
    }

    @GetMapping(value = "/challenges/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Inspect your own challenge, including delivery state",
            description = "Requires the originating CSRF cookie for registration or ownership and permission"
                    + " via a live session for other actions. expiresAt is for the current code;"
                    + " challengeExpiresAt is the fixed deadline for the request.")
    @ApiResponse(responseCode = "404", description = "Challenge not found or belongs to another account/browser")
    @ApiResponse(responseCode = "410", description = "Challenge is stale")
    Challenges.ChallengeView challenge(@PathVariable UUID id, @AuthenticationPrincipal SessionIdentity identity,
                                       HttpServletRequest request) {
        return challenges.inspect(id, identity, cookie(request, CSRF_COOKIE));
    }

    @PostMapping(value = "/challenges/{id}/resend", produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Replace the code for the same action and exact change",
            description = "Requires the same access as challenge inspection and resets the attempts for the new code."
                    + " Resending does not extend the challenge deadline; a full two-minute code window must remain.",
            security = @SecurityRequirement(name = "csrf"))
    @ApiResponse(responseCode = "200", description = "Code reissued", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "403", description = "Missing permission or invalid CSRF token")
    @ApiResponse(responseCode = "404", description = "Challenge not found or belongs to another account/browser")
    @ApiResponse(responseCode = "409", description = "Nickname unavailable or unresolved deletion obligations"
            + " (listed in obligations)")
    @ApiResponse(responseCode = "410", description = "Challenge consumed, stale, expired, or too close to expiry to resend")
    @ApiResponse(responseCode = "429", description = "Recipient cooldown",
            headers = @Header(name = HttpHeaders.RETRY_AFTER, schema = @Schema(type = "integer", minimum = "1")))
    Challenges.ChallengeView resend(@PathVariable UUID id, @AuthenticationPrincipal SessionIdentity identity,
                                    HttpServletRequest request) {
        return challenges.resend(id, identity, cookie(request, CSRF_COOKIE));
    }

    @PostMapping(value = "/challenges/{id}/confirm", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Consume a valid code and apply the challenge's stored change",
            description = "Registration starts a session. Account deletion and password changes revoke all sessions."
                    + " Delivery acknowledgement is not required. Deletion obligations are checked again before commit.",
            security = @SecurityRequirement(name = "csrf"))
    @ApiResponse(responseCode = "200", description = "Registration complete; session created",
            content = @Content(schema = @Schema(implementation = Sessions.SessionView.class)),
            headers = @Header(name = HttpHeaders.SET_COOKIE, description = "Host-only session cookie"))
    @ApiResponse(responseCode = "202", description = "Current nickname verified; confirm a new code at the same resource",
            content = @Content(schema = @Schema(implementation = Challenges.ChallengeView.class)))
    @ApiResponse(responseCode = "204", description = "Other account change complete", content = @Content)
    @ApiResponse(responseCode = "400", description = "Invalid request or incorrect code")
    @ApiResponse(responseCode = "403", description = "Missing permission or invalid CSRF token")
    @ApiResponse(responseCode = "404", description = "Challenge not found or belongs to another account/browser")
    @ApiResponse(responseCode = "409", description = "Nickname unavailable or unresolved deletion obligations"
            + " (listed in obligations)")
    @ApiResponse(responseCode = "410", description = "Code or challenge expired, or challenge consumed or stale")
    @ApiResponse(responseCode = "429", description = "Attempt limit reached; request a resend")
    Object confirm(@PathVariable UUID id, @RequestBody Confirm request,
                                 @AuthenticationPrincipal SessionIdentity identity,
                                 HttpServletRequest servletRequest, HttpServletResponse response) {
        if (request.code() == null || !request.code().isString()) throw AuthProblem.invalidRequest();
        var result = challenges.confirm(id, request.code().asString(), identity, cookie(servletRequest, CSRF_COOKIE));
        if (result.next() != null) {
            response.setStatus(HttpStatus.ACCEPTED.value());
            return result.next();
        }
        var issued = result.issued();
        if (issued != null) {
            setSessionCookie(response, issued.token(), settings.sessionLifetime());
            csrfTokens.saveToken(null, servletRequest, response);
            return issued.view();
        }
        // A nickname-only change leaves the session live.
        if (result.action() != ChallengeAction.CHANGE_NICKNAME) {
            clearCookies(servletRequest, response);
        }
        response.setStatus(HttpStatus.NO_CONTENT.value());
        return null;
    }

    private void clearCookies(HttpServletRequest request, HttpServletResponse response) {
        setSessionCookie(response, "", Duration.ZERO);
        csrfTokens.saveToken(null, request, response);
    }

    /** Platform credentials for a password-only login. */
    record Login(@Schema(pattern = "^[A-Za-z0-9_]{3,16}$") String nickname,
                 @Schema(format = "password", accessMode = Schema.AccessMode.WRITE_ONLY) String password) {
        @Override public String toString() { return "LoginRequest"; }
    }

    /** Requested account action and the proposed values, when that action needs them. */
    record CreateChallenge(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) ChallengeAction action,
                           @Schema(pattern = "^[A-Za-z0-9_]{3,16}$") String nickname,
                           @Schema(format = "password", accessMode = Schema.AccessMode.WRITE_ONLY) String password) {
        @Override public String toString() { return "CreateChallengeRequest"; }
    }

    /** Accepts a JSON string so six-digit codes retain leading zeros and numbers are rejected. */
    record Confirm(@Schema(type = "string", pattern = "^[0-9]{6}$", requiredMode = Schema.RequiredMode.REQUIRED,
            accessMode = Schema.AccessMode.WRITE_ONLY) JsonNode code) {
        @Override public String toString() { return "ConfirmChallengeRequest"; }
    }
}
