package ru.astrosoup.mineberries.delivery;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import ru.astrosoup.mineberries.bots.service.Couriers;
import ru.astrosoup.mineberries.integration.AbstractMarketplaceIntegrationTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Vertical order tests; the game side is represented by hand-published contract events. */
class DeliveryWorkflowIntegrationTest extends AbstractMarketplaceIntegrationTest {
    private static final Duration WAIT = Duration.ofSeconds(12);

    @Autowired private Couriers couriers;
    @Autowired private AdjustableClock clock;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        isolate(registry, "marketplace_workflow");
        registry.add("mineberries.delivery.reconcile-interval", () -> "100ms");
        registry.add("mineberries.delivery.dispatch-slots", () -> "2");
        registry.add("mineberries.messaging.deadlines.scan-interval", () -> "100ms");
    }

    @AfterEach
    void resetClockAndReadiness() {
        clock.offset.set(Duration.ZERO);
        jdbc.sql("UPDATE courier SET reported_state = NULL").update();
    }

    @Test
    void warehousePurchaseReservesBeforePaymentAndCompletesWithoutAPlayerPayout() throws Exception {
        var fixture = goods(12);
        var buyer = account("BUYER");
        Map<String, Object> checkout = buy(fixture, 4);
        String key = UUID.randomUUID().toString();
        long id = create(buyer, key, checkout);
        assertThat(create(buyer, key, checkout)).isEqualTo(id);
        write(buyer, json(post("/orders").header("Idempotency-Key", key), buy(fixture, 3))).andExpect(status().isConflict());
        assertThat(balance(fixture, "reserved_quantity")).isEqualTo(4);
        assertThat(jdbc.sql("SELECT count(*) FROM warehouse_work WHERE order_id = ?").param(id).query(Long.class).single()).isZero();
        collect(buyer, id, 40);
        prepareWarehouse(id, fixture, 4, true);
        expectState(id, "QUEUED");
        assertThat(jdbc.sql("SELECT count(*) FROM courier_dispatch WHERE order_id = ?").param(id).query(Long.class).single()).isZero();

        String bot = readyCourier();
        UUID task = dispatch(id);
        move(task, id, bot, "DELIVERED", "NONE", block(fixture.world, 40), amounts(fixture, 4), amounts(fixture, 4), false, 2);
        expectState(id, "DELIVERED");
        assertThat(jdbc.sql("SELECT status FROM payment WHERE order_id = ?").param(id).query(String.class).single()).isEqualTo("FROZEN");
        write(buyer, put("/orders/{id}/receipt", id)).andExpect(status().isNoContent());
        expectState(id, "COMPLETED");
        assertThat(balance(fixture, "quantity")).isEqualTo(8);
        assertThat(balance(fixture, "reserved_quantity")).isZero();
        assertThat(financial(id, "RELEASE", "task_id")).isNull();
        assertThat(financial(id, "RELEASE", "state")).isEqualTo("CONFIRMED");
        var release = warehouseTask(id, "RELEASE");
        var allocation = warehouseTask(id, "ALLOCATE");
        complete(release, 0, Map.of("allocationId", allocation.toString()));
        await().atMost(WAIT).until(() -> jdbc.sql("SELECT cleared_at IS NOT NULL FROM warehouse_parcel WHERE order_id = ?")
                .param(id).query(Boolean.class).single());
        read(buyer, get("/orders/{id}/tracking", id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.deliveredContainer.x").value(40));
    }

    @Test
    void watchdogCancelsUnfundedOrderAndLaterResultCannotReopenIt() throws Exception {
        var fixture = goods(10);
        var buyer = account("BUYER");
        long id = create(buyer, UUID.randomUUID().toString(), buy(fixture, 10));
        UUID job = moneyTask(id, "COLLECT");
        clock.offset.set(Duration.ofMinutes(22));
        await().atMost(WAIT).until(() -> jdbc.sql("SELECT cancel_requested_at IS NOT NULL FROM task WHERE task_id = ?")
                .param(job).query(Boolean.class).single());
        clock.offset.set(Duration.ofMinutes(25));
        expectState(id, "CANCELLED");
        complete(job, 0, Map.of("payerNickname", buyer.nickname(), "amount", 100, "paidAt", clock.instant().toString()));
        assertThat(financial(id, "COLLECT", "state")).isEqualTo("UNKNOWN");
        assertThat(balance(fixture, "reserved_quantity")).isZero();
        assertThat(balance(fixture, "quantity")).isEqualTo(10);
        assertThat(jdbc.sql("SELECT count(*) FROM warehouse_work WHERE order_id = ?").param(id).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM incident WHERE order_id = ? AND type = 'PAYMENT_ERROR'")
                .param(id).query(Long.class).single()).isOne();
    }

    @Test
    void warehouseBuyoutUsesTheQuoteAtVerifiedPickupAndUnloadNeverPaysAgain() throws Exception {
        var fixture = goods(0);
        var seller = account("SELLER");
        long id = create(seller, UUID.randomUUID().toString(), Map.of("type", "PLAYER_TO_WAREHOUSE",
                "pickup", block(fixture.world, 2), "items", List.of(Map.of("itemId", fixture.item, "quantity", 5))));
        var admin = account("ADMIN");
        jdbc.sql("UPDATE item SET buyout_price = 6 WHERE item_id = ?").param(fixture.item).update();
        read(seller, get("/orders/{id}", id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.goodsPrice").value(20.0)).andExpect(jsonPath("$.order.totalPrice").value(0.0));
        var parcel = prepareWarehouse(id, fixture, 5, false);
        String bot = readyCourier();
        UUID task = dispatch(id);
        assertThat(mapper.readTree(jdbc.sql("SELECT payload::text FROM task WHERE task_id = ?").param(task).query(String.class).single())
                .get("allowFallback").asBoolean()).isFalse();
        var cargo = amounts(fixture, 5);
        publish(task, 0, "ACCEPTED", clock.instant(), Map.of("bot", bot));
        expectState(id, "ASSIGNED");
        var at = clock.instant();
        var proof = Map.of("orderId", id, "courierNickname", bot, "container", block(fixture.world, 2),
                "items", cargo, "observedAt", at.toString());
        publish(task, 1, "PROGRESS", at, Map.of("stage", "PICKUP1"));
        var wrong = new HashMap<>(proof);
        wrong.put("items", amounts(fixture, 4));
        publish(task, 2, "PROGRESS", at, Map.of("stage", "PICKUP2", "pickup", wrong));
        wrong.put("items", cargo);
        wrong.put("container", block(fixture.world, 3));
        publish(task, 3, "PROGRESS", at, Map.of("stage", "PICKUP2", "pickup", wrong));
        wrong.put("container", proof.get("container"));
        wrong.put("courierNickname", "DifferentBot");
        publish(task, 4, "PROGRESS", at, Map.of("stage", "PICKUP2", "pickup", wrong));
        await().atMost(WAIT).until(() -> jdbc.sql("SELECT last_event_version FROM task WHERE task_id = ?")
                .param(task).query(Long.class).single() >= 4);
        assertThat(jdbc.sql("SELECT pickup_proof IS NULL AND picked_up_at IS NULL FROM courier_dispatch WHERE order_id = ?")
                .param(id).query(Boolean.class).single()).isTrue();
        assertThat(jdbc.sql("SELECT count(*) FROM financial_operation WHERE order_id = ?").param(id).query(Long.class).single()).isZero();

        publish(task, 5, "PROGRESS", at, Map.of("stage", "PICKUP2", "pickup", proof));
        UUID payment = moneyTask(id, "INTAKE");
        expectState(id, "IN_TRANSIT");
        assertThat(financial(id, "INTAKE", "amount").toString()).isEqualTo("20.00");
        assertThat(jdbc.sql("SELECT count(*) FROM warehouse_work WHERE order_id = ? AND kind = 'INTAKE'")
                .param(id).query(Long.class).single()).isZero();
        write(seller, post("/orders/{id}/cancel", id)).andExpect(status().isConflict());
        confirmPayment(payment, seller, 20);
        publish(task, 5, "PROGRESS", at, Map.of("stage", "PICKUP2", "pickup", proof));
        publish(task, 6, "PROGRESS", at, Map.of("stage", "PICKUP2", "pickup", proof));
        move(task, id, bot, "DELIVERED", "NONE", parcel, cargo, cargo, false, 7);
        UUID unload = warehouseTask(id, "INTAKE");
        complete(unload, 0, Map.of("parcelPoint", parcel, "unloadedItems", amounts(fixture, 4), "remainingItems",
                amounts(fixture, 1), "unloadedAt", clock.instant().toString(), "storage",
                Map.of("stockedItems", amounts(fixture, 4), "quarantinedItems", List.of())));
        expectState(id, "COMPLETED");
        assertThat(balance(fixture, "quantity")).isEqualTo(4);
        assertThat(financial(id, "INTAKE", "amount").toString()).isEqualTo("20.00");
        assertThat(jdbc.sql("SELECT cleared_at IS NULL FROM warehouse_parcel WHERE order_id = ?")
                .param(id).query(Boolean.class).single()).isTrue();
        write(seller, post("/admin/orders/{id}/parcel/release", id)).andExpect(status().isForbidden());
        read(admin, get("/admin/orders/{id}/logistics", id)).andExpect(status().isOk())
                 .andExpect(jsonPath("$.courier.report.disposition").value("DELIVERED"))
                 .andExpect(jsonPath("$.courier.pickupProof.items[0].quantity").value(5))
                 .andExpect(jsonPath("$.warehouse[?(@.kind == 'INTAKE')]").isNotEmpty());
        write(admin, post("/admin/orders/{id}/parcel/release", id)).andExpect(status().isAccepted());
        var release = warehouseTask(id, "RELEASE");
        complete(release, 0, Map.of("allocationId", warehouseTask(id, "ALLOCATE").toString()));
        await().atMost(WAIT).until(() -> jdbc.sql("SELECT cleared_at IS NOT NULL FROM warehouse_parcel WHERE order_id = ?")
                .param(id).query(Boolean.class).single());
        assertThat(jdbc.sql("SELECT count(*) FROM financial_operation WHERE order_id = ? AND kind = 'INTAKE'")
                .param(id).query(Long.class).single()).isOne();
    }

    @Test
    void aTerminalReplayOfPickupProofStillPaysBeforeIntake() throws Exception {
        var fixture = goods(0);
        var seller = account("SELLER");
        var pickup = block(fixture.world, 2);
        long id = create(seller, UUID.randomUUID().toString(), Map.of("type", "PLAYER_TO_WAREHOUSE",
                "pickup", pickup, "items", List.of(Map.of("itemId", fixture.item, "quantity", 5))));
        var parcel = prepareWarehouse(id, fixture, 5, false);
        String bot = readyCourier();
        var task = dispatch(id);
        var at = clock.instant();
        var cargo = amounts(fixture, 5);
        var proof = Map.of("orderId", id, "courierNickname", bot, "container", pickup,
                "items", cargo, "observedAt", at.toString());
        complete(task, 3, Map.of("orderId", id, "courierNickname", bot, "container", parcel, "usedFallback", false,
                "disposition", "DELIVERED", "reason", "NONE", "pickedUpItems", cargo, "locatedItems", cargo,
                "finishedAt", at.toString(), "pickup", proof));
        moneyTask(id, "INTAKE");
        warehouseTask(id, "INTAKE");
        publish(task, 1, "PROGRESS", at, Map.of("stage", "PICKUP2", "pickup", proof));
        expectState(id, "INTAKE");
        assertThat(financial(id, "INTAKE", "amount").toString()).isEqualTo("20.00");
        assertThat(jdbc.sql("SELECT count(*) FROM stock_item WHERE item_id = ?").param(fixture.item).query(Long.class).single()).isZero();
    }

    @Test
    void playerReceiptAndForceCompletionCompeteForExactlyOneSettlementAfterDispute() throws Exception {
        var fixture = goods(0);
        var buyer = account("BUYER");
        var seller = account("SELLER");
        var admin = account("ADMIN");
        var stranger = account("BUYER");
        long id = offer(fixture, buyer, seller);
        read(seller, get("/orders/{id}", id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.goodsPrice").value(75.0)).andExpect(jsonPath("$.deliveryFee").value(10.0))
                .andExpect(jsonPath("$.order.totalPrice").value(85.0));
        assertThat(jdbc.sql("SELECT count(*) FROM financial_operation WHERE order_id = ?").param(id).query(Long.class).single()).isZero();
        write(stranger, json(put("/orders/{id}/offer", id), Map.of("accept", true))).andExpect(status().isNotFound());
        accept(buyer, id);
        var bot = readyCourier();
        UUID task = dispatch(id);
        publish(task, 0, "ACCEPTED", clock.instant(), Map.of("bot", bot));
        publish(task, 1, "PROGRESS", clock.instant(), Map.of("stage", "PICKUP1"));
        publish(task, 2, "PROGRESS", clock.instant(), Map.of("stage", "POS1|5.5|64|0|" + fixture.world));
        expectState(id, "IN_TRANSIT");
        read(stranger, get("/orders/{id}/tracking", id)).andExpect(status().isNotFound());
        await().atMost(WAIT).until(() -> jdbc.sql("SELECT position_at IS NOT NULL FROM courier_dispatch WHERE order_id = ?")
                .param(id).query(Boolean.class).single());
        read(buyer, get("/orders/{id}/tracking", id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.location.position.x").value(5.5)).andExpect(jsonPath("$.pickedUpAt").isNotEmpty());
        move(task, id, bot, "DELIVERED", "NONE", block(fixture.world, 40), amounts(fixture, 3), amounts(fixture, 3), false, 3);
        expectState(id, "DELIVERED");
        String opened = write(buyer, json(post("/orders/{id}/disputes", id), Map.of("type", "DAMAGED", "description", "Some damage")))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        long dispute = mapper.readTree(opened).get("disputeId").asLong();
        write(buyer, put("/orders/{id}/receipt", id)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("dispute_holds_order"));
        write(admin, put("/admin/disputes/{id}/assignment", dispute)).andExpect(status().isNoContent());
        write(admin, json(post("/admin/disputes/{id}/decision", dispute), Map.of("approved", false, "reason", "Cargo verified intact")))
                .andExpect(status().isNoContent());
        var gate = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var one = pool.submit(() -> {
                gate.await();
                return write(buyer, put("/orders/{id}/receipt", id)).andReturn().getResponse().getStatus();
            });
            var two = pool.submit(() -> {
                gate.await();
                return write(admin, json(put("/admin/orders/{id}/force-completion", id), Map.of("reason", "Audited receipt")))
                        .andReturn().getResponse().getStatus();
            });
            gate.countDown();
            assertThat(List.of(one.get(5, TimeUnit.SECONDS), two.get(5, TimeUnit.SECONDS))).containsExactlyInAnyOrder(204, 409);
        }
        UUID payout = moneyTask(id, "RELEASE");
        assertThat(financial(id, "RELEASE", "amount").toString()).isEqualTo("75.00");
        confirmPayment(payout, seller, 75);
        expectState(id, "COMPLETED");
        assertThat(jdbc.sql("SELECT count(*) FROM financial_operation WHERE order_id = ? AND kind IN ('REFUND','RELEASE')")
                .param(id).query(Long.class).single()).isOne();
    }

    @Test
    void blockedDestinationNeedsVerifiedReturnAndOnlySellerPriceIsRefunded() throws Exception {
        var fixture = goods(0);
        var buyer = account("BUYER");
        var seller = account("SELLER");
        long id = offer(fixture, buyer, seller);
        accept(buyer, id);
        var bot = readyCourier();
        UUID task = dispatch(id);
        publish(task, 0, "ACCEPTED", clock.instant(), Map.of("bot", bot));
        publish(task, 1, "PROGRESS", clock.instant(), Map.of("stage", "PICKUP1"));
        publish(task, 2, "PROGRESS", clock.instant(), Map.of("stage", "BLOCKED1"));
        expectState(id, "WAITING_RECIPIENT");
        assertThat(jdbc.sql("SELECT count(*) FROM financial_operation WHERE order_id = ? AND kind = 'REFUND'")
                .param(id).query(Long.class).single()).isZero();
        move(task, id, bot, "RETURNED", "BLOCKED_DROPOFF", block(fixture.world, 2), amounts(fixture, 3), amounts(fixture, 3), false, 3);
        UUID refund = moneyTask(id, "REFUND");
        assertThat(financial(id, "REFUND", "amount").toString()).isEqualTo("75.00");
        confirmPayment(refund, buyer, 75);
        expectState(id, "CANCELLED");
    }

    @Test
    void confirmedWarehouseLossRecordsAShortfallAndLinksOneRefundToASystemCase() throws Exception {
        var fixture = goods(20);
        var buyer = account("BUYER");
        long id = create(buyer, UUID.randomUUID().toString(), buy(fixture, 3));
        collect(buyer, id, 30);
        prepareWarehouse(id, fixture, 3, true);
        String bot = readyCourier();
        UUID task = dispatch(id);
        publish(task, 0, "ACCEPTED", clock.instant(), Map.of("bot", bot));
        publish(task, 1, "PROGRESS", clock.instant(), Map.of("stage", "DEATH1"));
        expectState(id, "RECOVERING");
        assertThat(jdbc.sql("SELECT count(*) FROM warehouse_shortfall WHERE order_id = ?").param(id).query(Long.class).single()).isZero();
        move(task, id, bot, "LOST", "NONE", null, amounts(fixture, 3), List.of(), false, 2);
        UUID refund = moneyTask(id, "REFUND");
        assertThat(jdbc.sql("SELECT quantity FROM warehouse_shortfall WHERE order_id = ?").param(id).query(Integer.class).single())
                .isEqualTo(3);
        assertThat(jdbc.sql("""
                SELECT count(*) FROM dispute d JOIN financial_operation o ON d.refund_operation_id = o.operation_id
                WHERE d.order_id = ? AND d.source = 'SYSTEM_LOSS' AND d.opener_id IS NULL AND o.kind = 'REFUND'
                """).param(id).query(Long.class).single()).isOne();
        confirmPayment(refund, buyer, 30);
        expectState(id, "CANCELLED");
        assertThat(balance(fixture, "quantity")).isEqualTo(17);
        assertThat(jdbc.sql("SELECT count(*) FROM courier_dispatch WHERE order_id = ?").param(id).query(Long.class).single()).isOne();
    }

    @Test
    void dispatchBudgetPersistsQueueAndPreAssignmentCancellationDoesNotKeepTheFee() throws Exception {
        var fixture = goods(0);
        var seller = account("SELLER");
        var buyer = account("BUYER");
        var otherBuyer = account("BUYER");
        read(seller, get("/account/buyers/{nickname}", buyer.nickname())).andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(buyer.userId()));
        read(buyer, get("/account/buyers/{nickname}", otherBuyer.nickname())).andExpect(status().isForbidden());
        long first = offer(fixture, buyer, seller);
        accept(buyer, first);
        var bots = readyCouriers(2);
        UUID job = dispatch(first);

        long second = offer(fixture, otherBuyer, seller);
        accept(otherBuyer, second);
        expectState(second, "QUEUED");
        assertThat(jdbc.sql("SELECT count(*) FROM courier_dispatch WHERE order_id = ?")
                .param(second).query(Long.class).single()).isZero();
        write(buyer, post("/orders/{id}/cancel", first)).andExpect(status().isAccepted());
        await().atMost(WAIT).until(() -> jdbc.sql("SELECT EXISTS (SELECT 1 FROM outbox WHERE message_id = ? AND kind = 'cancel' AND sent_at IS NOT NULL)")
                .param(job).query(Boolean.class).single());
        move(job, first, null, "NOT_PICKED_UP", "CANCELLATION", block(fixture.world, 2), List.of(), List.of(), false, 0);
        UUID one = moneyTask(first, "REFUND");
        assertThat(financial(first, "REFUND", "amount").toString()).isEqualTo("85.00");
        confirmPayment(one, buyer, 85);
        expectState(first, "CANCELLED");
        UUID next = dispatch(second);
        move(next, second, bots.getLast(), "EMPTY_PICKUP", "NONE", block(fixture.world, 2), List.of(), List.of(), false, 0);
        UUID two = moneyTask(second, "REFUND");
        assertThat(financial(second, "REFUND", "amount").toString()).isEqualTo("75.00");
        confirmPayment(two, otherBuyer, 75);
        expectState(second, "CANCELLED");
    }

    @Test
    void rejectedWarehouseFallbackHasNoIntakeOrAutomaticAward() throws Exception {
        var fixture = goods(0);
        var seller = account("SELLER");
        long id = create(seller, UUID.randomUUID().toString(), Map.of("type", "PLAYER_TO_WAREHOUSE",
                "pickup", block(fixture.world, 2), "items", List.of(Map.of("itemId", fixture.item, "quantity", 5))));
        prepareWarehouse(id, fixture, 5, false);
        String bot = readyCourier();
        var cargo = amounts(fixture, 5);
        move(dispatch(id), id, bot, "DELIVERED", "NONE", block(fixture.world, 42), cargo, cargo, true, 0);
        expectState(id, "REVIEW");
        assertThat(jdbc.sql("SELECT count(*) FROM financial_operation WHERE order_id = ?").param(id).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM warehouse_work WHERE order_id = ? AND kind = 'INTAKE'")
                .param(id).query(Long.class).single()).isZero();
    }

    @Test
    void verifiedIntakeLossClosesWithoutAutomaticMoneyAndStillAllowsAFormalClaim() throws Exception {
        var fixture = goods(0);
        var seller = account("SELLER");
        long id = create(seller, UUID.randomUUID().toString(), Map.of("type", "PLAYER_TO_WAREHOUSE",
                "pickup", block(fixture.world, 2), "items", List.of(Map.of("itemId", fixture.item, "quantity", 5))));
        prepareWarehouse(id, fixture, 5, false);
        String bot = readyCourier();
        move(dispatch(id), id, bot, "LOST", "NONE", null, amounts(fixture, 5), List.of(), false, 0);
        expectState(id, "CANCELLED");
        assertThat(jdbc.sql("SELECT count(*) FROM financial_operation WHERE order_id = ?").param(id).query(Long.class).single()).isZero();
        write(seller, json(post("/orders/{id}/disputes", id), Map.of("type", "LOST", "description", "Verified loss claim")))
                .andExpect(status().isCreated());
        assertThat(jdbc.sql("SELECT count(*) FROM compensation").query(Long.class).single()).isZero();
    }

    private void accept(Caller buyer, long id) throws Exception {
        write(buyer, json(put("/orders/{id}/offer", id), Map.of("accept", true))).andExpect(status().isNoContent());
        collect(buyer, id, 85);
    }

    private long offer(Goods fixture, Caller buyer, Caller seller) throws Exception {
        return create(seller, UUID.randomUUID().toString(), Map.of("type", "PLAYER_TO_PLAYER", "buyerId", buyer.userId(),
                "pickup", block(fixture.world, 2), "dropoff", block(fixture.world, 40), "sellerPrice", 75,
                "items", List.of(Map.of("itemId", fixture.item, "quantity", 3))));
    }

    private long create(Caller caller, String key, Map<String, Object> input) throws Exception {
        var body = write(caller, json(post("/orders").header("Idempotency-Key", key), input)).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return mapper.readTree(body).get("orderId").asLong();
    }

    private Map<String, Object> buy(Goods fixture, int quantity) {
        return Map.of("type", "WAREHOUSE_TO_PLAYER", "dropoff", block(fixture.world, 40),
                "items", List.of(Map.of("itemId", fixture.item, "quantity", quantity)));
    }

    private Map<String, Object> prepareWarehouse(long order, Goods fixture, int qty, boolean outbound) {
        UUID allocate = warehouseTask(order, "ALLOCATE");
        long site = jdbc.sql("SELECT warehouse_id FROM warehouse_reservation WHERE order_id = ?").param(order).query(Long.class).single();
        var world = jdbc.sql("SELECT world FROM warehouse JOIN point USING (point_id) WHERE warehouse_id = ?")
                .param(site).query(String.class).single();
        var parcel = block(world, 20 + (int) (order % 20));
        complete(allocate, 0, Map.of("warehouseId", site, "parcelPoint", parcel));
        if (outbound) complete(warehouseTask(order, "LOAD"), 0, Map.of("parcelPoint", parcel, "loadedItems", amounts(fixture, qty),
                "missingItems", List.of(), "loadedAt", clock.instant().toString()));
        return parcel;
    }

    private void collect(Caller payer, long id, int amount) {
        complete(moneyTask(id, "COLLECT"), 0, Map.of("payerNickname", payer.nickname(), "amount", amount, "paidAt", clock.instant().toString()));
    }

    private void confirmPayment(UUID task, Caller receiver, int amount) {
        var report = Map.of("recipientNickname", receiver.nickname(), "amount", amount, "paidAt", clock.instant().toString());
        complete(task, 0, report);
        complete(task, 0, report);
    }

    private void complete(UUID task, long version, Map<String, ?> payload) {
        publish(task, version, "COMPLETED", clock.instant(), payload);
    }

    private void move(UUID task, long order, String bot, String disposition, String reason, Map<String, Object> at,
                      List<Map<String, Object>> picked, List<Map<String, Object>> located, boolean fallback, long version) {
        var result = new java.util.LinkedHashMap<String, Object>();
        result.putAll(Map.of("orderId", order, "disposition", disposition, "reason", reason,
                "pickedUpItems", picked, "locatedItems", located, "usedFallback", fallback, "finishedAt", clock.instant().toString()));
        result.put("courierNickname", bot);
        result.put("container", at);
        complete(task, version, result);
    }

    private void expectState(long order, String state) {
        await().atMost(WAIT).untilAsserted(() -> assertThat(jdbc.sql("SELECT status FROM delivery_order WHERE order_id = ?")
                .param(order).query(String.class).single()).isEqualTo(state));
    }

    private String readyCourier() throws Exception { return readyCouriers(1).getFirst(); }

    private List<String> readyCouriers(int count) throws Exception {
        var admin = account("ADMIN");
        var bots = new java.util.ArrayList<String>();
        for (int i = 0; i < count; i++) {
            String bot = "bot_" + UUID.randomUUID().toString().substring(0, 8);
            jdbc.sql("INSERT INTO courier (mc_nickname, registration, created_by) VALUES (?, 'REGISTERED', ?)")
                    .param(bot).param(admin.userId()).update();
            bots.add(bot);
        }
        couriers.poll();
        UUID sample = expectTask("SELECT message_id FROM courier_registry_poll WHERE message_id IS NOT NULL");
        complete(sample, 0, Map.of("observedAt", clock.instant().toString(), "couriers", bots.stream().map(
                bot -> Map.of("nickname", bot, "state", "READY", "position", block("overworld", 8))).toList()));
        await().atMost(WAIT).until(() -> !jdbc.sql("SELECT message_id IS NOT NULL FROM courier_registry_poll").query(Boolean.class).single());
        return bots;
    }

    private UUID moneyTask(long order, String kind) {
        return expectTask("SELECT task_id FROM financial_operation WHERE order_id = ? AND kind = ? AND task_id IS NOT NULL", order, kind);
    }

    private UUID warehouseTask(long order, String kind) {
        return expectTask("SELECT message_id FROM warehouse_work WHERE order_id = ? AND kind = ?", order, kind);
    }

    private UUID dispatch(long order) { return expectTask("SELECT message_id FROM courier_dispatch WHERE order_id = ?", order); }

    private UUID expectTask(String sql, Object... args) {
        var id = await().atMost(WAIT).until(() -> jdbc.sql(sql).params(args).query(UUID.class).optional().orElse(null), java.util.Objects::nonNull);
        await().atMost(WAIT).until(() -> jdbc.sql("SELECT sent_at IS NOT NULL FROM outbox WHERE message_id = ?")
                .param(id).query(Boolean.class).single());
        return id;
    }

    private Object financial(long order, String kind, String field) {
        return jdbc.sql("SELECT " + field + " FROM financial_operation WHERE order_id = ? AND kind = ?")
                .param(order).param(kind).query((r, n) -> java.util.Optional.ofNullable(r.getObject(1))).single().orElse(null);
    }

    private int balance(Goods fixture, String field) {
        return jdbc.sql("SELECT " + field + " FROM stock_item WHERE item_id = ?").param(fixture.item).query(Integer.class).single();
    }

    private Goods goods(int stock) {
        String key = UUID.randomUUID().toString().substring(0, 8);
        String world = "world_" + key;
        long location = pointId(world);
        long category = jdbc.sql("INSERT INTO category(name) VALUES (?) RETURNING category_id").param(key).query(Long.class).single();
        long item = jdbc.sql("""
                INSERT INTO item (category_id, name, mc_material, sell_price, buyout_price) VALUES (?, ?, ?, 10, 4) RETURNING item_id
                """).param(category).param(key).param("minecraft:" + key).query(Long.class).single();
        long site = jdbc.sql("INSERT INTO warehouse (name, point_id, capacity) VALUES (?, ?, 100) RETURNING warehouse_id")
                .param(key).param(location).query(Long.class).single();
        if (stock > 0) jdbc.sql("INSERT INTO stock_item (warehouse_id,item_id,quantity) VALUES (?,?,?)").param(site).param(item).param(stock).update();
        return new Goods(world, item, "minecraft:" + key);
    }

    private long pointId(String world) { return super.point(world, 0); }

    private static Map<String, Object> block(String world, int x) { return Map.of("world", world, "x", x, "y", 64, "z", 0); }

    private static List<Map<String, Object>> amounts(Goods fixture, int quantity) {
        return List.of(Map.of("itemId", fixture.item, "material", fixture.material, "quantity", quantity));
    }

    /** Independent catalog material and world fixture. */
    private record Goods(String world, long item, String material) {}

    /** Runs the exact production deadline watchdog against a clock the test can advance. */
    @TestConfiguration
    static class TestClock {
        @Bean @Primary AdjustableClock controlledClock() { return new AdjustableClock(); }
    }

    /** Advances UTC wall-clock time without sleeping or changing the database server. */
    static final class AdjustableClock extends Clock {
        final AtomicReference<Duration> offset = new AtomicReference<>(Duration.ZERO);
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.offset(Clock.system(zone), offset.get()); }
        @Override public Instant instant() { return Instant.now().plus(offset.get()); }
    }
}
