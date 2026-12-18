package com.stockflow.order.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderLine;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.PricingRequest;
import com.stockflow.order.internal.domain.PricingRequestRepository;
import com.stockflow.order.internal.domain.PricingRoute;
import com.stockflow.order.internal.repository.PricingRequestQueries;
import com.stockflow.order.internal.repository.RouteProducerQueries;
import com.stockflow.order.internal.service.PricingRequestViews.ProducerRef;
import com.stockflow.order.internal.service.PricingRequestViews.UserRef;
import com.stockflow.order.internal.service.PricingRequestViews.WarehouseRef;
import com.stockflow.warehouse.api.WarehouseService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The route an order follows (quote rework 18/12, HOP-DONG-API §8.1): the warehouse and, per line, the producer of its
 * pricing request's locked route - read-only on the order, changed only by a route change. An order without a pricing
 * request answers {@code fromRoute = false}, the warehouse chosen for it by hand (if any) and its lines with no producer:
 * its producers are chosen per production order.
 *
 * <p>A line's producer is read from its own request's current route ({@link RouteProducerQueries}), so a line a
 * supplement added shows the supplement's route. Producers are shown only to a holder of
 * {@code production-dispatch:READ} or {@code production-pricing-routes:READ} (D10, {@link PricingRequestReads#seesProducers}):
 * Sales never learn which producer prints a customer's goods.</p>
 */
@Service
@Transactional(readOnly = true)
public class OrderRouteReads {

    /** The open route change of the order's request, if any. */
    public record OpenRouteChange(UUID id, String status) {
    }

    /** One order line and the producer its route gives it; null where producers are hidden or it has none. */
    public record Line(UUID orderLineId, String sku, ProducerRef producer) {
    }

    public record OrderRoute(UUID orderId, boolean fromRoute, UUID pricingRequestId, String requestNumber,
                             WarehouseRef warehouse, boolean shippingWarehouseChosen, List<Line> lines,
                             Integer routeNo, UserRef lockedBy, Instant lockedAt, OpenRouteChange openRouteChange) {
    }

    private final OrderRepository orders;
    private final PricingRequestRepository requests;
    private final RouteProducerQueries routes;
    private final PricingRequestReads reads;
    private final PricingRequestQueries queries;
    private final WarehouseService warehouses;

    OrderRouteReads(OrderRepository orders, PricingRequestRepository requests, RouteProducerQueries routes,
                    PricingRequestReads reads, PricingRequestQueries queries, WarehouseService warehouses) {
        this.orders = orders;
        this.requests = requests;
        this.routes = routes;
        this.reads = reads;
        this.queries = queries;
        this.warehouses = warehouses;
    }

    /** @throws BusinessException {@code NOT_FOUND} */
    public OrderRoute of(UUID orderId, CurrentUser user) {
        Order order = orders.findById(new OrderId(orderId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No order " + orderId));
        boolean chosen = order.shippingWarehouseId() != null;
        PricingRequest request = order.pricingRequestId() == null ? null
                : requests.findById(order.pricingRequestId()).orElse(null);
        PricingRoute route = request == null ? null : request.currentRoute().orElse(null);
        if (route == null) {
            // HOP-DONG-API §8.1: without a route, the warehouse is the order's own choice (null until chosen) and no
            // line has a route producer.
            WarehouseRef own = !chosen ? null : warehouses.findWarehouse(order.shippingWarehouseId())
                    .map(PricingRequestReads::warehouseRef).orElse(null);
            return new OrderRoute(orderId, false, null, null, own, chosen, order.lines().stream()
                    .map(l -> new Line(l.id(), l.sku().code(), null)).toList(), null, null, null, null);
        }
        boolean shown = PricingRequestReads.seesProducers(user);
        Map<UUID, UUID> producerOf = shown ? routes.producersOf(order.lines().stream()
                .map(l -> l.id()).toList()) : Map.of();
        Map<UUID, ProducerRef> refs = shown ? reads.producerRefs(producerOf.values()) : Map.of();
        List<Line> lines = order.lines().stream().map(l -> line(l, producerOf, refs)).toList();
        WarehouseRef warehouse = warehouses.findWarehouse(route.warehouseId())
                .map(PricingRequestReads::warehouseRef).orElse(null);
        Map<String, Object> open = queries.openRouteChanges(List.of(request.id())).get(request.id());
        return new OrderRoute(orderId, true, request.id(), request.requestNumber(), warehouse, chosen, lines,
                route.routeNo(), PricingRequestReads.user(route.lockedBy(), reads.names(List.of(route.lockedBy()))),
                route.lockedAt(), open == null ? null
                : new OpenRouteChange((UUID) open.get("id"), (String) open.get("status")));
    }

    private static Line line(OrderLine l, Map<UUID, UUID> producerOf, Map<UUID, ProducerRef> refs) {
        UUID producer = producerOf.get(l.id());
        return new Line(l.id(), l.sku().code(), producer == null ? null : refs.get(producer));
    }
}
