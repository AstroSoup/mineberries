package ru.astrosoup.mineberries.moderation.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import ru.astrosoup.mineberries.moderation.persistence.OperationStore;

/** Records sanitized business diagnostics in the caller's transaction. */
@Service
@Slf4j
@Transactional(propagation = Propagation.MANDATORY)
public class Operations {
    private final OperationStore rows;

    Operations(OperationStore rows) { this.rows = rows; }

    /** Records a server-composed audit message; do not pass secrets or raw exception messages. */
    public void audit(Long actor, Long order, String event, String message) {
        rows.audit(actor, order, "INFO", event, message);
    }

    /** Records a failure and gives every eligible operator an independently readable notification. */
    public long report(Long order, String type, String severity, String details) {
        var id = rows.incident(order, type, severity, details);
        rows.audit(null, order, "WARN", type, "Incident " + id + " recorded");
        rows.notifyAdmins("incident.view", id, null, "Incident " + id + " requires review");
        log.warn("Recorded {} incident {} for order {}", type, id, order);
        return id;
    }

    public void disputeOpened(long dispute) {
        rows.notifyAdmins("dispute.view_all", null, dispute, "Dispute " + dispute + " requires review");
    }
}
