package ru.astrosoup.mineberries.auth.service;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.regex.Pattern;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.astrosoup.mineberries.auth.config.AuthSettings;
import ru.astrosoup.mineberries.auth.model.SessionIdentity;
import ru.astrosoup.mineberries.auth.persistence.AccountRepository;
import ru.astrosoup.mineberries.auth.persistence.SessionRepository;

/** Handles password-only login, cookie token authentication, and session inspection and revocation. */
@Service
public class Sessions {
    private static final Pattern NICKNAME = Pattern.compile("[A-Za-z0-9_]{3,16}");
    private final AccountRepository accounts;
    private final SessionRepository sessionRows;
    private final AuthSecrets secrets;
    private final AuthSettings settings;
    private final Clock clock;

    Sessions(AccountRepository accounts, SessionRepository sessionRows, AuthSecrets secrets, AuthSettings settings,
             Clock clock) {
        this.accounts = accounts;
        this.sessionRows = sessionRows;
        this.secrets = secrets;
        this.settings = settings;
        this.clock = clock;
    }

    @Transactional
    public Issued login(String nickname, String password, String priorToken) {
        validateNickname(nickname);
        validatePassword(password);
        var account = accounts.loginAccount(nickname);
        if (!secrets.matchesPassword(password, account == null ? null : account.passwordHash())) {
            throw new AuthProblem(HttpStatus.UNAUTHORIZED, "invalid_credentials");
        }
        // Login replaces a browser session, not the user's other devices.
        revoke(priorToken);
        return issue(account.id(), account.nickname(), now());
    }

    Issued issue(long userId, String nickname, Instant now) {
        String token = secrets.newSessionToken();
        Instant expires = now.plus(settings.sessionLifetime()).truncatedTo(ChronoUnit.MICROS);
        sessionRows.insert(userId, secrets.sessionDigest(token), now, expires);
        return new Issued(token, new SessionView(userId, nickname, expires));
    }

    public SessionIdentity authenticate(String token) {
        String digest = secrets.sessionDigest(token);
        return digest == null ? null : sessionRows.authenticate(digest, now());
    }

    @Transactional
    public SessionView inspect(SessionIdentity identity) {
        var account = requireAccount(identity, null, true);
        return new SessionView(account.id(), account.nickname(), sessionRows.expiry(identity.sessionId()));
    }

    @Transactional
    public void logout(String token) {
        revoke(token);
    }

    private void revoke(String token) {
        // Token possession identifies the session to revoke even while the account
        // cannot authenticate (for example during a temporary block).
        var digest = secrets.sessionDigest(token);
        if (digest != null) sessionRows.revoke(digest, now());
    }

    AccountRepository.Account requireAccount(SessionIdentity session, String permission, boolean lock) {
        if (session == null) throw AuthProblem.unauthenticated();
        // Lock the account before validating a session for a write. Re-read after the
        // lock in case an in-flight password change/logout revoked it while we waited.
        var account = accounts.sessionAccount(session, now(), lock);
        if (account == null || lock && accounts.sessionAccount(session, now(), false) == null) {
            throw AuthProblem.unauthenticated();
        }
        if (permission != null && !accounts.permitted(account.id(), permission)) throw AuthProblem.forbidden();
        return account;
    }

    Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    static void validateNickname(String nickname) {
        if (nickname == null || !NICKNAME.matcher(nickname).matches()) throw AuthProblem.invalidRequest();
    }

    static void validatePassword(String password) {
        if (password == null || password.isBlank() || password.length() > 1024) throw AuthProblem.invalidRequest();
    }

    /**
     * Public metadata for the current session, without its token.
     *
     * @param userId session owner's account identifier
     * @param nickname session owner's current nickname
     * @param expiresAt instant at or after which the session no longer authenticates
     */
    public record SessionView(long userId, String nickname, Instant expiresAt) {}

    /**
     * Newly issued credentials passed to the HTTP layer to set the cookie.
     *
     * @param token bearer token for the cookie only, never for JSON responses or logging
     * @param view public session metadata
     */
    public record Issued(String token, SessionView view) {
        @Override public String toString() { return "IssuedSession"; }
    }
}
