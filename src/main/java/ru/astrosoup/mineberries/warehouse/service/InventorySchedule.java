package ru.astrosoup.mineberries.warehouse.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Requests periodic and post-change scans, with per-warehouse retry isolation. */
@Component
@Slf4j
class InventorySchedule {
    private final Warehouses warehouses;

    InventorySchedule(Warehouses warehouses) { this.warehouses = warehouses; }

    @Scheduled(cron = "${mineberries.warehouse.inventory-cron:0 */30 * * * *}", zone = "UTC")
    void periodic() { scan(false); }

    @Scheduled(fixedDelayString = "${mineberries.warehouse.change-scan:5s}",
            initialDelayString = "${mineberries.warehouse.change-scan:5s}")
    void changed() { scan(true); }

    private void scan(boolean dirtyOnly) {
        for (long warehouse : warehouses.scanCandidates(dirtyOnly)) {
            try {
                warehouses.scan(warehouse);
            } catch (RuntimeException error) {
                log.error("Could not start inventory for warehouse {}", warehouse);
            }
        }
    }
}
