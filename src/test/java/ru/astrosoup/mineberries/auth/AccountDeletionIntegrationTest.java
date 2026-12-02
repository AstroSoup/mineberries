package ru.astrosoup.mineberries.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.ResultActions;

/** Verifies that unresolved obligations block deletion without consuming the code or revoking the session. */
class AccountDeletionIntegrationTest extends AbstractAuthIntegrationTest {
    private static final Map<String, String> DELETE = Map.of("action", "DELETE_ACCOUNT");

    @DynamicPropertySource
    static void isolateDeletion(DynamicPropertyRegistry registry) {
        isolateInfrastructure(registry, "account_deletion_integration");
    }

    @Test
    void unresolvedObligationsBlockBothOrderPartiesButNotUnrelatedAccounts() throws Exception {
        var buyer = party();
        var seller = party();
        var unrelated = party();
        long order = order(buyer, seller);
        clock.advance(Duration.ofSeconds(30));

        assertBlocked(requestChallenge(buyer.browser(), DELETE), "active_orders");
        assertBlocked(requestChallenge(seller.browser(), DELETE), "active_orders");
        assertThat(recipientTasks(buyer.nickname())).isOne();
        assertThat(recipientTasks(seller.nickname())).isOne();
        requestChallenge(unrelated.browser(), DELETE).andExpect(status().isCreated());

        close(order, "COMPLETED");
        addOutstandingDelivery(order, seller.id());
        addOutstandingSettlement(order, buyer.id(), seller.id());
        assertBlocked(requestChallenge(buyer.browser(), DELETE), "active_deliveries", "cargo_recovery",
                "frozen_payments", "open_disputes", "pending_compensation");
        assertBlocked(requestChallenge(seller.browser(), DELETE), "active_deliveries", "cargo_recovery",
                "frozen_payments", "open_disputes", "unpaid_payouts", "unsold_stock");
        jdbc.sql("UPDATE seller_payout SET status = 'FAILED' WHERE order_id = ?").param(order).update();
        assertBlocked(requestChallenge(seller.browser(), DELETE), "active_deliveries", "cargo_recovery",
                "frozen_payments", "open_disputes", "unpaid_payouts", "unsold_stock");
        assertThat(recipientTasks(buyer.nickname())).isOne();
        assertThat(recipientTasks(seller.nickname())).isOne();

        settle(order);
        requestChallenge(buyer.browser(), DELETE).andExpect(status().isCreated());
        requestChallenge(seller.browser(), DELETE).andExpect(status().isCreated());
    }

    @Test
    void newObligationBlocksResendAndConfirmationWithoutConsumingTheCode() throws Exception {
        var buyer = party();
        var seller = party();
        clock.advance(Duration.ofSeconds(30));
        UUID challenge = create(buyer.browser(), DELETE);
        var code = delivery(challenge, buyer.nickname(), clock.instant().plusSeconds(120));

        long order = order(buyer, seller);
        clock.advance(Duration.ofSeconds(30));
        assertBlocked(buyer.browser().write(post("/auth/challenges/{id}/resend", challenge)), "active_orders");
        assertBlocked(confirm(buyer.browser(), challenge, code.code()), "active_orders");
        assertThat(recipientTasks(buyer.nickname())).isEqualTo(2);
        buyer.browser().read(get("/auth/session")).andExpect(status().isOk());
        buyer.browser().read(get("/auth/challenges/{id}", challenge)).andExpect(jsonPath("$.status").value("OPEN"));

        close(order, "CANCELLED");
        confirm(buyer.browser(), challenge, code.code()).andExpect(status().isNoContent());
        buyer.browser().read(get("/auth/session")).andExpect(status().isUnauthorized());
        var status = jdbc.sql("SELECT status FROM delivery_order WHERE order_id = ?")
                .param(order).query(String.class).single();
        assertThat(status).isEqualTo("CANCELLED");
        assertThat(jdbc.sql("SELECT new_status FROM order_status_history WHERE order_id = ?")
                .param(order).query(String.class).list()).containsExactly("CANCELLED");
    }

    private static void assertBlocked(ResultActions response, String... reasons) throws Exception {
        response.andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("unresolved_obligations"))
                .andExpect(jsonPath("$.obligations", containsInAnyOrder(reasons)));
    }

    private Party party() throws Exception {
        String nick = nickname();
        var browser = register(nick);
        browser.refreshCsrf();
        long id = jdbc.sql("SELECT user_id FROM app_user WHERE nickname = ?").param(nick).query(Long.class).single();
        return new Party(id, nick, browser);
    }

    private long order(Party buyer, Party seller) {
        String world = UUID.randomUUID().toString();
        long pickup = point(world, 0);
        long dropoff = point(world, 1);
        return jdbc.sql("""
                INSERT INTO delivery_order (type, status, customer_id, seller_id, pickup_point_id, dropoff_point_id,
                    total_price) VALUES ('PLAYER_TO_PLAYER', 'IN_TRANSIT', ?, ?, ?, ?, 10) RETURNING order_id
                """).param(buyer.id()).param(seller.id()).param(pickup).param(dropoff).query(Long.class).single();
    }

    private long point(String world, int x) {
        return jdbc.sql("INSERT INTO point (world, x, y, z) VALUES (?, ?, 64, 0) RETURNING point_id")
                .param(world).param(x).query(Long.class).single();
    }

    private void close(long order, String status) {
        jdbc.sql("UPDATE delivery_order SET status = ?, closed_at = CURRENT_TIMESTAMP WHERE order_id = ?")
                .param(status).param(order).update();
    }

    private void addOutstandingDelivery(long order, long administrator) {
        long courier = jdbc.sql("""
                INSERT INTO courier (mc_nickname, password, created_by)
                VALUES ('test_courier', 'test-only-placeholder', ?) RETURNING courier_id
                """).param(administrator).query(Long.class).single();
        long task = jdbc.sql("INSERT INTO courier_task (order_id, courier_id) VALUES (?, ?) RETURNING task_id")
                .param(order).param(courier).query(Long.class).single();
        jdbc.sql("INSERT INTO cargo_incident (order_id, task_id, type) VALUES (?, ?, 'LOST')")
                .param(order).param(task).update();
    }

    private void addOutstandingSettlement(long order, long buyer, long seller) {
        jdbc.sql("INSERT INTO payment (order_id, payer_id, amount) VALUES (?, ?, 10)")
                .param(order).param(buyer).update();
        long dispute = jdbc.sql("""
                INSERT INTO dispute (order_id, opener_id, type, description)
                VALUES (?, ?, 'LOST', 'test dispute') RETURNING dispute_id
                """).param(order).param(buyer).query(Long.class).single();
        jdbc.sql("INSERT INTO compensation (dispute_id, recipient_id, admin_id, amount) VALUES (?, ?, ?, 10)")
                .param(dispute).param(buyer).param(seller).update();

        long category = jdbc.sql("INSERT INTO category (name) VALUES ('Test goods') RETURNING category_id")
                .query(Long.class).single();
        long item = jdbc.sql("""
                INSERT INTO item (category_id, name, mc_material, sell_price, buyout_price)
                VALUES (?, 'Test item', 'STONE', 10, 5) RETURNING item_id
                """).param(category).query(Long.class).single();
        long storage = point(UUID.randomUUID().toString(), 0);
        long warehouse = jdbc.sql("""
                INSERT INTO warehouse (name, point_id, capacity) VALUES ('Test warehouse', ?, 10) RETURNING warehouse_id
                """).param(storage).query(Long.class).single();
        long lot = jdbc.sql("""
                INSERT INTO seller_lot (seller_id, item_id, warehouse_id, source_order_id, quantity, sold_quantity, buyout_price)
                VALUES (?, ?, ?, ?, 2, 1, 5) RETURNING lot_id
                """).param(seller).param(item).param(warehouse).param(order).query(Long.class).single();
        jdbc.sql("INSERT INTO seller_payout (seller_id, lot_id, order_id, amount) VALUES (?, ?, ?, 5)")
                .param(seller).param(lot).param(order).update();
    }

    private void settle(long order) {
        jdbc.sql("UPDATE courier_task SET status = 'COMPLETED', completed_at = CURRENT_TIMESTAMP WHERE order_id = ?")
                .param(order).update();
        jdbc.sql("UPDATE cargo_incident SET status = 'RESOLVED', resolved_at = CURRENT_TIMESTAMP WHERE order_id = ?")
                .param(order).update();
        jdbc.sql("UPDATE payment SET status = 'REFUNDED', released_at = CURRENT_TIMESTAMP WHERE order_id = ?")
                .param(order).update();
        jdbc.sql("""
                UPDATE dispute SET status = 'RESOLVED', admin_id = opener_id, closed_at = CURRENT_TIMESTAMP WHERE order_id = ?
                """).param(order).update();
        jdbc.sql("UPDATE compensation SET status = 'PAID' WHERE dispute_id IN (SELECT dispute_id FROM dispute WHERE order_id = ?)")
                .param(order).update();
        jdbc.sql("UPDATE seller_payout SET status = 'PAID', paid_at = CURRENT_TIMESTAMP WHERE order_id = ?")
                .param(order).update();
        jdbc.sql("UPDATE seller_lot SET sold_quantity = quantity WHERE source_order_id = ?")
                .param(order).update();
    }

    /** Registered order participant and the browser authenticated as that account. */
    private record Party(long id, String nickname, Browser browser) {}
}
