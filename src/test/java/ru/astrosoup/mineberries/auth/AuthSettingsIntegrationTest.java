package ru.astrosoup.mineberries.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

/** Verifies that non-default OTP timing and attempt settings are enforced by the REST API. */
@TestPropertySource(properties = {
        "mineberries.auth.attempt-limit=2",
        "mineberries.auth.resend-cooldown=7s",
        "mineberries.auth.challenge-lifetime=5m"
})
class AuthSettingsIntegrationTest extends AbstractAuthIntegrationTest {
    @DynamicPropertySource
    static void isolateOverrides(DynamicPropertyRegistry registry) {
        isolateInfrastructure(registry, "auth_settings_integration");
    }

    @Test
    void configuredChallengeLifetimeIsFixedAndDistinctFromCodeExpiry() throws Exception {
        var browser = browser();
        String nick = nickname();
        UUID id = create(browser, Map.of("action", "REGISTER", "nickname", nick, "password", PASSWORD));
        var deadline = START.plus(Duration.ofMinutes(5));
        browser.read(get("/auth/challenges/{id}", id)).andExpect(jsonPath("$.challengeExpiresAt").value(deadline.toString()))
                .andExpect(jsonPath("$.expiresAt").value(START.plusSeconds(120).toString()));
        delivery(id, nick, START.plusSeconds(120));
        clock.advance(Duration.ofMinutes(3));
        browser.write(post("/auth/challenges/{id}/resend", id)).andExpect(status().isOk());
        var latest = delivery(id, nick, deadline);
        clock.advance(Duration.ofMinutes(2));
        confirm(browser, id, latest.code()).andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("challenge_expired"));
    }

    @Test
    void configuredAttemptLimitAndCooldownApplyAndResendResetsAttempts() throws Exception {
        var browser = browser();
        String nick = nickname();
        doReturn("004321", "065432").when(secrets).newCode();
        UUID id = create(browser, Map.of("action", "REGISTER", "nickname", nick, "password", PASSWORD));
        var initial = delivery(id, nick, START.plusSeconds(120));

        confirm(browser, id, "999999").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("incorrect_code"));
        browser.read(get("/auth/challenges/{id}", id)).andExpect(jsonPath("$.status").value("OPEN"))
                .andExpect(jsonPath("$.resendAvailableAt").value(START.plusSeconds(7).toString()));
        confirm(browser, id, "999999").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("incorrect_code"));
        browser.read(get("/auth/challenges/{id}", id)).andExpect(jsonPath("$.status").value("ATTEMPTS_EXHAUSTED"));
        confirm(browser, id, initial.code()).andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("attempt_limit_reached"));
        assertThat(accounts(nick)).isZero();

        clock.advance(Duration.ofMillis(6999));
        browser.write(post("/auth/challenges/{id}/resend", id)).andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("resend_cooldown"))
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "1"));
        assertThat(recipientTasks(nick)).isOne();
        clock.advance(Duration.ofMillis(1));
        browser.write(post("/auth/challenges/{id}/resend", id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("OPEN"));
        var replacement = delivery(id, nick, START.plusSeconds(127));
        assertThat(replacement.task()).isNotEqualTo(initial.task());
        confirm(browser, id, initial.code()).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("incorrect_code"));
        confirm(browser, id, replacement.code()).andExpect(status().isOk());
        assertThat(accounts(nick)).isOne();
        assertThat(sessions(nick)).isOne();
    }
}
