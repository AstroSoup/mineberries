package ru.astrosoup.mineberries.bots;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.MGF1ParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import ru.astrosoup.mineberries.bots.service.Couriers;
import ru.astrosoup.mineberries.bots.service.Dispatches;
import ru.astrosoup.mineberries.integration.AbstractMarketplaceIntegrationTest;
import ru.astrosoup.mineberries.messaging.common.domain.WorldPoint;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Covers protected registry commands and durable assignment/custody telemetry. */
class CourierIntegrationTest extends AbstractMarketplaceIntegrationTest {
    private static final KeyPair KEYS = keys();

    @Autowired private Couriers couriers;
    @Autowired private Dispatches dispatches;
    @Autowired private PlatformTransactionManager transactions;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        isolate(registry, "marketplace_courier");
        registry.add("mineberries.courier.credential-public-key", () -> Base64.getEncoder().encodeToString(KEYS.getPublic().getEncoded()));
        registry.add("mineberries.courier.credential-key-id", () -> "fixture");
    }

    @Test
    void registrationUsesOnlyCiphertextAndDrainDoesNotDiscardAcceptedWork() throws Exception {
        var admin = account("ADMIN");
        var player = account("BUYER");
        String nickname = "bot_fixture";
        String password = UUID.randomUUID().toString();
        var body = Map.of("nickname", nickname, "password", password);
        write(player, json(post("/admin/couriers"), body)).andExpect(status().isForbidden());
        long courier = Long.parseLong(write(admin, json(post("/admin/couriers"), body)).andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString());
        var command = command(courier);
        var stored = jdbc.sql("SELECT payload::text FROM task WHERE task_id = ?").param(command).query(String.class).single();
        var queued = jdbc.sql("SELECT payload::text FROM outbox WHERE message_id = ?").param(command).query(String.class).single();
        assertThat(stored).doesNotContain(password);
        assertThat(queued).doesNotContain(password);
        var credential = mapper.readTree(stored).get("credential");
        assertThat(credential.get("keyId").asString()).isEqualTo("fixture");
        var decrypt = Cipher.getInstance("RSA/ECB/OAEPPadding");
        decrypt.init(Cipher.DECRYPT_MODE, KEYS.getPrivate(), new OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256,
                new PSource.PSpecified(command.toString().getBytes(StandardCharsets.US_ASCII))));
        assertThat(new String(decrypt.doFinal(Base64.getDecoder().decode(credential.get("ciphertext").asString())),
                StandardCharsets.UTF_8)).isEqualTo(password);
        publish(command, 0, "COMPLETED", Instant.now(), Map.of("nickname", nickname, "action", "REGISTER"));
        processed(command);

        long order = order("WAREHOUSE_TO_PLAYER", "QUEUED", player.userId(), null, 25);
        var pickup = new WorldPoint("overworld", 2, 64, 0);
        var dropoff = new WorldPoint("overworld", 4, 64, 0);
        var tx = new TransactionTemplate(transactions);
        assertThat(tx.<Boolean>execute(status -> dispatches.submit(order, pickup, dropoff, true, null))).isFalse();
        couriers.poll();
        var sample = sent(jdbc.sql("SELECT message_id FROM courier_registry_poll").query(UUID.class).single());
        var at = Instant.now();
        publish(sample, 0, "COMPLETED", at, Map.of("observedAt", at, "couriers", List.of(
                Map.of("nickname", nickname, "state", "READY", "position", Map.of("world", "overworld", "x", 5, "y", 64, "z", 0)))));
        processed(sample);
        assertThat(tx.<Boolean>execute(status -> dispatches.submit(order, pickup, dropoff, true, null))).isTrue();
        var work = sent(dispatches.find(order).taskId());
        publish(work, 0, "ACCEPTED", Instant.now(), Map.of("bot", nickname));
        publish(work, 1, "PROGRESS", Instant.now(), Map.of("stage", "PICKUP1"));
        publish(work, 2, "PROGRESS", Instant.now(), Map.of("stage", "POS1|7.5|64|0|overworld"));
        publish(work, 3, "PROGRESS", Instant.now(), Map.of("stage", "DEATH1"));
        publish(work, 1, "PROGRESS", Instant.now(), Map.of("stage", "POS1|9.5|64|0|overworld"));
        await().atMost(Duration.ofSeconds(10)).until(() -> dispatches.find(order).deathAt() != null);
        assertThat(dispatches.find(order).pickedUpAt()).isNotNull();
        assertThat(dispatches.find(order).location().position().x()).isEqualTo(7.5);

        write(admin, delete("/admin/couriers/{id}", courier)).andExpect(status().isAccepted());
        var drain = command(courier);
        publish(drain, 0, "COMPLETED", Instant.now(), Map.of("nickname", nickname, "action", "DRAIN"));
        processed(drain);
        read(admin, get("/admin/couriers")).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].registration").value("DRAINED"))
                .andExpect(jsonPath("$[0].working").value(true)).andExpect(jsonPath("$[0].ready").value(false))
                .andExpect(jsonPath("$[0].location.position.x").value(7.5))
                .andExpect(jsonPath("$[0].password").doesNotExist());
        assertThat(dispatches.find(order).terminal()).isFalse();
        long other = order("WAREHOUSE_TO_PLAYER", "QUEUED", player.userId(), null, 25);
        assertThat(tx.<Boolean>execute(status -> dispatches.submit(other, pickup, dropoff, true, null))).isFalse();
    }

    private UUID command(long courier) {
        return sent(jdbc.sql("SELECT command_id FROM courier WHERE courier_id = ?").param(courier).query(UUID.class).single());
    }

    private UUID sent(UUID task) {
        await().atMost(Duration.ofSeconds(10)).until(() -> jdbc.sql("SELECT sent_at IS NOT NULL FROM outbox WHERE message_id = ?")
                .param(task).query(Boolean.class).single());
        return task;
    }

    private void processed(UUID task) {
        await().atMost(Duration.ofSeconds(10)).until(() -> jdbc.sql("SELECT processed_at IS NOT NULL FROM task WHERE task_id = ?")
                .param(task).query(Boolean.class).single());
    }

    private static KeyPair keys() {
        try {
            var generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
