package com.stockflow.order.internal.service;

import com.stockflow.customer.api.CustomerLabel;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.design.api.SkuDesign;
import com.stockflow.design.api.SkuDesigns;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.order.internal.domain.DelayAlert;
import com.stockflow.order.internal.domain.DeliveryBatchRecords.BatchWindow;
import com.stockflow.order.internal.domain.ProductionOrder;
import com.stockflow.order.internal.domain.ProductionOrderReceiptRepository;
import com.stockflow.order.internal.domain.ProductionOrderReceiptRepository.OpenHandover;
import com.stockflow.order.internal.domain.ProductionOrderRepository;
import com.stockflow.order.internal.domain.Workshop;
import com.stockflow.order.internal.domain.WorkshopPrintTerms;
import com.stockflow.order.internal.domain.WorkshopRepository;
import com.stockflow.order.internal.repository.ProductionOrderReferences;
import com.stockflow.product.api.CustomerSkus;
import com.stockflow.product.api.PrintMethodSummary;
import com.stockflow.product.api.PrintMethods;
import com.stockflow.warehouse.api.WarehouseService;
import com.stockflow.warehouse.api.WarehouseView;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The names a production order shows beside its ids (A13): its sales order's number, its customer, the
 * warehouse that receives it, the workshop of it that prints it, and the people who drew it up, approved or sent it
 * and moved its status. Without them the screen showed eight characters of each id, or needed the order, customer,
 * warehouse and user permissions to say more. With them what tells a planner what is made (#523): each line's product
 * name, design and preview, the delivery batch's number and window in force, and the open delay flags the production
 * schedule shows. A fixed number of reads for a whole page, whatever its size - never one per production order. And
 * what its detail page needs (#526): the code of the order a replacement makes up and the live replacements of an
 * original, and when it was accepted. And what the workshop states for each line's print method (its minimum order
 * quantity and lead time), which the line shows against its pieces - descriptive, never a refusal. And what was
 * handed over to the warehouse and not counted in yet.
 */
@Service
@Transactional(readOnly = true)
public class ProductionOrderLabels {

    private final ProductionOrderReferences references;
    private final CustomerService customers;
    private final WarehouseService warehouses;
    private final IdentityService identities;
    private final SkuDesigns designs;
    private final CustomerSkus customerSkus;
    private final DelayAlertService alerts;
    private final PrintMethods printMethods;
    private final WorkshopRepository workshops;
    private final PlateSetService plateSets;
    private final ProductionOrderReceiptRepository receipts;

    ProductionOrderLabels(ProductionOrderReferences references, CustomerService customers, WarehouseService warehouses,
                          IdentityService identities, SkuDesigns designs, CustomerSkus customerSkus,
                          DelayAlertService alerts, PrintMethods printMethods, PlateSetService plateSets,
                          WorkshopRepository workshops, ProductionOrderReceiptRepository receipts) {
        this.receipts = receipts;
        this.workshops = workshops;
        this.plateSets = plateSets;
        this.references = references;
        this.customers = customers;
        this.warehouses = warehouses;
        this.identities = identities;
        this.designs = designs;
        this.customerSkus = customerSkus;
        this.alerts = alerts;
        this.printMethods = printMethods;
    }

    /** What was found for a page of production orders; every lookup answers null for an id it does not know. */
    public record Labels(Map<UUID, String> orderNumbers, Map<UUID, CustomerLabel> customerLabels,
                         Map<UUID, WarehouseView> warehouseViews, Map<UUID, Workshop> workshops,
                         Map<UUID, String> people, Map<String, SkuDesign> designs,
                         Map<String, String> productNames, Map<UUID, BatchWindow> batches,
                         Map<UUID, List<DelayAlert>> flags, Map<UUID, String> productionOrderCodes,
                         Map<UUID, List<ProductionOrder.ReplacementRef>> replacements, Map<UUID, java.time.Instant> accepted,
                         Map<UUID, Map<String, WorkshopPrintTerms>> workshopPrintTerms,
                         Map<UUID, PlateSetService.LinePlate> plates, Map<UUID, List<OpenHandover>> handovers) {

        public static final Labels NONE = new Labels(Map.of(), Map.of(), Map.of(), Map.of(), Map.of(),
                Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of());

        /** What was handed over to the warehouse and not counted in yet, by receipt; empty when nothing is awaited. */
        public List<OpenHandover> handovers(UUID productionOrderId) {
            List<OpenHandover> found = get(handovers, productionOrderId);
            return found == null ? List.of() : found;
        }

        /** The plate set a line prints with, as the screen shows it; null for an unknown id. */
        public PlateSetService.LinePlate plate(UUID plateSetId) {
            return get(plates, plateSetId);
        }

        /**
         * What workshop {@code workshopId} states for the print method of code {@code methodCode};
         * {@link WorkshopPrintTerms#NONE} when it states nothing (the method's figures are then in force).
         */
        public WorkshopPrintTerms printTerms(UUID workshopId, String methodCode) {
            Map<String, WorkshopPrintTerms> byMethod = get(workshopPrintTerms, workshopId);
            WorkshopPrintTerms found = byMethod == null || methodCode == null ? null : byMethod.get(methodCode);
            return found == null ? WorkshopPrintTerms.NONE : found;
        }

        public String orderNumber(UUID id) {
            return get(orderNumbers, id);
        }

        public CustomerLabel customer(UUID id) {
            return get(customerLabels, id);
        }

        /** The code of a production order this page refers to (a replacement's original); null when unknown. */
        public String productionOrderCode(UUID id) {
            return get(productionOrderCodes, id);
        }

        /** The live replacements of a production order, oldest first; empty when none (17 §4.13). */
        public List<ProductionOrder.ReplacementRef> replacements(UUID productionOrderId) {
            List<ProductionOrder.ReplacementRef> found = get(replacements, productionOrderId);
            return found == null ? List.of() : found;
        }

        /** When its acceptance was last recorded; null before ACCEPTED. */
        public java.time.Instant acceptedAt(UUID productionOrderId) {
            return get(accepted, productionOrderId);
        }

        public WarehouseView warehouse(UUID id) {
            return get(warehouseViews, id);
        }

        public Workshop workshop(UUID id) {
            return get(workshops, id);
        }

        /** The name the workshop had when the order was sent, kept as written; a draft's is the workshop's today. */
        public String workshopName(ProductionOrder order) {
            Workshop workshop = workshop(order.workshopId());
            return order.workshopName() != null || workshop == null ? order.workshopName() : workshop.name();
        }

        public String workshopCode(ProductionOrder order) {
            Workshop workshop = workshop(order.workshopId());
            return workshop == null ? null : workshop.code();
        }

        public String person(UUID id) {
            return get(people, id);
        }

        /** The design of a line's SKU; null for a SKU that is not a customer's own, or whose design is gone. */
        public SkuDesign design(String sku) {
            return sku == null || designs == null ? null : designs.get(sku);
        }

        /** The name of a line's SKU, a customer's own; null for any other SKU. */
        public String productName(String sku) {
            return sku == null || productNames == null ? null : productNames.get(sku);
        }

        public BatchWindow batch(UUID deliveryBatchId) {
            return get(batches, deliveryBatchId);
        }

        /** Its open delay flags: its own, and while it is open its batch's DELIVERY_LATE; empty when none. */
        public List<DelayAlert> flags(UUID productionOrderId) {
            List<DelayAlert> found = get(flags, productionOrderId);
            return found == null ? List.of() : found;
        }

        private static <K, T> T get(Map<K, T> map, K id) {
            return id == null || map == null ? null : map.get(id);
        }
    }

    /** The labels of {@code orders}, and of the actors of {@code history} (null: no history is shown). */
    public Labels of(Collection<ProductionOrder> orders, List<ProductionOrderRepository.HistoryEntry> history) {
        if (orders.isEmpty()) {
            return Labels.NONE;
        }
        Set<UUID> people = new HashSet<>();
        orders.forEach(p -> {
            people.add(p.drawnUpBy());
            people.add(p.approvedBy());
            people.add(p.sentBy());
        });
        if (history != null) {
            history.forEach(h -> people.add(h.by()));
        }
        people.remove(null);
        List<String> skus = orders.stream().flatMap(p -> p.lines().stream()).map(ProductionOrder.Line::sku)
                .filter(Objects::nonNull).distinct().toList();
        Map<String, String> productNames = new LinkedHashMap<>();
        if (!skus.isEmpty()) {
            customerSkus.findAll(skus).forEach((sku, own) -> productNames.put(sku, own.name()));
        }
        Map<UUID, UUID> batchOf = new LinkedHashMap<>();
        // A closed one's batch running late is no flag of its: the schedule shows open ones only.
        orders.forEach(p -> batchOf.put(p.id(), p.status().open() ? p.deliveryBatchId() : null));
        List<UUID> productionOrderIds = ids(orders, ProductionOrder::id);
        Map<UUID, Workshop> printing = workshops.findAll(ids(orders, ProductionOrder::workshopId));
        return new Labels(references.orderNumbers(ids(orders, ProductionOrder::salesOrderId)),
                customers.labels(ids(orders, ProductionOrder::customerId)),
                warehouses.findWarehouses(ids(orders, ProductionOrder::receivingWarehouseId)), printing,
                people.isEmpty() ? Map.of() : identities.displayNames(people),
                skus.isEmpty() ? Map.of() : designs.ofSkus(skus), productNames,
                references.batchWindows(ids(orders, ProductionOrder::deliveryBatchId)),
                alerts.flagsOfProductionOrders(batchOf),
                references.productionOrderCodes(ids(orders, p -> p.replacement()
                        .map(ProductionOrder.Replacement::replacesId).orElse(null))),
                references.replacementsOf(productionOrderIds), references.acceptedAt(productionOrderIds),
                printTermsByCode(printing.values()),
                plateSets.linePlates(orders.stream().flatMap(p -> p.lines().stream())
                        .map(ProductionOrder.Line::plateSetId).filter(Objects::nonNull).distinct().toList()),
                receipts.openHandovers(productionOrderIds).stream()
                        .collect(Collectors.groupingBy(OpenHandover::productionOrderId)));
    }

    /**
     * What the workshops state, by workshop and method code, whatever the page: one read of the codes of the methods they
     * name (a line names its method by code, a workshop by id).
     */
    private Map<UUID, Map<String, WorkshopPrintTerms>> printTermsByCode(Collection<Workshop> printing) {
        Set<UUID> methodIds = new HashSet<>();
        printing.forEach(workshop -> methodIds.addAll(workshop.printMethods().keySet()));
        if (methodIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, PrintMethodSummary> methods = printMethods.methodsById(methodIds);
        Map<UUID, Map<String, WorkshopPrintTerms>> byCode = new LinkedHashMap<>();
        printing.forEach(workshop -> workshop.printMethods().forEach((methodId, stated) -> {
            PrintMethodSummary method = methods.get(methodId);
            if (method != null) {
                byCode.computeIfAbsent(workshop.id(), id -> new LinkedHashMap<>()).put(method.code(), stated);
            }
        }));
        return byCode;
    }

    private static List<UUID> ids(Collection<ProductionOrder> orders, Function<ProductionOrder, UUID> id) {
        return orders.stream().map(id).filter(Objects::nonNull).distinct().toList();
    }
}
