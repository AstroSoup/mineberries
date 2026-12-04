package ru.astrosoup.mineberries.warehouse.service;

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.astrosoup.mineberries.auth.model.SessionIdentity;
import ru.astrosoup.mineberries.auth.model.Avatar;
import ru.astrosoup.mineberries.auth.service.AccountAvatar;
import ru.astrosoup.mineberries.auth.service.AuthProblem;
import ru.astrosoup.mineberries.moderation.service.Operations;
import ru.astrosoup.mineberries.support.web.ApiProblem;
import ru.astrosoup.mineberries.users.service.Access;
import ru.astrosoup.mineberries.warehouse.model.WarehouseViews;
import ru.astrosoup.mineberries.warehouse.persistence.CatalogStore;

/** Publishes a restricted view of sellable stock and preserves historically referenced catalog cards. */
@Service
@Transactional
public class Catalog {
    private static final Set<String> SORTS = Set.of("name", "-name", "price", "-price");
    private final CatalogStore rows;
    private final Access access;
    private final Operations operations;

    Catalog(CatalogStore rows, Access access, Operations operations) {
        this.rows = rows;
        this.access = access;
        this.operations = operations;
    }

    @Transactional(readOnly = true)
    public List<WarehouseViews.PublicItem> browse(String query, long category, String sort, int offset, int limit) {
        if (query.length() > 100 || category < 0 || !SORTS.contains(sort) || offset < 0 || offset > 100000) throw ApiProblem.invalid();
        return rows.browse(query, category, sort, offset, ApiProblem.limit(limit)).stream().map(WarehouseViews.Item::publicView).toList();
    }

    @Transactional(readOnly = true)
    public WarehouseViews.Item card(long id) { return item(id, true, false); }

    @Transactional(readOnly = true)
    public List<WarehouseViews.Category> categories() { return rows.categories(); }

    public long addCategory(SessionIdentity caller, String name, Long parent) {
        long actor = access.require(caller, "category.manage");
        long id = rows.addCategory(ApiProblem.text(name, 100), parent);
        operations.audit(actor, null, "CATEGORY_CREATED", "Category " + id + " created");
        return id;
    }

    public void editCategory(SessionIdentity caller, long id, String name, boolean delete) {
        long actor = access.require(caller, "category.manage");
        if (!(delete ? rows.deleteCategory(id) : rows.renameCategory(id, ApiProblem.text(name, 100)))) throw ApiProblem.missing();
        operations.audit(actor, null, "CATEGORY_EDITED", "Category " + id + " changed");
    }

    public WarehouseViews.Item add(SessionIdentity caller, long category, String name, String material,
                                   BigDecimal sell, BigDecimal buyout, int stack) {
        long actor = access.require(caller, "item.create");
        prices(sell, buyout);
        if (stack < 1 || stack > 64) throw ApiProblem.invalid();
        String key = material(ApiProblem.text(material, 90));
        if (!key.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")) throw ApiProblem.invalid();
        if (rows.materialExists(key)) throw ApiProblem.conflict("material_already_catalogued");
        long id = rows.addItem(category, ApiProblem.text(name, 100), key, sell, buyout, stack);
        operations.audit(actor, null, "CATALOG_ITEM_CREATED", "Item " + id + " created");
        return item(id, false, false);
    }

    public WarehouseViews.Item edit(SessionIdentity caller, long id, long category, String name,
                                    BigDecimal sell, BigDecimal buyout) {
        long actor = access.require(caller, "item.edit");
        var old = item(id, false, true);
        if (sell != null || buyout != null) access.require(caller, "item.price.edit");
        var newSell = sell == null ? old.sellPrice() : sell;
        var newBuyout = buyout == null ? old.buyoutPrice() : buyout;
        prices(newSell, newBuyout);
        rows.editItem(id, category, ApiProblem.text(name, 100), newSell, newBuyout);
        operations.audit(actor, null, "CATALOG_ITEM_EDITED", "Item " + id + " edited");
        return item(id, false, false);
    }

    public void active(SessionIdentity caller, long id, boolean active) {
        long actor = access.require(caller, "item.deactivate");
        item(id, false, true);
        rows.active(id, active);
        operations.audit(actor, null, "CATALOG_VISIBILITY", "Item " + id + " active: " + active);
    }

    @Transactional(readOnly = true)
    public Avatar image(long id) {
        item(id, true, false);
        var image = rows.image(id);
        if (image == null) throw ApiProblem.missing();
        return image;
    }

    public void image(SessionIdentity caller, long id, String type, byte[] input) {
        long actor = access.require(caller, "item.edit");
        item(id, false, true);
        try {
            rows.image(id, input == null ? null : AccountAvatar.normalize(type, input));
        } catch (AuthProblem invalid) {
            throw new ApiProblem(invalid.status(), invalid.code());
        }
        operations.audit(actor, null, "CATALOG_IMAGE_EDITED", "Updated image for item " + id);
    }

    private WarehouseViews.Item item(long id, boolean active, boolean lock) {
        var item = rows.find(id, active, lock);
        if (item == null) throw ApiProblem.missing();
        return item;
    }

    private static void prices(BigDecimal sell, BigDecimal buyout) {
        ApiProblem.money(sell);
        if (buyout == null || buyout.signum() < 0 || buyout.compareTo(sell) > 0) throw ApiProblem.invalid();
        if (buyout.signum() != 0) ApiProblem.money(buyout);
    }

    /** A stable material key, including older unqualified Minecraft material names. */
    public static String material(String raw) {
        String normalized = raw.toLowerCase(Locale.ROOT);
        return normalized.indexOf(':') < 0 ? "minecraft:" + normalized : normalized;
    }
}
