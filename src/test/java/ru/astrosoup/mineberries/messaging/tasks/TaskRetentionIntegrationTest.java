package ru.astrosoup.mineberries.messaging.tasks;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import ru.astrosoup.mineberries.auth.security.AuthCookies;
import ru.astrosoup.mineberries.integration.AbstractMarketplaceIntegrationTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** PostgreSQL retention must preserve workflow history and every kind of pending work. */
class TaskRetentionIntegrationTest extends AbstractMarketplaceIntegrationTest {
    @Autowired private TaskCleanup cleanup;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) { isolate(registry, "marketplace_retention"); }

    @Test
    void deletesOldProcessedRowsButKeepsTheChallengeAndUnfinishedTasks() throws Exception {
        var csrf = mvc.perform(get("/auth/csrf").secure(true)).andExpect(status().isNoContent())
                .andReturn().getResponse().getCookie(AuthCookies.CSRF_COOKIE);
        String nickname = "retention_bot";
        var body = mvc.perform(json(post("/auth/challenges"), Map.of("action", "REGISTER", "nickname", nickname, "password", "fixture only"))
                .secure(true).cookie(csrf).header(AuthCookies.CSRF_HEADER, csrf.getValue()))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        var challenge = UUID.fromString(mapper.readTree(body).get("id").asString());
        var task = jdbc.sql("SELECT task_id FROM auth_verification_delivery WHERE challenge_id = ?").param(challenge).query(UUID.class).single();
        await().atMost(Duration.ofSeconds(10)).until(() -> jdbc.sql("SELECT sent_at IS NOT NULL FROM outbox WHERE message_id = ?")
                .param(task).query(Boolean.class).single());
        var now = Instant.now();
        publish(task, 0, "COMPLETED", now, Map.of("nickname", nickname, "deliveredAt", now.toString()));
        await().atMost(Duration.ofSeconds(10)).until(() -> jdbc.sql("SELECT processed_at IS NOT NULL FROM task WHERE task_id = ?")
                .param(task).query(Boolean.class).single());
        jdbc.sql("UPDATE task SET processed_at = now() - INTERVAL '91 days' WHERE task_id = ?").param(task).update();
        var active = task("ACCEPTED", false);
        var unprocessed = task("CANCELLED", false);
        var unsent = task("COMPLETED", true);
        jdbc.sql("""
                INSERT INTO outbox (message_id, kind, type, payload, next_attempt_at)
                VALUES (?, 'task', 'retention-fixture', '{}', now() + interval '1 day')
                """).param(unsent).update();

        cleanup.cleanup();
        assertThat(present(task)).isFalse();
        assertThat(present(active)).isTrue();
        assertThat(present(unprocessed)).isTrue();
        assertThat(present(unsent)).isTrue();
        mvc.perform(get("/auth/challenges/{id}", challenge).secure(true).cookie(csrf))
                .andExpect(status().isOk()).andExpect(jsonPath("$.deliveryStatus").value("DELIVERED"))
                .andExpect(jsonPath("$.expiresAt").value(mapper.readTree(body).get("expiresAt").asString()));
    }

    private UUID task(String state, boolean processed) {
        var id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO task (task_id,type,state,payload,processed_at)
                VALUES (?, 'retention-fixture', ?, '{}', CASE WHEN ? THEN now() - interval '91 days' END)
                """).param(id).param(state).param(processed).update();
        return id;
    }

    private boolean present(UUID id) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM task WHERE task_id = ?)").param(id).query(Boolean.class).single();
    }
}
