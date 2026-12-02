package com.stockflow.inventory.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.persistence.SortWhitelist;
import com.stockflow.common.security.CurrentUserProvider;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.inventory.api.InventoryService;
import com.stockflow.inventory.api.ItemLogistics;
import com.stockflow.inventory.api.SkuRetirement;
import com.stockflow.inventory.api.StockLevel;
import com.stockflow.inventory.internal.domain.WarehouseDirectory;
import com.stockflow.inventory.spi.SkuNames;
import com.stockflow.inventory.internal.domain.ItemLogisticsRules;
import com.stockflow.inventory.internal.repository.InventoryItemSearch;
import com.stockflow.inventory.internal.repository.InventoryPolicyRepository;
import com.stockflow.inventory.internal.repository.InventoryPolicyRepository.ItemRow;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.data.domain.Sort;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * The only place an inventory item is edited. It locks the item and reads it once, then applies the rules: the version
 * check (a stale or shared version is {@code OPTIMISTIC_LOCK}), the unit of measure of stock already held, and barcode
 * uniqueness. There is no stock policy to check any more (team plan 5-5, kltn-docs 01 BR-17). The audit row names the item id: an item is a customer's SKU's, opened when an order first names it (owner decision
 * Q5), and is reached from that SKU, its catalogue variant or none, so another id would make its trail depend on the
 * route taken. No product history is written and no product status is consulted; a
 * product under review does not freeze its warehouse data.
 *
 * <p>A retired SKU does ({@link SkuRetirement}, #120): an {@code OBSOLETE} customer's SKU keeps its stock only to ship it or
 * adjust it away, so its item is still read like any other but an edit of its logistics is {@code VARIANT_OBSOLETE},
 * not a 404 that would say the item does not exist.</p>
 */
@Service
@Transactional
class InventoryItemsImpl implements InventoryItems {
    private static final SortWhitelist SORT = SortWhitelist.of(InventoryItemSearch.SORTABLE.toArray(String[]::new))
            .withDefault("sku", Sort.Direction.ASC);

    private final InventoryPolicyRepository policies;
    private final InventoryItemSearch search;
    private final CurrentUserProvider users;
    /** Absent when the module owning SKUs is not loaded (an inventory-only module test): nothing is retired then. */
    private final ObjectProvider<SkuRetirement> retirement;
    private final InventoryService inventory;
    private final WarehouseDirectory warehouses;
    /** Absent when the module owning SKUs is not loaded: the list then names nothing. */
    private final ObjectProvider<SkuNames> skuNames;

    InventoryItemsImpl(InventoryPolicyRepository policies, InventoryItemSearch search, CurrentUserProvider users,
                       ObjectProvider<SkuRetirement> retirement, InventoryService inventory,
                       WarehouseDirectory warehouses, ObjectProvider<SkuNames> skuNames) {
        this.policies = policies;
        this.search = search;
        this.users = users;
        this.retirement = retirement;
        this.inventory = inventory;
        this.warehouses = warehouses;
        this.skuNames = skuNames;
    }

    /**
     * {@inheritDoc}
     *
     * <p>Two steps and a fixed number of queries, whatever the page holds (#555): one SQL statement filters, sorts and
     * pages on what SQL can state, then the page's SKUs are read together - their levels, their units per status,
     * their names. The levels are {@code levelsOfEach}'s, the same computation as a SKU's own levels, so the list
     * cannot show another figure than {@code GET /inventory/stock-levels}.</p>
     */
    @Override
    @Transactional(readOnly = true)
    public PageResponse<Summary> search(ItemQuery query) {
        Sort sort = SORT.parse(blankToNull(query.sort()));
        // BR-SEC-002: a limited caller's figures are those of their warehouses; asking for another is refused.
        Collection<String> prefixes = WarehouseScope.restriction().<Collection<String>>map(a -> a.prefixes())
                .orElse(null);
        String warehouse = blankToNull(query.warehouse());
        if (warehouse != null) {
            warehouse = warehouse.toUpperCase(Locale.ROOT);
            WarehouseScope.requirePrefix(warehouse);
            prefixes = List.of(warehouse);
        }
        var stockCriteria = query.withStock()
                ? new InventoryItemSearch.StockCriteria(prefixes, query.inStock(), query.hasHeld()) : null;
        var criteria = new InventoryItemSearch.Criteria(blankToNull(query.sku()), blankToNull(query.q()),
                stockCriteria);
        var rows = search.items(criteria, Pages.of(query.page(), query.size(), sort));
        List<String> skus = rows.getContent().stream().map(InventoryItemSearch.Row::sku).toList();
        SkuNames names = skuNames.getIfAvailable();
        Map<String, SkuNames.ItemNames> namesBySku = names == null || skus.isEmpty() ? Map.of()
                : names.itemNamesOf(skus);
        if (!query.withStock() || skus.isEmpty()) {
            return Pages.toResponse(rows.map(r -> new Summary(r.id(), r.sku(), r.unitOfMeasure(), r.barcode(),
                    namesBySku.get(r.sku()), null)));
        }
        List<Sku> page = skus.stream().map(Sku::new).toList();
        Map<Sku, InventoryService.Levels> levels = inventory.levelsOfEach(page);
        Map<String, Map<String, Integer>> byStatus = search.unitsByStatus(skus, prefixes);
        Map<String, String> warehouseNames = warehouses.namesByPrefix();
        Collection<String> shown = prefixes;
        return Pages.toResponse(rows.map(r -> {
            Sku sku = new Sku(r.sku());
            InventoryService.Levels of = levels.getOrDefault(sku, new InventoryService.Levels(List.of(), 0));
            List<StockLevel> here = of.byWarehouse().stream()
                    .filter(level -> shown == null || shown.contains(level.warehouseCode())).toList();
            return new Summary(r.id(), r.sku(), r.unitOfMeasure(), r.barcode(), namesBySku.get(r.sku()),
                    stock(here, of.atpSystemWide(), byStatus.getOrDefault(r.sku(), Map.of()),
                            warehouseNames, r.stock()));
        }));
    }

    /**
     * The levels summed over the warehouses shown. ATP no more than {@code systemWide}: each warehouse's ATP is capped
     * by it already, but two warehouses' together are not, and the item cannot promise more than the system has.
     */
    private static Stock stock(List<StockLevel> levels, int systemWide, Map<String, Integer> byStatus,
                               Map<String, String> warehouseNames, InventoryItemSearch.Stock read) {
        List<WarehouseStock> byWarehouse = new ArrayList<>();
        levels.forEach(level -> byWarehouse.add(new WarehouseStock(level.warehouseCode(),
                warehouseNames.get(level.warehouseCode()), level.onHand(), level.atp())));
        return new Stock(
                levels.stream().mapToInt(StockLevel::onHand).sum(),
                levels.stream().mapToInt(StockLevel::available).sum(),
                levels.stream().mapToInt(StockLevel::reserved).sum(),
                levels.stream().mapToInt(StockLevel::allocated).sum(),
                Math.min(levels.stream().mapToInt(StockLevel::atp).sum(), systemWide),
                levels.stream().mapToInt(StockLevel::onHandCartons).sum(),
                levels.stream().mapToInt(StockLevel::availableCartons).sum(),
                levels.stream().mapToInt(StockLevel::atpCartons).sum(),
                byStatus, byWarehouse,
                read.lotCount(), read.oldestReceivedAt(), read.lastMovementAt(), read.lastOutboundAt());
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    @Override
    @Transactional(readOnly = true)
    public Detail get(UUID id) {
        return detail(row(id));
    }

    @Override
    @Auditable(action = AuditAction.UPDATE, resourceType = "inventory-item", resourceId = "#id")
    public Detail describe(UUID id, long expectedVersion, ItemLogistics logistics) {
        saveLogistics(id, expectedVersion, logistics);
        return detail(row(id));
    }

    private ItemRow row(UUID id) {
        return policies.findById(id).orElseThrow(() -> notFound(id));
    }

    private static BusinessException notFound(UUID id) {
        return new BusinessException(ErrorCode.INVENTORY_ITEM_NOT_FOUND, "No inventory item " + id);
    }

    /**
     * Takes the item's advisory lock and reads the item under it. The lock is keyed by SKU and the request by id, so
     * the SKU is read before the lock, and a DRAFT variant renamed in between leaves the lock on the old SKU. The row
     * read under the lock then shows the new SKU, and the answer is {@code OPTIMISTIC_LOCK} rather than this method
     * re-locking on the new SKU: the rename trigger bumps the version, and it committed after this request began, so
     * the version the client quotes is stale whatever it is. Like every stale version here, the client retries after
     * a fresh read, which is what {@code OPTIMISTIC_LOCK.isRetryable()} means; resending the same body cannot pass.
     * A 404 would be wrong, since the item still exists.
     */
    private ItemRow lockItem(UUID id) {
        String sku = policies.findSku(id).orElseThrow(() -> notFound(id));
        policies.lock(sku);
        ItemRow locked = row(id);
        if (!locked.sku().equals(sku)) throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK);
        return locked;
    }

    /** The item under its lock, refused when its SKU is retired; asked before the version, as #120 did. */
    private ItemRow lockEditable(UUID id) {
        ItemRow locked = lockItem(id);
        SkuRetirement owner = retirement.getIfAvailable();
        if (owner != null && owner.retired(locked.sku())) {
            throw new BusinessException(ErrorCode.VARIANT_OBSOLETE,
                    "SKU %s is obsolete: its inventory settings are kept as they are".formatted(locked.sku()));
        }
        return locked;
    }

    /** One read of the row, so the version and the logistics shown are those of the same save. */
    private Detail detail(ItemRow row) {
        SkuNames names = skuNames.getIfAvailable();
        return new Detail(row.id(), row.sku(), row.version(), row.logistics(),
                names == null ? null : names.itemNamesOf(List.of(row.sku())).get(row.sku()));
    }

    private void saveLogistics(UUID id, long expectedVersion, ItemLogistics logistics) {
        ItemLogisticsRules.validate(logistics);
        ItemRow current = lockEditable(id);
        if (current.version() != expectedVersion) throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK);
        String sku = current.sku();
        if (!current.logistics().unitOfMeasure().equals(logistics.unitOfMeasure()) && policies.holdsStock(sku)) {
            throw new BusinessException(ErrorCode.INVENTORY_POLICY_STOCK_CONFLICT,
                    "The unit of measure of %s cannot change while stock of it is held".formatted(sku));
        }
        // The item's unit names its pieces; a packing unit must not be mistaken for it (tg_inventory_items_unit_code).
        if (!current.logistics().unitOfMeasure().equals(logistics.unitOfMeasure())
                && policies.packingUnitUses(sku, logistics.unitOfMeasure())) {
            throw new BusinessException(ErrorCode.UOM_CONVERSION_DUPLICATE,
                    "%s already has a packing unit %s".formatted(sku, logistics.unitOfMeasure()));
        }
        try {
            if (!policies.saveLogistics(sku, expectedVersion, logistics, actor()))
                throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK);
        } catch (DuplicateKeyException e) {
            throw new BusinessException(ErrorCode.CONFLICT,
                    "Another inventory item already has barcode " + logistics.barcode());
        }
    }

    private String actor() {
        return users.current().map(u -> u.userId().toString()).orElse("system");
    }
}
