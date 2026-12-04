package ru.astrosoup.mineberries.integration;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

import jakarta.servlet.http.Cookie;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import ru.astrosoup.mineberries.auth.security.AuthCookies;
import tools.jackson.databind.ObjectMapper;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Runs Service A with real PostgreSQL, RabbitMQ, Spring Security and independent test schemas and queues. */
@SpringBootTest(properties = {
        "mineberries.auth.otp-key=Q0FOTk9UX1VTRV9USGlTX1RFU1RfT05MWV9LRVkhISE=",
        "mineberries.auth.cleanup.cron=-",
        "mineberries.outbox.cleanup.cron=-",
        "mineberries.warehouse.inventory-cron=-",
        "mineberries.warehouse.change-scan=1h",
        "mineberries.courier.registry-interval=1h",
        "mineberries.outbox.relay.interval=100ms"
})
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public abstract class AbstractMarketplaceIntegrationTest extends AbstractIntegrationTest {
    private static final SecureRandom RANDOM = new SecureRandom();

    @Autowired protected JdbcClient jdbc;
    @Autowired protected MockMvc mvc;
    @Autowired protected ObjectMapper mapper;
    @Autowired protected RabbitTemplate rabbit;
    @Value("${mineberries.rabbitmq.tasks-queue}") protected String tasksQueue;
    @Value("${mineberries.rabbitmq.events-queue}") private String eventsQueue;

    protected static void isolate(DynamicPropertyRegistry registry, String schema) {
        if (!schema.matches("[a-z_]+")) throw new IllegalArgumentException("Invalid fixture schema");
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword()); var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA IF NOT EXISTS " + schema);
        } catch (SQLException e) {
            throw new IllegalStateException("Could not isolate marketplace integration data", e);
        }
        registry.add("spring.liquibase.default-schema", () -> schema);
        registry.add("spring.datasource.hikari.jdbc-url", () -> {
            var url = POSTGRES.getJdbcUrl();
            return url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema;
        });
        registry.add("mineberries.rabbitmq.tasks-queue", () -> "tasks." + schema);
        registry.add("mineberries.rabbitmq.events-queue", () -> "events." + schema);
    }

    protected Caller account(String... roles) throws Exception {
        String nickname = "u_" + UUID.randomUUID().toString().substring(0, 12).replace('-', '_');
        long id = jdbc.sql("INSERT INTO app_user (nickname, password_hash) VALUES (?, '!') RETURNING user_id")
                .param(nickname).query(Long.class).single();
        for (String role : roles) {
            jdbc.sql("INSERT INTO user_role (user_id, role_id) SELECT ?, role_id FROM role WHERE name = ?")
                    .param(id).param(role).update();
        }
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(token.getBytes(StandardCharsets.US_ASCII)));
        jdbc.sql("""
                INSERT INTO session (user_id, token_hash, created_at, expires_at)
                VALUES (?, ?, CURRENT_TIMESTAMP AT TIME ZONE 'UTC',
                        (CURRENT_TIMESTAMP AT TIME ZONE 'UTC') + INTERVAL '1 hour')
                """).param(id).param(digest).update();
        return new Caller(id, nickname, new Cookie(AuthCookies.SESSION_COOKIE, token));
    }

    protected ResultActions read(Caller caller, MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.secure(true).cookie(caller.session()));
    }

    protected ResultActions write(Caller caller, MockHttpServletRequestBuilder request) throws Exception {
        var csrf = read(caller, get("/auth/csrf")).andExpect(status().isNoContent())
                .andReturn().getResponse().getCookie(AuthCookies.CSRF_COOKIE);
        return read(caller, request.cookie(csrf).header(AuthCookies.CSRF_HEADER, csrf.getValue()));
    }

    protected MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, Object value) {
        return request.contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(value));
    }

    protected void publish(UUID task, long version, String type, Instant at, Map<String, ?> payload) {
        var properties = new MessageProperties();
        properties.setContentType(MediaType.APPLICATION_JSON_VALUE);
        var body = mapper.writeValueAsBytes(Map.of("messageId", task, "version", version, "type", type,
                "occurredAt", at.toString(), "payload", payload));
        rabbit.send(eventsQueue, new Message(body, properties));
    }

    protected long point(String world, int x) {
        return jdbc.sql("INSERT INTO point (world, x, y, z) VALUES (?, ?, 64, 0) RETURNING point_id")
                .param(world).param(x).query(Long.class).single();
    }

    protected long order(String type, String status, long buyer, Long seller, int price) {
        String world = "world_" + UUID.randomUUID();
        return jdbc.sql("""
                INSERT INTO delivery_order (type, status, customer_id, seller_id, pickup_point_id, dropoff_point_id,
                    total_price) VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING order_id
                """).param(type).param(status).param(buyer).param(seller).param(point(world, 0)).param(point(world, 1))
                .param(price).query(Long.class).single();
    }

    /** Test fixture for a real revocable cookie session. */
    protected record Caller(long userId, String nickname, Cookie session) {
        @Override public String toString() { return "TestCaller[" + userId + "]"; }
    }
}
