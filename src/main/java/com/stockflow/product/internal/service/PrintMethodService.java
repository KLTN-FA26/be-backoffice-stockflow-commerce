package com.stockflow.product.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.product.internal.domain.OverLimitPolicy;
import com.stockflow.product.internal.domain.PlateLife;
import com.stockflow.product.internal.domain.PlateReuse;
import com.stockflow.product.internal.domain.PrintCellValues;
import com.stockflow.product.internal.domain.PrintConfigStatus;
import com.stockflow.product.internal.domain.PrintInkMode;
import com.stockflow.product.internal.domain.PrintLayout;
import com.stockflow.product.internal.domain.PrintMethod;
import com.stockflow.product.internal.domain.PrintMethodRepository;
import com.stockflow.product.internal.domain.PrintMethodRule;
import com.stockflow.product.internal.domain.PrintMethodSpec;
import com.stockflow.product.internal.domain.PrintProductType;
import com.stockflow.product.internal.domain.PrintProductTypeRepository;
import com.stockflow.product.internal.domain.PrintRuleRows;
import com.stockflow.product.internal.domain.PrintRules;
import com.stockflow.product.internal.domain.PrintToneMode;
import com.stockflow.product.internal.domain.SeamMode;
import com.stockflow.product.internal.domain.TaperedCupArtwork;
import com.stockflow.product.spi.PrintMethodDesigns;
import com.stockflow.product.spi.PrintMethodWarehouses;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Print methods and their matrix (design-3d-print plan §3.1, §3.2, §3.5): the admin's list, one method with its cells,
 * create, the one "Save" that writes the specification and the whole matrix, and switching a method on and off. Every
 * write appends its history rows ({@link PrintRuleHistory}) in its own transaction, one change set per save.
 *
 * <p>A save locks the method's row first ({@code FOR UPDATE}) and checks the version the editor read: two Sales Managers
 * saving the same method are served one after the other, and the second is told it changed (409
 * {@code OPTIMISTIC_LOCK}) rather than overwriting it. A method is never deleted (plan §3.4): switched off, the drafts
 * on it choose again and approved designs keep what they froze; nothing is refused because designs or warehouses use
 * it - the counts are shown ({@link Usage}), the decision is the editor's.</p>
 */
@Service
public class PrintMethodService {

    private final PrintMethodRepository methods;
    private final PrintProductTypeRepository types;
    private final PrintRuleHistory history;
    private final PrintOptionService options;
    /** Absent where the design module is not: then the counts are unknown (null), never 0. */
    private final ObjectProvider<PrintMethodDesigns> designs;
    /** Absent where the order module is not, or before it implements the count. */
    private final ObjectProvider<PrintMethodWarehouses> warehouses;

    PrintMethodService(PrintMethodRepository methods, PrintProductTypeRepository types, PrintRuleHistory history,
                       PrintOptionService options, ObjectProvider<PrintMethodDesigns> designs,
                       ObjectProvider<PrintMethodWarehouses> warehouses) {
        this.methods = methods;
        this.types = types;
        this.history = history;
        this.options = options;
        this.designs = designs;
        this.warehouses = warehouses;
    }

    /**
     * One matrix cell as the editor sends it. {@code maxColours}, the frame and the seam are as sent (null: the
     * method's colours, no frame, no seam). The margins and the bleed may be left out: an existing cell keeps its own,
     * a new one takes 0.
     */
    public record Cell(UUID printProductTypeId, PrintLayout layout, Integer maxColours, BigDecimal frameWidthMm,
                       BigDecimal frameHeightMm, SeamMode seamMode, BigDecimal seamGapMm, BigDecimal safeTopMm,
                       BigDecimal safeBottomMm, BigDecimal safeSideMm, BigDecimal bleedMm) {
    }

    /**
     * A method's specification and matrix as the editor sends them. On an update every field left out (null) keeps
     * the stored value; {@code customerNote} sent empty removes the note; {@code cells} left out keeps the matrix,
     * sent (even empty) replaces it whole - a cell not listed is switched off. {@code minOrderQuantity} and
     * {@code leadTimeDays} sent as 0 remove the figure (not declared), as an empty note removes the note; so do
     * {@code plateIdleMonths} and {@code plateLifeUnits} (no limit). A method moved to {@code PER_RUN} drops the limits
     * it is not sent, since a set made for every run has none.
     */
    public record Edit(String name, PrintInkMode inkMode, Integer maxColours, Boolean whiteInk, Boolean whiteCounts,
                       Boolean whiteUnderbase, PrintToneMode toneMode, BigDecimal minLineMm, BigDecimal minTextPt,
                       BigDecimal minReverseLineMm, BigDecimal minReverseTextPt, Boolean specialInks,
                       OverLimitPolicy overLimitPolicy, TaperedCupArtwork taperedCupArtwork, String customerNote,
                       Integer sortOrder, List<Cell> cells, Integer minOrderQuantity, Integer leadTimeDays,
                       PlateReuse plateReuse, Integer plateIdleMonths, Long plateLifeUnits) {
    }

    /**
     * Who a method touches. {@code designs}, {@code pendingReviews} and {@code warehouses} are null while the module
     * that knows them does not answer ({@code product :: spi}).
     *
     * @param variants the variants whose active template offers the method
     */
    public record Usage(long variants, Long designs, Long pendingReviews, Long warehouses) {
    }

    /** A method with the codes and shapes of the types its cells name, and its usage. */
    public record View(PrintMethod method, Map<UUID, PrintProductType> types, Usage usage) {
    }

    @Transactional(readOnly = true)
    public List<View> list(PrintConfigStatus status) {
        List<PrintMethod> found = methods.findAll().stream()
                .filter(m -> status == null || m.status() == status)
                .toList();
        return views(found);
    }

    @Transactional(readOnly = true)
    public View get(UUID id) {
        return views(List.of(found(id))).get(0);
    }

    /**
     * A new, ACTIVE method with its cells.
     *
     * @throws BusinessException {@code PRINT_RULE_INVALID} (a field, or {@code cells[i].field});
     *         {@code PRINT_METHOD_CODE_TAKEN}, {@code PRINT_METHOD_NAME_TAKEN}; {@code PRINT_PRODUCT_TYPE_NOT_FOUND}
     */
    @Transactional
    @Auditable(action = AuditAction.CREATE, resourceType = "product-print-method", resourceId = "#result?.method().id()")
    public View create(String code, Edit edit, String note, UUID actor) {
        PrintRuleHistory.ChangeSet changes = history.open(actor, note);
        PrintMethodSpec spec = new PrintMethodSpec(edit.name(), edit.inkMode(), required(edit.maxColours(),
                "maxColours"), bool(edit.whiteInk()), bool(edit.whiteCounts()), bool(edit.whiteUnderbase()),
                edit.toneMode(), edit.minLineMm(), edit.minTextPt(), edit.minReverseLineMm(),
                edit.minReverseTextPt(), bool(edit.specialInks()),
                Objects.requireNonNullElse(edit.overLimitPolicy(), OverLimitPolicy.BLOCK),
                Objects.requireNonNullElse(edit.taperedCupArtwork(), TaperedCupArtwork.FLAT_DEVELOPED),
                note(edit.customerNote(), null), Objects.requireNonNullElse(edit.sortOrder(), 0),
                figure(edit.minOrderQuantity(), null), figure(edit.leadTimeDays(), null),
                plateLife(edit, PlateLife.KEPT_UNTIL_WORN));
        PrintMethod method = PrintMethod.create(Identifiers.newId(), code, spec);
        if (methods.existsByCode(method.code())) {
            throw new BusinessException(ErrorCode.PRINT_METHOD_CODE_TAKEN,
                    "Another print method has the code " + method.code());
        }
        requireNameFree(spec.name(), null);
        if (edit.cells() != null) {
            putCells(method, edit.cells());
        }
        PrintMethod saved = methods.save(method);
        changes.created(PrintRuleHistory.Subject.method(saved.id()), PrintRuleRows.of(saved));
        for (PrintMethodRule cell : saved.cells()) {
            changes.created(PrintRuleHistory.Subject.cell(saved.id(), cell.printProductTypeId(), cell.layout()),
                    PrintRuleRows.of(saved, cell));
        }
        changes.append();
        return views(List.of(saved)).get(0);
    }

    /**
     * The one "Save" of the admin screen: the specification and, when sent, the whole matrix, in one transaction with
     * one change set. A save that changes nothing writes nothing and leaves the version where it was.
     *
     * @throws BusinessException {@code PRINT_METHOD_NOT_FOUND}; {@code OPTIMISTIC_LOCK} when the method changed since
     *         {@code version}; {@code PRINT_RULE_INVALID}; {@code PRINT_METHOD_NAME_TAKEN};
     *         {@code PRINT_PRODUCT_TYPE_NOT_FOUND}
     */
    @Transactional
    @Auditable(action = AuditAction.UPDATE, resourceType = "product-print-method", resourceId = "#id")
    public View update(UUID id, long version, Edit edit, String note, UUID actor) {
        PrintRuleHistory.ChangeSet changes = history.open(actor, note);
        PrintMethod method = locked(id);
        method.requireVersion(version);
        Map<String, Object> rowBefore = PrintRuleRows.of(method);
        Map<CellKey, Map<String, Object>> cellsBefore = cellRows(method);
        apply(method, version, edit);
        changes.updated(PrintRuleHistory.Subject.method(id), rowBefore, PrintRuleRows.of(method));
        Map<CellKey, Map<String, Object>> cellsAfter = cellRows(method);
        cellsBefore.forEach((key, before) -> {
            Map<String, Object> after = cellsAfter.get(key);
            if (after == null) {
                changes.deleted(key.subject(id), before);
            } else {
                changes.updated(key.subject(id), before, after);
            }
        });
        cellsAfter.forEach((key, after) -> {
            if (!cellsBefore.containsKey(key)) {
                changes.created(key.subject(id), after);
            }
        });
        if (changes.isEmpty()) {
            return views(List.of(method)).get(0);
        }
        PrintMethod saved = methods.save(method);
        changes.append();
        return views(List.of(saved)).get(0);
    }

    /**
     * The edit a save would make, on {@code method} in memory: the specification with every field left out kept, and
     * the matrix replaced when sent. Shared by {@link #update}, which saves it, and {@link #impact}, which never does.
     */
    private void apply(PrintMethod method, long version, Edit edit) {
        PrintMethodSpec old = method.spec();
        PrintMethodSpec spec = new PrintMethodSpec(
                Objects.requireNonNullElse(edit.name(), old.name()),
                Objects.requireNonNullElse(edit.inkMode(), old.inkMode()),
                Objects.requireNonNullElse(edit.maxColours(), old.maxColours()),
                Objects.requireNonNullElse(edit.whiteInk(), old.whiteInk()),
                Objects.requireNonNullElse(edit.whiteCounts(), old.whiteCounts()),
                Objects.requireNonNullElse(edit.whiteUnderbase(), old.whiteUnderbase()),
                Objects.requireNonNullElse(edit.toneMode(), old.toneMode()),
                Objects.requireNonNullElse(edit.minLineMm(), old.minLineMm()),
                Objects.requireNonNullElse(edit.minTextPt(), old.minTextPt()),
                Objects.requireNonNullElse(edit.minReverseLineMm(), old.minReverseLineMm()),
                Objects.requireNonNullElse(edit.minReverseTextPt(), old.minReverseTextPt()),
                Objects.requireNonNullElse(edit.specialInks(), old.specialInks()),
                Objects.requireNonNullElse(edit.overLimitPolicy(), old.overLimitPolicy()),
                Objects.requireNonNullElse(edit.taperedCupArtwork(), old.taperedCupArtwork()),
                note(edit.customerNote(), old.customerNote()),
                Objects.requireNonNullElse(edit.sortOrder(), old.sortOrder()),
                figure(edit.minOrderQuantity(), old.minOrderQuantity()),
                figure(edit.leadTimeDays(), old.leadTimeDays()),
                plateLife(edit, old.plateLife()));
        if (!spec.name().equalsIgnoreCase(old.name())) {
            requireNameFree(spec.name(), method.id());
        }
        method.update(version, spec);
        if (edit.cells() != null) {
            replaceCells(method, edit.cells());
        }
    }

    /**
     * What a save of {@code edit} would do to the options customers are offered, without saving it (the admin's warning
     * before "Save"): every active template is resolved under the method as stored and as edited, and its options of
     * this method compared - by method and layout, and by {@link com.stockflow.product.api.PrintOption#fingerprint
     * fingerprint}, the value a waiting design is judged stale by. Read-only: the edited method is a copy loaded for
     * the purpose and never saved, and the transaction writes nothing.
     *
     * @throws BusinessException the refusals of {@link #update}: {@code PRINT_METHOD_NOT_FOUND}, {@code OPTIMISTIC_LOCK},
     *         {@code PRINT_RULE_INVALID}, {@code PRINT_METHOD_NAME_TAKEN}, {@code PRINT_PRODUCT_TYPE_NOT_FOUND}
     */
    @Transactional(readOnly = true)
    public Impact impact(UUID id, long version, Edit edit) {
        List<PrintMethod> stored = methods.findAll();
        PrintMethod edited = found(id);
        edited.requireVersion(version);
        apply(edited, version, edit);
        List<PrintMethod> after = stored.stream().map(m -> m.id().equals(id) ? edited : m).toList();
        Map<UUID, PrintOptionService.TemplateRule> rulesAfter = new java.util.HashMap<>();
        options.activeTemplatesUnder(after).forEach(rule -> rulesAfter.put(rule.templateId(), rule));
        List<Impact.Template> affected = new ArrayList<>();
        for (PrintOptionService.TemplateRule before : options.activeTemplatesUnder(stored)) {
            Map<PrintLayout, String> was = offered(before, id);
            PrintOptionService.TemplateRule now = rulesAfter.get(before.templateId());
            Map<PrintLayout, String> is = now == null ? Map.of() : offered(now, id);
            List<PrintLayout> lost = new ArrayList<>();
            List<PrintLayout> changed = new ArrayList<>();
            List<PrintLayout> gained = new ArrayList<>();
            for (PrintLayout layout : PrintLayout.values()) {
                if (was.containsKey(layout) && !is.containsKey(layout)) {
                    lost.add(layout);
                } else if (was.containsKey(layout) && !was.get(layout).equals(is.get(layout))) {
                    changed.add(layout);
                } else if (!was.containsKey(layout) && is.containsKey(layout)) {
                    gained.add(layout);
                }
            }
            if (!lost.isEmpty() || !changed.isEmpty() || !gained.isEmpty()) {
                affected.add(new Impact.Template(before.templateId(), before.code(), before.variantId(), lost, changed,
                        gained));
            }
        }
        boolean staling = affected.stream().anyMatch(t -> !t.lost().isEmpty() || !t.changed().isEmpty());
        PrintMethodDesigns designCounter = designs.getIfAvailable();
        Long pending = designCounter == null ? null : !staling ? Long.valueOf(0)
                : designCounter.countByMethod(List.of(edited.code()))
                        .getOrDefault(edited.code(), new PrintMethodDesigns.Usage(0, 0)).pendingReview();
        return Impact.of(id, affected, pending);
    }

    /** {@code rule}'s options of method {@code methodId}, by layout, each with its fingerprint. */
    private static Map<PrintLayout, String> offered(PrintOptionService.TemplateRule rule, UUID methodId) {
        Map<PrintLayout, String> found = new java.util.EnumMap<>(PrintLayout.class);
        rule.resolution().options().stream().filter(o -> o.printMethodId().equals(methodId))
                .forEach(o -> found.put(PrintLayout.valueOf(o.printLayout()), o.fingerprint()));
        return found;
    }

    /**
     * What a save would change for customers.
     *
     * @param pendingReviews designs waiting for review on the method, when an option of it is lost or changed: those
     *                       the save may make stale (the design module counts by method, so a design on a template
     *                       whose option did not change is counted too - an upper bound); 0 when nothing is lost or
     *                       changed; null while the design module does not answer
     */
    public record Impact(UUID methodId, int templatesLosing, int templatesChanging, int templatesGaining,
                         int variantsLosing, int variantsChanging, int variantsGaining, Long pendingReviews,
                         List<Template> templates) {

        /** One active template whose options of the method would differ; layouts lost, changed (rule) and gained. */
        public record Template(UUID templateId, String code, UUID variantId, List<PrintLayout> lost,
                               List<PrintLayout> changed, List<PrintLayout> gained) {
        }

        static Impact of(UUID methodId, List<Template> affected, Long pendingReviews) {
            return new Impact(methodId, count(affected, t -> !t.lost().isEmpty(), Template::templateId),
                    count(affected, t -> !t.changed().isEmpty(), Template::templateId),
                    count(affected, t -> !t.gained().isEmpty(), Template::templateId),
                    count(affected, t -> !t.lost().isEmpty(), Template::variantId),
                    count(affected, t -> !t.changed().isEmpty(), Template::variantId),
                    count(affected, t -> !t.gained().isEmpty(), Template::variantId), pendingReviews,
                    List.copyOf(affected));
        }

        private static int count(List<Template> affected, java.util.function.Predicate<Template> which,
                                 Function<Template, UUID> key) {
            return (int) affected.stream().filter(which).map(key).distinct().count();
        }
    }

    /** Offered again to customers. Already ACTIVE: nothing changes. */
    @Transactional
    @Auditable(action = AuditAction.UPDATE, resourceType = "product-print-method", resourceId = "#id")
    public View activate(UUID id, long version, String note, UUID actor) {
        return switchTo(id, version, PrintConfigStatus.ACTIVE, note, actor);
    }

    /**
     * No longer offered: drafts on it choose again, approved designs keep what they froze (plan §3.4). Never refused
     * for its usage, which the response shows.
     */
    @Transactional
    @Auditable(action = AuditAction.UPDATE, resourceType = "product-print-method", resourceId = "#id")
    public View deactivate(UUID id, long version, String note, UUID actor) {
        return switchTo(id, version, PrintConfigStatus.INACTIVE, note, actor);
    }

    private View switchTo(UUID id, long version, PrintConfigStatus target, String note, UUID actor) {
        PrintRuleHistory.ChangeSet changes = history.open(actor, note);
        PrintMethod method = locked(id);
        method.requireVersion(version);
        if (method.status() == target) {
            return views(List.of(method)).get(0);
        }
        Map<String, Object> before = PrintRuleRows.of(method);
        if (target == PrintConfigStatus.ACTIVE) {
            method.activate(version);
        } else {
            method.deactivate(version);
        }
        changes.updated(PrintRuleHistory.Subject.method(id), before, PrintRuleRows.of(method));
        PrintMethod saved = methods.save(method);
        changes.append();
        return views(List.of(saved)).get(0);
    }

    // ---------------------------------------------------------------------------------------------

    private record CellKey(UUID typeId, PrintLayout layout) {
        PrintRuleHistory.Subject subject(UUID methodId) {
            return PrintRuleHistory.Subject.cell(methodId, typeId, layout);
        }
    }

    private static Map<CellKey, Map<String, Object>> cellRows(PrintMethod method) {
        Map<CellKey, Map<String, Object>> rows = new java.util.LinkedHashMap<>();
        method.cells().forEach(c -> rows.put(new CellKey(c.printProductTypeId(), c.layout()),
                PrintRuleRows.of(method, c)));
        return rows;
    }

    /** A new method's cells, each refused with its position in the request. */
    private void putCells(PrintMethod method, List<Cell> cells) {
        Map<UUID, PrintProductType> byId = typesById();
        Set<CellKey> seen = new HashSet<>();
        for (int i = 0; i < cells.size(); i++) {
            Cell cell = cells.get(i);
            int at = i;
            atCell(at, () -> {
                put(method, byId, cell, at);
                if (!seen.add(new CellKey(cell.printProductTypeId(), cell.layout()))) {
                    throw PrintRules.invalid("printLayout", "Duplicate",
                            "The matrix lists this type and layout twice");
                }
            });
        }
    }

    /** The matrix as sent: listed cells written (an existing one keeps its id), the others removed. */
    private void replaceCells(PrintMethod method, List<Cell> cells) {
        putCells(method, cells);
        Set<CellKey> listed = new HashSet<>();
        cells.forEach(c -> listed.add(new CellKey(c.printProductTypeId(), c.layout())));
        for (PrintMethodRule existing : method.cells()) {
            if (!listed.contains(new CellKey(existing.printProductTypeId(), existing.layout()))) {
                method.removeCell(existing.printProductTypeId(), existing.layout());
            }
        }
    }

    private static void put(PrintMethod method, Map<UUID, PrintProductType> types, Cell cell, int at) {
        if (cell == null) {
            throw PrintRules.invalid("cell", "NotNull", "A cell is required");
        }
        if (cell.printProductTypeId() == null) {
            throw PrintRules.invalid("printProductTypeId", "NotNull", "A cell names its print product type");
        }
        if (cell.layout() == null) {
            throw PrintRules.invalid("printLayout", "NotNull", "A cell names its layout");
        }
        PrintProductType type = types.get(cell.printProductTypeId());
        if (type == null) {
            throw new BusinessException(ErrorCode.PRINT_PRODUCT_TYPE_NOT_FOUND,
                    "cells[%d]: print product type %s does not exist".formatted(at, cell.printProductTypeId()),
                    List.of(new FieldError("cells[" + at + "].printProductTypeId", "Not found", "NotFound")));
        }
        PrintMethodRule existing = method.cell(type.id(), cell.layout()).orElse(null);
        PrintCellValues kept = existing == null ? null : existing.values();
        PrintCellValues values = new PrintCellValues(cell.maxColours(), cell.frameWidthMm(), cell.frameHeightMm(),
                cell.seamMode(), cell.seamGapMm(),
                margin(cell.safeTopMm(), kept == null ? null : kept.safeTopMm()),
                margin(cell.safeBottomMm(), kept == null ? null : kept.safeBottomMm()),
                margin(cell.safeSideMm(), kept == null ? null : kept.safeSideMm()),
                margin(cell.bleedMm(), kept == null ? null : kept.bleedMm()));
        method.putCell(Identifiers.newId(), type.id(), type.shape(), cell.layout(), values,
                existing == null ? 0L : existing.version());
    }

    /** A margin left out: the cell's own, or 0 for a new cell. */
    private static BigDecimal margin(BigDecimal sent, BigDecimal kept) {
        if (sent != null) {
            return sent;
        }
        return kept != null ? kept : BigDecimal.ZERO;
    }

    /** Runs {@code put} and names the refused field by its place in the request ({@code cells[i].field}). */
    private static void atCell(int index, Runnable put) {
        try {
            put.run();
        } catch (BusinessException refused) {
            if (refused.errorCode() != ErrorCode.PRINT_RULE_INVALID) {
                throw refused;
            }
            List<FieldError> placed = refused.fieldErrors().stream()
                    .map(e -> new FieldError("cells[" + index + "]." + e.field(), e.message(), e.code()))
                    .toList();
            throw new BusinessException(ErrorCode.PRINT_RULE_INVALID, "cells[" + index + "]: " + refused.getMessage(),
                    placed);
        }
    }

    private void requireNameFree(String name, UUID excluding) {
        if (methods.nameTaken(name, excluding)) {
            throw new BusinessException(ErrorCode.PRINT_METHOD_NAME_TAKEN, "Another print method is named " + name,
                    List.of(new FieldError("name", "Another print method is named " + name, "Taken")));
        }
    }

    private PrintMethod found(UUID id) {
        return methods.findById(id).orElseThrow(() -> new BusinessException(ErrorCode.PRINT_METHOD_NOT_FOUND));
    }

    private PrintMethod locked(UUID id) {
        return methods.findForUpdate(id).orElseThrow(() -> new BusinessException(ErrorCode.PRINT_METHOD_NOT_FOUND));
    }

    private Map<UUID, PrintProductType> typesById() {
        return types.findAll().stream().collect(Collectors.toMap(PrintProductType::id, Function.identity()));
    }

    /** The methods with their types and usage: three to five statements, whatever their number. */
    private List<View> views(List<PrintMethod> found) {
        if (found.isEmpty()) {
            return List.of();
        }
        Map<UUID, PrintProductType> byId = typesById();
        Map<UUID, Long> offering = options.variantsOffering();
        PrintMethodDesigns designCounter = designs.getIfAvailable();
        Map<String, PrintMethodDesigns.Usage> designUsage = designCounter == null ? null
                : designCounter.countByMethod(found.stream().map(PrintMethod::code).toList());
        PrintMethodWarehouses warehouseCounter = warehouses.getIfAvailable();
        Map<UUID, Long> warehouseUsage = warehouseCounter == null ? null
                : warehouseCounter.countByMethod(found.stream().map(PrintMethod::id).toList());
        List<View> views = new ArrayList<>();
        for (PrintMethod method : found) {
            PrintMethodDesigns.Usage d = designUsage == null ? null
                    : designUsage.getOrDefault(method.code(), new PrintMethodDesigns.Usage(0, 0));
            Usage usage = new Usage(offering.getOrDefault(method.id(), 0L),
                    d == null ? null : d.designs(), d == null ? null : d.pendingReview(),
                    warehouseUsage == null ? null : warehouseUsage.getOrDefault(method.id(), 0L));
            views.add(new View(method, byId, usage));
        }
        return views;
    }

    private static int required(Integer value, String field) {
        if (value == null) {
            throw PrintRules.invalid(field, "NotNull", "The " + field + " is required");
        }
        return value;
    }

    private static boolean bool(Boolean value) {
        return Boolean.TRUE.equals(value);
    }

    /**
     * A minimum or a lead time: left out, {@code kept}; sent as 0, none (not declared). Any other value goes to
     * {@link PrintMethodSpec}, which refuses one below 1.
     */
    private static Integer figure(Integer sent, Integer kept) {
        if (sent == null) {
            return kept;
        }
        return sent == 0 ? null : sent;
    }

    /**
     * The plate life the edit leaves: each field left out kept, a limit sent as 0 none; a method that is (or becomes)
     * {@code PER_RUN} keeps no limit it was not sent, so {@link PlateLife} refuses only a limit actually typed.
     */
    private static PlateLife plateLife(Edit edit, PlateLife kept) {
        PlateReuse reuse = Objects.requireNonNullElse(edit.plateReuse(), kept.reuse());
        boolean perRun = reuse == PlateReuse.PER_RUN;
        Integer idle = edit.plateIdleMonths() == null ? (perRun ? null : kept.idleMonths())
                : figure(edit.plateIdleMonths(), null);
        Long life = edit.plateLifeUnits() == null ? (perRun ? null : kept.lifeUnits())
                : edit.plateLifeUnits() == 0 ? null : edit.plateLifeUnits();
        return new PlateLife(reuse, idle, life);
    }

    /** Left out: {@code kept}; sent empty: none. */
    private static String note(String sent, String kept) {
        if (sent == null) {
            return kept;
        }
        return sent.isBlank() ? null : sent;
    }
}
