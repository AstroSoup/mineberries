package ru.astrosoup.mineberries.support.persistence;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.Query;
import jakarta.persistence.Tuple;

/** Common JPA access for projections and PostgreSQL operations that require explicit SQL. */
public abstract class SqlStore {
    @PersistenceContext
    protected EntityManager entities;

    @SuppressWarnings("unchecked") // Hibernate maps the native result to the explicitly requested Tuple.
    protected List<Tuple> rows(String sql, Object... parameters) {
        return bind(entities.createNativeQuery(sql, Tuple.class), parameters).getResultList();
    }

    protected Tuple row(String sql, Object... parameters) {
        return (Tuple) bind(entities.createNativeQuery(sql, Tuple.class), parameters).getSingleResultOrNull();
    }

    protected <T> T scalar(String sql, Class<T> type, Object... parameters) {
        return type.cast(bind(entities.createNativeQuery(sql, type), parameters).getSingleResultOrNull());
    }

    protected int write(String sql, Object... parameters) {
        return bind(entities.createNativeQuery(sql), parameters).executeUpdate();
    }

    protected void serialize(String key, long namespace) {
        scalar("SELECT 1 FROM pg_advisory_xact_lock(hashtextextended(:key, :namespace))", Integer.class,
                "key", key, "namespace", namespace);
    }

    /** Reads timestamps from both the original local-UTC columns and newer instant columns. */
    protected static Instant instant(Tuple tuple, String column) {
        return switch (tuple.get(column)) {
            case null -> null;
            case Instant value -> value;
            case OffsetDateTime value -> value.toInstant();
            case LocalDateTime value -> value.toInstant(ZoneOffset.UTC);
            case java.sql.Timestamp value -> value.toLocalDateTime().toInstant(ZoneOffset.UTC);
            default -> throw new IllegalStateException("Unsupported database timestamp");
        };
    }

    private static Query bind(Query query, Object[] parameters) {
        for (int i = 0; i < parameters.length; i += 2) {
            query.setParameter((String) parameters[i], parameters[i + 1]);
        }
        return query;
    }
}
