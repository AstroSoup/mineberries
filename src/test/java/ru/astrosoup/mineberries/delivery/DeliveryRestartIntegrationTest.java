package ru.astrosoup.mineberries.delivery;

import java.math.BigDecimal;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import ru.astrosoup.mineberries.MineberriesApplication;
import ru.astrosoup.mineberries.auth.model.SessionIdentity;
import ru.astrosoup.mineberries.delivery.model.OrderCommands.Create;
import ru.astrosoup.mineberries.delivery.model.OrderViews.Route;
import ru.astrosoup.mineberries.delivery.service.OrderPlacement;
import ru.astrosoup.mineberries.delivery.service.OrderWorkflow;
import ru.astrosoup.mineberries.integration.AbstractIntegrationTest;
import ru.astrosoup.mineberries.messaging.common.domain.WorldPoint;
import ru.astrosoup.mineberries.warehouse.model.WarehouseViews.Line;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Recreates all Service A beans after pickup with the same PostgreSQL and RabbitMQ state. */
class DeliveryRestartIntegrationTest extends AbstractIntegrationTest {
    private static final String SCHEMA = "marketplace_restart";
    private static final String EVENTS = "events." + SCHEMA;
    private static final Duration WAIT = Duration.ofSeconds(12);
    private static final WorldPoint PICKUP = new WorldPoint("overworld", 2, 64, 0);
    private static final WorldPoint DROPOFF = new WorldPoint("overworld", 30, 64, 0);
    private static final String BOT = "restart_bot";
    private static final String BUYER = "restart_buyer";
    private static final String SELLER = "restart_seller";

    @Test
    void durablePickupSurvivesProcessRestartAndCooperativeReturnRefundsOnce() throws Exception {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + SCHEMA);
        }
        long id;
        long item;
        UUID job;
        SessionIdentity buyer;
        try (var first = start()) {
            var jdbc = first.getBean(JdbcClient.class);
            buyer = account(jdbc, BUYER, "BUYER");
            var seller = account(jdbc, SELLER, "SELLER");
            var operator = account(jdbc, "restart_admin", "ADMIN");
            long category = jdbc.sql("INSERT INTO category(name) VALUES ('restart') RETURNING category_id").query(Long.class).single();
            item = jdbc.sql("""
                    INSERT INTO item (category_id,name,mc_material,sell_price,buyout_price) VALUES (?, 'Gold', 'GOLD_INGOT', 5, 2)
                    RETURNING item_id
                    """).param(category).query(Long.class).single();
            jdbc.sql("""
                    INSERT INTO courier (mc_nickname, created_by, registration, reported_state, registry_at)
                    VALUES (?, ?, 'REGISTERED', 'READY', now())
                    """).param(BOT).param(operator.userId()).update();
            var placed = first.getBean(OrderPlacement.class).create(seller, "restart-fixture",
                    new Create(Route.PLAYER_TO_PLAYER, buyer.userId(), PICKUP, DROPOFF, List.of(new Line(item, 3)), new BigDecimal("75")));
            id = placed.orderId();
            first.getBean(OrderWorkflow.class).decideOffer(buyer, id, true);
            var collect = sent(jdbc, "SELECT task_id FROM financial_operation WHERE order_id = ? AND kind = 'COLLECT'", id);
            event(first, collect, 0, "COMPLETED", Map.of("payerNickname", BUYER, "amount", 85, "paidAt", Instant.now().toString()));
            job = sent(jdbc, "SELECT message_id FROM courier_dispatch WHERE order_id = ?", id);
            event(first, job, 0, "ACCEPTED", Map.of("bot", BOT));
            event(first, job, 1, "PROGRESS", Map.of("stage", "PICKUP1"));
            event(first, job, 2, "PROGRESS", Map.of("stage", "POS1|7|64|0|overworld"));
            await().atMost(WAIT).until(() -> first.getBean(OrderWorkflow.class).tracking(buyer, id, false).location() != null);
            assertThat(first.getBean(OrderWorkflow.class).tracking(buyer, id, false).pickedUpAt()).isNotNull();
        }

        try (var second = start()) {
            var jdbc = second.getBean(JdbcClient.class);
            var workflow = second.getBean(OrderWorkflow.class);
            var view = workflow.tracking(buyer, id, false);
            assertThat(view.pickedUpAt()).isNotNull();
            assertThat(view.location().position().x()).isEqualTo(7);
            workflow.cancel(buyer, id);
            await().atMost(WAIT).until(() -> jdbc.sql("""
                    SELECT sent_at IS NOT NULL FROM outbox WHERE message_id = ? AND kind = 'cancel'
                    """).param(job).query(Boolean.class).optional().orElse(false));
            assertThat(jdbc.sql("SELECT count(*) FROM financial_operation WHERE order_id = ? AND kind = 'REFUND'")
                    .param(id).query(Long.class).single()).isZero();
            event(second, job, 1, "PROGRESS", Map.of("stage", "POS1|9|64|0|overworld"));
            var items = List.of(Map.of("itemId", item, "material", "minecraft:gold_ingot", "quantity", 3));
            var returned = Map.of("orderId", id, "courierNickname", BOT, "disposition", "RETURNED", "reason", "CANCELLATION",
                    "container", PICKUP, "usedFallback", false, "pickedUpItems", items, "locatedItems", items,
                    "finishedAt", Instant.now().toString());
            event(second, job, 3, "COMPLETED", returned);
            event(second, job, 3, "COMPLETED", returned);
            var refund = sent(jdbc, "SELECT task_id FROM financial_operation WHERE order_id = ? AND kind = 'REFUND'", id);
            assertThat(jdbc.sql("SELECT amount::int FROM financial_operation WHERE task_id = ?").param(refund).query(Integer.class).single())
                    .isEqualTo(85);
            event(second, refund, 0, "COMPLETED", Map.of("recipientNickname", BUYER, "amount", 85, "paidAt", Instant.now().toString()));
            await().atMost(WAIT).until(() -> workflow.tracking(buyer, id, false).state().equals("CANCELLED"));
            assertThat(workflow.tracking(buyer, id, false).location().position().x()).isEqualTo(7);
            assertThat(jdbc.sql("SELECT count(*) FROM courier_dispatch WHERE order_id = ?").param(id).query(Long.class).single()).isOne();
        }
    }

    private static ConfigurableApplicationContext start() {
        var url = POSTGRES.getJdbcUrl();
        return new SpringApplicationBuilder(MineberriesApplication.class).properties(Map.ofEntries(
                Map.entry("server.port", "0"),
                Map.entry("spring.datasource.url", url + (url.contains("?") ? "&" : "?") + "currentSchema=" + SCHEMA),
                Map.entry("spring.datasource.username", POSTGRES.getUsername()),
                Map.entry("spring.datasource.password", POSTGRES.getPassword()),
                Map.entry("spring.liquibase.default-schema", SCHEMA),
                Map.entry("spring.rabbitmq.host", RABBITMQ.getHost()),
                Map.entry("spring.rabbitmq.port", RABBITMQ.getAmqpPort()),
                Map.entry("spring.rabbitmq.username", RABBITMQ.getAdminUsername()),
                Map.entry("spring.rabbitmq.password", RABBITMQ.getAdminPassword()),
                Map.entry("mineberries.rabbitmq.tasks-queue", "tasks." + SCHEMA),
                Map.entry("mineberries.rabbitmq.events-queue", EVENTS),
                Map.entry("mineberries.auth.otp-key", "Q0FOTk9UX1VTRV9USGlTX1RFU1RfT05MWV9LRVkhISE="),
                Map.entry("mineberries.warehouse.inventory-cron", "-"),
                Map.entry("mineberries.delivery.reconcile-interval", "100ms"),
                Map.entry("mineberries.courier.registry-interval", "1h"),
                Map.entry("mineberries.outbox.relay.interval", "100ms")
        )).run();
    }

    private static SessionIdentity account(JdbcClient jdbc, String nickname, String role) {
        long id = jdbc.sql("INSERT INTO app_user (nickname,password_hash) VALUES (?, '!') RETURNING user_id")
                .param(nickname).query(Long.class).single();
        jdbc.sql("INSERT INTO user_role (user_id, role_id) SELECT ?, role_id FROM role WHERE name = ?")
                .param(id).param(role).update();
        return new SessionIdentity(UUID.randomUUID(), id);
    }

    private static UUID sent(JdbcClient jdbc, String query, long order) {
        var id = await().atMost(WAIT).until(() -> jdbc.sql(query).param(order).query(UUID.class).optional().orElse(null),
                java.util.Objects::nonNull);
        await().atMost(WAIT).until(() -> jdbc.sql("SELECT EXISTS (SELECT 1 FROM outbox WHERE message_id = ? AND sent_at IS NOT NULL)")
                .param(id).query(Boolean.class).single());
        return id;
    }

    private static void event(ConfigurableApplicationContext app, UUID id, long version, String type, Map<String, ?> payload) {
        var body = app.getBean(ObjectMapper.class).writeValueAsBytes(Map.of("messageId", id, "version", version,
                "type", type, "occurredAt", Instant.now().toString(), "payload", payload));
        var properties = new MessageProperties();
        properties.setContentType("application/json");
        app.getBean(RabbitTemplate.class).send(EVENTS, new Message(body, properties));
    }
}
