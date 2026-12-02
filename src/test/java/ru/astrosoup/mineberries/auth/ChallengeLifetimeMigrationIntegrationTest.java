package ru.astrosoup.mineberries.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.junit.jupiter.api.Test;
import ru.astrosoup.mineberries.integration.AbstractIntegrationTest;

/** Verifies that the challenge-lifetime migration preserves already issued code windows. */
class ChallengeLifetimeMigrationIntegrationTest extends AbstractIntegrationTest {
    private static final OffsetDateTime CREATED = OffsetDateTime.ofInstant(
            Instant.parse("2026-11-19T10:15:30Z"), ZoneOffset.UTC);

    @Test
    void upgradesAlreadyAppliedSchemaWithoutShorteningAnIssuedCode() throws Exception {
        try (var connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
            try (var statement = connection.createStatement()) {
                statement.execute("CREATE SCHEMA auth_challenge_upgrade");
            }
            connection.setSchema("auth_challenge_upgrade");
            try (var liquibase = new Liquibase("db/changelog/db.changelog-master.yaml",
                    new ClassLoaderResourceAccessor(), new JdbcConnection(connection))) {
                var contexts = new Contexts("test");
                // Changesets 001–015, through the deployed account auth schema (08).
                liquibase.update(15, contexts, new LabelExpression());
                UUID ordinary = issueCode(connection, CREATED.plusMinutes(2));
                UUID lateResend = issueCode(connection, CREATED.plusMinutes(61));
                if (!connection.getAutoCommit()) connection.commit();

                liquibase.update(contexts);
                assertThat(challengeExpiry(connection, ordinary)).isEqualTo(CREATED.plusHours(1));
                assertThat(challengeExpiry(connection, lateResend)).isEqualTo(CREATED.plusMinutes(61));
            }
        }
    }

    private static UUID issueCode(Connection connection, OffsetDateTime expiresAt) throws Exception {
        var id = UUID.randomUUID();
        var task = UUID.randomUUID();
        try (var statement = connection.prepareStatement("""
                INSERT INTO auth_challenge (challenge_id, action, browser_hash, recipient, pending_password, created_at)
                VALUES (?, 'REGISTER', '\\x01'::bytea, 'test_nick', 'test-hash', ?)
                """)) {
            statement.setObject(1, id);
            statement.setObject(2, CREATED);
            statement.executeUpdate();
        }
        try (var statement = connection.prepareStatement("""
                INSERT INTO task (task_id, type, state, payload, expires_at)
                VALUES (?, 'banker.send_verification_code', 'NEW', '{"nickname":"test_nick","code":"012345"}', ?)
                """)) {
            statement.setObject(1, task);
            statement.setObject(2, expiresAt);
            statement.executeUpdate();
        }
        try (var statement = connection.prepareStatement("""
                INSERT INTO auth_verification_delivery (task_id, challenge_id, recipient_key, issued_at, code_hash)
                VALUES (?, ?, 'test_nick', ?, '\\x01'::bytea)
                """)) {
            statement.setObject(1, task);
            statement.setObject(2, id);
            statement.setObject(3, expiresAt.minusMinutes(2));
            statement.executeUpdate();
        }
        return id;
    }

    private static OffsetDateTime challengeExpiry(Connection connection, UUID challenge) throws Exception {
        try (var statement = connection.prepareStatement("SELECT expires_at FROM auth_challenge WHERE challenge_id = ?")) {
            statement.setObject(1, challenge);
            try (var result = statement.executeQuery()) {
                assertThat(result.next()).isTrue();
                return result.getObject(1, OffsetDateTime.class);
            }
        }
    }
}
