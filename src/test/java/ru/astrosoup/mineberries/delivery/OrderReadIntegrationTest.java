package ru.astrosoup.mineberries.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import ru.astrosoup.mineberries.auth.security.AuthCookies;
import ru.astrosoup.mineberries.integration.AbstractIntegrationTest;

/** Verifies order reads through Spring MVC, live cookie authorization, and Liquibase-managed PostgreSQL. */
@SpringBootTest(properties = {
        "mineberries.auth.otp-key=Q0FOTk9UX1VTRV9USGlTX1RFU1RfT05MWV9LRVkhISE=",
        "mineberries.auth.cleanup.cron=-",
        "mineberries.outbox.cleanup.cron=-"
})
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class OrderReadIntegrationTest extends AbstractIntegrationTest {
    private static final String SCHEMA = "delivery_order_reads";
    private static final String VIEW_OWN = "order.view_own";
    private static final String VIEW_ALL = "orders.view_all";
    private static final SecureRandom RANDOM = new SecureRandom();

    @Autowired private JdbcClient jdbc;
    @Autowired private MockMvc mvc;

    @DynamicPropertySource
    static void isolateInfrastructure(DynamicPropertyRegistry registry) {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword()); var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA IF NOT EXISTS " + SCHEMA);
        } catch (SQLException e) {
            throw new IllegalStateException("Could not isolate delivery integration data", e);
        }
        registry.add("spring.liquibase.default-schema", () -> SCHEMA);
        registry.add("spring.datasource.hikari.jdbc-url", () -> {
            var url = POSTGRES.getJdbcUrl();
            return url + (url.contains("?") ? "&" : "?") + "currentSchema=" + SCHEMA;
        });
        registry.add("mineberries.rabbitmq.tasks-queue", () -> "tasks." + SCHEMA);
        registry.add("mineberries.rabbitmq.events-queue", () -> "events." + SCHEMA);
    }

    @BeforeEach
    void verifyFixtureSchema() {
        assertThat(jdbc.sql("SELECT current_schema()").query(String.class).single()).isEqualTo(SCHEMA);
    }

    @Test
    void aParticipantCanPageAndFilterAllThreeRoutesWithoutSeeingOthersOrders() throws Exception {
        var participant = account(VIEW_OWN);
        var stranger = account(VIEW_OWN);
        long purchased = order("WAREHOUSE_TO_PLAYER", "QUEUED", participant.userId(), null);
        long intake = order("PLAYER_TO_WAREHOUSE", "QUEUED", participant.userId(), participant.userId());
        long offered = order("PLAYER_TO_PLAYER", "AWAITING_PAYMENT", stranger.userId(), participant.userId());
        order("WAREHOUSE_TO_PLAYER", "QUEUED", stranger.userId(), null);

        read(participant, get("/orders").param("limit", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].orderId").value(offered))
                .andExpect(jsonPath("$.items[1].orderId").value(intake))
                .andExpect(jsonPath("$.nextCursor").value(intake));
        read(participant, get("/orders").param("limit", "2").param("beforeId", Long.toString(intake)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].orderId").value(purchased))
                .andExpect(jsonPath("$.nextCursor").value(nullValue()));
        read(participant, get("/orders").param("status", "QUEUED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].type").value("PLAYER_TO_WAREHOUSE"))
                .andExpect(jsonPath("$.items[1].type").value("WAREHOUSE_TO_PLAYER"));
        read(participant, get("/orders").param("status", "COMPLETED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty());
    }

    @Test
    void detailsExposeTheRecordedPriceToBothParticipantsButNotToAnotherUser() throws Exception {
        var buyer = account(VIEW_OWN);
        var seller = account(VIEW_OWN);
        var stranger = account(VIEW_OWN);
        long order = order("PLAYER_TO_PLAYER", "AWAITING_PAYMENT", buyer.userId(), seller.userId());
        long item = line(order);
        jdbc.sql("UPDATE item SET sell_price = 12.00 WHERE item_id = ?").param(item).update();

        read(buyer, get("/orders/{orderId}", order))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.order.orderId").value(order))
                .andExpect(jsonPath("$.order.status").value("AWAITING_PAYMENT"))
                .andExpect(jsonPath("$.order.customerId").value(buyer.userId()))
                .andExpect(jsonPath("$.order.sellerId").value(seller.userId()))
                .andExpect(jsonPath("$.order.totalPrice").value(9.0))
                .andExpect(jsonPath("$.pickupPoint.x").value(0))
                .andExpect(jsonPath("$.dropoffPoint.x").value(1))
                .andExpect(jsonPath("$.items[0].itemId").value(item))
                .andExpect(jsonPath("$.items[0].quantity").value(2))
                .andExpect(jsonPath("$.items[0].unitPrice").value(4.5));
        read(seller, get("/orders/{orderId}", order)).andExpect(status().isOk());
        for (long hidden : new long[]{order, Long.MAX_VALUE}) {
            read(stranger, get("/orders/{orderId}", hidden))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("order_not_found"));
            read(stranger, get("/orders/{orderId}/history", hidden))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("order_not_found"));
        }
    }

    @Test
    void historyUsesDatabaseTransitionsAndDoesNotInventACreationEntry() throws Exception {
        var buyer = account(VIEW_OWN);
        long order = order("WAREHOUSE_TO_PLAYER", "AWAITING_PAYMENT", buyer.userId(), null);
        read(buyer, get("/orders/{id}/history", order))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty());
        jdbc.sql("UPDATE delivery_order SET status = ? WHERE order_id = ?").param("AWAITING_PAYMENT").param(order).update();
        jdbc.sql("UPDATE delivery_order SET status = ? WHERE order_id = ?").param("QUEUED").param(order).update();
        jdbc.sql("UPDATE delivery_order SET status = ? WHERE order_id = ?").param("IN_TRANSIT").param(order).update();
        var historyIds = jdbc.sql("SELECT history_id FROM order_status_history WHERE order_id = ? ORDER BY history_id")
                .param(order).query(Long.class).list();
        assertThat(historyIds).hasSize(2);

        read(buyer, get("/orders/{id}/history", order).param("limit", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].oldStatus").value("AWAITING_PAYMENT"))
                .andExpect(jsonPath("$.items[0].newStatus").value("QUEUED"))
                .andExpect(jsonPath("$.items[0].changedAt").isString())
                .andExpect(jsonPath("$.nextCursor").value(historyIds.getFirst()));
        read(buyer, get("/orders/{id}/history", order).param("afterId", historyIds.getFirst().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].newStatus").value("IN_TRANSIT"))
                .andExpect(jsonPath("$.nextCursor").value(nullValue()));
        read(buyer, get("/orders/{id}", order))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.order.status").value("IN_TRANSIT"));
        assertThat(jdbc.sql("SELECT count(*) FROM outbox").query(Long.class).single()).isZero();
    }

    @Test
    void administrativeReadsRequireTheirOwnPermissionAndCanFilterEitherParticipant() throws Exception {
        var buyer = account(VIEW_OWN);
        var seller = account(VIEW_OWN);
        var admin = account(VIEW_ALL);
        long purchase = order("WAREHOUSE_TO_PLAYER", "QUEUED", buyer.userId(), null);
        long offer = order("PLAYER_TO_PLAYER", "AWAITING_PAYMENT", buyer.userId(), seller.userId());
        read(buyer, get("/admin/orders")).andExpect(status().isForbidden());
        read(buyer, get("/admin/orders/{id}", offer)).andExpect(status().isForbidden());
        read(buyer, get("/admin/orders/{id}/history", offer)).andExpect(status().isForbidden());
        read(admin, get("/orders")).andExpect(status().isForbidden());

        read(admin, get("/admin/orders").param("userId", Long.toString(seller.userId())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].orderId").value(offer));
        read(admin, get("/admin/orders").param("userId", Long.toString(buyer.userId())).param("status", "QUEUED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].orderId").value(purchase));
        read(admin, get("/admin/orders/{id}", offer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.order.orderId").value(offer));
        read(admin, get("/admin/orders/{id}/history", offer)).andExpect(status().isOk());
    }

    @Test
    void securityDeniesAnonymousRevokedAndUnprivilegedSessionsAndReadGrantsDoNotAuthorizeWrites() throws Exception {
        var owner = account(VIEW_OWN);
        var selfServiceOnly = account();
        for (String endpoint : new String[]{"/orders", "/admin/orders"}) {
            mvc.perform(get(endpoint).secure(true))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("authentication_required"));
        }
        read(selfServiceOnly, get("/orders")).andExpect(status().isForbidden());
        var csrf = read(owner, get("/auth/csrf")).andExpect(status().isNoContent())
                .andReturn().getResponse().getCookie(AuthCookies.CSRF_COOKIE);
        assertThat(csrf).isNotNull();
        read(owner, post("/orders").cookie(csrf).header(AuthCookies.CSRF_HEADER, csrf.getValue())
                .header("Idempotency-Key", "fixture-read-only").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"type":"WAREHOUSE_TO_PLAYER","dropoff":{"world":"overworld","x":2,"y":64,"z":0},
                         "items":[{"itemId":1,"quantity":1}]}
                        """))
                .andExpect(status().isForbidden());

        jdbc.sql("DELETE FROM user_role WHERE user_id = ?").param(owner.userId()).update();
        read(owner, get("/orders")).andExpect(status().isForbidden());
        jdbc.sql("UPDATE session SET revoked_at = CURRENT_TIMESTAMP WHERE user_id = ?").param(owner.userId()).update();
        read(owner, get("/orders")).andExpect(status().isUnauthorized());
    }

    @Test
    void invalidFiltersAreReportedAndOrderReadsAreDocumentedInOpenApi() throws Exception {
        var owner = account(VIEW_OWN);
        for (var invalid : new MockHttpServletRequestBuilder[]{
                get("/orders").param("limit", "101"), get("/orders").param("beforeId", "0"),
                get("/orders").param("status", "unexpected"), get("/orders/{id}", -1),
                get("/orders/{id}/history", 1).param("afterId", "-1")}) {
            read(owner, invalid).andExpect(status().isBadRequest())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.code").value("invalid_order_query"));
        }
        mvc.perform(get("/v3/api-docs").secure(true))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paths['/orders'].get.security[0].session").isArray())
                .andExpect(jsonPath("$.paths['/orders'].get.responses['200']").exists())
                .andExpect(jsonPath("$.paths['/admin/orders/{orderId}/history'].get").exists());
    }

    private ResultActions read(Caller caller, MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.secure(true).cookie(caller.session()));
    }

    private Caller account(String... permissions) throws Exception {
        long userId = jdbc.sql("INSERT INTO app_user (nickname, password_hash) VALUES (?, '!') RETURNING user_id")
                .param("read_" + UUID.randomUUID().toString().substring(0, 8)).query(Long.class).single();
        for (String permission : permissions) {
            jdbc.sql("INSERT INTO permission (code) VALUES (?) ON CONFLICT DO NOTHING").param(permission).update();
            long role = jdbc.sql("INSERT INTO role (name) VALUES (?) RETURNING role_id")
                    .param(UUID.randomUUID().toString()).query(Long.class).single();
            jdbc.sql("INSERT INTO role_permission SELECT ?, permission_id FROM permission WHERE code = ?")
                    .param(role).param(permission).update();
            jdbc.sql("INSERT INTO user_role (user_id, role_id) VALUES (?, ?)").param(userId).param(role).update();
        }

        // Seed an existing session without substituting a mock principal for the real cookie filter.
        var tokenBytes = new byte[32];
        RANDOM.nextBytes(tokenBytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(tokenBytes);
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(token.getBytes(StandardCharsets.UTF_8)));
        jdbc.sql("""
                INSERT INTO session (user_id, token_hash, created_at, expires_at)
                VALUES (?, ?, CURRENT_TIMESTAMP AT TIME ZONE 'UTC',
                        (CURRENT_TIMESTAMP AT TIME ZONE 'UTC') + INTERVAL '1 hour')
                """).param(userId).param(digest).update();
        return new Caller(userId, new Cookie(AuthCookies.SESSION_COOKIE, token));
    }

    private long order(String type, String status, long buyer, Long seller) {
        String world = "world_" + UUID.randomUUID();
        long pickup = point(world, 0);
        long dropoff = point(world, 1);
        return jdbc.sql("""
                INSERT INTO delivery_order (type, status, customer_id, seller_id, pickup_point_id, dropoff_point_id,
                    total_price) VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING order_id
                """).param(type).param(status).param(buyer).param(seller).param(pickup).param(dropoff)
                .param("PLAYER_TO_WAREHOUSE".equals(type) ? 0 : 9).query(Long.class).single();
    }

    private long point(String world, int x) {
        return jdbc.sql("INSERT INTO point (world, x, y, z) VALUES (?, ?, 64, 0) RETURNING point_id")
                .param(world).param(x).query(Long.class).single();
    }

    private long line(long order) {
        long category = jdbc.sql("INSERT INTO category (name) VALUES (?) RETURNING category_id")
                .param(UUID.randomUUID().toString()).query(Long.class).single();
        long item = jdbc.sql("""
                INSERT INTO item (category_id, name, mc_material, sell_price, buyout_price)
                VALUES (?, 'Diamond', 'minecraft:diamond', 9.00, 4.00) RETURNING item_id
                """).param(category).query(Long.class).single();
        jdbc.sql("INSERT INTO order_item (order_id, item_id, quantity, unit_price) VALUES (?, ?, 2, 4.50)")
                .param(order).param(item).update();
        return item;
    }

    /** A test account and its real session cookie. */
    private record Caller(long userId, Cookie session) {
        @Override public String toString() { return "Caller[" + userId + "]"; }
    }
}
