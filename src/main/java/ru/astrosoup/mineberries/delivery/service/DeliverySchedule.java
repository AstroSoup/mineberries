package ru.astrosoup.mineberries.delivery.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Resumes durable order steps without relying on process-local future callbacks. */
@Component
@Slf4j
class DeliverySchedule {
    private final OrderWorkflow workflow;

    DeliverySchedule(OrderWorkflow workflow) { this.workflow = workflow; }

    @Scheduled(fixedDelayString = "${mineberries.delivery.reconcile-interval:500ms}")
    void reconcile() {
        try {
            workflow.sendCancellationRequests();
        } catch (RuntimeException failure) {
            log.error("Could not request cancellation for outstanding delivery work");
        }
        for (long order : workflow.due()) {
            try {
                workflow.advance(order);
            } catch (RuntimeException failure) {
                log.error("Could not advance order {}; durable state left for retry", order);
            }
        }
    }
}
