package ru.astrosoup.mineberries.moderation.service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.astrosoup.mineberries.auth.model.SessionIdentity;
import ru.astrosoup.mineberries.moderation.model.ModerationViews.*;
import ru.astrosoup.mineberries.moderation.persistence.OperationStore;
import ru.astrosoup.mineberries.support.web.ApiProblem;
import ru.astrosoup.mineberries.users.service.Access;

/** Provides bounded administrative reports and an owner-scoped incident inbox. */
@Service
@Transactional
public class Reports {
    private final OperationStore rows;
    private final Operations operations;
    private final Access access;

    Reports(OperationStore rows, Operations operations, Access access) {
        this.rows = rows;
        this.operations = operations;
        this.access = access;
    }

    @Transactional(readOnly = true)
    public List<Incident> incidents(SessionIdentity caller, Instant from, Instant to, long before, int limit, boolean open) {
        access.require(caller, "incident.view");
        validate(from, to, before);
        return rows.incidents(utc(from), utc(to), before, ApiProblem.limit(limit), open);
    }

    @Transactional(readOnly = true)
    public List<Audit> logs(SessionIdentity caller, Instant from, Instant to, long before, int limit, Long order) {
        access.require(caller, "logs.view");
        validate(from, to, before);
        return rows.logs(utc(from), utc(to), before, ApiProblem.limit(limit), order);
    }

    public void resolve(SessionIdentity caller, long id, String reason) {
        long actor = access.require(caller, "incident.resolve");
        if (!rows.resolve(id, actor, ApiProblem.text(reason, 4000))) throw ApiProblem.conflict("incident_not_open");
        operations.audit(actor, null, "INCIDENT_RESOLVED", "Incident " + id + " marked reviewed");
    }

    @Transactional(readOnly = true)
    public List<Notice> inbox(SessionIdentity caller, long before, int limit) {
        if (before < 1) throw ApiProblem.invalid();
        long user = access.require(caller, "admin_notification.view");
        return rows.notices(user, before, ApiProblem.limit(limit), access.permitted(user, "incident.view"),
                access.permitted(user, "dispute.view_all"));
    }

    public void markRead(SessionIdentity caller, long id) {
        long user = access.require(caller, "admin_notification.view");
        if (!rows.markRead(user, id, access.permitted(user, "incident.view"), access.permitted(user, "dispute.view_all"))) {
            throw ApiProblem.missing();
        }
    }

    private static void validate(Instant from, Instant to, long before) {
        if (from == null || to == null || !from.isBefore(to) || Duration.between(from, to).compareTo(Duration.ofDays(31)) > 0
                || before < 1 || from.isBefore(Instant.EPOCH) || to.isAfter(Instant.parse("2200-01-01T00:00:00Z"))) {
            throw ApiProblem.invalid();
        }
    }

    private static LocalDateTime utc(Instant at) { return LocalDateTime.ofInstant(at, ZoneOffset.UTC); }
}
