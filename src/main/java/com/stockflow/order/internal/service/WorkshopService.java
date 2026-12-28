package com.stockflow.order.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.order.internal.domain.WarehouseDirectory;
import com.stockflow.order.internal.domain.Workshop;
import com.stockflow.order.internal.domain.WorkshopRepository;
import com.stockflow.product.api.PrintMethodSummary;
import com.stockflow.product.api.PrintMethods;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * The workshops of the warehouses (owner decision 2026-12-22, ADR-0023), kept by the Production Coordinator, who also
 * chooses the workshop of each production order: of a warehouse with one in use nothing has to be chosen
 * ({@link #choose}). The warehouses are {@code warehouse}'s and the print methods {@code product}'s, each read through its
 * {@code api}.
 */
@Service
@Transactional
public class WorkshopService {

    /** A workshop and the warehouse it stands in. */
    public record Shown(Workshop workshop, WarehouseDirectory.Warehouse warehouse) {
    }

    /** A workshop and the production orders sent to it and not over. */
    public record InProgress(Shown shown, WorkshopRepository.Progress progress) {
    }

    private final WorkshopRepository workshops;
    private final WarehouseDirectory warehouses;
    private final PrintMethods printMethods;

    WorkshopService(WorkshopRepository workshops, WarehouseDirectory warehouses, PrintMethods printMethods) {
        this.workshops = workshops;
        this.warehouses = warehouses;
        this.printMethods = printMethods;
    }

    /** The workshops of {@code warehouseId} in {@code status} (null: any), by warehouse code, then by code. */
    @Transactional(readOnly = true)
    public List<Shown> list(UUID warehouseId, Workshop.Status status) {
        List<Workshop> found = workshops.search(warehouseId, status);
        Map<UUID, WarehouseDirectory.Warehouse> places = warehouses.findAll(found.stream()
                .map(Workshop::warehouseId).collect(Collectors.toSet()));
        return found.stream().map(w -> new Shown(w, places.get(w.warehouseId())))
                .sorted(Comparator.comparing((Shown s) -> s.warehouse().code())
                        .thenComparing(s -> s.workshop().code())).toList();
    }

    /**
     * How far each workshop of {@code warehouseId} (null: any) is with what was sent to it, in the order of {@link #list}:
     * every one in use, and one out of use while it still prints. A warehouse-bound caller sees those of their warehouses.
     */
    @Transactional(readOnly = true)
    public List<InProgress> progress(UUID warehouseId) {
        Map<UUID, WorkshopRepository.Progress> found = workshops.progress();
        return list(warehouseId, null).stream()
                .filter(s -> s.workshop().active() || found.containsKey(s.workshop().id()))
                .filter(s -> WarehouseScope.restriction()
                        .map(allowed -> allowed.ids().contains(s.workshop().warehouseId())).orElse(true))
                .map(s -> new InProgress(s, found.getOrDefault(s.workshop().id(), WorkshopRepository.Progress.NONE)))
                .toList();
    }

    /** @throws BusinessException {@code WORKSHOP_NOT_FOUND} */
    @Transactional(readOnly = true)
    public Shown get(UUID id) {
        return shown(find(id));
    }

    /** What still counts on workshop {@code id}: shown to whoever takes it out of use. */
    @Transactional(readOnly = true)
    public WorkshopRepository.Usage usageOf(UUID id) {
        return workshops.usageOf(id);
    }

    /**
     * A new workshop of {@code warehouseId}, in use at once.
     *
     * @throws BusinessException {@code WAREHOUSE_NOT_FOUND} unless the warehouse is ACTIVE; {@code VALIDATION_FAILED}
     *         ({@link Workshop#create}); {@code WORKSHOP_CODE_TAKEN}; {@code WORKSHOP_NAME_TAKEN};
     *         {@code PRINT_METHOD_NOT_FOUND}; {@code PRINT_METHOD_INACTIVE}
     */
    @Auditable(action = AuditAction.CREATE, resourceType = "workshop", resourceId = "#result?.workshop()?.id()")
    public Shown create(UUID warehouseId, String code, Workshop.Details details) {
        if (warehouses.active().stream().noneMatch(w -> w.id().equals(warehouseId))) {
            throw new BusinessException(ErrorCode.WAREHOUSE_NOT_FOUND, "No active warehouse " + warehouseId);
        }
        requireDeclarable(Set.of(), details.printMethods().keySet());
        return shown(workshops.save(Workshop.create(warehouseId, code, details)));
    }

    /**
     * New details of a workshop read at {@code version}, its print methods replaced whole.
     *
     * @throws BusinessException {@code WORKSHOP_NOT_FOUND}; {@code OPTIMISTIC_LOCK}; {@code VALIDATION_FAILED};
     *         {@code WORKSHOP_NAME_TAKEN}; {@code PRINT_METHOD_NOT_FOUND}; {@code PRINT_METHOD_INACTIVE} for a method newly
     *         declared
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "workshop", resourceId = "#id")
    public Shown change(UUID id, long version, Workshop.Details details) {
        return edit(id, version, workshop -> {
            requireDeclarable(workshop.printMethods().keySet(), details.printMethods().keySet());
            workshop.change(details);
        });
    }

    /**
     * Out of use: given no new production order, and no draft of it is sent. Never refused for what it still prints - that
     * goes on ({@link #usageOf} says how much).
     *
     * @throws BusinessException {@code WORKSHOP_NOT_FOUND}; {@code OPTIMISTIC_LOCK}
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "workshop", resourceId = "#id")
    public Shown deactivate(UUID id, long version) {
        return edit(id, version, Workshop::deactivate);
    }

    /** @throws BusinessException {@code WORKSHOP_NOT_FOUND}; {@code OPTIMISTIC_LOCK} */
    @Auditable(action = AuditAction.UPDATE, resourceType = "workshop", resourceId = "#id")
    public Shown activate(UUID id, long version) {
        return edit(id, version, Workshop::activate);
    }

    /**
     * The print methods {@code shown} print, by id, for showing them by code and name: one read for them all. A method is
     * shown whatever its status, so one switched off since it was declared is still seen.
     */
    @Transactional(readOnly = true)
    public Map<UUID, PrintMethodSummary> printMethodsOf(Collection<Shown> shown) {
        Set<UUID> ids = shown.stream().flatMap(s -> s.workshop().printMethods().keySet().stream())
                .collect(Collectors.toSet());
        return ids.isEmpty() ? Map.of() : printMethods.methodsById(ids);
    }

    /**
     * The workshop of {@code warehouseId} a production order goes to: the one the coordinator named, or - only while the
     * warehouse has one in use - that one. The system never chooses among several, nor the lines each prints.
     *
     * @param linesNamed whether the coordinator named the cartons too, or nothing about them is to be chosen
     * @throws BusinessException {@code WORKSHOP_NOT_FOUND} (another warehouse's included); {@code WORKSHOP_INACTIVE};
     *         {@code WORKSHOP_CHOICE_REQUIRED} while several are in use and the workshop or the cartons are not named;
     *         {@code WAREHOUSE_CANNOT_PRINT} for a warehouse with none in use
     */
    @Transactional(readOnly = true)
    public Workshop choose(UUID warehouseId, UUID workshopId, boolean linesNamed) {
        Workshop named = workshopId == null ? null : require(workshopId);
        if (named != null && !named.warehouseId().equals(warehouseId)) {
            throw notFound(workshopId);
        }
        List<Workshop> active = workshops.activeOf(warehouseId);
        if (active.size() > 1 && (named == null || !linesNamed)) {
            throw new BusinessException(ErrorCode.WORKSHOP_CHOICE_REQUIRED, "The warehouse has several workshops in "
                    + "use: name the workshop and the cartons of each line it prints", List.of(),
                    Map.of("workshops", active.stream().map(Workshop::code).toList()));
        }
        if (named == null && active.isEmpty()) {
            throw new BusinessException(ErrorCode.WAREHOUSE_CANNOT_PRINT, "Warehouse " + warehouseId
                    + " has no workshop in use");
        }
        return named == null ? active.getFirst() : named;
    }

    /** The workshops of {@code warehouseId} in use, by code. */
    @Transactional(readOnly = true)
    public List<Workshop> activeOf(UUID warehouseId) {
        return workshops.activeOf(warehouseId);
    }

    /** @throws BusinessException {@code WORKSHOP_NOT_FOUND}; {@code WORKSHOP_INACTIVE} */
    @Transactional(readOnly = true)
    public Workshop require(UUID workshopId) {
        Workshop workshop = find(workshopId);
        if (!workshop.active()) {
            throw new BusinessException(ErrorCode.WORKSHOP_INACTIVE, "Workshop %s is out of use"
                    .formatted(workshop.code()), List.of(), Map.of("workshop", workshop.code()));
        }
        return workshop;
    }

    private Shown edit(UUID id, long version, Consumer<Workshop> change) {
        Workshop workshop = find(id);
        if (workshop.version() != version) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK, "Workshop %s changed since it was read"
                    .formatted(workshop.code()));
        }
        change.accept(workshop);
        return shown(workshops.save(workshop));
    }

    private Shown shown(Workshop workshop) {
        return new Shown(workshop, warehouses.find(workshop.warehouseId()).orElseThrow());
    }

    private Workshop find(UUID id) {
        return workshops.find(id).orElseThrow(() -> notFound(id));
    }

    private static BusinessException notFound(UUID id) {
        return new BusinessException(ErrorCode.WORKSHOP_NOT_FOUND, "No workshop " + id);
    }

    /**
     * A method newly declared must exist and be ACTIVE. One declared before may stay after it was switched off: sending
     * the set back unchanged with another lead time must not fail on a decision nobody made now.
     */
    private void requireDeclarable(Set<UUID> declared, Set<UUID> methodIds) {
        Set<UUID> added = methodIds.stream().filter(id -> id != null && !declared.contains(id))
                .collect(Collectors.toSet());
        Map<UUID, PrintMethodSummary> found = added.isEmpty() ? Map.of() : printMethods.methodsById(added);
        List<UUID> unknown = added.stream().filter(id -> !found.containsKey(id)).sorted().toList();
        if (!unknown.isEmpty()) {
            throw new BusinessException(ErrorCode.PRINT_METHOD_NOT_FOUND, "No print method " + unknown);
        }
        List<String> inactive = found.values().stream().filter(m -> !m.active()).map(PrintMethodSummary::code)
                .sorted().toList();
        if (!inactive.isEmpty()) {
            throw new BusinessException(ErrorCode.PRINT_METHOD_INACTIVE, "A workshop declares only active print "
                    + "methods: " + inactive);
        }
    }
}
