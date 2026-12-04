package ru.astrosoup.mineberries.payments;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import ru.astrosoup.mineberries.integration.AbstractMarketplaceIntegrationTest;
import ru.astrosoup.mineberries.payments.service.Payments;
import ru.astrosoup.mineberries.support.web.ApiProblem;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Exercises banker continuations through actual RabbitMQ and verifies the committed financial ledger. */
class PaymentIntegrationTest extends AbstractMarketplaceIntegrationTest {
    @Autowired private Payments payments;
    @Autowired private PlatformTransactionManager transactions;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) { isolate(registry, "marketplace_payments"); }

    @Test
    void freezesOnceAndUsesThePayeeSnapshotForTheSingleSellerTransfer() throws Exception {
        var buyer = account("BUYER");
        var seller = account("SELLER");
        var stranger = account("BUYER");
        long order = order("PLAYER_TO_PLAYER", "AWAITING_PAYMENT", buyer.userId(), seller.userId(), 110);
        transaction(() -> {
            payments.collect(order);
            payments.collect(order);
        });
        var collect = sent(order, "COLLECT");
        // Even a far-later envelope timestamp does not make the earlier actual transfer late.
        var paidAt = deadline(collect).minusSeconds(1);
        var received = Map.of("payerNickname", buyer.nickname(), "amount", 110, "paidAt", paidAt.toString());
        publish(collect, 0, "COMPLETED", paidAt.plusSeconds(1800), received);
        publish(collect, 0, "COMPLETED", paidAt.plusSeconds(1800), received);
        finished(collect, "CONFIRMED");
        assertThat(paymentState(order)).isEqualTo("FROZEN");
        assertThat(ledgerCount(order)).isOne();
        read(stranger, get("/orders/{id}/payment", order)).andExpect(status().isNotFound());
        read(buyer, get("/orders/{id}/payment", order)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].state").value("CONFIRMED"))
                .andExpect(jsonPath("$[0].nickname").doesNotExist());

        String renamed = seller.nickname().toUpperCase(java.util.Locale.ROOT);
        jdbc.sql("UPDATE app_user SET nickname = ? WHERE user_id = ?").param(renamed).param(seller.userId()).update();
        transaction(() -> {
            payments.release(order, new BigDecimal("100.00"));
            payments.release(order, new BigDecimal("100.00"));
        });
        var release = sent(order, "RELEASE");
        assertThat(paymentState(order)).isEqualTo("FROZEN");
        assertThat(jdbc.sql("SELECT payload->'payload'->>'recipientNickname' FROM outbox WHERE message_id = ?")
                .param(release).query(String.class).single()).isEqualTo(renamed);
        jdbc.sql("UPDATE app_user SET nickname = ? WHERE user_id = ?").param(seller.nickname() + "x")
                .param(seller.userId()).update();
        publish(release, 0, "COMPLETED", paidAt, Map.of("recipientNickname", renamed, "amount", 100, "paidAt", paidAt.toString()));
        finished(release, "CONFIRMED");
        assertThat(paymentState(order)).isEqualTo("RELEASED");
        assertThat(ledgerCount(order)).isEqualTo(2);
        read(seller, get("/account/payouts")).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].amount").value(100.0));
    }

    @Test
    void lateOrMismatchedTransfersDoNotFreezeFundsAndCreateAnIncident() throws Exception {
        var payer = account("BUYER");
        account("ADMIN");
        long lateOrder = order("WAREHOUSE_TO_PLAYER", "AWAITING_PAYMENT", payer.userId(), null, 25);
        transaction(() -> payments.collect(lateOrder));
        var first = sent(lateOrder, "COLLECT");
        var late = deadline(first).plusSeconds(301);
        publish(first, 0, "COMPLETED", late, Map.of("payerNickname", payer.nickname(), "amount", 25, "paidAt", late.toString()));
        finished(first, "LATE");
        assertThat(ledgerCount(lateOrder)).isZero();
        assertThat(incidents(lateOrder)).isOne();

        long mismatched = order("WAREHOUSE_TO_PLAYER", "AWAITING_PAYMENT", payer.userId(), null, 25);
        transaction(() -> payments.collect(mismatched));
        var second = sent(mismatched, "COLLECT");
        var onTime = deadline(second).minusSeconds(80);
        publish(second, 0, "COMPLETED", onTime,
                Map.of("payerNickname", payer.nickname(), "amount", 24, "paidAt", onTime.toString()));
        finished(second, "UNKNOWN");
        assertThat(ledgerCount(mismatched)).isZero();
        assertThat(incidents(mismatched)).isOne();
        transaction(() -> payments.collect(mismatched));
        assertThat(jdbc.sql("SELECT count(*) FROM financial_operation WHERE order_id = ?")
                .param(mismatched).query(Long.class).single()).isOne();
    }

    @Test
    void unknownPayoutNeverCreatesAReplacementTransfer() throws Exception {
        var seller = account("SELLER");
        long intake = order("PLAYER_TO_WAREHOUSE", "QUEUED", seller.userId(), seller.userId(), 0);
        transaction(() -> payments.intake(intake, new BigDecimal("28.00")));
        var task = sent(intake, "INTAKE");
        publish(task, 0, "FAILED", Instant.now(), Map.of("message", "Unknown outcome", "outcomeUnknown", true, "retryable", false));
        finished(task, "UNKNOWN");
        transaction(() -> payments.intake(intake, new BigDecimal("28.00")));
        assertThat(jdbc.sql("SELECT count(*) FROM financial_operation WHERE order_id = ?")
                .param(intake).query(Long.class).single()).isOne();
        assertThat(incidents(intake)).isOne();
    }

    @Test
    void payerNicknameCannotBeReusedForAnAmbiguousCollectionWhileTheOriginalIsOutstanding() throws Exception {
        var buyer = account("BUYER");
        long first = order("WAREHOUSE_TO_PLAYER", "AWAITING_PAYMENT", buyer.userId(), null, 25);
        transaction(() -> payments.collect(first));
        var op = sent(first, "COLLECT");
        var paidAt = deadline(op).minus(Duration.ofMinutes(20));
        publish(op, 0, "COMPLETED", Instant.now(), Map.of("payerNickname", buyer.nickname(), "amount", 25, "paidAt", paidAt.toString()));
        finished(op, "UNKNOWN");
        jdbc.sql("UPDATE app_user SET nickname = ? WHERE user_id = ?").param(buyer.nickname() + "z").param(buyer.userId()).update();
        var other = account("BUYER");
        jdbc.sql("UPDATE app_user SET nickname = ? WHERE user_id = ?")
                .param(buyer.nickname().toUpperCase(java.util.Locale.ROOT)).param(other.userId()).update();
        long second = order("WAREHOUSE_TO_PLAYER", "AWAITING_PAYMENT", other.userId(), null, 25);
        assertThatThrownBy(() -> transaction(() -> payments.collect(second))).isInstanceOfSatisfying(ApiProblem.class,
                problem -> assertThat(problem.getCode()).isEqualTo("collection_already_active"));
        assertThat(ledgerCount(first)).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM financial_operation WHERE order_id = ?").param(second).query(Long.class).single()).isZero();
    }

    private void transaction(Runnable action) {
        new TransactionTemplate(transactions).executeWithoutResult(status -> action.run());
    }

    private UUID sent(long order, String kind) {
        var task = jdbc.sql("SELECT task_id FROM financial_operation WHERE order_id = ? AND kind = ?")
                .param(order).param(kind).query(UUID.class).single();
        await().atMost(Duration.ofSeconds(10)).until(() -> jdbc.sql("""
                SELECT sent_at IS NOT NULL FROM outbox WHERE message_id = ?
                """).param(task).query(Boolean.class).single());
        return task;
    }

    private Instant deadline(UUID task) {
        return jdbc.sql("SELECT finish_by FROM task WHERE task_id = ?").param(task)
                .query(OffsetDateTime.class).single().toInstant();
    }

    private void finished(UUID task, String state) {
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            assertThat(jdbc.sql("SELECT processed_at IS NOT NULL FROM task WHERE task_id = ?")
                    .param(task).query(Boolean.class).single()).isTrue();
            assertThat(jdbc.sql("SELECT state FROM financial_operation WHERE task_id = ?")
                    .param(task).query(String.class).single()).isEqualTo(state);
        });
    }

    private String paymentState(long order) {
        return jdbc.sql("SELECT status FROM payment WHERE order_id = ?").param(order).query(String.class).single();
    }

    private long ledgerCount(long order) {
        return jdbc.sql("SELECT count(*) FROM payment_transaction JOIN payment USING (payment_id) WHERE order_id = ?")
                .param(order).query(Long.class).single();
    }

    private long incidents(long order) {
        return jdbc.sql("SELECT count(*) FROM incident WHERE order_id = ? AND type = 'PAYMENT_ERROR'")
                .param(order).query(Long.class).single();
    }
}
