package ru.astrosoup.mineberries.messaging.tasks;

import java.time.Duration;
import java.time.OffsetDateTime;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Expires processed terminal task payloads without touching active, unprocessed, or unsent work. */
@Component
@Slf4j
public class TaskCleanup {
    private static final int BATCH = 1000;
    private final JdbcClient jdbc;
    private final TransactionTemplate transactions;
    private final Duration retention;

    TaskCleanup(JdbcClient jdbc, PlatformTransactionManager transactions, @Value("${mineberries.messaging.task-retention:90d}") Duration retention) {
        if (retention.isNegative() || retention.isZero()) throw new IllegalArgumentException("Invalid task retention");
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactions);
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.retention = retention;
    }

    @Scheduled(cron = "${mineberries.messaging.task-cleanup-cron:0 15 * * * *}", zone = "UTC")
    public void cleanup() {
        var cutoff = jdbc.sql("SELECT statement_timestamp()").query(OffsetDateTime.class).single().minus(retention);
        int removed;
        long total = 0;
        do {
            removed = transactions.execute(status -> jdbc.sql("""
                    DELETE FROM task WHERE task_id IN (
                        SELECT t.task_id FROM task t WHERE t.processed_at < :cutoff AND t.state IN ('COMPLETED','FAILED','CANCELLED')
                        AND NOT EXISTS (SELECT 1 FROM outbox o WHERE o.message_id = t.task_id AND o.sent_at IS NULL)
                        ORDER BY t.processed_at, t.task_id LIMIT :batch FOR UPDATE OF t SKIP LOCKED
                    )
                    """).param("cutoff", cutoff).param("batch", BATCH).update());
            total += removed;
        } while (removed == BATCH);
        if (total != 0) log.info("Expired {} processed terminal tasks", total);
    }
}
