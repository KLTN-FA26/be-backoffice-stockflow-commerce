package com.stockflow.order.internal.service;

import com.stockflow.customer.api.CustomerLabel;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.design.api.SkuDesign;
import com.stockflow.design.api.SkuDesigns;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.order.internal.domain.DelayAlert;
import com.stockflow.order.internal.domain.DeliveryBatchRecords.BatchWindow;
import com.stockflow.order.internal.domain.Producer;
import com.stockflow.order.internal.domain.ProducerPrintTerms;
import com.stockflow.order.internal.domain.ProductionOrder;
import com.stockflow.order.internal.domain.ProductionOrderRepository;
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

/**
 * The names a production order shows beside its ids (A13): its sales order's number, its customer, its producer, its
 * receiving warehouse and the people who drew it up, approved or sent it and moved its status. Without them the screen
 * showed eight characters of each id, or needed the order, customer, warehouse and user permissions to say more. With
 * them what tells a planner what is made (#523): each line's product name, design and preview, the delivery batch's
 * number and window in force, and the open delay flags the production schedule shows. A fixed number of reads for a
 * whole page, whatever its size - never one per production order. And what its detail page needs (#526): how to reach
 * the producer, the code of the order a replacement makes up and the live replacements of an original, and when the
 * producer accepted it. And what the producer states for each line's print method (its minimum order quantity and
 * lead time), which the line shows against its pieces - descriptive, never a refusal.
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
    private final PlateSetService plateSets;
    private com.stockflow.order.internal.repository.RouteProducerQueries routes;

    /** Injected by setter (quote rework 18/12): the constructor stays the one the module's tests build. */
    @org.springframework.beans.factory.annotation.Autowired
    void routes(com.stockflow.order.internal.repository.RouteProducerQueries routes) {
        this.routes = routes;
    }

    ProductionOrderLabels(ProductionOrderReferences references, CustomerService customers, WarehouseService warehouses,
                          IdentityService identities, SkuDesigns designs, CustomerSkus customerSkus,
                          DelayAlertService alerts, PrintMethods printMethods, PlateSetService plateSets) {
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
                         Map<UUID, Producer.Contact> producers, Map<UUID, WarehouseView> warehouseViews,
                         Map<UUID, String> people, Map<String, SkuDesign> designs,
                         Map<String, String> productNames, Map<UUID, BatchWindow> batches,
                         Map<UUID, List<DelayAlert>> flags, Map<UUID, String> productionOrderCodes,
                         Map<UUID, List<ProductionOrder.ReplacementRef>> replacements, Map<UUID, java.time.Instant> accepted,
                         Map<UUID, Map<String, ProducerPrintTerms>> producerPrintTerms,
                         Map<UUID, PlateSetService.LinePlate> plates, Set<UUID> routed) {

        public static final Labels NONE = new Labels(Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(),
                Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Set.of());

        /**
         * Quote rework 18/12 (HOP-DONG-API §8.4): whether a line of the production order is routed by its pricing
         * request - its producer is the route's, read-only.
         */
        public boolean fromRoute(UUID productionOrderId) {
            return routed != null && routed.contains(productionOrderId);
        }

        /** The plate set a line prints with, as the screen shows it; null for an unknown id. */
        public PlateSetService.LinePlate plate(UUID plateSetId) {
            return get(plates, plateSetId);
        }

        /**
         * What producer {@code producerId} states for the print method of code {@code methodCode};
         * {@link ProducerPrintTerms#NONE} when it states nothing (the method's figures are then in force).
         */
        public ProducerPrintTerms printTerms(UUID producerId, String methodCode) {
            Map<String, ProducerPrintTerms> byMethod = get(producerPrintTerms, producerId);
            ProducerPrintTerms found = byMethod == null || methodCode == null ? null : byMethod.get(methodCode);
            return found == null ? ProducerPrintTerms.NONE : found;
        }

        public String orderNumber(UUID id) {
            return get(orderNumbers, id);
        }

        public CustomerLabel customer(UUID id) {
            return get(customerLabels, id);
        }

        public String producer(UUID id) {
            Producer.Contact producer = producerLabel(id);
            return producer == null ? null : producer.name();
        }

        /** The producer with how to reach it (#526); null for an unknown id. */
        public Producer.Contact producerLabel(UUID id) {
            return get(producers, id);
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

        /** When the producer's acceptance was last recorded; null before ACCEPTED. */
        public java.time.Instant acceptedAt(UUID productionOrderId) {
            return get(accepted, productionOrderId);
        }

        public WarehouseView warehouse(UUID id) {
            return get(warehouseViews, id);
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
        return new Labels(references.orderNumbers(ids(orders, ProductionOrder::salesOrderId)),
                customers.labels(ids(orders, ProductionOrder::customerId)),
                references.producers(ids(orders, ProductionOrder::producerId)),
                warehouses.findWarehouses(ids(orders, ProductionOrder::receivingWarehouseId)),
                people.isEmpty() ? Map.of() : identities.displayNames(people),
                skus.isEmpty() ? Map.of() : designs.ofSkus(skus), productNames,
                references.batchWindows(ids(orders, ProductionOrder::deliveryBatchId)),
                alerts.flagsOfProductionOrders(batchOf),
                references.productionOrderCodes(ids(orders, p -> p.replacement()
                        .map(ProductionOrder.Replacement::replacesId).orElse(null))),
                references.replacementsOf(productionOrderIds), references.acceptedAt(productionOrderIds),
                printTermsByCode(ids(orders, ProductionOrder::producerId)),
                plateSets.linePlates(orders.stream().flatMap(p -> p.lines().stream())
                        .map(ProductionOrder.Line::plateSetId).filter(Objects::nonNull).distinct().toList()),
                routed(orders));
    }

    /** The production orders of {@code orders} with a line routed by a pricing request: one statement. */
    private Set<UUID> routed(Collection<ProductionOrder> orders) {
        if (routes == null) {
            return Set.of();
        }
        Set<UUID> routedLines = routes.producersOf(orders.stream().flatMap(p -> p.lines().stream())
                .map(ProductionOrder.Line::orderLineId).distinct().toList()).keySet();
        Set<UUID> found = new HashSet<>();
        orders.forEach(p -> {
            if (p.lines().stream().anyMatch(line -> routedLines.contains(line.orderLineId()))) {
                found.add(p.id());
            }
        });
        return found;
    }

    /**
     * What the producers state, by producer and method code: two reads whatever the page - the producers' figures,
     * then the codes of the methods they name (a line names its method by code, a producer by id).
     */
    private Map<UUID, Map<String, ProducerPrintTerms>> printTermsByCode(List<UUID> producerIds) {
        Map<UUID, Map<UUID, ProducerPrintTerms>> byId = references.producerPrintTerms(producerIds);
        if (byId.isEmpty()) {
            return Map.of();
        }
        Set<UUID> methodIds = new HashSet<>();
        byId.values().forEach(m -> methodIds.addAll(m.keySet()));
        Map<UUID, PrintMethodSummary> methods = printMethods.methodsById(methodIds);
        Map<UUID, Map<String, ProducerPrintTerms>> byCode = new LinkedHashMap<>();
        byId.forEach((producerId, terms) -> terms.forEach((methodId, stated) -> {
            PrintMethodSummary method = methods.get(methodId);
            if (method != null) {
                byCode.computeIfAbsent(producerId, id -> new LinkedHashMap<>()).put(method.code(), stated);
            }
        }));
        return byCode;
    }

    private static List<UUID> ids(Collection<ProductionOrder> orders, Function<ProductionOrder, UUID> id) {
        return orders.stream().map(id).filter(Objects::nonNull).distinct().toList();
    }
}
