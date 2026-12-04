package ru.astrosoup.mineberries.support.persistence;

import jakarta.persistence.Tuple;
import org.springframework.stereotype.Repository;
import ru.astrosoup.mineberries.messaging.common.domain.WorldPoint;
import ru.astrosoup.mineberries.support.web.ApiProblem;

/** Resolves immutable world coordinates to the draft schema's reusable point rows. */
@Repository
public class Points extends SqlStore {
    public long save(WorldPoint point) {
        if (!storable(point)) throw ApiProblem.invalid();
        var id = scalar("""
                INSERT INTO point (world, x, y, z) VALUES (:world, :x, :y, :z)
                ON CONFLICT (world, x, y, z) DO NOTHING RETURNING point_id
                """, Long.class, "world", point.world(), "x", point.x(), "y", point.y(), "z", point.z());
        return id != null ? id : scalar("""
                SELECT point_id FROM point WHERE world = :world AND x = :x AND y = :y AND z = :z
                """, Long.class, "world", point.world(), "x", point.x(), "y", point.y(), "z", point.z());
    }

    public WorldPoint find(long id) { return point(row("SELECT * FROM point WHERE point_id = :id", "id", id)); }

    public static boolean storable(WorldPoint point) {
        return point != null && point.world().length() <= 50 && point.world().indexOf('\0') < 0;
    }

    public static WorldPoint point(Tuple row) {
        return row == null ? null : new WorldPoint(row.get("world", String.class), row.get("x", Integer.class),
                row.get("y", Integer.class), row.get("z", Integer.class));
    }
}
