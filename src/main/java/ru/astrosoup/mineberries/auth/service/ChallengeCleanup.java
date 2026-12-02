package ru.astrosoup.mineberries.auth.service;

import java.time.Clock;
import java.time.temporal.ChronoUnit;

import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import ru.astrosoup.mineberries.auth.persistence.ChallengeRepository;
import ru.astrosoup.mineberries.auth.persistence.DeliveryRepository;

/** Clears expired auth secrets without touching the task links used by terminal continuations. */
@Component
@Slf4j
public class ChallengeCleanup {
    private static final int BATCH_SIZE = 1_000;

    private final ChallengeRepository challenges;
    private final DeliveryRepository deliveries;
    private final Clock clock;
    private final TransactionTemplate batchTransaction;

    ChallengeCleanup(ChallengeRepository challenges, DeliveryRepository deliveries, Clock clock,
                     PlatformTransactionManager transactions) {
        this.challenges = challenges;
        this.deliveries = deliveries;
        this.clock = clock;
        this.batchTransaction = new TransactionTemplate(transactions);
        this.batchTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Scheduled(cron = "${mineberries.auth.cleanup.cron:0 * * * * *}", zone = "UTC")
    public void cleanup() {
        var cutoff = clock.instant().truncatedTo(ChronoUnit.MICROS);
        try {
            long total = 0;
            int cleaned;
            do {
                cleaned = batchTransaction.execute(status -> {
                    var ids = challenges.lockExpiredWithSecrets(cutoff, BATCH_SIZE);
                    if (!ids.isEmpty()) {
                        challenges.clearExpiredSecrets(ids, cutoff);
                        deliveries.forgetCodes(ids);
                    }
                    return ids.size();
                });
                total += cleaned;
            } while (cleaned == BATCH_SIZE);
            if (total > 0) log.info("Cleared secrets for {} expired account challenges", total);
        } catch (RuntimeException e) {
            // ORM and driver exceptions can include credential material.
            log.error("Could not clear expired account challenge secrets; will retry on the next cleanup");
        }
    }
}
