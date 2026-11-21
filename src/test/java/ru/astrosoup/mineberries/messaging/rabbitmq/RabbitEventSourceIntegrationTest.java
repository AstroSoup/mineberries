package ru.astrosoup.mineberries.messaging.rabbitmq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static ru.astrosoup.mineberries.messaging.fixtures.MessagingFixtures.SCAN_PACKAGES;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.GetResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.boot.amqp.autoconfigure.RabbitAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import ru.astrosoup.mineberries.integration.AbstractIntegrationTest;
import ru.astrosoup.mineberries.messaging.banker.results.PaymentSentResult;
import ru.astrosoup.mineberries.messaging.banker.tasks.SendPayment;
import ru.astrosoup.mineberries.messaging.common.EventType;
import ru.astrosoup.mineberries.messaging.common.TaskManager;
import ru.astrosoup.mineberries.messaging.common.TaskState;
import ru.astrosoup.mineberries.messaging.common.broker.EventSource;
import ru.astrosoup.mineberries.messaging.common.codec.ResultMetaRegistry;
import ru.astrosoup.mineberries.messaging.common.codec.TaskCodec;
import ru.astrosoup.mineberries.messaging.common.codec.TaskMetaRegistry;
import ru.astrosoup.mineberries.messaging.common.dtos.EventDto;
import ru.astrosoup.mineberries.messaging.outbox.OutboxMessageSender;
import ru.astrosoup.mineberries.messaging.tasks.NewTask;
import ru.astrosoup.mineberries.messaging.tasks.TaskRecord;
import ru.astrosoup.mineberries.messaging.tasks.TaskRepository;
import tools.jackson.databind.ObjectMapper;

class RabbitEventSourceIntegrationTest extends AbstractIntegrationTest {
    private final UUID id = UUID.randomUUID();
    private final String queue = "events.source-" + id;
    private final String deadLetters = queue + ".dlq";
    private DriverManagerDataSource dataSource;
    private JdbcClient jdbc;
    private DataSourceTransactionManager transactions;
    private TaskRepository repository;

    @BeforeEach
    void setUp() {
        dataSource = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        jdbc = JdbcClient.create(dataSource);
        transactions = new DataSourceTransactionManager(dataSource);
        repository = new TaskRepository(jdbc);
    }

    @AfterEach
    void deleteTestTask() {
        jdbc.sql("DELETE FROM outbox WHERE message_id = ?").param(id).update();
        jdbc.sql("DELETE FROM task WHERE task_id = ?").param(id).update();
    }

    @Test
    void deliveryStaysUnacknowledgedUntilTheDatabaseCommit() {
        contextRunner().run(context -> {
            assertThat(context).hasNotFailed();
            var beforeCommit = new CountDownLatch(1);
            var allowCommit = new CountDownLatch(1);
            context.getBean(EventSource.class).subscribe(event -> {
                insertTask(event.messageId());
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void beforeCommit(boolean readOnly) {
                        beforeCommit.countDown();
                        try {
                            if (!allowCommit.await(20, TimeUnit.SECONDS)) {
                                throw new IllegalStateException("Test did not release the commit");
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException("Test interrupted before commit");
                        }
                    }
                });
            });

            publish(context.getBean(ConnectionFactory.class), validBody());
            try {
                assertTrue(beforeCommit.await(5, TimeUnit.SECONDS), "Handler did not enter commit");
                assertEquals(0, committedTasks(), "The write must not yet be visible");
                await().atMost(Duration.ofSeconds(10)).until(() -> unacknowledged() == 1);
            } finally {
                allowCommit.countDown();
            }

            await().atMost(Duration.ofSeconds(10)).until(() -> committedTasks() == 1 && unacknowledged() == 0);
        });
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void malformedAndSchemaInvalidEventsGoToTheDeadLetterQueueWithoutHandling(CapturedOutput output) {
        var logger = (Logger) LoggerFactory.getLogger("org.springframework.amqp.rabbit.listener.BlockingQueueConsumer");
        var previousLevel = logger.getLevel();
        logger.setLevel(Level.DEBUG);
        var marker = "test-sensitive-value";
        try {
            contextRunner().run(context -> {
                assertThat(context).hasNotFailed();
                var handled = new AtomicInteger();
                context.getBean(EventSource.class).subscribe(event -> handled.incrementAndGet());
                var rabbit = context.getBean(ConnectionFactory.class);
                var bodies = List.of("{not json: " + marker, validBody().replace("\"version\":0,", ""));
                for (String body : bodies) {
                    publish(rabbit, body, Map.of("untrusted-header", marker));
                    var message = takeDeadLetter(rabbit);
                    assertEquals(body, new String(message.getBody(), StandardCharsets.UTF_8));
                    assertEquals("rejected", deadLetterReason(message));
                }
                assertEquals(0, handled.get());
            });
            assertTrue(output.getAll().contains("Received message:"));
            assertFalse(output.getAll().contains(marker), "Delivery bodies and headers must not be logged");
        } finally {
            logger.setLevel(previousLevel);
        }
    }

    @Test
    void transientHandlerFailureRollsBackAndRedelivers() {
        contextRunner().run(context -> {
            assertThat(context).hasNotFailed();
            var attempts = new AtomicInteger();
            context.getBean(EventSource.class).subscribe(event -> {
                insertTask(event.messageId());
                if (attempts.incrementAndGet() == 1) {
                    throw new TransientDataAccessResourceException("Simulated transient handler failure");
                }
            });
            publish(context.getBean(ConnectionFactory.class), validBody());

            await().atMost(Duration.ofSeconds(10)).until(() -> committedTasks() == 1 && unacknowledged() == 0);
            assertEquals(2, attempts.get());
        });
    }

    @Test
    void repeatedFailuresCountTowardTheQuorumDeliveryLimit() {
        contextRunner().withPropertyValues("mineberries.rabbitmq.delivery-limit=2").run(context -> {
            assertThat(context).hasNotFailed();
            var attempts = new AtomicInteger();
            context.getBean(EventSource.class).subscribe(event -> {
                attempts.incrementAndGet();
                throw new TransientDataAccessResourceException("Simulated recurring handler failure");
            });
            var rabbit = context.getBean(ConnectionFactory.class);
            publish(rabbit, validBody());

            assertEquals("delivery_limit", deadLetterReason(takeDeadLetter(rabbit)));
            assertTrue(attempts.get() > 1);
        });
    }

    @Nested
    class ReceivingTasks {
        private final PaymentSentResult payment = new PaymentSentResult(
                "seller", new BigDecimal("12.00"), Instant.parse("2026-11-21T12:00:00Z"));
        private final ObjectMapper mapper = TaskCodec.defaultMapper();

        @Test
        void duplicateDeliveriesDoNotRepeatProgressOrTerminalHandling() {
            var trace = new ReceivingTrace(id, false);
            receiver(trace).run(app -> {
                assertThat(app).hasNotFailed();
                var task = submit(app.getBean(TaskManager.class));
                var accepted = validBody();
                var progress = progress(1, "sending");
                var completed = completed(2);
                publishFromBot(accepted, accepted, progress, progress, completed, completed);

                awaitCommitted(trace, 0L, 0L, 1L, 1L, 2L, 2L);
                assertEquals(List.of(task), trace.attached);
                assertEquals(List.of("sending"), trace.stages);
                assertEquals(List.of(task), trace.terminal);
                assertCompleted(trace, 2, "sending");
            });
        }

        @Test
        void outOfOrderVersionsCannotRewindProgressOrReplaceATerminalResult() {
            var trace = new ReceivingTrace(id, false);
            receiver(trace).run(app -> {
                assertThat(app).hasNotFailed();
                submit(app.getBean(TaskManager.class));
                publishFromBot(validBody(), progress(2, "sending"), progress(1, "queued"), completed(3),
                        event(EventType.FAILED, 4, Map.of("message", "Late failure",
                                "retryable", false, "outcomeUnknown", true)));

                awaitCommitted(trace, 0L, 2L, 1L, 3L, 4L);
                assertEquals(List.of("sending"), trace.stages);
                assertCompleted(trace, 3, "sending");
            });
        }

        @Test
        void aFreshManagerReattachesToAnAcceptedTaskAndReceivesTheRest() {
            var original = new ReceivingTrace(id, false);
            receiver(original).run(app -> {
                assertThat(app).hasNotFailed();
                var task = submit(app.getBean(TaskManager.class));
                publishFromBot(validBody(), progress(1, "queued"));
                awaitCommitted(original, 0L, 1L);
                assertEquals(List.of(task), original.attached);
                assertEquals(List.of("queued"), original.stages);
                assertTrue(original.terminal.isEmpty());
                assertFalse(task.result().isDone());
                assertAccepted(row(), 1, "queued");
            });

            var restarted = new ReceivingTrace(id, false);
            receiver(restarted).run(app -> {
                assertThat(app).hasNotFailed();
                assertEquals(1, restarted.attached.size());
                var restored = restarted.attached.getFirst();
                assertNotSame(original.attached.getFirst(), restored);
                assertEquals(id, restored.id());
                assertEquals(TaskState.ACCEPTED, restored.state());
                assertEquals("queued", restored.progress().stage());
                assertFalse(restored.result().isDone());

                publishFromBot(progress(1, "stale"), progress(2, "sending"), completed(3));
                awaitCommitted(restarted, 1L, 2L, 3L);
                assertEquals(List.of("sending"), restarted.stages);
                assertEquals(List.of(restored), restarted.terminal);
                assertCompleted(restarted, 3, "sending");
                assertFalse(original.attached.getFirst().result().isDone());
            });
        }

        @Test
        void restartReplaysTheContinuationForACommittedButUnhandledCompletion() {
            var original = new ReceivingTrace(id, true);
            receiver(original).run(app -> {
                assertThat(app).hasNotFailed();
                var task = submit(app.getBean(TaskManager.class));
                publishFromBot(validBody(), completed(1));
                awaitCommitted(original, 0L, 1L);
                assertEquals(List.of(task), original.terminal);
                assertEquals(payment, task.result().join());
                assertStoredCompletion(1, null, false);
            });

            var restarted = new ReceivingTrace(id, false);
            receiver(restarted).run(app -> {
                assertThat(app).hasNotFailed();
                assertTrue(restarted.attached.isEmpty());
                assertCompleted(restarted, 1, null);
                assertNotSame(original.terminal.getFirst(), restarted.terminal.getFirst());
                assertTrue(restarted.committedVersions.isEmpty(), "Replay must not depend on a broker delivery");
            });
        }

        @Test
        void poisonEventIsDeadLetteredAndDoesNotPreventTheTaskFromCompleting() {
            var trace = new ReceivingTrace(id, false);
            receiver(trace).run(app -> {
                assertThat(app).hasNotFailed();
                var task = submit(app.getBean(TaskManager.class));
                var poison = event(EventType.PROGRESS, 1, Map.of("stage", 123));
                publishFromBot(validBody(), poison);

                var deadLetter = takeDeadLetter(app.getBean(ConnectionFactory.class));
                assertEquals("rejected", deadLetterReason(deadLetter));
                assertEquals(poison, new String(deadLetter.getBody(), StandardCharsets.UTF_8));
                awaitCommitted(trace, 0L);
                assertAccepted(row(), 0, null);
                assertFalse(task.result().isDone());

                publishFromBot(progress(1, "sending"), completed(2));
                awaitCommitted(trace, 0L, 1L, 2L);
                assertEquals(List.of("sending"), trace.stages);
                assertCompleted(trace, 2, "sending");
            });
        }

        @Test
        void eventsQueuedWhileServiceAIsDownAreAppliedInOrderAtStartup() throws Exception {
            var original = new ReceivingTrace(id, false);
            receiver(original).run(app -> {
                assertThat(app).hasNotFailed();
                submit(app.getBean(TaskManager.class));
            });

            var queueState = publishFromBot(validBody(), progress(1, "queued"), progress(2, "sending"), completed(3));
            assertEquals(0, queueState.getConsumerCount());
            assertEquals(4, queueState.getMessageCount());
            var offline = row();
            assertEquals(TaskState.NEW, offline.state());
            assertEquals(-1, offline.lastEventVersion());
            assertTrue(original.committedVersions.isEmpty());

            var restarted = new ReceivingTrace(id, false);
            receiver(restarted).run(app -> {
                assertThat(app).hasNotFailed();
                awaitCommitted(restarted, 0L, 1L, 2L, 3L);
                assertEquals(List.of("queued", "sending"), restarted.stages);
                assertEquals(1, restarted.attached.size());
                assertEquals(restarted.attached, restarted.terminal);
                assertCompleted(restarted, 3, "sending");
            });
        }

        private ApplicationContextRunner receiver(ReceivingTrace trace) {
            return contextRunner().withUserConfiguration(TaskReceiverConfig.class)
                    .withBean(ReceivingTrace.class, () -> trace)
                    .withBean(TaskRepository.class, () -> repository)
                    .withBean(OutboxMessageSender.class, () -> new OutboxMessageSender(dataSource, mapper));
        }

        private SendPayment submit(TaskManager manager) {
            return new TransactionTemplate(transactions)
                    .execute(status -> manager.submit(new SendPayment(id, payment.recipientNickname(), payment.amount())));
        }

        private TaskRecord row() {
            return new TransactionTemplate(transactions)
                    .execute(status -> repository.findByIdForUpdate(id).orElseThrow());
        }

        private void assertAccepted(TaskRecord row, long version, String stage) {
            assertEquals(TaskState.ACCEPTED, row.state());
            assertEquals(version, row.lastEventVersion());
            assertEquals("banker_bot", row.assignedBot());
            assertEquals(stage, row.progressStage());
            assertNull(row.result());
            assertNull(row.processedAt());
        }

        private void assertCompleted(ReceivingTrace trace, long version, String stage) {
            assertEquals(1, trace.terminal.size(), "The terminal continuation must run");
            var task = trace.terminal.getFirst();
            assertEquals(id, task.id());
            assertEquals(TaskState.COMPLETED, task.state());
            assertTrue(task.result().isDone());
            assertEquals(payment, task.result().join());
            assertStoredCompletion(version, stage, true);
        }

        private void assertStoredCompletion(long version, String stage, boolean processed) {
            var row = row();
            assertEquals(TaskState.COMPLETED, row.state());
            assertEquals(version, row.lastEventVersion());
            assertEquals("banker_bot", row.assignedBot());
            assertEquals(stage, row.progressStage());
            assertNull(row.error());
            var result = mapper.readTree(row.result());
            assertEquals(payment.recipientNickname(), result.path("recipientNickname").asString());
            assertEquals(0, payment.amount().compareTo(result.path("amount").decimalValue()));
            assertEquals(payment.paidAt().toString(), result.path("paidAt").asString());
            assertEquals(processed, row.processedAt() != null);
        }

        private String progress(long version, String stage) {
            return event(EventType.PROGRESS, version, Map.of("stage", stage));
        }

        private String completed(long version) {
            return event(EventType.COMPLETED, version, Map.of("recipientNickname", payment.recipientNickname(),
                    "amount", payment.amount(), "paidAt", payment.paidAt().toString()));
        }

        private String event(EventType type, long version, Map<String, Object> payload) {
            return mapper.writeValueAsString(Map.of("messageId", id.toString(), "version", version, "type", type.name(),
                    "occurredAt", payment.paidAt().toString(), "payload", payload));
        }

        private AMQP.Queue.DeclareOk publishFromBot(String... bodies) throws Exception {
            var rabbit = new com.rabbitmq.client.ConnectionFactory();
            rabbit.setHost(RABBITMQ.getHost());
            rabbit.setPort(RABBITMQ.getAmqpPort());
            rabbit.setUsername(RABBITMQ.getAdminUsername());
            rabbit.setPassword(RABBITMQ.getAdminPassword());
            rabbit.setAutomaticRecoveryEnabled(false);
            try (var connection = rabbit.newConnection(); var channel = connection.createChannel()) {
                var returned = new AtomicBoolean();
                channel.addReturnListener(message -> returned.set(true));
                channel.confirmSelect();
                var properties = new AMQP.BasicProperties.Builder().contentType("application/json").deliveryMode(2).build();
                for (String body : bodies) {
                    channel.basicPublish("", queue, true, properties, body.getBytes(StandardCharsets.UTF_8));
                }
                channel.waitForConfirmsOrDie(5000);
                assertFalse(returned.get(), "Every event must route to the real events queue");
                return channel.queueDeclarePassive(queue);
            }
        }

        private void awaitCommitted(ReceivingTrace trace, Long... versions) {
            await().atMost(Duration.ofSeconds(10))
                    .untilAsserted(() -> assertEquals(List.of(versions), trace.committedVersions));
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TaskReceiverConfig {
        @Bean
        TaskManager taskManager(OutboxMessageSender sender, EventSource events, TaskRepository repository,
                                ObjectMapper mapper, PlatformTransactionManager transactions, ReceivingTrace trace) {
            var results = new ResultMetaRegistry(SCAN_PACKAGES);
            var codec = new TaskCodec(new TaskMetaRegistry(results, SCAN_PACKAGES), results, mapper);
            var manager = new TaskManager(sender, events, codec, repository, mapper, transactions);
            // Register before the listener starts so reattached tasks see even the first queued event.
            manager.reattach(SendPayment.class, trace::continueTask);
            events.subscribe(trace::trackCommit);
            return manager;
        }
    }

    private static final class ReceivingTrace {
        private final UUID id;
        private final boolean failTerminal;
        private final List<Long> committedVersions = new CopyOnWriteArrayList<>();
        private final List<SendPayment> attached = new CopyOnWriteArrayList<>();
        private final List<String> stages = new CopyOnWriteArrayList<>();
        private final List<SendPayment> terminal = new CopyOnWriteArrayList<>();

        ReceivingTrace(UUID id, boolean failTerminal) {
            this.id = id;
            this.failTerminal = failTerminal;
        }

        void continueTask(SendPayment task) {
            if (!id.equals(task.id())) return;
            if (task.state().isTerminal()) {
                terminal.add(task);
                if (failTerminal) throw new IllegalStateException("Simulated interruption of terminal work");
            } else {
                attached.add(task);
                task.onProgress(progress -> stages.add(progress.stage()));
            }
        }

        void trackCommit(EventDto event) {
            if (!id.equals(event.messageId())) return;
            // The manager registers its afterCommit first, so this also waits for callbacks.
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    committedVersions.add(event.version());
                }
            });
        }
    }

    private ApplicationContextRunner contextRunner() {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(RabbitAutoConfiguration.class))
                .withUserConfiguration(RabbitTopologyConfiguration.class, RabbitEventSourceConfiguration.class)
                .withBean(ObjectMapper.class, TaskCodec::defaultMapper)
                .withBean(PlatformTransactionManager.class, () -> transactions)
                .withPropertyValues(
                        "spring.rabbitmq.host=" + RABBITMQ.getHost(),
                        "spring.rabbitmq.port=" + RABBITMQ.getAmqpPort(),
                        "spring.rabbitmq.username=" + RABBITMQ.getAdminUsername(),
                        "spring.rabbitmq.password=" + RABBITMQ.getAdminPassword(),
                        "mineberries.rabbitmq.tasks-queue=tasks.source-" + id,
                        "mineberries.rabbitmq.events-queue=" + queue,
                        "mineberries.rabbitmq.events-dead-letter-queue=" + deadLetters);
    }

    private void insertTask(UUID id) {
        repository.insert(new NewTask(id, "event-test", "{}", null, null, null));
    }

    private long committedTasks() {
        return jdbc.sql("SELECT count(*) FROM task WHERE task_id = ?").param(id).query(Long.class).single();
    }

    private int unacknowledged() throws Exception {
        var result = RABBITMQ.execInContainer("rabbitmqctl", "-q", "list_queues", "name", "messages_unacknowledged");
        assertEquals(0, result.getExitCode());
        return result.getStdout().lines()
                .map(line -> line.strip().split("\\s+"))
                .filter(columns -> columns.length == 2 && queue.equals(columns[0]))
                .mapToInt(columns -> Integer.parseInt(columns[1]))
                .findFirst().orElseThrow();
    }

    private String validBody() {
        return """
                {"messageId":"%s","version":0,"type":"ACCEPTED","occurredAt":"2026-11-21T12:00:00Z",
                 "payload":{"bot":"banker_bot"}}
                """.formatted(id);
    }

    private void publish(ConnectionFactory rabbit, String body) throws Exception {
        publish(rabbit, body, Map.of());
    }

    private void publish(ConnectionFactory rabbit, String body, Map<String, Object> headers) throws Exception {
        try (var connection = rabbit.createConnection();
             var channel = connection.getDelegate().openChannel().orElseThrow()) {
            channel.confirmSelect();
            var properties = new AMQP.BasicProperties.Builder().contentType("application/json")
                    .deliveryMode(2).headers(headers).build();
            channel.basicPublish("", queue, true, properties,
                    body.getBytes(StandardCharsets.UTF_8));
            channel.waitForConfirmsOrDie(5000);
        }
    }

    private GetResponse takeDeadLetter(ConnectionFactory rabbit) {
        return await().atMost(Duration.ofSeconds(10)).until(() -> {
            try (var connection = rabbit.createConnection();
                 var channel = connection.getDelegate().openChannel().orElseThrow()) {
                return channel.basicGet(deadLetters, true);
            }
        }, Objects::nonNull);
    }

    private static String deadLetterReason(GetResponse message) {
        var history = assertInstanceOf(List.class, message.getProps().getHeaders().get("x-death"));
        var death = assertInstanceOf(Map.class, history.getFirst());
        return death.get("reason").toString();
    }
}
