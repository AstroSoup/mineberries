package ru.astrosoup.mineberries.bots.persistence;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import jakarta.persistence.Tuple;
import org.springframework.stereotype.Repository;
import ru.astrosoup.mineberries.bots.model.BotViews.*;
import ru.astrosoup.mineberries.messaging.courier.model.CourierSignal.Live;
import ru.astrosoup.mineberries.messaging.courier.model.CourierSignal.Position;
import ru.astrosoup.mineberries.support.persistence.SqlStore;
import tools.jackson.databind.ObjectMapper;

/** Stores courier registrations, a live registry sample, and the most recent observed location. */
@Repository
public class CourierStore extends SqlStore {
    private static final String WORK = """
            EXISTS (SELECT 1 FROM courier_dispatch d WHERE d.courier_id = c.courier_id AND d.terminal_at IS NULL)
            """;
    private static final String LIST = "SELECT c.*, " + WORK + " AS working FROM courier c";
    private final ObjectMapper json;

    CourierStore(ObjectMapper json) { this.json = json; }

    public List<Courier> list(long after, int limit, Instant cutoff) {
        return rows(LIST + " WHERE c.courier_id > :after ORDER BY c.courier_id LIMIT :lim",
                "after", after, "lim", limit).stream().map(r -> courier(r, cutoff)).toList();
    }

    public Entry entry(long id) { return entry(row("SELECT * FROM courier WHERE courier_id = :id FOR UPDATE", "id", id)); }

    public Entry byName(String nickname, boolean lock) {
        return entry(row("SELECT * FROM courier WHERE lower(mc_nickname) = lower(:name)" + (lock ? " FOR UPDATE" : ""), "name", nickname));
    }

    public Entry command(UUID id) { return entry(row("SELECT * FROM courier WHERE command_id = :id FOR UPDATE", "id", id)); }

    public long add(String nickname, long actor, UUID command) {
        return scalar("""
                INSERT INTO courier (mc_nickname, created_by, registration, command_id)
                VALUES (:name, :actor, 'PENDING', :command) RETURNING courier_id
                """, Long.class, "name", nickname, "actor", actor, "command", command);
    }

    public void request(long id, boolean active, String state, UUID command) {
        write("""
                UPDATE courier SET status = 'OFFLINE', is_active = :active, registration = :state,
                    command_id = :command, registry_at = NULL, reported_state = NULL WHERE courier_id = :id
                """, "id", id, "active", active, "state", state, "command", command);
    }

    public void confirm(long id, String state) {
        write("UPDATE courier SET registration = :state WHERE courier_id = :id", "state", state, "id", id);
    }

    public boolean monitoringNeeded() {
        return scalar("""
                SELECT EXISTS (SELECT 1 FROM courier WHERE is_active AND registration = 'REGISTERED')
                    OR EXISTS (SELECT 1 FROM courier_dispatch WHERE terminal_at IS NULL)
                """, Boolean.class);
    }

    public Poll lockPoll() {
        var r = row("SELECT * FROM courier_registry_poll WHERE singleton FOR UPDATE");
        return new Poll(r.get("message_id", UUID.class), instant(r, "requested_at"), instant(r, "observed_at"));
    }

    public void startPoll(UUID task, Instant now) {
        write("UPDATE courier_registry_poll SET message_id = :task, requested_at = :now WHERE singleton", "task", task, "now", now);
    }

    public void finishPoll(Instant observed) {
        write("UPDATE courier_registry_poll SET message_id = NULL, observed_at = COALESCE(:at, observed_at) WHERE singleton",
                "at", observed);
    }

    public void beginSnapshot(Instant at) {
        write("UPDATE courier SET reported_state = 'OFFLINE', registry_at = :at WHERE registration = 'REGISTERED' OR registry_at IS NOT NULL",
                "at", at);
    }

    public void observe(String nickname, Live state, Instant at, Position position) {
        write("""
                UPDATE courier SET reported_state = :state, registry_at = :at
                WHERE lower(mc_nickname) = lower(:name) AND registration IN ('REGISTERED','DRAINING','DRAINED')
                """, "name", nickname, "at", at, "state", state.name());
        if (position != null) {
            write("""
                    UPDATE courier SET last_position = CAST(:pos AS jsonb), position_at = :at
                    WHERE lower(mc_nickname) = lower(:name) AND registration IN ('REGISTERED','DRAINING','DRAINED')
                      AND (position_at IS NULL OR position_at < :at)
                    """, "name", nickname, "at", at, "pos", json.writeValueAsString(position));
        }
    }

    public long ready(Instant cutoff) {
        return scalar("""
                SELECT count(*) FROM courier c WHERE c.is_active AND c.registration = 'REGISTERED'
                AND c.reported_state = 'READY' AND c.registry_at >= :cutoff AND NOT
                """ + WORK, Long.class, "cutoff", cutoff);
    }

    public void invalidateReady(String nickname) {
        write("UPDATE courier SET reported_state = NULL WHERE lower(mc_nickname) = lower(:name) AND reported_state = 'READY'",
                "name", nickname);
    }

    private Courier courier(Tuple r, Instant cutoff) {
        var observed = instant(r, "registry_at");
        var registration = r.get("registration", String.class);
        var rawState = r.get("reported_state", String.class);
        var state = rawState == null ? null : Live.valueOf(rawState);
        var active = r.get("is_active", Boolean.class);
        var busy = r.get("working", Boolean.class);
        var rawPosition = r.get("last_position");
        return new Courier(r.get("courier_id", Long.class), r.get("mc_nickname", String.class), registration,
                active, state, observed, active && !busy && registration.equals("REGISTERED") && state == Live.READY
                && observed != null && !observed.isBefore(cutoff), busy,
                rawPosition == null ? null : new Location(json.readValue(rawPosition.toString(), Position.class), instant(r, "position_at")));
    }

    private static Entry entry(Tuple r) {
        return r == null ? null : new Entry(r.get("courier_id", Long.class), r.get("mc_nickname", String.class),
                r.get("registration", String.class), r.get("is_active", Boolean.class));
    }

    /** The mutable configuration state, projected under a row lock for commands. */
    public record Entry(long id, String nickname, String state, boolean active) {
        public boolean known() { return !state.equals("UNCONFIGURED") && !state.equals("PENDING"); }
    }

    /** Singleton poll control plus the latest complete observation time. */
    public record Poll(UUID taskId, Instant requestedAt, Instant observedAt) {}
}
