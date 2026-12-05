package ru.astrosoup.mineberries.warehouse.persistence;

import java.math.BigDecimal;
import java.util.List;

import jakarta.persistence.Tuple;
import org.springframework.stereotype.Repository;
import ru.astrosoup.mineberries.auth.model.Avatar;
import ru.astrosoup.mineberries.support.persistence.SqlStore;
import ru.astrosoup.mineberries.warehouse.model.WarehouseViews.Category;
import ru.astrosoup.mineberries.warehouse.model.WarehouseViews.Item;
import ru.astrosoup.mineberries.warehouse.model.WarehouseViews.Line;

/** JPA catalog queries that never advertise a combined multi-warehouse quantity. */
@Repository
public class CatalogStore extends SqlStore {
    private static final String ITEMS = """
            SELECT i.*,
                COALESCE((SELECT max(s.quantity - s.reserved_quantity) FROM stock_item s
                    JOIN warehouse w USING (warehouse_id)
                    WHERE s.item_id = i.item_id AND w.is_active AND NOT s.quarantined), 0) AS available,
                EXISTS (SELECT 1 FROM item_image img WHERE img.item_id = i.item_id) AS has_image
            FROM item i
            """;

    public List<Item> browse(String query, long category, String sort, int offset, int limit) {
        String order = switch (sort) {
            case "price" -> "i.sell_price";
            case "-price" -> "i.sell_price DESC";
            case "-name" -> "lower(i.name) DESC";
            default -> "lower(i.name)";
        };
        return rows("""
                WITH RECURSIVE tree AS (
                    SELECT category_id FROM category WHERE category_id = :category
                    UNION SELECT c.category_id FROM category c JOIN tree t ON c.parent_id = t.category_id
                )
                """ + ITEMS + """
                WHERE i.is_active AND position(lower(:search) IN lower(i.name)) > 0
                  AND (:category = 0 OR i.category_id IN (SELECT category_id FROM tree))
                ORDER BY
                """ + order + ", i.item_id OFFSET :offset LIMIT :limit", "category", category, "search", query,
                "offset", offset, "limit", limit).stream().map(CatalogStore::item).toList();
    }

    public Item find(long id, boolean publicOnly, boolean lock) {
        return item(row(ITEMS + " WHERE i.item_id = :id" + (publicOnly ? " AND i.is_active" : "")
                + (lock ? " FOR NO KEY UPDATE OF i" : ""), "id", id));
    }

    public List<Category> categories() {
        return rows("SELECT * FROM category ORDER BY lower(name), category_id").stream()
                .map(r -> new Category(r.get("category_id", Long.class), r.get("parent_id", Long.class),
                        r.get("name", String.class))).toList();
    }

    public long addCategory(String name, Long parent) {
        return scalar("INSERT INTO category (name, parent_id) VALUES (:name, :parent) RETURNING category_id",
                Long.class, "name", name, "parent", parent);
    }

    public boolean renameCategory(long id, String name) {
        return write("UPDATE category SET name = :name WHERE category_id = :id", "id", id, "name", name) > 0;
    }

    public boolean deleteCategory(long id) { return write("DELETE FROM category WHERE category_id = :id", "id", id) > 0; }

    public long addItem(long category, String name, String material, BigDecimal sell, BigDecimal buyout, int stack) {
        return scalar("""
                INSERT INTO item (category_id, name, mc_material, sell_price, buyout_price, stack_size)
                VALUES (:category, :name, :material, :sell, :buyout, :stack) RETURNING item_id
                """, Long.class, "category", category, "name", name, "material", material, "sell", sell,
                "buyout", buyout, "stack", stack);
    }

    public boolean materialExists(String material) {
        serialize(material, 13001L);
        return scalar("""
                SELECT EXISTS (SELECT 1 FROM item WHERE
                   CASE WHEN position(':' IN mc_material) > 0 THEN lower(mc_material)
                        ELSE 'minecraft:' || lower(mc_material) END = :material)
                """, Boolean.class, "material", material);
    }

    public void editItem(long id, long category, String name, BigDecimal sell, BigDecimal buyout) {
        write("""
                UPDATE item SET category_id = :category, name = :name, sell_price = :sell, buyout_price = :buyout
                WHERE item_id = :id
                """, "id", id, "category", category, "name", name, "sell", sell, "buyout", buyout);
    }

    public void active(long id, boolean active) {
        write("UPDATE item SET is_active = :active WHERE item_id = :id", "id", id, "active", active);
    }

    public void image(long id, Avatar image) {
        if (image == null) {
            write("DELETE FROM item_image WHERE item_id = :id", "id", id);
            return;
        }
        write("""
                INSERT INTO item_image (item_id, media_type, content) VALUES (:id, :media, :content)
                ON CONFLICT (item_id) DO UPDATE SET media_type = EXCLUDED.media_type, content = EXCLUDED.content
                """, "id", id, "media", image.contentType(), "content", image.content());
    }

    public Avatar image(long id) {
        var image = row("SELECT media_type, content FROM item_image WHERE item_id = :id", "id", id);
        return image == null ? null : new Avatar(image.get("media_type", String.class), image.get("content", byte[].class));
    }

    public List<Line> lines(long order) {
        return rows("SELECT item_id, quantity FROM order_item WHERE order_id = :id ORDER BY item_id", "id", order).stream()
                .map(r -> new Line(r.get("item_id", Long.class), r.get("quantity", Integer.class))).toList();
    }

    public List<OrderLine> intakePrices(long order) {
        return rows("""
                SELECT i.item_id, i.mc_material, i.stack_size,
                    CASE WHEN w.purchase_at_pickup THEN oi.unit_price ELSE i.buyout_price END AS buyout_price, oi.quantity
                FROM order_item oi JOIN item i USING (item_id)
                LEFT JOIN delivery_workflow w ON w.order_id = oi.order_id
                WHERE oi.order_id = :id ORDER BY i.item_id
                """, "id", order).stream().map(r -> new OrderLine(r.get("item_id", Long.class),
                r.get("mc_material", String.class), r.get("stack_size", Number.class).intValue(),
                r.get("buyout_price", BigDecimal.class), r.get("quantity", Integer.class))).toList();
    }

    /** One declared line with its price read as part of the intake snapshot. */
    public record OrderLine(long itemId, String material, int stackSize, BigDecimal price, int quantity) {}

    private static Item item(Tuple r) {
        return r == null ? null : new Item(r.get("item_id", Long.class), r.get("category_id", Long.class),
                r.get("name", String.class), r.get("mc_material", String.class), r.get("sell_price", BigDecimal.class),
                r.get("buyout_price", BigDecimal.class), r.get("stack_size", Number.class).intValue(), r.get("available", Integer.class),
                r.get("is_active", Boolean.class), r.get("has_image", Boolean.class));
    }
}
