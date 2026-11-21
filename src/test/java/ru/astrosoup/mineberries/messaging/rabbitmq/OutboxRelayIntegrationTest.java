package ru.astrosoup.mineberries.messaging.rabbitmq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static ru.astrosoup.mineberries.messaging.fixtures.MessagingFixtures.SCAN_PACKAGES;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import com.rabbitmq.client.Channel;
import com.rabbitmq.client.GetResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.rabbit.connection.Connection;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.boot.amqp.autoconfigure.RabbitAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import org.testcontainers.utility.DockerImageName;

import ru.astrosoup.mineberries.integration.AbstractIntegrationTest;
import ru.astrosoup.mineberries.messaging.banker.tasks.SendPayment;
import ru.astrosoup.mineberries.messaging.common.TaskManager;
import ru.astrosoup.mineberries.messaging.common.codec.ResultMetaRegistry;
import ru.astrosoup.mineberries.messaging.common.codec.TaskCodec;
import ru.astrosoup.mineberries.messaging.common.codec.TaskMetaRegistry;
import ru.astrosoup.mineberries.messaging.common.dtos.MessageDto;
import ru.astrosoup.mineberries.messaging.outbox.OutboxMessageSender;
import ru.astrosoup.mineberries.messaging.support.InMemoryBroker;
import ru.astrosoup.mineberries.messaging.tasks.TaskRepository;
import tools.jackson.databind.ObjectMapper;

class OutboxRelayIntegrationTest extends AbstractIntegrationTest {
    private static final Duration CONFIRM_TIMEOUT = Duration.ofSeconds(5);
    private static final OutboxRetryBackoff BACKOFF =
            new OutboxRetryBackoff(Duration.ofSeconds(30), Duration.ofMinutes(2));

    private final String tasksQueue = "tasks.relay-" + UUID.randomUUID();
    private final List<UUID> taskIds = new ArrayList<>();
    private final List<MessageDto> expected = new ArrayList<>();
    private final TaskCodec codec;
    private final ObjectMapper mapper = TaskCodec.defaultMapper();
    private JdbcClient jdbc;
    private DataSourceTransactionManager transactions;
    private OutboxMessageSender sender;
    private TaskManager manager;

    OutboxRelayIntegrationTest() {
        var results = new ResultMetaRegistry(SCAN_PACKAGES);
        codec = new TaskCodec(new TaskMetaRegistry(results, SCAN_PACKAGES), results, mapper);
    }

    @BeforeEach
    void setUp() {
        var dataSource = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        jdbc = JdbcClient.create(dataSource);
        transactions = new DataSourceTransactionManager(dataSource);
        sender = new OutboxMessageSender(dataSource, mapper);
        manager = newTaskManager();
    }

    @AfterEach
    void deleteRows() {
        if (taskIds.isEmpty()) return;
        jdbc.sql("DELETE FROM outbox WHERE message_id IN (:ids)").param("ids", taskIds).update();
        jdbc.sql("DELETE FROM task WHERE task_id IN (:ids)").param("ids", taskIds).update();
    }

    @Test
    void scheduledRelayPublishesInIdOrderAndMarksRowsSent() {
        contextRunner()
                .withUserConfiguration(OutboxRelayConfiguration.class)
                .withBean(JdbcClient.class, () -> jdbc)
                .withBean(PlatformTransactionManager.class, () -> transactions)
                .withPropertyValues("mineberries.outbox.relay.interval=25ms",
                        "mineberries.outbox.relay.batch-size=2", "mineberries.outbox.relay.confirm-timeout=5s")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    submitTasks(4, true);
                    await().atMost(Duration.ofSeconds(10)).until(() -> sentTaskIds().size() == expected.size());
                    assertEquals(expected.stream().map(MessageDto::messageId).toList(), sentTaskIds());

                    assertMessages(expected, drain(context.getBean(ConnectionFactory.class)));
                });
    }

    @Test
    void applicationStartsAndAcceptsTasksWhileRabbitMqIsStoppedThenRelaysThem() throws Exception {
        assertEquals(0, RABBITMQ.execInContainer("rabbitmqctl", "stop_app").getExitCode());
        var brokerStarted = new AtomicBoolean();
        try {
            contextRunner()
                    .withUserConfiguration(OutboxRelayConfiguration.class, RabbitEventSourceConfiguration.class,
                            StartupTaskManagerConfiguration.class)
                    .withBean(JdbcClient.class, () -> jdbc)
                    .withBean(PlatformTransactionManager.class, () -> transactions)
                    .withBean(ObjectMapper.class, () -> mapper)
                    .withBean(TaskCodec.class, () -> codec)
                    .withBean(OutboxMessageSender.class, () -> sender)
                    .withPropertyValues("spring.rabbitmq.connection-timeout=500ms",
                            "mineberries.rabbitmq.events-queue=" + tasksQueue + ".events",
                            "mineberries.outbox.relay.interval=50ms",
                            "mineberries.outbox.relay.retry-base=100ms",
                            "mineberries.outbox.relay.retry-cap=500ms")
                    .run(app -> {
                        assertThat(app).hasNotFailed();
                        submitTasks(app.getBean(TaskManager.class), 1, false);
                        assertEquals(taskIds, storedTaskIds());
                        assertEquals(taskIds, unsentTaskIds());
                        await().atMost(Duration.ofSeconds(5)).until(() -> retryStates().getFirst().attempts() > 0);

                        assertEquals(0, RABBITMQ.execInContainer("rabbitmqctl", "start_app").getExitCode());
                        brokerStarted.set(true);
                        await().atMost(Duration.ofSeconds(20)).until(() -> sentTaskIds().equals(taskIds));
                        assertMessages(expected, drain(app.getBean(ConnectionFactory.class)));
                    });
        } finally {
            if (!brokerStarted.get()) {
                assertEquals(0, RABBITMQ.execInContainer("rabbitmqctl", "start_app").getExitCode());
            }
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class StartupTaskManagerConfiguration {
        @Bean
        TaskManager startupTaskManager(JdbcClient jdbc, PlatformTransactionManager transactions, ObjectMapper mapper,
                                       TaskCodec codec, OutboxMessageSender sender, RabbitEventSource events) {
            return new TaskManager(sender, events, codec, new TaskRepository(jdbc), mapper, transactions);
        }
    }

    @Test
    void concurrentRelaysSkipEachOthersLocksAndDoNotPublishDuplicates() {
        contextRunner().run(context -> {
            assertThat(context).hasNotFailed();
            submitTasks(4, false);
            var rabbit = context.getBean(ConnectionFactory.class);
            var firstHasLockedRows = new CountDownLatch(1);
            var releaseFirst = new CountDownLatch(1);
            var pausedRabbit = mock(ConnectionFactory.class);
            when(pausedRabbit.createConnection()).thenAnswer(call -> {
                firstHasLockedRows.countDown();
                assertTrue(releaseFirst.await(10, TimeUnit.SECONDS), "First relay was not released");
                return rabbit.createConnection();
            });

            var first = relay(pausedRabbit);
            var second = relay(rabbit);
            try (var executor = Executors.newFixedThreadPool(2)) {
                var firstRun = executor.submit(first::relayBatch);
                try {
                    assertTrue(firstHasLockedRows.await(5, TimeUnit.SECONDS), "First relay did not lock its batch");
                    assertTrue(sentTaskIds().isEmpty());
                    executor.submit(second::relayBatch).get(5, TimeUnit.SECONDS);
                    assertEquals(taskIds.subList(2, 4), sentTaskIds());
                } finally {
                    releaseFirst.countDown();
                }
                firstRun.get(5, TimeUnit.SECONDS);
            }

            assertEquals(taskIds, sentTaskIds());
            var expectedOrder = List.of(expected.get(2), expected.get(3), expected.get(0), expected.get(1));
            assertMessages(expectedOrder, drain(rabbit));
        });
    }

    @Test
    void concurrentRelayCannotPublishACancelWhileAnotherRelayHoldsItsTask() {
        contextRunner().run(context -> {
            assertThat(context).hasNotFailed();
            submitTasks(2, true);
            var rabbit = context.getBean(ConnectionFactory.class);
            var taskLocked = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var pausedRabbit = mock(ConnectionFactory.class);
            when(pausedRabbit.createConnection()).thenAnswer(call -> {
                taskLocked.countDown();
                assertTrue(release.await(10, TimeUnit.SECONDS));
                return rabbit.createConnection();
            });
            var first = new OutboxRelay(jdbc, transactions, pausedRabbit, tasksQueue, 1, CONFIRM_TIMEOUT, BACKOFF);
            var second = relay(rabbit);
            try (var executor = Executors.newFixedThreadPool(2)) {
                var firstRun = executor.submit(first::relayBatch);
                try {
                    assertTrue(taskLocked.await(5, TimeUnit.SECONDS));
                    executor.submit(second::relayBatch).get(5, TimeUnit.SECONDS);
                    assertEquals(List.of(taskIds.get(1)), sentTaskIds(), "Only the unrelated row is eligible");
                    assertEquals(List.of(taskIds.getFirst(), taskIds.getFirst()), unsentTaskIds());
                } finally {
                    release.countDown();
                }
                firstRun.get(5, TimeUnit.SECONDS);
            }
            second.relayBatch();
            assertMessages(List.of(expected.get(1), expected.get(0), expected.get(2)), drain(rabbit));
        });
    }

    @Test
    void publishesCommittedTasksAfterTheSubmittingProcessDiesBeforeRelay() {
        contextRunner().withBean(TaskManager.class, this::newTaskManager).run(submittingProcess -> {
            assertThat(submittingProcess).hasNotFailed();
            submitTasks(submittingProcess.getBean(TaskManager.class), 2, false);
            assertEquals(2, storedTaskIds().size());
            assertEquals(taskIds, unsentTaskIds());
            assertTrue(drain(submittingProcess.getBean(ConnectionFactory.class)).isEmpty());
        });

        // A new context and relay recover using only the committed database rows.
        contextRunner().run(restartedProcess -> {
            assertThat(restartedProcess).hasNotFailed();
            var rabbit = restartedProcess.getBean(ConnectionFactory.class);
            relay(rabbit).relayBatch();

            assertEquals(taskIds, sentTaskIds());
            assertMessages(expected, drain(rabbit));
        });
    }

    @Test
    void republishesWithTheSameMessageIdAfterCrashingBetweenConfirmAndSentAt() {
        contextRunner().run(originalProcess -> {
            assertThat(originalProcess).hasNotFailed();
            submitTasks(1, false);
            var rabbit = originalProcess.getBean(ConnectionFactory.class);
            var crashingJdbc = mock(JdbcClient.class, delegatesTo(jdbc));
            // Only the post-confirm update is intercepted. The SELECT, transaction and publish are real.
            doThrow(SimulatedCrash.class).when(crashingJdbc).sql(startsWith("UPDATE outbox SET sent_at"));
            var crashingRelay = new OutboxRelay(crashingJdbc, transactions, rabbit, tasksQueue, 2,
                    CONFIRM_TIMEOUT, BACKOFF);

            assertThrows(SimulatedCrash.class, crashingRelay::relayBatch);
            assertEquals(taskIds, unsentTaskIds());
            await().atMost(Duration.ofSeconds(5)).until(() -> queuedMessages(rabbit) == 1);
        });

        contextRunner().run(restartedProcess -> {
            assertThat(restartedProcess).hasNotFailed();
            var rabbit = restartedProcess.getBean(ConnectionFactory.class);
            var recoveredRelay = relay(rabbit);
            recoveredRelay.relayBatch();
            assertEquals(taskIds, sentTaskIds());
            recoveredRelay.relayBatch(); // Once marked sent, no further copy is published.

            var submitted = expected.getFirst();
            // assertMessages checks the original ID in both AMQP properties and the JSON envelope.
            assertMessages(List.of(submitted, submitted), drain(rabbit));
        });
    }

    @Test
    void retriesAfterRabbitMqStopsAndRecovers() {
        contextRunner().run(context -> {
            assertThat(context).hasNotFailed();
            submitTasks(2, false);
            var rabbit = context.getBean(ConnectionFactory.class);
            var relay = relay(rabbit);

            try {
                assertEquals(0, RABBITMQ.execInContainer("rabbitmqctl", "stop_app").getExitCode());
                relay.relayBatch();
                assertTrue(sentTaskIds().isEmpty());
                assertEquals(List.of(new RetryState(1, "RabbitMQ connection or publish failed", true),
                        new RetryState(0, null, false)), retryStates());

                makeRetriesDue();
                var waiting = retryStates();
                relay.relayBatch();
                assertEquals(waiting, retryStates(), "The affected relay must pause before opening another batch");

                relay(rabbit).relayBatch();
                assertEquals(List.of(new RetryState(2, "RabbitMQ connection or publish failed", true),
                        new RetryState(0, null, false)), retryStates());
            } finally {
                assertEquals(0, RABBITMQ.execInContainer("rabbitmqctl", "start_app").getExitCode());
            }

            makeRetriesDue();
            relay(rabbit).relayBatch();
            assertEquals(taskIds, sentTaskIds());
            assertEquals(List.of(new RetryState(2, null, false), new RetryState(0, null, false)), retryStates());
            assertMessages(expected, drain(rabbit));
        });
    }

    @Test
    void recoveryPublishesCommittedTaskButNotTaskRolledBackAfterSubmit() {
        contextRunner().run(originalProcess -> {
            assertThat(originalProcess).hasNotFailed();
            submitTasks(1, false);
            new TransactionTemplate(transactions).executeWithoutResult(status -> {
                submitTasks(1, false);
                assertEquals(2, storedTaskIds().size());
                assertEquals(taskIds, unsentTaskIds());
                status.setRollbackOnly();
            });

            assertEquals(List.of(taskIds.getFirst()), storedTaskIds());
            assertEquals(List.of(taskIds.getFirst()), unsentTaskIds());
        });

        contextRunner().run(restartedProcess -> {
            assertThat(restartedProcess).hasNotFailed();
            var rabbit = restartedProcess.getBean(ConnectionFactory.class);
            relay(rabbit).relayBatch();

            assertEquals(List.of(taskIds.getFirst()), sentTaskIds());
            assertMessages(List.of(expected.getFirst()), drain(rabbit));
        });
    }

    @Test
    void mandatoryReturnFromDeletedQueueIsRecordedAndRetried() {
        contextRunner().run(context -> {
            assertThat(context).hasNotFailed();
            submitTasks(2, false);
            var rabbit = context.getBean(ConnectionFactory.class);
            // Open the publisher connection before deleting; opening it can trigger auto-declaration.
            try (var connection = rabbit.getPublisherConnectionFactory().createConnection();
                 var channel = connection.getDelegate().openChannel().orElseThrow()) {
                channel.queueDelete(tasksQueue);
            }

            var relay = relay(rabbit);
            relay.relayBatch();
            assertRetries(1, "RabbitMQ returned an unroutable message");

            context.getBean(AmqpAdmin.class).initialize();
            makeRetriesDue();
            relay.relayBatch();
            assertEquals(taskIds, sentTaskIds());
            assertMessages(expected, drain(rabbit));
        });
    }

    @Test
    void rejectedTaskBlocksItsDueCancelButNotAnUnrelatedRow() {
        try (var broker = new RabbitMQContainer(DockerImageName.parse("rabbitmq:4-management"))
                .withAdminUser(RABBITMQ.getAdminUsername())
                .withAdminPassword(RABBITMQ.getAdminPassword())
                .withCopyToContainer(Transferable.of("max_message_size = 4096\n"),
                        "/etc/rabbitmq/conf.d/91-test-size.conf")) {
            broker.start();
            contextRunner(broker).run(context -> {
                assertThat(context).hasNotFailed();
                submitTasks(2, true);
                jdbc.sql("""
                        UPDATE outbox
                        SET payload = payload || jsonb_build_object('extra', repeat('x', 8192))
                        WHERE message_id = ? AND kind = 'task'
                        """).param(taskIds.getFirst()).update();
                var rabbit = context.getBean(ConnectionFactory.class);

                var relay = relay(rabbit);
                relay.relayBatch();
                relay.relayBatch(); // The cancel remains ineligible while the task is waiting for retry.

                assertEquals(List.of(taskIds.get(1)), sentTaskIds());
                assertEquals(List.of(new RetryState(1, "RabbitMQ rejected an oversized message", true),
                        new RetryState(0, null, false), new RetryState(0, null, false)), retryStates());
                assertMessages(List.of(expected.get(1)), drain(rabbit));

                jdbc.sql("UPDATE outbox SET payload = payload - 'extra' WHERE message_id = ? AND kind = 'task'")
                        .param(taskIds.getFirst()).update();
                makeRetriesDue();
                relay.relayBatch();
                assertMessages(List.of(expected.getFirst()), drain(rabbit));
                assertEquals(List.of(taskIds.getFirst()), unsentTaskIds());
                relay.relayBatch();
                assertMessages(List.of(expected.getLast()), drain(rabbit));
            });
        }
    }

    @Test
    void unresponsiveBrokerAbortsALargeBatchAfterOneConfirmTimeout() {
        contextRunner().run(context -> {
            assertThat(context).hasNotFailed();
            submitTasks(24, false);
            var publisher = context.getBean(ConnectionFactory.class).getPublisherConnectionFactory();
            var connection = publisher.createConnection();
            var delegate = connection.getDelegate();
            var channel = delegate.openChannel().orElseThrow();
            var paused = new AtomicBoolean();
            var wrapped = mock(Channel.class, delegatesTo(channel));
            doAnswer(call -> {
                RABBITMQ.getDockerClient().pauseContainerCmd(RABBITMQ.getContainerId()).exec();
                paused.set(true);
                channel.basicPublish(call.getArgument(0), call.getArgument(1), call.getArgument(2),
                        call.getArgument(3), call.getArgument(4));
                return null;
            }).when(wrapped).basicPublish(anyString(), anyString(), anyBoolean(), any(), any());
            var wrappedDelegate = mock(com.rabbitmq.client.Connection.class, delegatesTo(delegate));
            doReturn(Optional.of(wrapped)).when(wrappedDelegate).openChannel();
            var wrappedConnection = mock(Connection.class, delegatesTo(connection));
            when(wrappedConnection.getDelegate()).thenReturn(wrappedDelegate);
            var factory = mock(ConnectionFactory.class);
            when(factory.createConnection()).thenReturn(wrappedConnection);

            var relay = new OutboxRelay(jdbc, transactions, factory, tasksQueue, 100,
                    Duration.ofMillis(500), BACKOFF);
            try (var executor = Executors.newSingleThreadExecutor()) {
                var run = executor.submit(relay::relayBatch);
                try {
                    run.get(4, TimeUnit.SECONDS);
                    assertTrue(paused.get());
                    var states = retryStates();
                    assertEquals(new RetryState(1, "Timed out waiting for RabbitMQ publisher confirm", true), states.getFirst());
                    assertTrue(states.subList(1, states.size()).stream().allMatch(state -> state.attempts() == 0));
                    assertEquals(taskIds, unsentTaskIds());
                    // The transaction is closed and the lock can be taken by another transaction.
                    assertEquals(1, jdbc.sql("""
                            SELECT id FROM outbox WHERE message_id = ? FOR UPDATE NOWAIT
                            """).param(taskIds.getLast()).query(Long.class).list().size());
                } finally {
                    if (paused.get()) {
                        RABBITMQ.getDockerClient().unpauseContainerCmd(RABBITMQ.getContainerId()).exec();
                    }
                }
            }
        });
    }

    @Test
    void nackAndConfirmTimeoutAreRecordedSeparately() throws Exception {
        submitTasks(2, false);
        var nack = mock(Channel.class);
        var timeout = mock(Channel.class);
        when(nack.waitForConfirms(CONFIRM_TIMEOUT.toMillis())).thenReturn(false);
        when(timeout.waitForConfirms(CONFIRM_TIMEOUT.toMillis())).thenThrow(new TimeoutException("test details"));
        var delegate = mock(com.rabbitmq.client.Connection.class);
        when(delegate.openChannel()).thenReturn(Optional.of(nack)).thenReturn(Optional.of(timeout));
        var connection = mock(Connection.class);
        when(connection.getDelegate()).thenReturn(delegate);
        var rabbit = mock(ConnectionFactory.class);
        when(rabbit.createConnection()).thenReturn(connection);

        relay(rabbit).relayBatch();

        assertTrue(sentTaskIds().isEmpty());
        assertEquals(List.of(
                new RetryState(1, "RabbitMQ did not acknowledge the message", true),
                new RetryState(1, "Timed out waiting for RabbitMQ publisher confirm", true)), retryStates());
    }

    private ApplicationContextRunner contextRunner() {
        return contextRunner(RABBITMQ);
    }

    private ApplicationContextRunner contextRunner(RabbitMQContainer broker) {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(RabbitAutoConfiguration.class))
                .withUserConfiguration(RabbitTopologyConfiguration.class)
                .withPropertyValues(
                        "spring.rabbitmq.host=" + broker.getHost(),
                        "spring.rabbitmq.port=" + broker.getAmqpPort(),
                        "spring.rabbitmq.username=" + broker.getAdminUsername(),
                        "spring.rabbitmq.password=" + broker.getAdminPassword(),
                        "mineberries.rabbitmq.tasks-queue=" + tasksQueue);
    }

    private OutboxRelay relay(ConnectionFactory rabbit) {
        return new OutboxRelay(jdbc, transactions, rabbit, tasksQueue, 2, CONFIRM_TIMEOUT, BACKOFF);
    }

    private TaskManager newTaskManager() {
        return new TaskManager(sender, new InMemoryBroker(), codec, new TaskRepository(jdbc), mapper, transactions);
    }

    private void submitTasks(int count, boolean includeCancel) {
        submitTasks(manager, count, includeCancel);
    }

    private void submitTasks(TaskManager taskManager, int count, boolean includeCancel) {
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            for (int i = 1; i <= count; i++) {
                var task = new SendPayment("seller_" + i, BigDecimal.valueOf(i));
                taskIds.add(task.id());
                taskManager.submit(task);
                expected.add(codec.encode(task));
            }
            if (includeCancel) {
                var id = taskIds.getFirst();
                sender.sendCancel(id, 1).join();
                expected.add(new MessageDto(id, "cancel", null, 1, null, null));
            }
        });
    }

    private List<UUID> storedTaskIds() {
        return jdbc.sql("SELECT task_id FROM task WHERE task_id IN (:ids)")
                .param("ids", taskIds).query(UUID.class).list();
    }

    private List<UUID> unsentTaskIds() {
        return jdbc.sql("""
                SELECT message_id FROM outbox
                WHERE message_id IN (:ids) AND sent_at IS NULL
                ORDER BY id
                """).param("ids", taskIds).query(UUID.class).list();
    }

    private List<UUID> sentTaskIds() {
        return jdbc.sql("""
                SELECT message_id FROM outbox
                WHERE message_id IN (:ids) AND sent_at IS NOT NULL
                ORDER BY id
                """).param("ids", taskIds).query(UUID.class).list();
    }

    private void assertRetries(int attempts, String error) {
        assertTrue(sentTaskIds().isEmpty());
        assertEquals(taskIds.stream().map(id -> new RetryState(attempts, error, true)).toList(), retryStates());
    }

    private List<RetryState> retryStates() {
        return jdbc.sql("""
                SELECT attempts, last_error, next_attempt_at > statement_timestamp() AS waiting
                FROM outbox WHERE message_id IN (:ids) ORDER BY id
                """).param("ids", taskIds)
                .query((row, i) -> new RetryState(row.getInt("attempts"), row.getString("last_error"),
                        row.getBoolean("waiting")))
                .list();
    }

    private void makeRetriesDue() {
        jdbc.sql("""
                UPDATE outbox SET next_attempt_at = statement_timestamp()
                WHERE message_id IN (:ids) AND sent_at IS NULL
                """).param("ids", taskIds).update();
    }

    private record RetryState(int attempts, String error, boolean waiting) {}

    private static class SimulatedCrash extends RuntimeException {}

    private int queuedMessages(ConnectionFactory rabbit) throws Exception {
        try (var connection = rabbit.createConnection(); var channel = connection.getDelegate().openChannel().orElseThrow()) {
            return channel.queueDeclarePassive(tasksQueue).getMessageCount();
        }
    }

    private List<GetResponse> drain(ConnectionFactory rabbit) throws Exception {
        try (var connection = rabbit.createConnection(); var channel = connection.getDelegate().openChannel().orElseThrow()) {
            var messages = new ArrayList<GetResponse>();
            GetResponse message;
            while ((message = channel.basicGet(tasksQueue, true)) != null) {
                messages.add(message);
            }
            return messages;
        }
    }

    private void assertMessages(List<MessageDto> expected, List<GetResponse> actual) {
        assertEquals(expected.size(), actual.size(), "Number of messages on the tasks queue");
        for (int i = 0; i < expected.size(); i++) {
            var dto = expected.get(i);
            var message = actual.get(i);
            var properties = message.getProps();
            var body = mapper.readTree(message.getBody());
            boolean cancel = "cancel".equals(dto.kind());

            assertEquals(dto.messageId().toString(), properties.getMessageId());
            assertEquals(dto.kind(), properties.getHeaders().get("kind").toString());
            assertEquals(cancel ? "cancel" : dto.type(), properties.getHeaders().get("type").toString());
            assertEquals(2, properties.getDeliveryMode());
            assertEquals("application/json", properties.getContentType());
            assertEquals(dto.messageId().toString(), body.path("messageId").asString());
            assertEquals(dto.kind(), body.path("kind").asString());
            assertEquals(dto.schemaVersion(), body.path("schemaVersion").asInt());
            if (cancel) {
                assertEquals(3, body.size());
            } else {
                assertEquals(dto.type(), body.path("type").asString());
                assertEquals(mapper.readTree(mapper.writeValueAsString(dto.payload())), body.path("payload"));
            }
        }
    }
}
