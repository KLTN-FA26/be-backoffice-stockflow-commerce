package com.stockflow.order.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.internal.domain.WarehouseDirectory;
import com.stockflow.order.internal.domain.WarehousePrintProfile;
import com.stockflow.order.internal.domain.WarehousePrintProfileRepository;
import com.stockflow.order.internal.domain.WarehousePrintTerms;
import com.stockflow.product.api.PrintMethodSummary;
import com.stockflow.product.api.PrintMethods;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Which print methods each warehouse prints (owner decision 2026-12-22): declared by the Production Coordinator, who
 * then chooses an order's warehouse among those that print its lines ({@link WarehousePrintCapability}). The warehouses
 * are {@code warehouse}'s and the methods {@code product}'s, each read through its {@code api}.
 */
@Service
@Transactional
public class WarehousePrintProfileService {

    /** A warehouse and what it prints. */
    public record Declared(WarehouseDirectory.Warehouse warehouse, WarehousePrintProfile profile) {
    }

    private final WarehousePrintProfileRepository profiles;
    private final WarehouseDirectory warehouses;
    private final PrintMethods printMethods;

    WarehousePrintProfileService(WarehousePrintProfileRepository profiles, WarehouseDirectory warehouses,
                                 PrintMethods printMethods) {
        this.profiles = profiles;
        this.warehouses = warehouses;
        this.printMethods = printMethods;
    }

    /** Every ACTIVE warehouse with what it prints, one nothing was declared for included; by warehouse code. */
    @Transactional(readOnly = true)
    public List<Declared> active() {
        List<WarehouseDirectory.Warehouse> active = warehouses.active();
        Map<UUID, WarehousePrintProfile> found = profiles.of(active.stream().map(WarehouseDirectory.Warehouse::id)
                .toList());
        return active.stream().map(w -> new Declared(w, found.get(w.id()))).toList();
    }

    /** @throws BusinessException {@code WAREHOUSE_NOT_FOUND} */
    @Transactional(readOnly = true)
    public Declared get(UUID warehouseId) {
        return new Declared(warehouse(warehouseId), profiles.of(warehouseId));
    }

    /**
     * What {@code warehouseId} prints from now on, read at {@code version} (null: nothing was declared for it yet).
     *
     * @param leadDays days from sending a production order to the goods in stock; null for the default (B44)
     * @param methods  the methods it prints with what it states for each (null terms: nothing), replacing those declared
     * @throws BusinessException {@code WAREHOUSE_NOT_FOUND}; {@code OPTIMISTIC_LOCK}; {@code VALIDATION_FAILED};
     *         {@code PRINT_METHOD_NOT_FOUND}; {@code PRINT_METHOD_INACTIVE} for a method newly declared
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "warehouse-print-profile", resourceId = "#warehouseId")
    public Declared declare(UUID warehouseId, Long version, Integer leadDays, Map<UUID, WarehousePrintTerms> methods) {
        WarehouseDirectory.Warehouse warehouse = warehouse(warehouseId);
        WarehousePrintProfile profile = profiles.of(warehouseId);
        if (!Objects.equals(profile.version(), version)) {
            throw changed(warehouse, null);
        }
        requireDeclarable(profile, methods.keySet());
        profile.declare(leadDays, methods);
        try {
            return new Declared(warehouse, profiles.save(profile));
        } catch (DataIntegrityViolationException raced) {
            // pk_warehouse_print_profile: first declared by someone else since the read.
            throw changed(warehouse, raced);
        }
    }

    /**
     * The print methods {@code shown} print, by id, for showing them by code and name: one read for them all. A method is
     * shown whatever its status, so one switched off since it was declared is still seen.
     */
    @Transactional(readOnly = true)
    public Map<UUID, PrintMethodSummary> printMethodsOf(Collection<Declared> shown) {
        Set<UUID> ids = shown.stream().flatMap(d -> d.profile().printMethods().keySet().stream())
                .collect(Collectors.toSet());
        return ids.isEmpty() ? Map.of() : printMethods.methodsById(ids);
    }

    /**
     * A method newly declared must exist and be ACTIVE. One declared before may stay after it was switched off: sending
     * the set back unchanged with another lead time must not fail on a decision nobody made now.
     */
    private void requireDeclarable(WarehousePrintProfile profile, Set<UUID> methodIds) {
        Set<UUID> added = methodIds.stream().filter(id -> id != null && !profile.prints(id))
                .collect(Collectors.toSet());
        Map<UUID, PrintMethodSummary> found = added.isEmpty() ? Map.of() : printMethods.methodsById(added);
        List<UUID> unknown = added.stream().filter(id -> !found.containsKey(id)).sorted().toList();
        if (!unknown.isEmpty()) {
            throw new BusinessException(ErrorCode.PRINT_METHOD_NOT_FOUND, "No print method " + unknown);
        }
        List<String> inactive = found.values().stream().filter(m -> !m.active()).map(PrintMethodSummary::code)
                .sorted().toList();
        if (!inactive.isEmpty()) {
            throw new BusinessException(ErrorCode.PRINT_METHOD_INACTIVE, "A warehouse declares only active print "
                    + "methods: " + inactive);
        }
    }

    private WarehouseDirectory.Warehouse warehouse(UUID warehouseId) {
        return warehouses.find(warehouseId).orElseThrow(() -> new BusinessException(ErrorCode.WAREHOUSE_NOT_FOUND,
                "No warehouse " + warehouseId));
    }

    private static BusinessException changed(WarehouseDirectory.Warehouse warehouse, Throwable cause) {
        return new BusinessException(ErrorCode.OPTIMISTIC_LOCK,
                "What warehouse %s prints changed since it was read".formatted(warehouse.code()), cause);
    }
}
