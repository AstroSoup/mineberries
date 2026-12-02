package ru.astrosoup.mineberries.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import ru.astrosoup.mineberries.auth.security.AuthCookies;
import ru.astrosoup.mineberries.auth.service.AuthSecrets;
import ru.astrosoup.mineberries.integration.AbstractIntegrationTest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Shared auth integration fixture with isolated PostgreSQL schemas, RabbitMQ queues, and a test clock. */
@SpringBootTest(properties = {
        "mineberries.auth.otp-key=Q0FOTk9UX1VTRV9USGlTX1RFU1RfT05MWV9LRVkhISE=",
        "mineberries.outbox.relay.interval=100ms",
        "mineberries.messaging.deadlines.scan-interval=1h",
        "mineberries.auth.cleanup.cron=-",
        "mineberries.outbox.cleanup.cron=-"
})
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Import(AbstractAuthIntegrationTest.TestClockConfiguration.class)
abstract class AbstractAuthIntegrationTest extends AbstractIntegrationTest {
    static final Instant START = Instant.parse("2026-11-19T10:15:30Z");
    static final String PASSWORD = "a-platform-password";
    static final String NEW_PASSWORD = "another-platform-password";
    static final Duration WAIT = Duration.ofSeconds(10);

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired ObjectMapper mapper;
    @Autowired AdjustableClock clock;
    @MockitoSpyBean AuthSecrets secrets;

    @Autowired private RabbitTemplate rabbit;
    @Value("${spring.liquibase.default-schema}") private String schema;
    @Value("${mineberries.rabbitmq.tasks-queue}") private String tasksQueue;
    @Value("${mineberries.rabbitmq.events-queue}") private String eventsQueue;

    static void isolateInfrastructure(DynamicPropertyRegistry registry, String schema) {
        // A real relay must not pick up outbox rows belonging to another test context.
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword()); var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA IF NOT EXISTS " + schema);
        } catch (SQLException e) {
            throw new IllegalStateException("Could not isolate auth integration data", e);
        }
        registry.add("spring.liquibase.default-schema", () -> schema);
        registry.add("spring.datasource.hikari.jdbc-url", () -> {
            var url = POSTGRES.getJdbcUrl();
            return url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema;
        });
        registry.add("mineberries.rabbitmq.tasks-queue", () -> "tasks." + schema);
        registry.add("mineberries.rabbitmq.events-queue", () -> "events." + schema);
    }

    @BeforeEach
    void setTime() {
        assertThat(jdbc.sql("SELECT current_schema()").query(String.class).single()).isEqualTo(schema);
        clock.now.set(START);
    }

    Browser register(String nick) throws Exception {
        var browser = browser();
        UUID id = create(browser, Map.of("action", "REGISTER", "nickname", nick, "password", PASSWORD));
        var current = delivery(id, nick, clock.instant().plusSeconds(120));
        browser.captureSession(confirm(browser, id, current.code()).andExpect(status().isOk()));
        return browser;
    }

    Browser browser() throws Exception {
        var browser = new Browser();
        browser.refreshCsrf();
        return browser;
    }

    ResultActions login(Browser browser, String nickname, String password) throws Exception {
        return browser.write(post("/auth/session").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("nickname", nickname, "password", password))));
    }

    UUID create(Browser browser, Map<String, String> change) throws Exception {
        var body = requestChallenge(browser, change)
                .andExpect(status().isCreated()).andExpect(jsonPath("$.code").doesNotExist())
                .andExpect(jsonPath("$.password").doesNotExist()).andReturn().getResponse().getContentAsString();
        return UUID.fromString(mapper.readTree(body).get("id").asString());
    }

    ResultActions requestChallenge(Browser browser, Map<String, String> change) throws Exception {
        return browser.write(post("/auth/challenges").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(change)));
    }

    ResultActions confirm(Browser browser, UUID challenge, String code) throws Exception {
        return confirm(browser, challenge, Map.of("code", code));
    }

    ResultActions confirm(Browser browser, UUID challenge, Map<String, String> body) throws Exception {
        return browser.write(post("/auth/challenges/{id}/confirm", challenge).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(body)));
    }

    Dispatch delivery(UUID challenge, String recipient, Instant expiresAt) {
        UUID task = jdbc.sql("""
                SELECT task_id FROM auth_verification_delivery WHERE challenge_id = ? ORDER BY delivery_id DESC LIMIT 1
                """).param(challenge).query(UUID.class).single();
        var found = new AtomicReference<JsonNode>();
        await().atMost(WAIT).until(() -> {
            Message message;
            while ((message = rabbit.receive(tasksQueue)) != null) {
                var json = mapper.readTree(message.getBody());
                if (task.toString().equals(json.get("messageId").asString())) {
                    found.set(json);
                    return true;
                }
            }
            return false;
        });
        var wire = found.get();
        assertThat(wire.get("type").asString()).isEqualTo("banker.send_verification_code");
        assertThat(Instant.parse(wire.get("expiresAt").asString())).isEqualTo(expiresAt);
        assertThat(wire.get("payload").get("nickname").asString()).isEqualTo(recipient);
        var code = wire.get("payload").get("code").asString();
        assertThat(code).matches("[0-9]{6}");
        return new Dispatch(task, code);
    }

    void complete(Dispatch delivery, String recipient, Instant deliveredAt) {
        publish(delivery.task(), "COMPLETED", deliveredAt,
                Map.of("nickname", recipient, "deliveredAt", deliveredAt.toString()));
    }

    void publish(UUID task, String type, Instant occurredAt, Map<String, Object> payload) {
        var body = mapper.writeValueAsBytes(Map.of("messageId", task, "version", 0, "type", type,
                "occurredAt", occurredAt.toString(), "payload", payload));
        var properties = new MessageProperties();
        properties.setContentType(MediaType.APPLICATION_JSON_VALUE);
        rabbit.send(eventsQueue, new Message(body, properties));
    }

    boolean processed(UUID task) {
        return jdbc.sql("SELECT processed_at IS NOT NULL FROM task WHERE task_id = ?").param(task)
                .query(Boolean.class).single();
    }

    String deliveryState(UUID task) {
        return jdbc.sql("SELECT state FROM auth_verification_delivery WHERE task_id = ?").param(task)
                .query(String.class).single();
    }

    long recipientTasks(String nickname) {
        return jdbc.sql("SELECT count(*) FROM task WHERE payload->>'nickname' = ?")
                .param(nickname).query(Long.class).single();
    }

    long accounts(String nickname) {
        return jdbc.sql("SELECT count(*) FROM app_user WHERE nickname = ?")
                .param(nickname).query(Long.class).single();
    }

    long sessions(String nickname) {
        return jdbc.sql("SELECT count(*) FROM session JOIN app_user USING (user_id) WHERE nickname = ?")
                .param(nickname).query(Long.class).single();
    }

    static String nickname() {
        return "acct_" + UUID.randomUUID().toString().substring(0, 8);
    }

    static String sha256(String token) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(token.getBytes(StandardCharsets.UTF_8)));
    }

    /** Test peer's view of a dispatched banker task and its wire code. */
    record Dispatch(UUID task, String code) {}

    /** Mock MVC client that keeps the session and CSRF cookies for a single browser. */
    final class Browser {
        private Cookie csrf;
        private Cookie session;

        void refreshCsrf() throws Exception {
            // Model a new CSRF bootstrap after a session transition cleared the prior cookie.
            csrf = null;
            csrf = read(get("/auth/csrf")).andExpect(status().isNoContent()).andReturn().getResponse()
                    .getCookie(AuthCookies.CSRF_COOKIE);
            assertThat(csrf).isNotNull();
        }

        String csrfToken() { return csrf.getValue(); }

        String sessionToken() { return session.getValue(); }

        String captureSession(ResultActions result) throws Exception {
            session = result.andExpect(cookie().secure(AuthCookies.SESSION_COOKIE, true))
                    .andExpect(cookie().httpOnly(AuthCookies.SESSION_COOKIE, true))
                    .andExpect(cookie().sameSite(AuthCookies.SESSION_COOKIE, "Strict")).andReturn().getResponse()
                    .getCookie(AuthCookies.SESSION_COOKIE);
            return sessionToken();
        }

        ResultActions read(MockHttpServletRequestBuilder request) throws Exception {
            if (csrf != null) request.cookie(csrf);
            if (session != null) request.cookie(session);
            return mvc.perform(request.secure(true));
        }

        ResultActions write(MockHttpServletRequestBuilder request) throws Exception {
            return read(request.header(AuthCookies.CSRF_HEADER, csrfToken()));
        }
    }

    /** Supplies a controllable clock for auth and messaging deadline checks. */
    @TestConfiguration
    static class TestClockConfiguration {
        @Bean @Primary AdjustableClock adjustableClock() { return new AdjustableClock(); }
    }

    /** UTC clock that tests can advance without sleeping. */
    static final class AdjustableClock extends Clock {
        private final AtomicReference<Instant> now = new AtomicReference<>(START);

        void advance(Duration duration) { now.updateAndGet(instant -> instant.plus(duration)); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
        @Override public Instant instant() { return now.get(); }
    }
}
