package ru.astrosoup.mineberries.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.reset;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import ru.astrosoup.mineberries.auth.persistence.DeliveryRepository;
import ru.astrosoup.mineberries.auth.security.AuthCookies;
import ru.astrosoup.mineberries.auth.service.ChallengeCleanup;
import ru.astrosoup.mineberries.auth.service.VerificationDelivery;
import ru.astrosoup.mineberries.messaging.common.TaskManager;
import ru.astrosoup.mineberries.messaging.common.broker.MessageSender;
import ru.astrosoup.mineberries.messaging.common.codec.TaskCodec;
import ru.astrosoup.mineberries.messaging.support.InMemoryBroker;
import ru.astrosoup.mineberries.messaging.tasks.TaskRepository;

/** Verifies auth REST flows, authorization, and durable banker delivery handling with the default settings. */
class AuthIntegrationTest extends AbstractAuthIntegrationTest {
    @Autowired TaskRepository taskRows;
    @Autowired TaskCodec codec;
    @Autowired MessageSender sender;
    @Autowired PlatformTransactionManager transactions;
    @Autowired ChallengeCleanup cleanup;
    @MockitoSpyBean DeliveryRepository deliveries;

    @DynamicPropertySource
    static void isolateDefaults(DynamicPropertyRegistry registry) {
        isolateInfrastructure(registry, "auth_integration");
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void confirmsLeadingZeroBeforeAckExactlyOnceWithoutLoggingSecrets(CapturedOutput output) throws Exception {
        String nick = nickname();
        var anonymous = browser();
        doReturn("012345").when(secrets).newCode();
        UUID id = create(anonymous, Map.of("action", "REGISTER", "nickname", nick, "password", PASSWORD));
        var delivery = delivery(id, nick, START.plusSeconds(120));
        assertThat(delivery.code()).isEqualTo("012345");
        anonymous.read(get("/auth/challenges/{id}", id)).andExpect(jsonPath("$.deliveryStatus").value("PENDING"));
        anonymous.write(post("/auth/challenges/{id}/confirm", id).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":12345}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("invalid_request"));
        confirm(anonymous, id, "12345")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("invalid_request"));

        var signedIn = new Browser(); // Keep the original anonymous cookies for the replay checks.
        String sessionToken = signedIn.captureSession(confirm(anonymous, id, delivery.code()).andExpect(status().isOk())
                .andExpect(jsonPath("$.nickname").value(nick))
                .andExpect(jsonPath("$.expiresAt").value(START.plus(Duration.ofHours(24)).toString()))
                .andExpect(jsonPath("$.token").doesNotExist()));
        assertThat(passwordHash(nick)).startsWith("{pbkdf2-v58}").doesNotContain(PASSWORD);
        assertConsumed(anonymous, id, delivery);
        assertThat(accounts(nick)).isOne();
        assertThat(sessions(nick)).isOne();
        assertThat(usedAt(id).toInstant()).isEqualTo(START);
        anonymous.read(get("/auth/challenges/{id}", id)).andExpect(jsonPath("$.deliveryStatus").value("PENDING"));

        clock.advance(Duration.ofMinutes(3)); // Delivery was on time; its acknowledgement arrives after expiry.
        complete(delivery, nick, START.plusSeconds(2));
        await().atMost(WAIT).until(() -> deliveryState(delivery.task()).equals("DELIVERED") && processed(delivery.task()));
        assertConsumed(anonymous, id, delivery);
        assertThat(accounts(nick)).isOne();
        assertThat(sessions(nick)).isOne();
        assertThat(usedAt(id).toInstant()).isEqualTo(START);
        signedIn.read(get("/auth/session")).andExpect(status().isOk()).andExpect(jsonPath("$.nickname").value(nick));
        String diagnostic = "Challenge " + id + " confirmed without recorded delivery acknowledgement for task "
                + delivery.task();
        assertThat(output.getAll().lines().filter(line -> line.contains("without recorded delivery acknowledgement")))
                .singleElement().asString().endsWith(diagnostic);
        assertThat(output.getAll()).doesNotContain(PASSWORD, delivery.code(), sessionToken, anonymous.csrfToken(), nick);
    }

    @Test
    void ordinaryPasswordLoginEnqueuesNoBankerTaskAndLogoutRevokesOnlyThatSession() throws Exception {
        String nick = nickname();
        var browser = register(nick);
        var another = browser();
        var workBeforeLogin = bankerWork();
        var loginToken = another.captureSession(login(another, nick.toUpperCase(Locale.ROOT), PASSWORD)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.expiresAt").value(START.plus(Duration.ofHours(24)).toString()))
                .andExpect(jsonPath("$.token").doesNotExist()));
        assertThat(bankerWork()).isEqualTo(workBeforeLogin);
        assertThat(sessions(nick)).isEqualTo(2);
        assertThat(jdbc.sql("SELECT token_hash FROM session JOIN app_user USING (user_id) WHERE nickname = ?")
                .param(nick).query(String.class).list()).contains(sha256(loginToken)).doesNotContain(loginToken);

        browser.read(delete("/auth/session")).andExpect(status().isForbidden()); // No CSRF header.
        browser.read(get("/auth/session")).andExpect(status().isOk());
        browser.refreshCsrf();
        browser.write(delete("/auth/session")).andExpect(status().isNoContent())
                .andExpect(cookie().maxAge(AuthCookies.SESSION_COOKIE, 0));
        browser.read(get("/auth/session")).andExpect(status().isUnauthorized()); // Replay old cookie.
        assertThat(revoked(browser)).isTrue();
        another.read(get("/auth/session")).andExpect(status().isOk()).andExpect(jsonPath("$.nickname").value(nick));
        assertThat(revoked(another)).isFalse();
    }

    @Test
    void sessionExpiresAtItsDeadlineWithoutBeingRevoked() throws Exception {
        var another = register(nickname());
        var microsecond = Duration.ofNanos(1_000);
        clock.advance(Duration.ofHours(24).minus(microsecond));
        another.read(get("/auth/session")).andExpect(status().isOk());
        clock.advance(microsecond);
        another.read(get("/auth/session")).andExpect(status().isUnauthorized());
        assertThat(revoked(another)).isFalse();
    }

    @Test
    void resendIsRecipientLimitedBrowserBoundAndDoesNotInheritTheOldAcknowledgement() throws Exception {
        String nick = nickname();
        var owner = browser();
        var other = browser();
        doReturn("000001", "000002", "000003").when(secrets).newCode();
        UUID id = create(owner, Map.of("action", "REGISTER", "nickname", nick, "password", PASSWORD));
        var initial = delivery(id, nick, START.plusSeconds(120));
        other.read(get("/auth/challenges/{id}", id)).andExpect(status().isNotFound());
        confirm(other, id, initial.code()).andExpect(status().isNotFound());
        other.write(post("/auth/challenges/{id}/resend", id)).andExpect(status().isNotFound());
        owner.write(post("/auth/challenges/{id}/resend", id)).andExpect(status().isTooManyRequests())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "30"));
        other.write(post("/auth/challenges").contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(
                        Map.of("action", "REGISTER", "nickname", nick.toUpperCase(Locale.ROOT), "password", NEW_PASSWORD))))
                .andExpect(status().isTooManyRequests());
        for (int i = 0; i < 5; i++) {
            confirm(owner, id, "999999").andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("incorrect_code"));
        }
        confirm(owner, id, initial.code()).andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("attempt_limit_reached"));
        owner.read(get("/auth/challenges/{id}", id)).andExpect(jsonPath("$.status").value("ATTEMPTS_EXHAUSTED"));
        clock.advance(Duration.ofSeconds(30));
        owner.write(post("/auth/challenges/{id}/resend", id)).andExpect(status().isOk());
        var resend = delivery(id, nick, START.plusSeconds(150));
        assertThat(resend.code()).isNotEqualTo(initial.code());
        confirm(owner, id, initial.code()).andExpect(status().isBadRequest());
        complete(initial, nick, START.plusSeconds(6));
        await().atMost(WAIT).until(() -> processed(initial.task()));
        owner.read(get("/auth/challenges/{id}", id)).andExpect(jsonPath("$.deliveryStatus").value("PENDING"));
        clock.advance(Duration.ofMinutes(2)); // Exact code-window boundary, still inside the delivery buffer.
        complete(resend, nick, START.plusSeconds(151));
        await().atMost(WAIT).until(() -> processed(resend.task()));
        owner.read(get("/auth/challenges/{id}", id)).andExpect(jsonPath("$.status").value("EXPIRED"))
                .andExpect(jsonPath("$.deliveryStatus").value("DELIVERED"));
        confirm(owner, id, resend.code()).andExpect(status().isGone()).andExpect(jsonPath("$.code").value("code_expired"));
        owner.write(post("/auth/challenges/{id}/resend", id)).andExpect(status().isOk());
        var third = delivery(id, nick, START.plusSeconds(270));
        confirm(owner, id, Map.of("code", third.code(), "password", NEW_PASSWORD)).andExpect(status().isOk());
        assertThat(passwordHash(nick)).matches(hash -> secrets.matchesPassword(PASSWORD, hash)
                && !secrets.matchesPassword(NEW_PASSWORD, hash));
    }

    @Test
    void challengeExpiryDoesNotLockOutFreshRequestsOrInterruptDeliveryRecovery() throws Exception {
        var browser = browser();
        String nick = nickname();
        doReturn("111101", "111102", "111103").when(secrets).newCode();
        var request = Map.of("action", "REGISTER", "nickname", nick, "password", PASSWORD);
        UUID abandoned = create(browser, request);
        delivery(abandoned, nick, START.plusSeconds(120));
        var deadline = START.plus(Duration.ofHours(1));
        browser.read(get("/auth/challenges/{id}", abandoned))
                .andExpect(jsonPath("$.challengeExpiresAt").value(deadline.toString()));

        clock.advance(Duration.ofMinutes(58));
        browser.write(post("/auth/challenges/{id}/resend", abandoned)).andExpect(status().isOk())
                .andExpect(jsonPath("$.challengeExpiresAt").value(deadline.toString()));
        var lastDelivery = delivery(abandoned, nick, deadline);
        clock.advance(Duration.ofMinutes(1));
        browser.write(post("/auth/challenges/{id}/resend", abandoned)).andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("challenge_resend_window_closed"));
        browser.read(get("/auth/challenges/{id}", abandoned)).andExpect(jsonPath("$.status").value("OPEN"));
        assertThat(recipientTasks(nick)).isEqualTo(2);

        // A fresh request is already allowed, even before the old one reaches the age limit.
        UUID fresh = create(browser, Map.of("action", "REGISTER", "nickname", nick, "password", NEW_PASSWORD));
        assertThat(fresh).isNotEqualTo(abandoned);
        var freshDelivery = delivery(fresh, nick, clock.instant().plusSeconds(120));
        clock.advance(Duration.ofMinutes(1));
        browser.read(get("/auth/challenges/{id}", abandoned))
                .andExpect(jsonPath("$.status").value("CHALLENGE_EXPIRED"));
        confirm(browser, abandoned, lastDelivery.code()).andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("challenge_expired"));
        browser.write(post("/auth/challenges/{id}/resend", abandoned)).andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("challenge_expired"));
        assertThat(retainsPendingPassword(abandoned)).isTrue(); // Expiry enforcement is independent of cleanup.

        var beforeCleanup = bankerWork();
        cleanup.cleanup();
        cleanup.cleanup(); // Safe to retry.
        assertThat(retainsPendingPassword(abandoned)).isFalse();
        assertThat(retainsPendingPassword(fresh)).isTrue();
        assertThat(jdbc.sql("""
                SELECT count(*) FROM auth_verification_delivery WHERE challenge_id = ? AND code_hash IS NOT NULL
                """).param(abandoned).query(Long.class).single()).isZero();
        assertThat(bankerWork()).isEqualTo(beforeCleanup);
        assertThat(deliveryState(lastDelivery.task())).isEqualTo("PENDING");
        complete(lastDelivery, nick, deadline.minusSeconds(1));
        await().atMost(WAIT).until(() -> processed(lastDelivery.task()));
        assertThat(deliveryState(lastDelivery.task())).isEqualTo("DELIVERED");
        assertThat(accounts(nick)).isZero();
        confirm(browser, fresh, freshDelivery.code()).andExpect(status().isOk());
        assertThat(passwordHash(nick)).matches(hash -> secrets.matchesPassword(NEW_PASSWORD, hash));
    }

    @Test
    void codesCannotBeUsedForAnotherActionEvenForTheSameAccountAndRecipient() throws Exception {
        String nick = nickname();
        var owner = register(nick);
        owner.refreshCsrf();
        doReturn("012300", "012301").when(secrets).newCode();
        clock.advance(Duration.ofSeconds(30));
        UUID password = create(owner, Map.of("action", "CHANGE_PASSWORD", "password", NEW_PASSWORD));
        var passwordCode = delivery(password, nick, clock.instant().plusSeconds(120));
        clock.advance(Duration.ofSeconds(30));
        UUID deletion = create(owner, Map.of("action", "DELETE_ACCOUNT"));
        var deletionCode = delivery(deletion, nick, clock.instant().plusSeconds(120));

        confirm(owner, deletion, passwordCode.code()).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("incorrect_code"));
        confirm(owner, password, deletionCode.code()).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("incorrect_code"));
        assertThat(usedAt(password)).isNull();
        assertThat(usedAt(deletion)).isNull();
        assertThat(passwordHash(nick)).matches(hash -> secrets.matchesPassword(PASSWORD, hash)
                && !secrets.matchesPassword(NEW_PASSWORD, hash));
        owner.read(get("/auth/session")).andExpect(status().isOk());

        confirm(owner, password, passwordCode.code()).andExpect(status().isNoContent());
        var newSession = browser();
        newSession.captureSession(login(newSession, nick, NEW_PASSWORD).andExpect(status().isCreated()));
        assertThat(usedAt(deletion)).isNull();
    }

    @Test
    void confirmationAppliesOnlyStoredChangeDataForTheMatchingChallenge() throws Exception {
        String before = nickname();
        String requested = nickname();
        String substituted = nickname();
        var owner = register(before);
        owner.refreshCsrf();
        doReturn("021234", "031234", "041234").when(secrets).newCode();
        clock.advance(Duration.ofSeconds(30));
        UUID original = create(owner, Map.of("action", "CHANGE_NICKNAME", "nickname", requested));
        var originalCode = delivery(original, before, clock.instant().plusSeconds(120));
        assertThat(recipientTasks(requested)).isZero();
        clock.advance(Duration.ofSeconds(30));
        UUID other = create(owner, Map.of("action", "CHANGE_NICKNAME", "nickname", substituted));
        delivery(other, before, clock.instant().plusSeconds(120));

        confirm(owner, other, originalCode.code()).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("incorrect_code"));
        owner.read(get("/auth/session")).andExpect(jsonPath("$.nickname").value(before));
        assertThat(accounts(requested)).isZero();
        assertThat(accounts(substituted)).isZero();

        confirm(owner, original, Map.of("code", originalCode.code(), "action", "DELETE_ACCOUNT",
                "nickname", substituted, "password", NEW_PASSWORD)).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.proof").value("NEW_NICKNAME"));
        var target = delivery(original, requested, clock.instant().plusSeconds(120));
        owner.read(get("/auth/session")).andExpect(jsonPath("$.nickname").value(before));
        confirm(owner, original, originalCode.code()).andExpect(status().isBadRequest());
        complete(originalCode, before, clock.instant());
        await().atMost(WAIT).until(() -> deliveryState(originalCode.task()).equals("DELIVERED"));
        confirm(owner, original, Map.of("code", target.code(), "action", "DELETE_ACCOUNT",
                "nickname", substituted, "password", NEW_PASSWORD)).andExpect(status().isNoContent());
        owner.read(get("/auth/session")).andExpect(status().isOk()).andExpect(jsonPath("$.nickname").value(requested));
        assertThat(accounts(substituted)).isZero();
        assertThat(usedAt(other)).isNull();
        assertThat(passwordHash(requested)).matches(hash -> secrets.matchesPassword(PASSWORD, hash));
    }

    @Test
    void selfServiceChecksOwnershipAndPermissionAndAppliesOnlyTheRequestedAction() throws Exception {
        String oldNick = nickname();
        String newNick = nickname();
        var owner = register(oldNick);
        var stranger = register(nickname());
        var secondDevice = browser();
        secondDevice.captureSession(login(secondDevice, oldNick, PASSWORD).andExpect(status().isCreated()));

        owner.refreshCsrf();
        var image = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB), "png", image);
        long tasksBeforePicture = recipientTasks(oldNick);
        owner.write(put("/account/avatar").contentType(MediaType.IMAGE_PNG).content(image.toByteArray()))
                .andExpect(status().isNoContent());
        owner.read(get("/account/avatar")).andExpect(status().isOk()).andExpect(content().contentType("image/png"));
        stranger.read(get("/account/avatar")).andExpect(status().isNotFound());
        assertThat(recipientTasks(oldNick)).isEqualTo(tasksBeforePicture);

        clock.advance(Duration.ofSeconds(30));
        UUID stale = create(owner, Map.of("action", "CHANGE_PASSWORD", "password", NEW_PASSWORD));
        var staleDelivery = delivery(stale, oldNick, clock.instant().plusSeconds(120));
        clock.advance(Duration.ofSeconds(30));
        UUID rename = create(owner, Map.of("action", "CHANGE_NICKNAME", "nickname", newNick));
        var initialProof = delivery(rename, oldNick, clock.instant().plusSeconds(120));
        stranger.refreshCsrf();
        confirm(stranger, rename, initialProof.code()).andExpect(status().isNotFound());
        confirm(owner, rename, initialProof.code()).andExpect(status().isAccepted());
        var renameDelivery = delivery(rename, newNick, clock.instant().plusSeconds(120));
        confirm(owner, rename, renameDelivery.code()).andExpect(status().isNoContent());
        owner.read(get("/auth/session")).andExpect(jsonPath("$.nickname").value(newNick));
        confirm(owner, rename, renameDelivery.code()).andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("challenge_consumed"));
        confirm(owner, stale, staleDelivery.code()).andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("challenge_stale"));

        clock.advance(Duration.ofSeconds(30));
        UUID password = create(owner, Map.of("action", "CHANGE_PASSWORD", "password", NEW_PASSWORD));
        var passwordDelivery = delivery(password, newNick, clock.instant().plusSeconds(120));
        confirm(owner, password, passwordDelivery.code()).andExpect(status().isNoContent());
        owner.read(get("/auth/session")).andExpect(status().isUnauthorized());
        secondDevice.read(get("/auth/session")).andExpect(status().isUnauthorized());
        assertThat(revoked(owner)).isTrue();
        assertThat(revoked(secondDevice)).isTrue();
        owner.refreshCsrf();
        login(owner, newNick, PASSWORD).andExpect(status().isUnauthorized());
        owner.captureSession(login(owner, newNick, NEW_PASSWORD).andExpect(status().isCreated()));
        owner.refreshCsrf();
        int removed = jdbc.sql("""
                DELETE FROM user_role USING app_user, role WHERE user_role.user_id = app_user.user_id
                        AND user_role.role_id = role.role_id AND nickname = ? AND name = 'ACCOUNT_SELF_SERVICE'
                """).param(newNick).update();
        assertThat(removed).isOne();
        owner.write(post("/auth/challenges").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"DELETE_ACCOUNT\"}"))
                .andExpect(status().isForbidden());
        jdbc.sql("""
                INSERT INTO user_role (user_id, role_id) SELECT user_id, role_id FROM app_user CROSS JOIN role
                WHERE nickname = ? AND name = 'ACCOUNT_SELF_SERVICE'
                """).param(newNick).update();
        secondDevice.refreshCsrf();
        secondDevice.captureSession(login(secondDevice, newNick, NEW_PASSWORD).andExpect(status().isCreated()));
        clock.advance(Duration.ofSeconds(30));
        UUID deletion = create(owner, Map.of("action", "DELETE_ACCOUNT"));
        var deletionDelivery = delivery(deletion, newNick, clock.instant().plusSeconds(120));
        confirm(owner, deletion, deletionDelivery.code()).andExpect(status().isNoContent());
        owner.read(get("/auth/session")).andExpect(status().isUnauthorized());
        secondDevice.read(get("/auth/session")).andExpect(status().isUnauthorized());
        assertThat(revoked(owner)).isTrue();
        assertThat(revoked(secondDevice)).isTrue();
        login(browser(), newNick, NEW_PASSWORD).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("invalid_credentials"))
                .andExpect(cookie().doesNotExist(AuthCookies.SESSION_COOKIE));
        assertThat(jdbc.sql("SELECT status FROM app_user WHERE nickname = ?").param(newNick).query(String.class).single())
                .isEqualTo("DELETED");
        assertThat(jdbc.sql("SELECT count(*) FROM account_avatar JOIN app_user USING (user_id) WHERE nickname = ?")
                .param(newNick).query(Long.class).single()).isZero();
        clock.advance(Duration.ofSeconds(30));
        var replacement = register(newNick);
        replacement.read(get("/auth/session")).andExpect(jsonPath("$.nickname").value(newNick));
    }

    @ParameterizedTest
    @ValueSource(strings = {"BLOCKED", "DELETED"})
    void unavailableAccountsCannotLogInEvenWithTheCorrectPassword(String accountStatus) throws Exception {
        String nick = nickname();
        var existing = register(nick);
        // Keep a valid hash to test the status check independently of credential erasure.
        jdbc.sql("""
                UPDATE app_user SET status = ?, deleted_at = CASE WHEN ? = 'DELETED' THEN now() END WHERE nickname = ?
                """).param(accountStatus).param(accountStatus).param(nick).update();
        var before = bankerWork();
        login(browser(), nick, PASSWORD).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("invalid_credentials"))
                .andExpect(cookie().doesNotExist(AuthCookies.SESSION_COOKIE));
        existing.read(get("/auth/session")).andExpect(status().isUnauthorized());
        assertThat(sessions(nick)).isOne();
        assertThat(bankerWork()).isEqualTo(before);
    }

    @Test
    void anActiveBlockRecordDeniesPasswordLoginAndExistingSessions() throws Exception {
        String nick = nickname();
        String administrator = nickname();
        var existing = register(nick);
        register(administrator);
        assertThat(jdbc.sql("""
                INSERT INTO user_block (user_id, admin_id, reason)
                SELECT target.user_id, admin.user_id, 'test block' FROM app_user target CROSS JOIN app_user admin
                WHERE target.nickname = ? AND admin.nickname = ?
                """).param(nick).param(administrator).update()).isOne();
        var before = bankerWork();
        login(browser(), nick, PASSWORD).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("invalid_credentials"))
                .andExpect(cookie().doesNotExist(AuthCookies.SESSION_COOKIE));
        existing.read(get("/auth/session")).andExpect(status().isUnauthorized());
        assertThat(sessions(nick)).isOne();
        assertThat(bankerWork()).isEqualTo(before);
    }

    @Test
    void logoutWhileBlockedPreventsSessionReplayAfterUnblocking() throws Exception {
        String nick = nickname();
        var browser = register(nick);
        jdbc.sql("UPDATE app_user SET status = 'BLOCKED' WHERE nickname = ?").param(nick).update();
        browser.read(get("/auth/session")).andExpect(status().isUnauthorized());
        browser.refreshCsrf();
        browser.write(delete("/auth/session")).andExpect(status().isNoContent());
        assertThat(revoked(browser)).isTrue();
        jdbc.sql("UPDATE app_user SET status = 'ACTIVE' WHERE nickname = ?").param(nick).update();
        browser.read(get("/auth/session")).andExpect(status().isUnauthorized());
    }

    @Test
    void concurrentFirstDispatchesShareTheRecipientCooldown() throws Exception {
        String nick = nickname();
        var firstBrowser = browser();
        var secondBrowser = browser();
        var change = Map.of("action", "REGISTER", "nickname", nick, "password", PASSWORD);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            var first = executor.submit(() -> {
                start.await();
                return requestChallenge(firstBrowser, change).andReturn().getResponse().getStatus();
            });
            var second = executor.submit(() -> {
                start.await();
                return requestChallenge(secondBrowser, change).andReturn().getResponse().getStatus();
            });
            start.countDown();
            assertThat(java.util.List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(201, 429);
        }
        assertThat(recipientTasks(nick)).isOne();
        assertThat(jdbc.sql("SELECT count(*) FROM auth_challenge WHERE recipient = ?")
                .param(nick).query(Long.class).single()).isOne();
    }

    @Test
    void concurrentConfirmationCreatesOnlyOneAccountAndSession() throws Exception {
        var browser = browser();
        String nick = nickname();
        UUID id = create(browser, Map.of("action", "REGISTER", "nickname", nick, "password", PASSWORD));
        var current = delivery(id, nick, START.plusSeconds(120));
        try (var executor = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            var first = executor.submit(() -> {
                start.await();
                return confirm(browser, id, current.code()).andReturn().getResponse();
            });
            var second = executor.submit(() -> {
                start.await();
                return confirm(browser, id, current.code()).andReturn().getResponse();
            });
            start.countDown();
            var responses = java.util.List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
            assertThat(responses).extracting(response -> response.getStatus())
                    .containsExactlyInAnyOrder(200, 410);
            var rejected = responses.stream().filter(response -> response.getStatus() == 410).findFirst().orElseThrow();
            assertThat(mapper.readTree(rejected.getContentAsString()).get("code").asString())
                    .isEqualTo("challenge_consumed");
            assertThat(rejected.getCookie(AuthCookies.SESSION_COOKIE)).isNull();
        }
        assertThat(accounts(nick)).isOne();
        assertThat(sessions(nick)).isOne();
        assertThat(usedAt(id).toInstant()).isEqualTo(START);
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aLinkWriteFailureRollsBackChallengeTaskAndOutbox(CapturedOutput output) throws Exception {
        var browser = browser();
        String nick = "link_fail_user";
        jdbc.sql("""
                ALTER TABLE auth_verification_delivery ADD CONSTRAINT ck_test_link_reject
                    CHECK (recipient_key <> 'link_fail_user')
                """).update();
        try {
            browser.write(post("/auth/challenges").contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(
                            Map.of("action", "REGISTER", "nickname", nick, "password", PASSWORD))))
                    .andExpect(status().isInternalServerError()).andExpect(jsonPath("$.code").value("internal_error"))
                    .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString(nick))));
        } finally {
            jdbc.sql("ALTER TABLE auth_verification_delivery DROP CONSTRAINT ck_test_link_reject").update();
        }
        assertThat(output.getAll()).doesNotContain(nick, "ck_test_link_reject");
        assertThat(recipientTasks(nick)).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM auth_challenge WHERE recipient = ?")
                .param(nick).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM outbox WHERE payload->'payload'->>'nickname' = ?")
                .param(nick).query(Long.class).single()).isZero();
    }

    @Test
    void aFailedContinuationRollsBackAndRestartReplaysItWithProcessedAt() throws Exception {
        String nick = nickname();
        var browser = browser();
        UUID id = create(browser, Map.of("action", "REGISTER", "nickname", nick, "password", PASSWORD));
        var current = delivery(id, nick, START.plusSeconds(120));
        var tried = new CountDownLatch(1);
        doAnswer(call -> {
            call.callRealMethod();
            tried.countDown();
            throw new IllegalStateException("Force rollback after the continuation writes");
        }).when(deliveries).finish(eq(current.task()), any(), any());
        complete(current, nick, START.plusSeconds(1));
        assertThat(tried.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(processed(current.task())).isFalse();
        assertThat(deliveryState(current.task())).isEqualTo("PENDING");
        reset(deliveries);

        var restarted = new TaskManager(sender, new InMemoryBroker(), codec, taskRows, mapper, transactions);
        new VerificationDelivery(restarted, deliveries).attach();
        assertThat(processed(current.task())).isTrue();
        assertThat(deliveryState(current.task())).isEqualTo("DELIVERED");
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void deliveryFailureIsDurableButDoesNotExposePeerPayload(CapturedOutput output) throws Exception {
        String nick = nickname();
        var browser = browser();
        doReturn("111001", "111002").when(secrets).newCode();
        UUID id = create(browser, Map.of("action", "REGISTER", "nickname", nick, "password", PASSWORD));
        var current = delivery(id, nick, START.plusSeconds(120));
        String marker = "sensitive-peer-payload";
        publish(current.task(), "FAILED", START, Map.of("message", marker, "retryable", true, "outcomeUnknown", false));
        await().atMost(WAIT).until(() -> processed(current.task()));
        browser.read(get("/auth/challenges/{id}", id)).andExpect(jsonPath("$.deliveryStatus").value("FAILED"))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString(marker))));
        assertThat(accounts(nick)).isZero();
        assertThat(sessions(nick)).isZero();
        assertThat(usedAt(id)).isNull();
        assertThat(output.getAll()).doesNotContain(marker);

        clock.advance(Duration.ofSeconds(30));
        browser.write(post("/auth/challenges/{id}/resend", id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.deliveryStatus").value("PENDING"));
        var retry = delivery(id, nick, clock.instant().plusSeconds(120));
        complete(retry, nick, clock.instant());
        await().atMost(WAIT).until(() -> processed(retry.task()));
        browser.read(get("/auth/challenges/{id}", id)).andExpect(jsonPath("$.deliveryStatus").value("DELIVERED"));
        assertThat(accounts(nick)).isZero();
        confirm(browser, id, retry.code()).andExpect(status().isOk());
        assertThat(accounts(nick)).isOne();
    }

    @Test
    void acknowledgedButUnconfirmedRegistrationCreatesNeitherAccountNorSession() throws Exception {
        String nick = nickname();
        var browser = browser();
        UUID id = create(browser, Map.of("action", "REGISTER", "nickname", nick, "password", PASSWORD));
        var current = delivery(id, nick, START.plusSeconds(120));

        complete(current, nick, START.plusSeconds(1));
        await().atMost(WAIT).until(() -> processed(current.task()));
        browser.read(get("/auth/challenges/{id}", id)).andExpect(jsonPath("$.deliveryStatus").value("DELIVERED"))
                .andExpect(jsonPath("$.status").value("OPEN"));
        assertThat(accounts(nick)).isZero();
        assertThat(sessions(nick)).isZero();
        login(browser, nick, PASSWORD).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("invalid_credentials"))
                .andExpect(cookie().doesNotExist(AuthCookies.SESSION_COOKIE));

        clock.advance(Duration.ofMinutes(2));
        confirm(browser, id, current.code()).andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("code_expired"))
                .andExpect(cookie().doesNotExist(AuthCookies.SESSION_COOKIE));
        assertThat(usedAt(id)).isNull();
        assertThat(accounts(nick)).isZero();
        assertThat(sessions(nick)).isZero();
    }

    @Test
    void publishesOpenApiForAccountResources() throws Exception {
        mvc.perform(get("/v3/api-docs").secure(true)).andExpect(status().isOk())
                .andExpect(jsonPath("$.paths['/auth/session'].post.responses['201'].content['application/json']"
                        + ".schema['$ref']").value("#/components/schemas/SessionView"))
                .andExpect(jsonPath("$.paths['/auth/challenges'].post.responses['201'].content['application/json']"
                        + ".schema['$ref']").value("#/components/schemas/ChallengeView"))
                .andExpect(jsonPath("$.components.schemas.ChallengeView.properties.challengeExpiresAt").exists())
                .andExpect(jsonPath("$.paths['/auth/challenges/{id}/confirm'].post.responses['204']").exists())
                .andExpect(jsonPath("$.paths['/account/avatar'].put.security[0].session").isArray())
                .andExpect(jsonPath("$.paths['/account/avatar'].put.security[0].csrf").isArray())
                .andExpect(jsonPath("$.components.securitySchemes.session.in").value("cookie"));
    }

    private void assertConsumed(Browser browser, UUID challenge, Dispatch delivery) throws Exception {
        confirm(browser, challenge, delivery.code()).andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("challenge_consumed"))
                .andExpect(cookie().doesNotExist(AuthCookies.SESSION_COOKIE));
    }

    private OffsetDateTime usedAt(UUID challenge) {
        return jdbc.sql("SELECT used_at FROM auth_challenge WHERE challenge_id = ? AND used_at IS NOT NULL")
                .param(challenge).query(OffsetDateTime.class).optional().orElse(null);
    }

    private String passwordHash(String nick) {
        return jdbc.sql("SELECT password_hash FROM app_user WHERE nickname = ?")
                .param(nick).query(String.class).single();
    }

    private boolean revoked(Browser browser) throws Exception {
        return jdbc.sql("SELECT revoked_at IS NOT NULL FROM session WHERE token_hash = ?")
                .param(sha256(browser.sessionToken())).query(Boolean.class).single();
    }

    private boolean retainsPendingPassword(UUID challenge) {
        return jdbc.sql("SELECT pending_password IS NOT NULL FROM auth_challenge WHERE challenge_id = ?")
                .param(challenge).query(Boolean.class).single();
    }

    private BankerWork bankerWork() {
        return new BankerWork(jdbc.sql("SELECT count(*) FROM task WHERE type LIKE 'banker.%'")
                .query(Long.class).single(), jdbc.sql("SELECT count(*) FROM outbox WHERE type LIKE 'banker.%'")
                .query(Long.class).single());
    }

    /** Counts durable banker submissions and outbox rows for detecting unintended dispatches. */
    private record BankerWork(long tasks, long outboxRows) {}
}
