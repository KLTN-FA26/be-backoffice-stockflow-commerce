package com.stockflow.order.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.error.NotFoundException;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.design.api.DesignPrint;
import com.stockflow.design.api.DesignPrints;
import com.stockflow.order.internal.domain.CostSheet;
import com.stockflow.order.internal.domain.PlateSetStatus;
import com.stockflow.order.internal.domain.PrintComparison;
import com.stockflow.order.internal.entity.CostRequestJpaEntity;
import com.stockflow.order.internal.entity.SkuCostSheetJpaEntity;
import com.stockflow.order.internal.repository.CostRequestJpaRepository;
import com.stockflow.order.internal.repository.CostSheetPersistenceMapper;
import com.stockflow.order.internal.repository.PlateUsageQuery;
import com.stockflow.order.internal.repository.SkuCostSheetJpaRepository;
import com.stockflow.product.api.CustomerSku;
import com.stockflow.product.api.CustomerSkus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * "Compared with the previous version" (ADR-0021; KE-HOACH 3.11.4b; BR-Q31; THIET-KE k.2): a SKU whose design revises
 * an approved one, side by side with the SKU of that one - method, layout, colours, plates, inks and what differs. The
 * Accountant and the Sales Manager also see the previous SKU's last cost sheet, the figure they price the revision
 * from; Sales see the same block without any cost ({@link SalesComparison} has no field that could carry one). Both
 * see the plate sets the previous SKU printed with (status, keeper, last use), staff with their cost. Nothing here
 * decides whether a plate is reused or what a print costs: people do (BR-Q01).
 *
 * <p>A SKU that revises nothing has no previous side ({@code parent} null, no differences): the screen shows no block.
 * Reads only, a fixed number of statements.</p>
 */
@Service
public class SkuComparisonService {

    public record InkView(String hex, String name, String ref, boolean white, boolean spot, boolean special) {
    }

    /** What a SKU is printed with, from its approved design; null fields when the design is not readable. */
    public record PrintView(String methodCode, String methodName, String layout, Integer colourCount,
                            Integer plateCount, List<InkView> inks) {
    }

    public record SkuSide(UUID customerSkuId, String sku, String name, String status, PrintView print) {
    }

    public record CostBreakView(int minCartons, BigDecimal unitCost) {
    }

    /** The previous SKU's newest cost sheet, whatever its state: what the revision is priced from. */
    public record LastCostSheetView(UUID id, CostSheet.Status status, LocalDate validFrom, LocalDate validUntil,
                                    List<CostBreakView> breaks) {
    }

    /**
     * A plate set the previous SKU printed with (THIET-KE k.6: status, keeper, last use, units printed, and the cost
     * for those who may see it), so whoever prices the revision sees whether its plates are still there to reuse.
     */
    public record PlateSetSide(UUID id, PlateSetStatus status, boolean expired, String plateReuse, int plateCount,
                               String holderName, LocalDate lastUsedOn, long unitsPrinted, LocalDate keepUntil,
                               BigDecimal cost) {
    }

    /** {@link PlateSetSide} without the cost, for Sales. */
    public record SalesPlateSetSide(UUID id, PlateSetStatus status, boolean expired, String plateReuse, int plateCount,
                                    String holderName, LocalDate lastUsedOn, long unitsPrinted, LocalDate keepUntil) {
    }

    /** The staff's block, with the previous SKU's last cost sheet and plate sets ({@code sales-cost-sheets:READ}). */
    public record CostComparison(SkuSide current, SkuSide parent, LastCostSheetView parentLastCostSheet,
                                 List<PlateSetSide> parentPlateSets, List<PrintComparison.Difference> differences) {
    }

    /** Sales' block: the same sides and differences, and no cost (BR-Q31; quote rework: Sales never see a cost). */
    public record SalesComparison(SkuSide current, SkuSide parent, List<SalesPlateSetSide> parentPlateSets,
                                  List<PrintComparison.Difference> differences) {
    }

    /** At most this many of the previous SKU's plate sets are shown, newest first. */
    private static final int PLATE_SETS_SHOWN = 20;
    /** The page of the plate set list read at a time while looking for the previous SKU's own sets. */
    private static final int PLATE_SET_PAGE = 50;

    private final CustomerSkus customerSkus;
    private final SkuRevisions revisions;
    private final DesignPrints prints;
    private final SkuCostSheetJpaRepository sheets;
    private final CostRequestJpaRepository requests;
    private final CustomerOwnership ownership;
    private final PlateSetService plateSets;
    private final PlateUsageQuery plateUsage;

    SkuComparisonService(CustomerSkus customerSkus, SkuRevisions revisions, DesignPrints prints,
                         SkuCostSheetJpaRepository sheets, CostRequestJpaRepository requests,
                         CustomerOwnership ownership, PlateSetService plateSets, PlateUsageQuery plateUsage) {
        this.customerSkus = customerSkus;
        this.revisions = revisions;
        this.prints = prints;
        this.sheets = sheets;
        this.requests = requests;
        this.ownership = ownership;
        this.plateSets = plateSets;
        this.plateUsage = plateUsage;
    }

    /** The block of a pricing request's SKU. 404 for no such request. */
    @Transactional(readOnly = true)
    public CostComparison ofRequest(UUID requestId) {
        CostRequestJpaEntity request = requests.findById(requestId)
                .orElseThrow(() -> new NotFoundException("cost-request", requestId));
        return withCost(sku(request.getSku()));
    }

    /** The block of a cost sheet's SKU. 404 {@code COST_SHEET_NOT_FOUND}. */
    @Transactional(readOnly = true)
    public CostComparison ofSheet(UUID sheetId) {
        SkuCostSheetJpaEntity sheet = sheets.findById(sheetId).orElseThrow(() -> new BusinessException(
                ErrorCode.COST_SHEET_NOT_FOUND, "Cost sheet " + sheetId + " not found"));
        return withCost(sku(sheet.getSku()));
    }

    /** The block of a SKU. 404 {@code CUSTOMER_SKU_NOT_FOUND}. */
    @Transactional(readOnly = true)
    public CostComparison ofSku(String sku) {
        return withCost(sku(sku));
    }

    /**
     * Sales' block of a SKU of a customer they act for (14 BR-25), from a quote line.
     *
     * @throws BusinessException 404 {@code CUSTOMER_SKU_NOT_FOUND}; 409 {@code CUSTOMER_OWNED_BY_OTHER_SALES}
     */
    @Transactional(readOnly = true)
    public SalesComparison forSales(CurrentUser user, String sku) {
        CustomerSku current = sku(sku);
        ownership.requireMayActFor(user, current.ownerCustomerId());
        Sides sides = sides(current);
        List<SalesPlateSetSide> plates = parentPlateSets(sides).stream()
                .map(p -> new SalesPlateSetSide(p.id(), p.status(), p.expired(), p.plateReuse(), p.plateCount(),
                        p.holderName(), p.lastUsedOn(), p.unitsPrinted(), p.keepUntil()))
                .toList();
        return new SalesComparison(sides.current, sides.parent, plates, sides.differences);
    }

    private CostComparison withCost(CustomerSku current) {
        Sides sides = sides(current);
        LastCostSheetView last = null;
        if (sides.parent != null) {
            List<SkuCostSheetJpaEntity> all = sheets.findAllOfSkuWithBreaks(sides.parent.sku());
            if (!all.isEmpty()) {
                CostSheet sheet = CostSheetPersistenceMapper.toDomain(all.get(0));
                last = new LastCostSheetView(sheet.id(), sheet.status(), sheet.validFrom(), sheet.validUntil(),
                        sheet.breaks().stream().map(b -> new CostBreakView(b.minCartons(), b.unitCost())).toList());
            }
        }
        return new CostComparison(sides.current, sides.parent, last, parentPlateSets(sides), sides.differences);
    }

    /** The previous SKU's plate sets, newest first; none when the SKU revises nothing. */
    private List<PlateSetSide> parentPlateSets(Sides sides) {
        if (sides.parent == null) {
            return List.of();
        }
        String parentSku = sides.parent.sku();
        // The sets naming the previous SKU itself, by its exact code (one statement); the screen's list filters by part
        // of a code, so its pages are read until each of them was met - a code that begins twenty newer SKUs' codes
        // would otherwise push them off the first page (SOAT-CODE-3 #11).
        Set<UUID> exact = new HashSet<>(plateUsage.setsOfSkus(List.of(parentSku)).getOrDefault(parentSku, List.of()));
        int wanted = Math.min(exact.size(), PLATE_SETS_SHOWN);
        List<PlateSetSide> found = new ArrayList<>(wanted);
        for (int page = 0; found.size() < wanted; page++) {
            List<PlateSetService.PlateSetView> items = plateSets.list(new PlateSetService.Filter(null, null, null,
                    parentSku, null), page, PLATE_SET_PAGE).items();
            items.stream().filter(set -> exact.contains(set.id())).limit(wanted - found.size())
                    .map(set -> new PlateSetSide(set.id(), set.status(), set.expired(), set.plateReuse(),
                            set.plateCount(), set.holderName(), set.lastUsedOn(), set.unitsPrinted(), set.keepUntil(),
                            set.cost()))
                    .forEach(found::add);
            if (items.size() < PLATE_SET_PAGE) {
                break;
            }
        }
        return found;
    }

    private record Sides(SkuSide current, SkuSide parent, List<PrintComparison.Difference> differences) {
    }

    private Sides sides(CustomerSku current) {
        CustomerSku parent = revisions.parentOf(current).orElse(null);
        List<UUID> snapshots = new ArrayList<>();
        snapshots.add(current.designSnapshotId());
        if (parent != null) {
            snapshots.add(parent.designSnapshotId());
        }
        Map<UUID, DesignPrint> read = prints.ofSnapshots(snapshots.stream().filter(Objects::nonNull).toList());
        DesignPrint currentPrint = current.designSnapshotId() == null ? null : read.get(current.designSnapshotId());
        if (parent == null) {
            return new Sides(side(current, currentPrint), null, List.of());
        }
        DesignPrint parentPrint = parent.designSnapshotId() == null ? null : read.get(parent.designSnapshotId());
        return new Sides(side(current, currentPrint), side(parent, parentPrint),
                PrintComparison.differences(parentPrint, currentPrint));
    }

    private CustomerSku sku(String code) {
        String sku = code == null ? "" : code.strip();
        return customerSkus.find(sku).orElseThrow(() -> new BusinessException(ErrorCode.CUSTOMER_SKU_NOT_FOUND,
                "Customer SKU " + sku + " not found"));
    }

    private static SkuSide side(CustomerSku sku, DesignPrint print) {
        PrintView view = print == null ? new PrintView(null, null, null, null, null, List.of())
                : new PrintView(print.methodCode(), print.methodName(), print.layout(), print.colourCount(),
                print.plateCount(), print.inks().stream().map(i -> new InkView(i.hex(), i.name(), i.ref(),
                i.white(), i.spot(), i.special())).toList());
        return new SkuSide(sku.id(), sku.sku(), sku.name(), sku.status(), view);
    }
}
