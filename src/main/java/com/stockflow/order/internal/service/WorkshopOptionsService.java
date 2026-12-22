package com.stockflow.order.internal.service;

import com.stockflow.order.internal.domain.OrderLine;
import com.stockflow.order.internal.domain.ProductionOrderRepository;
import com.stockflow.order.internal.domain.Workshop;
import com.stockflow.order.internal.domain.WorkshopRepository;
import com.stockflow.product.api.CustomerSkus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * What the Production Coordinator chooses a workshop from (owner 22/12: they choose the workshop, the lines and the
 * cartons themselves): for each workshop in use of the order's warehouse, each line lacking cartons, whether it prints it,
 * whether it keeps its plates and when it last printed it. Facts, in the workshops' own order - never a suggestion.
 */
@Service
@Transactional(readOnly = true)
public class WorkshopOptionsService {

    /** A workshop, and what it means for each line lacking cartons. */
    public record Option(UUID workshopId, String workshopCode, String workshopName, int standardLeadDays,
                         List<LineOption> lines) {
    }

    /**
     * @param lackingCartons the most a production order drawn up now makes of the line, at all workshops together
     * @param lostCartons    of them, cartons of a make-up a count did not find: made again only with a lostCartonsNote
     * @param keepsPlates    a live plate set of the SKU is at this workshop: nothing is moved or made
     * @param lastPrintedAt  when it last started mass printing the SKU; null for never
     */
    public record LineOption(UUID orderLineId, String sku, int lackingCartons, int lostCartons, boolean printable,
                             boolean keepsPlates, Instant lastPrintedAt) {
    }

    private final ProductionOrderService productionOrders;
    private final ProductionOrderRepository repository;
    private final WorkshopRepository workshops;
    private final WarehousePrintCapability printCapability;
    private final CustomerSkus customerSkus;
    private final PlateSetService plateSets;

    WorkshopOptionsService(ProductionOrderService productionOrders, ProductionOrderRepository repository,
                           WorkshopRepository workshops, WarehousePrintCapability printCapability,
                           CustomerSkus customerSkus, PlateSetService plateSets) {
        this.productionOrders = productionOrders;
        this.repository = repository;
        this.workshops = workshops;
        this.printCapability = printCapability;
        this.customerSkus = customerSkus;
        this.plateSets = plateSets;
    }

    /**
     * For what delivery batch {@code batchSeq} lacks; empty for an order with no warehouse chosen.
     *
     * @throws com.stockflow.common.error.BusinessException {@code NOT_FOUND}
     */
    public List<Option> ofBatch(UUID salesOrderId, int batchSeq) {
        return of(productionOrders.lackingOf(salesOrderId, batchSeq));
    }

    /**
     * For what the make-up of shortfall card {@code cardId} lacks.
     *
     * @throws com.stockflow.common.error.BusinessException {@code NOT_FOUND}
     */
    public List<Option> ofMakeUp(UUID cardId) {
        return of(productionOrders.makeUpLackingOf(cardId));
    }

    private List<Option> of(ProductionOrderService.Lacking lacking) {
        if (lacking.order().shippingWarehouseId() == null) {
            return List.of();
        }
        List<OrderLine> lines = lacking.order().lines().stream()
                .filter(line -> lacking.cartonsByLine().getOrDefault(line.id(), 0) > 0).toList();
        List<String> skus = lines.stream().map(line -> line.sku().code()).distinct().toList();
        List<Workshop> active = workshops.activeOf(lacking.order().shippingWarehouseId());
        Map<UUID, List<WarehousePrintCapability.Unprintable>> refused = printCapability.unprintableBy(active,
                customerSkus.findAll(skus).values().stream().map(own -> new WarehousePrintCapability.PrintedLine(
                        own.sku(), own.designSnapshotId())).toList());
        Map<String, Set<UUID>> keptBy = plateSets.keptBy(skus);
        Map<UUID, Map<String, Instant>> printed = repository.lastPrinted(active.stream().map(Workshop::id).toList(),
                skus);
        return active.stream().map(workshop -> {
            Set<String> notPrinted = refused.get(workshop.id()).stream()
                    .map(WarehousePrintCapability.Unprintable::sku).collect(Collectors.toSet());
            Map<String, Instant> last = printed.getOrDefault(workshop.id(), Map.of());
            return new Option(workshop.id(), workshop.code(), workshop.name(), workshop.standardLeadDays(),
                    lines.stream().map(line -> new LineOption(line.id(), line.sku().code(),
                            lacking.cartonsByLine().get(line.id()), lacking.cartonsByLine().get(line.id())
                                    - lacking.sureByLine().getOrDefault(line.id(), 0), !notPrinted.contains(line.sku().code()),
                            keptBy.getOrDefault(line.sku().code(), Set.of()).contains(workshop.id()),
                            last.get(line.sku().code()))).toList());
        }).toList();
    }
}
