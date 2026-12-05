package ru.astrosoup.mineberries.warehouse;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import ru.astrosoup.mineberries.integration.AbstractMarketplaceIntegrationTest;
import ru.astrosoup.mineberries.support.web.ApiProblem;
import ru.astrosoup.mineberries.warehouse.model.WarehouseViews.Line;
import ru.astrosoup.mineberries.warehouse.service.Warehouses;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Covers one-site stock reservations, immutable scan observations, and verified intake. */
class WarehouseIntegrationTest extends AbstractMarketplaceIntegrationTest {
    @Autowired private Warehouses warehouses;
    @Autowired private PlatformTransactionManager transactions;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) { isolate(registry, "marketplace_warehouse"); }

    @Test
    void competingOrdersCannotReserveTheSameStock() throws Exception {
        var fixture = catalog();
        stock(fixture, 12);
        var buyer = account("BUYER");
        long first = order("WAREHOUSE_TO_PLAYER", "AWAITING_PAYMENT", buyer.userId(), null, 100);
        long second = order("WAREHOUSE_TO_PLAYER", "AWAITING_PAYMENT", buyer.userId(), null, 100);
        line(first, fixture.item, 10);
        line(second, fixture.item, 10);
        var gate = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var one = pool.submit(() -> tryReserve(gate, first, fixture));
            var two = pool.submit(() -> tryReserve(gate, second, fixture));
            gate.countDown();
            assertThat(List.of(one.get(5, TimeUnit.SECONDS), two.get(5, TimeUnit.SECONDS))).containsExactlyInAnyOrder(true, false);
        }
        mvc.perform(get("/catalog/items").param("query", fixture.name))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].available").value(2))
                .andExpect(jsonPath("$[0].buyoutPrice").doesNotExist());
        read(buyer, get("/admin/warehouses/{id}/stock", fixture.warehouse)).andExpect(status().isForbidden());
    }

    @Test
    void staleInventoryPersistsItsReportWithoutHidingOrOverwritingNewStock() throws Exception {
        var fixture = catalog();
        stock(fixture, 15);
        long check = Long.parseLong(write(fixture.admin, post("/admin/warehouses/{id}/inventory", fixture.warehouse))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString());
        var task = jdbc.sql("SELECT message_id FROM inventory_check WHERE check_id = ?").param(check).query(UUID.class).single();
        sent(task);
        stock(fixture, 22);
        var at = Instant.now();
        publish(task, 0, "COMPLETED", at, Map.of("warehouseId", fixture.warehouse,
                "actualItems", List.of(amount(fixture, 2)), "discrepancies", List.of(), "completedAt", at.toString()));
        processed(task);
        assertThat(jdbc.sql("SELECT stale FROM inventory_check WHERE check_id = ?").param(check).query(Boolean.class).single()).isTrue();
        assertThat(jdbc.sql("SELECT count(*) FROM inventory_discrepancy WHERE check_id = ?").param(check).query(Long.class).single()).isOne();
        assertThat(quantity(fixture)).isEqualTo(22);
        read(fixture.admin, get("/admin/warehouses/{site}/inventory/{id}/discrepancies", fixture.warehouse, check))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].expected").value(15))
                .andExpect(jsonPath("$[0].actual").value(2));
        mvc.perform(get("/catalog/items/{id}", fixture.item)).andExpect(status().isOk()).andExpect(jsonPath("$.available").value(22));
    }

    @Test
    void unloadCapsPurchaseAtDeclaredQuantityAndRetainsSurplusAndRemainderForReview() throws Exception {
        var fixture = catalog();
        var seller = account("SELLER");
        long order = order("PLAYER_TO_WAREHOUSE", "QUEUED", seller.userId(), seller.userId(), 0);
        line(order, fixture.item, 4);
        inTransaction(() -> {
            warehouses.reserve(order, fixture.warehouse, true);
            warehouses.allocateParcel(order);
        });
        var allocation = work(order, "ALLOCATE");
        var point = Map.of("world", fixture.world, "x", 2, "y", 64, "z", 0);
        publish(allocation, 0, "COMPLETED", Instant.now(), Map.of("warehouseId", fixture.warehouse, "parcelPoint", point));
        processed(allocation);
        assertThat(jdbc.sql("SELECT count(*) FROM financial_operation WHERE order_id = ?")
                .param(order).query(Long.class).single()).isZero();
        write(fixture.admin, json(patch("/admin/catalog/items/{id}", fixture.item),
                Map.of("categoryId", fixture.category, "name", fixture.name, "buyoutPrice", 6))).andExpect(status().isOk());
        inTransaction(() -> warehouses.unload(order, true));

        var intake = work(order, "INTAKE");
        var report = Map.of("parcelPoint", point, "unloadedItems", List.of(amount(fixture, 7)),
                "remainingItems", List.of(amount(fixture, 1)), "unloadedAt", Instant.now().toString(),
                "storage", Map.of("stockedItems", List.of(amount(fixture, 4)), "quarantinedItems", List.of(amount(fixture, 3))));
        publish(intake, 0, "COMPLETED", Instant.now(), report);
        publish(intake, 0, "COMPLETED", Instant.now(), report);
        processed(intake);
        assertThat(quantity(fixture)).isEqualTo(4);
        assertThat(jdbc.sql("SELECT amount::int FROM financial_operation WHERE order_id = ? AND kind = 'INTAKE'")
                .param(order).query(Integer.class).single()).isEqualTo(24);
        assertThat(jdbc.sql("SELECT unit_price::int FROM warehouse_intake_line WHERE order_id = ?")
                .param(order).query(Integer.class).single()).isEqualTo(6);
        assertThat(jdbc.sql("SELECT cleared_at IS NULL FROM warehouse_parcel WHERE order_id = ?")
                .param(order).query(Boolean.class).single()).isTrue();
        assertThat(jdbc.sql("SELECT count(*) FROM incident WHERE order_id = ?").param(order).query(Long.class).single()).isOne();
        assertThat(quarantine(fixture)).isOne();
        write(seller, json(put("/admin/warehouses/{id}/quarantine", fixture.warehouse),
                Map.of("slots", 0, "reason", "Physically cleared"))).andExpect(status().isForbidden());
        write(fixture.admin, json(put("/admin/warehouses/{id}/quarantine", fixture.warehouse),
                Map.of("slots", 0, "reason", "Physically cleared"))).andExpect(status().isNoContent());
        assertThat(quarantine(fixture)).isZero();
        assertThat(quantity(fixture)).isEqualTo(4);
    }

    private boolean tryReserve(CountDownLatch gate, long order, Fixture fixture) throws Exception {
        gate.await();
        try {
            inTransaction(() -> {
                var site = warehouses.select(List.of(new Line(fixture.item, 10)), false);
                warehouses.reserve(order, site.warehouseId(), false);
            });
            return true;
        } catch (ApiProblem insufficient) {
            assertThat(insufficient.getCode()).isEqualTo("insufficient_single_warehouse_stock");
            return false;
        }
    }

    private Fixture catalog() throws Exception {
        var admin = account("ADMIN");
        String key = UUID.randomUUID().toString().substring(0, 8);
        long category = Long.parseLong(write(admin, json(post("/admin/catalog/categories"), Map.of("name", key)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString());
        var body = write(admin, json(post("/admin/catalog/items"), Map.of("categoryId", category, "name", key,
                "material", "minecraft:" + key, "sellPrice", 10, "buyoutPrice", 4, "stackSize", 16)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        long item = mapper.readTree(body).get("itemId").asLong();
        String world = "world_" + key;
        body = write(admin, json(post("/admin/warehouses"), Map.of("name", key, "capacity", 50,
                "point", Map.of("world", world, "x", 0, "y", 64, "z", 0))))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return new Fixture(admin, category, item, mapper.readTree(body).get("warehouseId").asLong(), key, world);
    }

    private void stock(Fixture fixture, int quantity) throws Exception {
        write(fixture.admin, json(put("/admin/warehouses/{id}/stock/{item}", fixture.warehouse, fixture.item),
                Map.of("quantity", quantity, "reason", "Physical count"))).andExpect(status().isNoContent());
    }

    private int quantity(Fixture fixture) {
        return jdbc.sql("SELECT quantity FROM stock_item WHERE warehouse_id = ? AND item_id = ?")
                .param(fixture.warehouse).param(fixture.item).query(Integer.class).single();
    }

    private long quarantine(Fixture fixture) {
        return jdbc.sql("SELECT quarantine_slots FROM warehouse WHERE warehouse_id = ?")
                .param(fixture.warehouse).query(Long.class).single();
    }

    private void line(long order, long item, int quantity) {
        jdbc.sql("INSERT INTO order_item (order_id, item_id, quantity, unit_price) VALUES (?, ?, ?, 0)")
                .param(order).param(item).param(quantity).update();
    }

    private static Map<String, Object> amount(Fixture fixture, int quantity) {
        return Map.of("itemId", fixture.item, "material", "minecraft:" + fixture.name, "quantity", quantity);
    }

    private void inTransaction(Runnable action) { new TransactionTemplate(transactions).executeWithoutResult(s -> action.run()); }

    private UUID work(long order, String kind) {
        return sent(jdbc.sql("SELECT message_id FROM warehouse_work WHERE order_id = ? AND kind = ?")
                .param(order).param(kind).query(UUID.class).single());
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

    /** Independent catalog/warehouse values; the shared schema needs no cleanup between scenarios. */
    private record Fixture(Caller admin, long category, long item, long warehouse, String name, String world) {}
}
