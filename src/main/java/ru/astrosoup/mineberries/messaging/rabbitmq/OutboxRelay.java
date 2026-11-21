package ru.astrosoup.mineberries.messaging.rabbitmq;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.ChannelContinuationTimeoutException;
import com.rabbitmq.client.ShutdownSignalException;
import lombok.extern.slf4j.Slf4j;

import org.springframework.amqp.AmqpException;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Publishes due outbox rows, recording the outcome of each publish independently. */
@Slf4j
public class OutboxRelay {
    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;
    private final ConnectionFactory rabbit;
    private final String tasksQueue;
    private final int batchSize;
    private final long confirmTimeoutMillis;
    private final OutboxRetryBackoff retryBackoff;
    private Long resumeAtNanos;

    OutboxRelay(JdbcClient jdbc, PlatformTransactionManager transactionManager, ConnectionFactory rabbit,
                String tasksQueue, int batchSize, Duration confirmTimeout, OutboxRetryBackoff retryBackoff) {
        if (batchSize < 1 || confirmTimeout.toMillis() < 1) {
            throw new IllegalArgumentException("Outbox relay requires a positive batch size and confirm timeout");
        }
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        ConnectionFactory publisher = rabbit.getPublisherConnectionFactory();
        this.rabbit = publisher != null ? publisher : rabbit;
        this.tasksQueue = tasksQueue;
        this.batchSize = batchSize;
        this.confirmTimeoutMillis = confirmTimeout.toMillis();
        this.retryBackoff = retryBackoff;
    }

    @Scheduled(fixedDelayString = "${mineberries.outbox.relay.interval:1s}")
    public synchronized void relayBatch() {
        if (resumeAtNanos != null && resumeAtNanos - System.nanoTime() > 0) return;
        resumeAtNanos = null;

        var pauseMillis = transaction.execute(status -> {
            // Only one row per message can be eligible in this snapshot. A locked or failed
            // predecessor remains unsent and blocks its successors, including in other relays.
            var rows = jdbc.sql("""
                    SELECT id, message_id, kind, type, payload, attempts
                    FROM outbox AS candidate
                    WHERE candidate.sent_at IS NULL AND candidate.next_attempt_at <= statement_timestamp()
                      AND NOT EXISTS (
                          SELECT 1 FROM outbox AS earlier
                          WHERE earlier.message_id = candidate.message_id
                            AND earlier.id < candidate.id AND earlier.sent_at IS NULL
                      )
                    ORDER BY id
                    LIMIT :limit
                    FOR UPDATE OF candidate SKIP LOCKED
                    """)
                    .param("limit", batchSize)
                    .query((row, index) -> new OutboxRow(row.getLong("id"), row.getObject("message_id", UUID.class),
                            row.getString("kind"), row.getString("type"), row.getString("payload"),
                            row.getInt("attempts")))
                    .list();

            for (OutboxRow row : rows) {
                PublishOutcome outcome = publishAndConfirm(row);
                if (outcome == PublishOutcome.CONFIRMED) {
                    jdbc.sql("UPDATE outbox SET sent_at = statement_timestamp(), last_error = NULL WHERE id = ?")
                            .param(row.id())
                            .update();
                } else {
                    long delay = recordFailure(row, outcome);
                    if (outcome.infrastructureFailure) return delay;
                }
            }
            return 0L;
        });
        if (pauseMillis != null && pauseMillis > 0) {
            resumeAtNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(pauseMillis);
        }
    }

    private long recordFailure(OutboxRow row, PublishOutcome outcome) {
        int attempt = row.attempts() == Integer.MAX_VALUE ? Integer.MAX_VALUE : row.attempts() + 1;
        long delay = retryBackoff.delayMillis(attempt);
        jdbc.sql("""
                UPDATE outbox
                SET attempts = :attempt, last_error = :error,
                    next_attempt_at = statement_timestamp() + :delay * INTERVAL '1 millisecond'
                WHERE id = :id
                """)
                .param("attempt", attempt)
                .param("error", outcome.error)
                .param("delay", delay)
                .param("id", row.id())
                .update();
        log.warn("Outbox publish failed: message_id={}, attempt={}, reason={}", row.messageId(), attempt, outcome.error);
        return delay;
    }

    private PublishOutcome publishAndConfirm(OutboxRow row) {
        // Use a fresh channel without RabbitTemplate's body logging.
        try (var connection = rabbit.createConnection()) {
            var delegate = connection.getDelegate();
            Channel channel = null;
            try {
                channel = delegate.openChannel().orElse(null);
                if (channel == null) return PublishOutcome.PUBLISH_ERROR;
                var outcome = publishOnChannel(channel, row);
                channel.close();
                return outcome;
            } catch (TimeoutException | ChannelContinuationTimeoutException e) {
                // Closing a raw channel waits for a broker RPC. On timeout, discard
                // the publisher connection with a short limit instead of waiting again.
                abortPublisher(delegate);
                return PublishOutcome.TIMEOUT;
            } catch (InterruptedException e) {
                abortPublisher(delegate);
                throw e;
            } catch (IOException | ShutdownSignalException | IllegalArgumentException e) {
                if (channel != null && channel.isOpen()) abortPublisher(delegate);
                return classifyPublishError(e);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while publishing the outbox row");
        } catch (AmqpException | ShutdownSignalException | IllegalArgumentException e) {
            // Exception details can include broker credentials or message contents.
            return PublishOutcome.PUBLISH_ERROR;
        }
    }

    private PublishOutcome publishOnChannel(Channel channel, OutboxRow row)
            throws IOException, InterruptedException, TimeoutException {
        channel.confirmSelect();
        var returned = new AtomicBoolean();
        channel.addReturnListener(message -> returned.set(true));
        var properties = new AMQP.BasicProperties.Builder()
                .messageId(row.messageId().toString())
                .headers(Map.of("kind", row.kind(), "type", row.type()))
                .contentType("application/json")
                .contentEncoding(StandardCharsets.UTF_8.name())
                .deliveryMode(2)
                .build();
        channel.basicPublish("", tasksQueue, true, properties, row.payload().getBytes(StandardCharsets.UTF_8));

        boolean confirmed = channel.waitForConfirms(confirmTimeoutMillis);
        // RabbitMQ sends basic.return before confirming an unroutable mandatory publish.
        if (returned.get()) return PublishOutcome.UNROUTABLE;
        return confirmed ? PublishOutcome.CONFIRMED : PublishOutcome.NACK;
    }

    private void abortPublisher(com.rabbitmq.client.Connection connection) {
        connection.abort((int) Math.min(confirmTimeoutMillis, 100));
    }

    private static PublishOutcome classifyPublishError(Throwable error) {
        for (var cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof ShutdownSignalException shutdown
                    && shutdown.getReason() instanceof AMQP.Channel.Close close
                    && close.getReplyCode() == AMQP.PRECONDITION_FAILED
                    && close.getClassId() == 60 && close.getMethodId() == 40 // basic.publish
                    && close.getReplyText().startsWith("PRECONDITION_FAILED - message size ")) {
                // RabbitMQ closes the channel for an oversized message; only this payload was rejected.
                return PublishOutcome.MESSAGE_TOO_LARGE;
            }
        }
        return PublishOutcome.PUBLISH_ERROR;
    }

    private enum PublishOutcome {
        CONFIRMED(null, false),
        UNROUTABLE("RabbitMQ returned an unroutable message", false),
        NACK("RabbitMQ did not acknowledge the message", false),
        MESSAGE_TOO_LARGE("RabbitMQ rejected an oversized message", false),
        TIMEOUT("Timed out waiting for RabbitMQ publisher confirm", true),
        PUBLISH_ERROR("RabbitMQ connection or publish failed", true);

        private final String error;
        private final boolean infrastructureFailure;

        PublishOutcome(String error, boolean infrastructureFailure) {
            this.error = error;
            this.infrastructureFailure = infrastructureFailure;
        }
    }

    private record OutboxRow(long id, UUID messageId, String kind, String type, String payload, int attempts) {}
}
