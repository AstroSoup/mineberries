package ru.astrosoup.mineberries.moderation;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import ru.astrosoup.mineberries.integration.AbstractMarketplaceIntegrationTest;
import ru.astrosoup.mineberries.moderation.service.Disputes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Covers the dispute hold, resource-local evidence permissions and the single authorized award. */
class ModerationIntegrationTest extends AbstractMarketplaceIntegrationTest {
    @Autowired private Disputes disputes;
    @Autowired private PlatformTransactionManager transactions;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) { isolate(registry, "marketplace_moderation"); }

    @Test
    void privateCaseAndAwardUseOneLockedWorkflow() throws Exception {
        var buyer = account("BUYER");
        var seller = account("SELLER");
        var stranger = account("BUYER");
        var admin = account("ADMIN");
        var otherAdmin = account("ADMIN");
        long order = order("PLAYER_TO_PLAYER", "DELIVERED", buyer.userId(), seller.userId(), 50);
        var claim = Map.of("type", "DAMAGED", "description", "Some items missing");
        write(stranger, json(post("/orders/{id}/disputes", order), claim)).andExpect(status().isNotFound());
        var opened = write(buyer, json(post("/orders/{id}/disputes", order), claim)).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        long id = mapper.readTree(opened).get("disputeId").asLong();
        assertThat(held(order)).isTrue();
        write(buyer, json(post("/orders/{id}/disputes", order), claim)).andExpect(status().isConflict());
        read(admin, get("/admin/notifications")).andExpect(status().isOk()).andExpect(jsonPath("$[0].disputeId").value(id));
        var output = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), "png", output);
        long screenshot = Long.parseLong(write(buyer, post("/disputes/{id}/evidence", id).contentType("image/png")
                .content(output.toByteArray())).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        read(stranger, get("/disputes/{id}/evidence/{file}", id, screenshot)).andExpect(status().isNotFound());
        read(seller, get("/disputes/{id}/evidence/{file}", id, screenshot)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"));

        assertThat(jdbc.sql("SELECT count(*) FROM financial_operation WHERE order_id = ?").param(order).query(Long.class).single()).isZero();
        write(admin, put("/admin/disputes/{id}/assignment", id)).andExpect(status().isNoContent());
        write(otherAdmin, put("/admin/disputes/{id}/assignment", id)).andExpect(status().isConflict());
        var decision = Map.of("approved", true, "reason", "Verified evidence supports partial award", "recipientId", buyer.userId(), "amount", 5);
        write(admin, json(post("/admin/disputes/{id}/decision", id), decision)).andExpect(status().isNoContent());
        write(admin, json(post("/admin/disputes/{id}/decision", id), decision)).andExpect(status().isConflict());
        assertThat(held(order)).isFalse();
        var task = jdbc.sql("SELECT task_id FROM financial_operation WHERE order_id = ? AND kind = 'COMPENSATION'")
                .param(order).query(UUID.class).single();
        await().atMost(Duration.ofSeconds(10)).until(() -> jdbc.sql("SELECT sent_at IS NOT NULL FROM outbox WHERE message_id = ?")
                .param(task).query(Boolean.class).single());
        var time = Instant.now();
        var paid = Map.of("recipientNickname", buyer.nickname(), "amount", 5, "paidAt", time.toString());
        publish(task, 0, "COMPLETED", time, paid);
        publish(task, 0, "COMPLETED", time, paid);
        await().atMost(Duration.ofSeconds(10)).until(() -> jdbc.sql("SELECT state FROM financial_operation WHERE task_id = ?")
                .param(task).query(String.class).single().equals("CONFIRMED"));
        assertThat(jdbc.sql("""
                SELECT count(*) FROM compensation_transaction JOIN compensation USING (compensation_id) WHERE dispute_id = ?
                """).param(id).query(Long.class).single()).isOne();
        read(admin, get("/admin/logs").param("from", time.minusSeconds(30).toString())
                .param("to", time.plusSeconds(5).toString()).param("orderId", Long.toString(order)))
                .andExpect(status().isOk()).andExpect(jsonPath("$[?(@.eventType == 'DISPUTE_DECIDED')]").isNotEmpty());
    }

    private boolean held(long order) {
        return Boolean.TRUE.equals(new TransactionTemplate(transactions).execute(status -> disputes.held(order)));
    }
}
