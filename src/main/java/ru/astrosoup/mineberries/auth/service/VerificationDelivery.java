package ru.astrosoup.mineberries.auth.service;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import ru.astrosoup.mineberries.auth.model.DeliveryState;
import ru.astrosoup.mineberries.auth.persistence.DeliveryRepository;
import ru.astrosoup.mineberries.messaging.banker.tasks.SendVerificationCode;
import ru.astrosoup.mineberries.messaging.common.TaskManager;

/**
 * Owns terminal banker delivery handling, including replay on restart.
 * Records delivery outcomes in the same transaction that marks the task processed.
 */
@Component
@Slf4j
public class VerificationDelivery {
    private final TaskManager tasks;
    private final DeliveryRepository deliveries;

    public VerificationDelivery(TaskManager tasks, DeliveryRepository deliveries) {
        this.tasks = tasks;
        this.deliveries = deliveries;
    }

    @PostConstruct
    public void attach() {
        tasks.reattach(SendVerificationCode.class, this::handle);
    }

    private void handle(SendVerificationCode task) {
        if (!task.state().isTerminal()) return;
        var recipient = deliveries.recipient(task.id());
        if (recipient == null) {
            // Standalone verification tasks from before auth have no business record to update.
            log.warn("Verification task {} has no challenge link", task.id());
            return;
        }
        switch (task.state()) {
            case COMPLETED -> {
                var result = task.result().join();
                if (recipient.equalsIgnoreCase(result.nickname())) {
                    deliveries.finish(task.id(), DeliveryState.DELIVERED, result.deliveredAt());
                } else {
                    log.warn("Verification acknowledgement recipient mismatch for task {}", task.id());
                    deliveries.finish(task.id(), DeliveryState.FAILED, null);
                }
            }
            case FAILED -> deliveries.finish(task.id(), DeliveryState.FAILED, null);
            case CANCELLED -> deliveries.finish(task.id(), DeliveryState.CANCELLED, null);
            default -> throw new IllegalStateException("Expected terminal verification task");
        }
    }
}
