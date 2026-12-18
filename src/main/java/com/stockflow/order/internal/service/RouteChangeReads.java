package com.stockflow.order.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.customer.api.CustomerLabel;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.PricingRequest;
import com.stockflow.order.internal.domain.PricingRequestLine;
import com.stockflow.order.internal.domain.PricingRequestRepository;
import com.stockflow.order.internal.domain.PricingRoute;
import com.stockflow.order.internal.domain.RouteChangeRequest;
import com.stockflow.order.internal.domain.RouteChangeRequestRepository;
import com.stockflow.order.internal.repository.RouteChangeQueries;
import com.stockflow.order.internal.service.PricingRequestViews.ProducerRef;
import com.stockflow.order.internal.service.PricingRequestViews.UserRef;
import com.stockflow.order.internal.service.PricingRequestViews.WarehouseRef;
import com.stockflow.warehouse.api.WarehouseService;
import com.stockflow.warehouse.api.WarehouseView;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Route change requests as the screens show them (HOP-DONG-API §5 RouteChangeResponse): the request and customer by
 * name, the route it changes, each touched line's producers by name, and the costs only to a holder of
 * {@code sales-cost-sheets:READ}; the producers only to a holder of {@code production-pricing-routes:READ} or
 * {@code production-dispatch:READ} (D10). Every holder of {@code production-route-changes:READ} holds the first of
 * those today; the check stays so a grant changed later does not leak them.
 */
@Service
@Transactional(readOnly = true)
public class RouteChangeReads {

    public record LineView(UUID lineId, String sku, ProducerRef fromProducer, ProducerRef toProducer,
                           BigDecimal currentUnitCost, BigDecimal proposedUnitCost, Boolean rose) {
    }

    public record OrderEffects(List<UUID> cancelledProductionOrderIds, boolean shippingWarehouseChanged) {
    }

    public record View(UUID id, UUID pricingRequestId, String requestNumber, String customerName, UUID orderId,
                       String orderNumber, String status, String reason, PricingRequestViews.Route fromRoute,
                       WarehouseRef warehouse, List<LineView> lines, Boolean costRose, LocalDate costValidUntil,
                       String costNote, UserRef requestedBy, Instant requestedAt, UserRef costedBy, Instant costedAt,
                       UserRef decidedBy, Instant decidedAt, String decisionNote, UserRef withdrawnBy,
                       Instant withdrawnAt, String withdrawReason, Integer appliedRouteNo, OrderEffects orderEffects,
                       long version) {
    }

    private final RouteChangeRequestRepository changes;
    private final PricingRequestRepository requests;
    private final OrderRepository orders;
    private final RouteChangeQueries queries;
    private final RouteChangeService service;
    private final PricingRequestReads reads;
    private final CustomerService customers;
    private final WarehouseService warehouses;

    RouteChangeReads(RouteChangeRequestRepository changes, PricingRequestRepository requests, OrderRepository orders,
                     RouteChangeQueries queries, RouteChangeService service, PricingRequestReads reads,
                     CustomerService customers, WarehouseService warehouses) {
        this.changes = changes;
        this.requests = requests;
        this.orders = orders;
        this.queries = queries;
        this.service = service;
        this.reads = reads;
        this.customers = customers;
        this.warehouses = warehouses;
    }

    public View one(UUID id, CurrentUser user) {
        return view(service.get(id), user);
    }

    /** A page of the changes; a page holds at most 200, each read with its request: a bounded number of reads. */
    public PageResponse<View> page(String status, UUID pricingRequestId, int page, int size, CurrentUser user) {
        List<View> views = queries.page(status, pricingRequestId, page, size).stream()
                .map(id -> changes.findById(id).orElse(null)).filter(Objects::nonNull)
                .map(change -> view(change, user)).toList();
        return PageResponse.of(views, page, size, queries.count(status, pricingRequestId));
    }

    public View view(RouteChangeRequest change, CurrentUser user) {
        PricingRequest request = requests.findById(change.pricingRequestId())
                .orElseThrow(PricingRequestService::notFound);
        boolean producersShown = PricingRequestReads.seesProducers(user);
        boolean costsShown = user.can(OrderPermissions.COST_SHEETS, Action.READ);
        PricingRoute from = request.routes().stream().filter(r -> r.id().equals(change.fromRouteId())).findFirst()
                .orElseThrow();
        Set<UUID> producerIds = new HashSet<>(from.producers().values());
        change.lines().stream().map(RouteChangeRequest.Line::producerId).filter(Objects::nonNull)
                .forEach(producerIds::add);
        producerIds.remove(null);
        Map<UUID, ProducerRef> producerRefs = producersShown ? reads.producerRefs(producerIds) : Map.of();
        Set<UUID> warehouseIds = new HashSet<>();
        warehouseIds.add(from.warehouseId());
        if (change.warehouseId() != null) {
            warehouseIds.add(change.warehouseId());
        }
        Map<UUID, WarehouseView> warehouseViews = warehouses.findWarehouses(warehouseIds);
        List<UUID> people = new ArrayList<>(List.of(change.requestedBy()));
        people.add(change.costedBy());
        people.add(change.decidedBy());
        people.add(change.withdrawnBy());
        people.add(from.lockedBy());
        Map<UUID, String> names = reads.names(people);
        List<LineView> lines = change.lines().stream().map(line -> {
            String sku = request.line(line.pricingRequestLineId()).map(PricingRequestLine::sku).orElse(null);
            ProducerRef fromProducer = producersShown ? from.producerOf(line.pricingRequestLineId())
                    .map(producerRefs::get).orElse(null) : null;
            ProducerRef toProducer = producersShown && line.producerId() != null ? producerRefs.get(line.producerId())
                    : null;
            return new LineView(line.pricingRequestLineId(), sku, fromProducer, toProducer,
                    costsShown ? line.currentUnitCost() : null, costsShown ? line.proposedUnitCost() : null,
                    costsShown && line.currentUnitCost() != null && line.proposedUnitCost() != null ? line.rose()
                            : null);
        }).toList();
        UUID orderId = queries.orderOf(request.id()).orElse(null);
        String orderNumber = orderId == null ? null : orders.findById(new OrderId(orderId))
                .map(Order::orderNumber).map(Object::toString).orElse(null);
        CustomerLabel customer = customers.labels(List.of(request.customerId())).get(request.customerId());
        Integer appliedRouteNo = change.appliedRouteId() == null ? null : request.routes().stream()
                .filter(r -> r.id().equals(change.appliedRouteId())).map(PricingRoute::routeNo).findFirst()
                .orElse(null);
        RouteChangeService.Effects effects = service.effectsOf(change);
        WarehouseView asked = change.warehouseId() == null ? null : warehouseViews.get(change.warehouseId());
        return new View(change.id(), request.id(), request.requestNumber(), customer == null ? null : customer.name(),
                orderId, orderNumber, change.status().name(), change.reason(),
                reads.route(request, from, warehouseViews, producerRefs, producersShown, names),
                change.warehouseId() == null ? null : asked == null
                        ? new WarehouseRef(change.warehouseId(), null, null, null) : PricingRequestReads.warehouseRef(asked),
                lines, costsShown ? change.costRose() : null, change.costValidUntil(), change.costNote(),
                PricingRequestReads.user(change.requestedBy(), names), change.requestedAt(),
                PricingRequestReads.user(change.costedBy(), names), change.costedAt(),
                PricingRequestReads.user(change.decidedBy(), names), change.decidedAt(), change.decisionNote(),
                PricingRequestReads.user(change.withdrawnBy(), names), change.withdrawnAt(), change.withdrawReason(),
                appliedRouteNo, effects == null ? null
                : new OrderEffects(effects.cancelledProductionOrderIds(), effects.shippingWarehouseChanged()),
                change.version());
    }
}
