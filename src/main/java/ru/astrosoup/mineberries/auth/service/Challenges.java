package ru.astrosoup.mineberries.auth.service;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import ru.astrosoup.mineberries.auth.config.AuthSettings;
import ru.astrosoup.mineberries.auth.model.ChallengeAction;
import ru.astrosoup.mineberries.auth.model.DeliveryState;
import ru.astrosoup.mineberries.auth.model.SessionIdentity;
import ru.astrosoup.mineberries.auth.persistence.AccountRepository;
import ru.astrosoup.mineberries.auth.persistence.AvatarRepository;
import ru.astrosoup.mineberries.auth.persistence.ChallengeRepository;
import ru.astrosoup.mineberries.auth.persistence.ChallengeRepository.Challenge;
import ru.astrosoup.mineberries.auth.persistence.DeletionObligationsRepository;
import ru.astrosoup.mineberries.auth.persistence.DeliveryRepository;
import ru.astrosoup.mineberries.auth.persistence.DeliveryRepository.Delivery;
import ru.astrosoup.mineberries.auth.persistence.SessionRepository;
import ru.astrosoup.mineberries.messaging.banker.tasks.SendVerificationCode;
import ru.astrosoup.mineberries.messaging.common.TaskManager;
import ru.astrosoup.mineberries.users.persistence.UserStore;

import static ru.astrosoup.mineberries.auth.config.AuthSettings.CODE_LIFETIME;

/**
 * Issues and verifies codes for a fixed account action. Each dispatch is submitted in the
 * challenge transaction, and a valid code is consumed atomically with the account change.
 * Code and challenge expiry are independent of delivery acknowledgement.
 */
@Service
@Slf4j
public class Challenges {
    private static final Pattern CODE = Pattern.compile("[0-9]{6}");

    private final AccountRepository accounts;
    private final AvatarRepository avatars;
    private final ChallengeRepository challengeRows;
    private final DeletionObligationsRepository obligations;
    private final DeliveryRepository deliveries;
    private final SessionRepository sessionRows;
    private final AuthSecrets secrets;
    private final AuthSettings settings;
    private final Sessions sessions;
    private final TaskManager tasks;
    private final UserStore users;

    Challenges(AccountRepository accounts, AvatarRepository avatars, ChallengeRepository challengeRows,
               DeletionObligationsRepository obligations, DeliveryRepository deliveries, SessionRepository sessionRows,
               AuthSecrets secrets, AuthSettings settings, Sessions sessions, TaskManager tasks, UserStore users) {
        this.accounts = accounts;
        this.avatars = avatars;
        this.challengeRows = challengeRows;
        this.obligations = obligations;
        this.deliveries = deliveries;
        this.sessionRows = sessionRows;
        this.secrets = secrets;
        this.settings = settings;
        this.sessions = sessions;
        this.tasks = tasks;
        this.users = users;
    }

    @Transactional
    public ChallengeView create(ChallengeAction action, String nickname, String password, SessionIdentity identity,
                                String browserCookie) {
        if (action == null) throw AuthProblem.invalidRequest();
        Long userId = null;
        Long revision = null;
        byte[] browserHash = null;
        String recipient = nickname;
        String pendingPassword = null;
        String requestedNickname = null;
        if (action == ChallengeAction.REGISTER) {
            if (identity != null) throw new AuthProblem(HttpStatus.CONFLICT, "already_authenticated");
            if (browserCookie == null) throw AuthProblem.forbidden();
            Sessions.validateNickname(nickname);
            Sessions.validatePassword(password);
            browserHash = secrets.browserDigest(browserCookie);
            pendingPassword = secrets.passwordHash(password);
        } else {
            var account = sessions.requireAccount(identity, action.permission(), true);
            userId = account.id();
            revision = account.revision();
            recipient = account.nickname();
            switch (action) {
                case CHANGE_NICKNAME -> {
                    if (password != null) throw AuthProblem.invalidRequest();
                    Sessions.validateNickname(nickname);
                    if (account.nickname().equals(nickname)) throw AuthProblem.invalidRequest();
                    // The current game identity authorizes the change before any new-identity code is sent.
                    requestedNickname = nickname;
                }
                case CHANGE_PASSWORD -> {
                    if (nickname != null) throw AuthProblem.invalidRequest();
                    Sessions.validatePassword(password);
                    pendingPassword = secrets.passwordHash(password);
                }
                case DELETE_ACCOUNT -> {
                    if (nickname != null || password != null) throw AuthProblem.invalidRequest();
                }
                default -> throw AuthProblem.invalidRequest();
            }
        }
        var now = lockRecipient(recipient);
        var lifetime = settings.challengeLifetime();
        if (requestedNickname != null && !recipient.equalsIgnoreCase(requestedNickname)
                && lifetime.compareTo(CODE_LIFETIME.multipliedBy(2).plus(settings.resendCooldown())) < 0) {
            lifetime = CODE_LIFETIME.multipliedBy(2).plus(settings.resendCooldown());
        }
        var deadline = now.plus(lifetime).truncatedTo(ChronoUnit.MICROS);
        var challenge = new Challenge(UUID.randomUUID(), action, userId, revision, browserHash, recipient,
                pendingPassword, deadline, null, null, requestedNickname, false);
        return dispatch(challenge, null, now);
    }

    @Transactional(readOnly = true)
    public ChallengeView inspect(UUID id, SessionIdentity identity, String browserCookie) {
        var challenge = authorize(id, identity, browserCookie, false);
        var delivery = deliveries.current(id);
        var lastSent = deliveries.lastSent(normalized(challenge.recipient()));
        return view(challenge, delivery, sessions.now(), lastSent == null ? delivery.issuedAt() : lastSent);
    }

    @Transactional
    public ChallengeView resend(UUID id, SessionIdentity identity, String browserCookie) {
        var challenge = authorize(id, identity, browserCookie, true);
        requireOpen(challenge, sessions.now());
        var delivery = deliveries.current(id);
        return dispatch(challenge, delivery, lockRecipient(challenge.recipient()));
    }

    @Transactional(noRollbackFor = AuthProblem.IncorrectCode.class)
    public Confirmation confirm(UUID id, String code, SessionIdentity identity, String browserCookie) {
        if (code == null || !CODE.matcher(code).matches()) throw AuthProblem.invalidRequest();
        var challenge = authorize(id, identity, browserCookie, true);
        requireOpen(challenge, sessions.now());
        var delivery = deliveries.current(id);
        if (!sessions.now().isBefore(delivery.expiresAt())) {
            throw new AuthProblem(HttpStatus.GONE, "code_expired");
        }
        if (delivery.attempts() >= settings.attemptLimit()) {
            throw new AuthProblem(HttpStatus.TOO_MANY_REQUESTS, "attempt_limit_reached");
        }
        if (!AuthSecrets.sameDigest(delivery.codeHash(), secrets.codeDigest(id, code))) {
            deliveries.recordAttempt(delivery.taskId());
            throw new AuthProblem.IncorrectCode();
        }

        if (claimsNickname(challenge.action())) {
            lockRecipient(nicknameToClaim(challenge));
            checkAvailableNickname(challenge);
        }
        checkDeletionObligations(challenge);
        // A lock wait must not carry a previously valid code past its deadline.
        var now = sessions.now();
        requireOpen(challenge, now);
        if (!now.isBefore(delivery.expiresAt())) throw new AuthProblem(HttpStatus.GONE, "code_expired");
        if (challenge.action() == ChallengeAction.CHANGE_NICKNAME && !challenge.newNicknameProof()
                && !challenge.recipient().equalsIgnoreCase(challenge.requestedNickname())) {
            var next = dispatch(challengeRows.startNewNicknameProof(id), delivery, now);
            logEarlyConfirmation(id, delivery);
            return new Confirmation(challenge.action(), null, next);
        }
        Sessions.Issued issued = null;
        switch (challenge.action()) {
            case REGISTER -> {
                var userId = accounts.register(challenge.recipient(), challenge.pendingPassword());
                if (userId == null) throw nicknameTaken();
                issued = sessions.issue(userId, challenge.recipient(), now);
            }
            case CHANGE_NICKNAME -> {
                accounts.changeNickname(challenge.userId(), challenge.requestedNickname());
                users.notify(challenge.userId(), "SYSTEM", "You updated your nickname");
            }
            case CHANGE_PASSWORD -> {
                accounts.changePassword(challenge.userId(), challenge.pendingPassword());
                sessionRows.revokeAll(challenge.userId(), now);
                users.notify(challenge.userId(), "SYSTEM", "You updated your platform password");
            }
            case DELETE_ACCOUNT -> {
                accounts.markDeleted(challenge.userId(), now);
                avatars.delete(challenge.userId());
                sessionRows.revokeAll(challenge.userId(), now);
            }
        }
        challengeRows.consume(id, now);
        if (challenge.userId() != null) challengeRows.forgetPendingPasswords(challenge.userId());
        deliveries.forgetCode(delivery.taskId());
        logEarlyConfirmation(id, delivery);
        return new Confirmation(challenge.action(), issued, null);
    }

    private void logEarlyConfirmation(UUID id, Delivery delivery) {
        if (delivery.state() != DeliveryState.DELIVERED) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() {
                    log.info("Challenge {} confirmed without recorded delivery acknowledgement for task {}",
                            id, delivery.taskId());
                }
            });
        }
    }

    private Challenge authorize(UUID id, SessionIdentity identity, String browserCookie, boolean lock) {
        var challenge = challengeRows.find(id);
        if (challenge == null) throw AuthProblem.notFound();
        if (challenge.action() == ChallengeAction.REGISTER) {
            if (identity != null
                    || !AuthSecrets.sameDigest(challenge.browserHash(), secrets.browserDigest(browserCookie))) {
                throw AuthProblem.notFound();
            }
        } else {
            if (identity == null || identity.userId() != challenge.userId()) throw AuthProblem.notFound();
            var account = sessions.requireAccount(identity, challenge.action().permission(), lock);
            if (lock) challenge = challengeRows.lock(id);
            if (!Objects.equals(account.revision(), challenge.revision()) && challenge.usedAt() == null) {
                throw new AuthProblem(HttpStatus.GONE, "challenge_stale");
            }
            if (challenge.action() == ChallengeAction.CHANGE_NICKNAME && challenge.requestedNickname() == null
                    && challenge.usedAt() == null) throw new AuthProblem(HttpStatus.GONE, "challenge_stale");
            return challenge;
        }
        return lock ? challengeRows.lock(id) : challenge;
    }

    /** Caller holds the recipient lock and, for self-service, the owner's account lock. */
    private ChallengeView dispatch(Challenge challenge, Delivery previous, Instant now) {
        var recipient = normalized(challenge.recipient());
        requireOpen(challenge, now);
        var codeExpiresAt = now.plus(CODE_LIFETIME);
        if (codeExpiresAt.isAfter(challenge.expiresAt())) {
            throw new AuthProblem(HttpStatus.GONE, "challenge_resend_window_closed");
        }
        if (claimsNickname(challenge.action())) checkAvailableNickname(challenge);
        checkDeletionObligations(challenge);
        var lastSent = deliveries.lastSent(recipient);
        if (lastSent != null && now.isBefore(lastSent.plus(settings.resendCooldown()))) {
            var remaining = Duration.between(now, lastSent.plus(settings.resendCooldown()));
            throw new AuthProblem(HttpStatus.TOO_MANY_REQUESTS, "resend_cooldown",
                    remaining.toSeconds() + (remaining.getNano() == 0 ? 0 : 1));
        }
        String code;
        byte[] digest;
        do {
            code = secrets.newCode();
            digest = secrets.codeDigest(challenge.id(), code);
        } while (previous != null && AuthSecrets.sameDigest(previous.codeHash(), digest));
        if (previous == null) challengeRows.insert(challenge, now);
        var task = tasks.submit(new SendVerificationCode(UUID.randomUUID(), challenge.recipient(), code,
                codeExpiresAt));
        deliveries.insert(challenge.id(), task.id(), recipient, digest, now, task.expiresAt());
        if (previous != null) deliveries.forgetCode(previous.taskId());
        return view(challenge, new Delivery(task.id(), digest, 0, DeliveryState.PENDING, now, task.expiresAt()), now, now);
    }

    private ChallengeView view(Challenge challenge, Delivery delivery, Instant now, Instant lastSent) {
        var status = challenge.usedAt() != null ? Status.CONSUMED
                : expired(challenge, now) ? Status.CHALLENGE_EXPIRED
                : !now.isBefore(delivery.expiresAt()) ? Status.EXPIRED
                : delivery.attempts() >= settings.attemptLimit() ? Status.ATTEMPTS_EXHAUSTED : Status.OPEN;
        var step = challenge.action() != ChallengeAction.CHANGE_NICKNAME ? Proof.SINGLE
                : challenge.newNicknameProof() ? Proof.NEW_NICKNAME : Proof.CURRENT_NICKNAME;
        return new ChallengeView(challenge.id(), challenge.action(), delivery.expiresAt(), challenge.expiresAt(),
                lastSent.plus(settings.resendCooldown()), status, delivery.state(), step);
    }

    private Instant lockRecipient(String nickname) {
        challengeRows.lockRecipient(normalized(nickname));
        return sessions.now();
    }

    private void checkAvailableNickname(Challenge challenge) {
        if (accounts.nicknameTaken(nicknameToClaim(challenge), challenge.userId())) throw nicknameTaken();
    }

    private static String nicknameToClaim(Challenge challenge) {
        return challenge.requestedNickname() == null ? challenge.recipient() : challenge.requestedNickname();
    }

    private void checkDeletionObligations(Challenge challenge) {
        if (challenge.action() != ChallengeAction.DELETE_ACCOUNT) return;
        // The authorized account is locked. Marketplace writers must take that same lock
        // and recheck the account is active before creating or reopening an obligation.
        var unresolved = obligations.unresolvedFor(challenge.userId());
        if (!unresolved.isEmpty()) throw new AuthProblem.UnresolvedObligations(unresolved);
    }

    private static boolean claimsNickname(ChallengeAction action) {
        return action == ChallengeAction.REGISTER || action == ChallengeAction.CHANGE_NICKNAME;
    }

    private static String normalized(String nickname) {
        return nickname.toLowerCase(Locale.ROOT);
    }

    private static AuthProblem nicknameTaken() {
        return new AuthProblem(HttpStatus.CONFLICT, "nickname_unavailable");
    }

    private static void requireOpen(Challenge challenge, Instant now) {
        if (challenge.usedAt() != null) throw new AuthProblem(HttpStatus.GONE, "challenge_consumed");
        if (expired(challenge, now)) throw new AuthProblem(HttpStatus.GONE, "challenge_expired");
    }

    private static boolean expired(Challenge challenge, Instant now) {
        return challenge.secretsClearedAt() != null || !now.isBefore(challenge.expiresAt());
    }

    /**
     * Verification status of the challenge. {@code EXPIRED} means the current code expired;
     * {@code CHALLENGE_EXPIRED} means the saved request itself can no longer be resumed.
     */
    public enum Status { OPEN, EXPIRED, CHALLENGE_EXPIRED, ATTEMPTS_EXHAUSTED, CONSUMED }

    /** Which Minecraft identity is proving the current step of the action. */
    public enum Proof { SINGLE, CURRENT_NICKNAME, NEW_NICKNAME }

    /**
     * Public challenge state without the OTP, verifier, or proposed credentials.
     *
     * @param id challenge identifier
     * @param action saved account action
     * @param expiresAt deadline for entering the current code
     * @param challengeExpiresAt fixed deadline for the saved request
     * @param resendAvailableAt time the recipient cooldown ends, subject to challenge expiry
     * @param status current verification status
     * @param deliveryStatus state of the latest banker dispatch
     * @param proof current identity verification step
     */
    public record ChallengeView(UUID id, ChallengeAction action, Instant expiresAt, Instant challengeExpiresAt,
                                Instant resendAvailableAt, Status status, DeliveryState deliveryStatus, Proof proof) {}

    /**
     * Result of consuming a challenge and applying its saved change.
     *
     * @param action account operation that was applied
     * @param issued session created by registration, or {@code null} for other actions
     * @param next next proof for a rename, or {@code null} when the change is complete
     */
    public record Confirmation(ChallengeAction action, Sessions.Issued issued, ChallengeView next) {}
}
