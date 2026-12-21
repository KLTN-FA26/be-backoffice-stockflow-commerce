package com.stockflow.product.internal.repository;

import com.stockflow.product.internal.domain.PlateLife;
import com.stockflow.product.internal.domain.PrintCellValues;
import com.stockflow.product.internal.domain.PrintMethod;
import com.stockflow.product.internal.domain.PrintMethodRule;
import com.stockflow.product.internal.domain.PrintMethodSpec;
import com.stockflow.product.internal.domain.PrintProductType;
import com.stockflow.product.internal.domain.PrintRuleChange;
import com.stockflow.product.internal.domain.PrintVariantRule;
import com.stockflow.product.internal.domain.PrintVariantType;
import com.stockflow.product.internal.entity.PrintMethodJpaEntity;
import com.stockflow.product.internal.entity.PrintMethodRuleJpaEntity;
import com.stockflow.product.internal.entity.PrintProductTypeJpaEntity;
import com.stockflow.product.internal.entity.PrintRuleChangeJpaEntity;
import com.stockflow.product.internal.entity.PrintVariantRuleJpaEntity;
import com.stockflow.product.internal.entity.PrintVariantTypeJpaEntity;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The print configuration's aggregates to their rows and back. Every aggregate is rebuilt through its rehydration
 * constructor, so a stored row that breaks a rule fails on load rather than in a customer's design.
 *
 * <p>{@link #merge} works cell by cell on the managed collection, as {@code AttributePersistenceMapper} does: an
 * unchanged cell issues no UPDATE and keeps its version, a new one is appended, a removed one is orphan-deleted. A
 * cell's key never moves to another row, so the unique key never sees a delete and an insert of the same cell.</p>
 */
public final class PrintRulesPersistenceMapper {

    private PrintRulesPersistenceMapper() {
    }

    // ---- print method and its cells -----------------------------------------------------------------------------

    public static PrintMethod toDomain(PrintMethodJpaEntity row) {
        PrintMethodSpec spec = new PrintMethodSpec(row.getName(), row.getInkMode(), row.getMaxColours(),
                row.isWhiteInk(), row.isWhiteCounts(), row.isWhiteUnderbase(), row.getToneMode(), row.getMinLineMm(),
                row.getMinTextPt(), row.getMinReverseLineMm(), row.getMinReverseTextPt(), row.isSpecialInks(),
                row.getOverLimitPolicy(), row.getTaperedCupArtwork(), row.getCustomerNote(), row.getSortOrder(),
                row.getMinOrderQuantity(), row.getLeadTimeDays(),
                new PlateLife(row.getPlateReuse(), row.getPlateIdleMonths(), row.getPlateLifeUnits()));
        return new PrintMethod(row.getId(), row.getCode(), spec, row.getStatus(), row.getVersion(),
                row.getCells().stream().map(PrintRulesPersistenceMapper::toDomain).toList());
    }

    private static PrintMethodRule toDomain(PrintMethodRuleJpaEntity row) {
        return new PrintMethodRule(row.getId(), row.getPrintProductTypeId(), row.getShape(), row.getLayout(),
                new PrintCellValues(row.getMaxColours(), row.getFrameWidthMm(), row.getFrameHeightMm(),
                        row.getSeamMode(), row.getSeamGapMm(), row.getSafeTopMm(), row.getSafeBottomMm(),
                        row.getSafeSideMm(), row.getBleedMm()),
                row.getVersion());
    }

    static PrintMethodJpaEntity newEntity(PrintMethod method) {
        PrintMethodJpaEntity row = new PrintMethodJpaEntity(method.id(), method.code());
        apply(method, row);
        method.cells().forEach(cell -> row.addCell(newEntity(cell)));
        return row;
    }

    /** @param row the managed method row with its cells initialised */
    static void merge(PrintMethod method, PrintMethodJpaEntity row) {
        apply(method, row);
        Set<UUID> kept = method.cells().stream().map(PrintMethodRule::id).collect(Collectors.toSet());
        row.getCells().removeIf(cell -> !kept.contains(cell.getId()));
        Map<UUID, PrintMethodRuleJpaEntity> rows = new HashMap<>();
        row.getCells().forEach(cell -> rows.put(cell.getId(), cell));
        for (PrintMethodRule cell : method.cells()) {
            PrintMethodRuleJpaEntity cellRow = rows.get(cell.id());
            if (cellRow == null) {
                row.addCell(newEntity(cell));
            } else {
                apply(cell.values(), cellRow);
            }
        }
    }

    private static PrintMethodRuleJpaEntity newEntity(PrintMethodRule cell) {
        PrintMethodRuleJpaEntity row = new PrintMethodRuleJpaEntity(cell.id(), cell.printProductTypeId(),
                cell.shape(), cell.layout());
        apply(cell.values(), row);
        return row;
    }

    private static void apply(PrintMethod method, PrintMethodJpaEntity row) {
        PrintMethodSpec s = method.spec();
        row.apply(s.name(), s.inkMode(), s.maxColours(), s.whiteInk(), s.whiteCounts(), s.whiteUnderbase(),
                s.toneMode(), s.minLineMm(), s.minTextPt(), s.minReverseLineMm(), s.minReverseTextPt(),
                s.specialInks(), s.overLimitPolicy(), s.taperedCupArtwork(), s.customerNote(), method.status(),
                s.sortOrder());
        row.applyTerms(s.minOrderQuantity(), s.leadTimeDays());
        row.applyPlateLife(s.plateLife().reuse(), s.plateLife().idleMonths(), s.plateLife().lifeUnits());
    }

    private static void apply(PrintCellValues v, PrintMethodRuleJpaEntity row) {
        row.apply(v.maxColours(), v.frameWidthMm(), v.frameHeightMm(), v.seamMode(), v.seamGapMm(), v.safeTopMm(),
                v.safeBottomMm(), v.safeSideMm(), v.bleedMm());
    }

    // ---- print product type -------------------------------------------------------------------------------------

    public static PrintProductType toDomain(PrintProductTypeJpaEntity row) {
        return new PrintProductType(row.getId(), row.getCode(), row.getShape(), row.getName(), row.getSortOrder(),
                row.getStatus(), row.getVersion(), row.getMaterials());
    }

    static PrintProductTypeJpaEntity newEntity(PrintProductType type) {
        PrintProductTypeJpaEntity row = new PrintProductTypeJpaEntity(type.id(), type.code(), type.shape());
        apply(type, row);
        return row;
    }

    static void apply(PrintProductType type, PrintProductTypeJpaEntity row) {
        row.apply(type.name(), type.status(), type.sortOrder(), type.materials().stream().sorted().toList());
    }

    // ---- variant exception and manual type ----------------------------------------------------------------------

    public static PrintVariantRule toDomain(PrintVariantRuleJpaEntity row) {
        return new PrintVariantRule(row.getId(), row.getVariantId(), row.getPrintMethodId(), row.getLayout(),
                row.isAllowed(),
                new PrintCellValues(row.getMaxColours(), row.getFrameWidthMm(), row.getFrameHeightMm(),
                        row.getSeamMode(), row.getSeamGapMm(), row.getSafeTopMm(), row.getSafeBottomMm(),
                        row.getSafeSideMm(), row.getBleedMm()),
                row.getReason(), row.getVersion());
    }

    static PrintVariantRuleJpaEntity newEntity(PrintVariantRule rule) {
        PrintVariantRuleJpaEntity row = new PrintVariantRuleJpaEntity(rule.id(), rule.variantId(),
                rule.printMethodId(), rule.layout());
        apply(rule, row);
        return row;
    }

    static void apply(PrintVariantRule rule, PrintVariantRuleJpaEntity row) {
        PrintCellValues v = rule.values();
        row.apply(rule.allowed(), v.maxColours(), v.frameWidthMm(), v.frameHeightMm(), v.seamMode(), v.seamGapMm(),
                v.safeTopMm(), v.safeBottomMm(), v.safeSideMm(), v.bleedMm(), rule.reason());
    }

    public static PrintVariantType toDomain(PrintVariantTypeJpaEntity row) {
        return new PrintVariantType(row.getId(), row.getVariantId(), row.getPrintProductTypeId(), row.getVersion());
    }

    static PrintVariantTypeJpaEntity newEntity(PrintVariantType choice) {
        PrintVariantTypeJpaEntity row = new PrintVariantTypeJpaEntity(choice.id(), choice.variantId());
        row.apply(choice.printProductTypeId());
        return row;
    }

    // ---- history ------------------------------------------------------------------------------------------------

    static PrintRuleChangeJpaEntity newEntity(PrintRuleChange change) {
        return new PrintRuleChangeJpaEntity(change.id(), change.changeSetId(), change.tier(), change.action(),
                change.printMethodId(), change.printProductTypeId(), change.variantId(), change.layout(),
                change.before(), change.after(), change.reason(), change.changedBy(), change.changedAt(),
                change.printMaterialId());
    }

    static List<PrintRuleChangeJpaEntity> newEntities(List<PrintRuleChange> changes) {
        return changes.stream().map(PrintRulesPersistenceMapper::newEntity).toList();
    }
}
