package ru.astrosoup.mineberries.bots.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Polls live state independently of order processing; stale samples never imply readiness. */
@Component
@Slf4j
class CourierRegistrySchedule {
    private final Couriers couriers;

    CourierRegistrySchedule(Couriers couriers) { this.couriers = couriers; }

    @Scheduled(fixedDelayString = "${mineberries.courier.registry-interval:8s}",
            initialDelayString = "${mineberries.courier.registry-interval:8s}")
    void sample() {
        try {
            couriers.poll();
        } catch (RuntimeException failure) {
            log.error("Could not request live courier registry");
        }
    }
}
