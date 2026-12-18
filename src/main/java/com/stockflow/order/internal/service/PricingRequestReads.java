package com.stockflow.order.internal.service;

import com.stockflow.common.domain.Sku;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.customer.api.CustomerLabel;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.SalesReach;
import com.stockflow.design.api.CustomerDesign;
import com.stockflow.design.api.CustomerDesigns;
import com.stockflow.design.api.SkuDesign;
import com.stockflow.design.api.SkuDesigns;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.inventory.api.UomConversion;
import com.stockflow.inventory.api.UomConversionService;
import com.stockflow.order.internal.domain.PricingDeliveryAddress;
import com.stockflow.order.internal.domain.PricingRequest;
import com.stockflow.order.internal.domain.PricingRequestLine;
import com.stockflow.order.internal.domain.PricingRequestStatus;
import com.stockflow.order.internal.domain.PricingRoute;
import com.stockflow.order.internal.domain.Producer;
import com.stockflow.order.internal.domain.ProducerRepository;
import com.stockflow.order.internal.repository.PricingRequestQueries;
import com.stockflow.order.internal.service.PricingRequestViews.Batch;
import com.stockflow.order.internal.service.PricingRequestViews.DeliveryAddress;
import com.stockflow.order.internal.service.PricingRequestViews.ProducerRef;
import com.stockflow.order.internal.service.PricingRequestViews.UserRef;
import com.stockflow.order.internal.service.PricingRequestViews.WarehouseRef;
import com.stockflow.product.api.CustomerSku;
import com.stockflow.product.api.CustomerSkus;
import com.stockflow.warehouse.api.WarehouseService;
import com.stockflow.warehouse.api.WarehouseView;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Builds what the pricing request screens read (HOP-DONG-API §2.1, §2.2) from the requests and one read per kind of
 * fact - customers, projects, people, warehouses, producers, SKUs, cartons, quotes - whatever the number of requests on
 * the page. Also answers the two questions every read and step asks of the caller: whom they may see (a Sales Staff, the
 * customers they act for; anyone holding {@code production-pricing-routes:READ} or acting for every customer, all) and
 * whether they may see a producer (D10).
 */
@Component
public class PricingRequestReads {

    private static final BigDecimal MILLION = BigDecimal.valueOf(1_000_000);

    private final PricingRequestQueries queries;
    private final CustomerService customers;
    private final CustomerDesigns projects;
    private final SkuDesigns skuDesigns;
    private final CustomerSkus customerSkus;
    private final UomConversionService units;
    private final IdentityService identity;
    private final WarehouseService warehouses;
    private final ProducerRepository producers;
    private final SalesReach reach;
    private final Clock clock;

    PricingRequestReads(PricingRequestQueries queries, CustomerService customers, CustomerDesigns projects,
                        SkuDesigns skuDesigns, CustomerSkus customerSkus, UomConversionService units,
                        IdentityService identity, WarehouseService warehouses, ProducerRepository producers,
                        SalesReach reach, Clock clock) {
        this.queries = queries;
        this.customers = customers;
        this.projects = projects;
        this.skuDesigns = skuDesigns;
        this.customerSkus = customerSkus;
        this.units = units;
        this.identity = identity;
        this.warehouses = warehouses;
        this.producers = producers;
        this.reach = reach;
        this.clock = clock;
    }

    // ---- who sees what ----------------------------------------------------------------------------------------------

    /**
     * The customers the caller may read the requests of: null for every customer (a holder of
     * {@code production-pricing-routes:READ} - the coordinator, the Accountant - or someone acting for every customer),
     * else the customers a Sales Staff acts for today.
     */
    public Set<UUID> visibleCustomers(CurrentUser user) {
        if (user.can(OrderPermissions.PRICING_ROUTES, Action.READ)) {
            return null;
        }
        SalesReach.Reach of = reach.reachOf(user.userId(), null);
        return of.everyCustomer() ? null : of.actingFor();
    }

    /** Whether the caller may read {@code customerId}'s requests: else 404, never 403. */
    public boolean mayRead(CurrentUser user, UUID customerId) {
        Set<UUID> visible = visibleCustomers(user);
        return visible == null || visible.contains(customerId);
    }

    /** D10: producers only for the coordinator's and dispatch's readers - never a Sales Staff. */
    public static boolean seesProducers(CurrentUser user) {
        return user.can(OrderPermissions.PRICING_ROUTES, Action.READ)
                || user.can(OrderPermissions.PRODUCTION_DISPATCH, Action.READ);
    }

    // ---- the rows ---------------------------------------------------------------------------------------------------

    public List<PricingRequestViews.Row> rows(List<PricingRequest> requests) {
        if (requests.isEmpty()) {
            return List.of();
        }
        Instant now = clock.instant();
        Set<UUID> ids = ids(requests);
        Map<UUID, CustomerLabel> labels = customers.labels(requests.stream().map(PricingRequest::customerId).toList());
        Map<UUID, CustomerDesign> projectsById = projectsOf(requests);
        Map<UUID, String> names = names(requests.stream().map(PricingRequest::confirmedBy).toList());
        Map<UUID, WarehouseView> warehouseViews = warehouses.findWarehouses(requests.stream()
                .map(r -> r.currentRoute().map(PricingRoute::warehouseId).orElse(null)).filter(Objects::nonNull)
                .toList());
        Map<UUID, PricingRequestQueries.LiveQuote> quotes = queries.liveQuotes(ids);
        Map<UUID, java.time.LocalDate> validUntil = queries.costValidUntil(ids);
        return requests.stream().map(r -> {
            CustomerLabel label = labels.get(r.customerId());
            CustomerDesign project = r.projectId() == null ? null : projectsById.get(r.projectId());
            PricingRequestQueries.LiveQuote quote = quotes.get(r.id());
            WarehouseView warehouse = r.currentRoute().map(route -> warehouseViews.get(route.warehouseId()))
                    .orElse(null);
            return new PricingRequestViews.Row(r.id(), r.requestNumber(), r.revisionNo(), r.status().name(),
                    r.source().name(), r.customerId(), label == null ? null : label.name(),
                    label == null ? null : label.code(), r.projectId(), project == null ? null : project.name(),
                    r.lines().size(), totalCartons(r), r.batchCount(), r.address().toQuoteAddress().addressLine(),
                    warehouse == null ? null : warehouseRef(warehouse), user(r.confirmedBy(), names),
                    r.confirmedAt(), r.dueAt().orElse(null), r.overdue(now), validUntil.get(r.id()),
                    r.costsReusedFromId() != null, quote == null ? null : quote.quoteId(),
                    quote == null ? null : quote.quoteNumber(), quote == null ? null : quote.status(), r.version());
        }).toList();
    }

    // ---- the detail -------------------------------------------------------------------------------------------------

    /** The detail of one request as the caller may read it: producers hidden per D10, the actions they may take. */
    public PricingRequestViews.Detail detail(CurrentUser user, PricingRequest r) {
        Instant now = clock.instant();
        java.time.LocalDate costValidUntil = queries.costValidUntil(List.of(r.id())).get(r.id());
        boolean producersShown = seesProducers(user);
        Set<UUID> people = new HashSet<>();
        people.add(r.confirmedBy());
        Stream.of(r.costedBy(), r.returnedBy(), r.cancelledBy()).filter(Objects::nonNull).forEach(people::add);
        r.routes().forEach(route -> people.add(route.lockedBy()));
        Map<UUID, String> names = names(people);
        CustomerLabel label = customers.labels(List.of(r.customerId())).get(r.customerId());
        CustomerDesign project = r.projectId() == null ? null : projects.project(r.projectId()).orElse(null);
        Measures measures = measures(r.lines());
        Map<UUID, WarehouseView> warehouseViews = warehouses.findWarehouses(r.routes().stream()
                .map(PricingRoute::warehouseId).distinct().toList());
        Map<UUID, ProducerRef> producerRefs = producersShown ? producerRefs(r.routes().stream()
                .flatMap(route -> route.lines().stream()).map(PricingRoute.RouteLine::producerId).toList()) : Map.of();
        Map<UUID, PricingRequestQueries.LiveQuote> quotes = queries.liveQuotes(List.of(r.id()));
        PricingRequestQueries.LiveQuote quote = quotes.get(r.id());
        Map<String, Object> openChange = queries.openRouteChanges(List.of(r.id())).get(r.id());
        Map<UUID, String> quoteNumbers = r.requotedFromQuoteId() == null ? Map.of()
                : queries.quoteNumbers(List.of(r.requotedFromQuoteId()));
        Map<UUID, String> orderNumbers = queries.orderNumbers(Stream.of(r.requotedFromOrderId(), r.amendsOrderId())
                .filter(Objects::nonNull).toList());
        String reusedFromNumber = r.costsReusedFromId() == null ? null
                : queries.requestNumbers(List.of(r.costsReusedFromId())).get(r.costsReusedFromId());
        List<PricingRequestViews.Revision> revisions = queries.revisions(r.rootId()).stream()
                .map(v -> new PricingRequestViews.Revision(v.id(), v.revisionNo(), v.status(), v.confirmedAt()))
                .toList();
        return new PricingRequestViews.Detail(r.id(), r.requestNumber(), r.revisionNo(), r.rootId(), r.revisionOfId(),
                r.supersededById(), revisions, r.status().name(), r.source().name(), r.sourceQuoteRequestId(),
                r.requotedFromQuoteId(), at(quoteNumbers, r.requotedFromQuoteId()), r.requotedFromOrderId(),
                at(orderNumbers, r.requotedFromOrderId()), r.amendsOrderId(), at(orderNumbers, r.amendsOrderId()),
                r.customerId(), label == null ? null : label.name(), label == null ? null : label.code(),
                r.projectId(), project == null ? null : project.name(), r.batchCount(), r.requestedDeliveryDate(),
                r.deliveryDates(), address(r.address()), r.salesNote(), r.belowMoqNote(), lines(r.lines(), measures), batches(r, measures),
                r.currentRoute().map(route -> route(r, route, warehouseViews, producerRefs, producersShown, names))
                        .orElse(null),
                routeHistory(r, warehouseViews, names), user(r.confirmedBy(), names), r.confirmedAt(), r.routeDueAt(),
                r.costDueAt(), r.overdue(now),
                r.costedAt() == null ? null : new PricingRequestViews.Costed(r.costedAt(),
                        r.costedBy() == null ? null : user(r.costedBy(), names), costValidUntil,
                        r.costsReusedFromId(), reusedFromNumber),
                r.returnedAt() == null ? null : new PricingRequestViews.Returned(r.returnedAt(),
                        user(r.returnedBy(), names), r.returnedFrom().name(), r.returnReason()),
                r.cancelledAt() == null ? null : new PricingRequestViews.Cancelled(r.cancelledAt(),
                        user(r.cancelledBy(), names), r.cancelReason()),
                quote == null ? null : new PricingRequestViews.QuoteRef(quote.quoteId(), quote.quoteNumber(),
                        quote.status(), quote.version()),
                openChange == null ? null : new PricingRequestViews.OpenRouteChange((UUID) openChange.get("id"),
                        (String) openChange.get("status"), (Instant) openChange.get("requestedAt")),
                actions(user, r, quote, openChange != null), r.version());
    }

    /**
     * What the caller may do now (HOP-DONG-API §2.2 {@code actions}): a permission they hold, a state that allows it,
     * and - for Sales' steps - a customer they act for. The steps refuse on their own; this only spares a button.
     */
    List<String> actions(CurrentUser user, PricingRequest r, PricingRequestQueries.LiveQuote quote,
                         boolean openRouteChange) {
        List<String> actions = new ArrayList<>();
        PricingRequestStatus s = r.status();
        boolean routes = user.can(OrderPermissions.PRICING_ROUTES, Action.UPDATE);
        boolean costs = user.can(OrderPermissions.COST_SHEETS, Action.CREATE);
        boolean actsFor = reach.reachOf(user.userId(), null).mayActFor(r.customerId());
        if (s == PricingRequestStatus.AWAITING_ROUTE && routes) {
            actions.add("LOCK_ROUTE");
            actions.add("RETURN_ROUTING");
        }
        if (s == PricingRequestStatus.AWAITING_COST && routes) {
            actions.add("CORRECT_ROUTE");
        }
        if (s == PricingRequestStatus.AWAITING_COST && costs) {
            actions.add("ENTER_COSTS");
            actions.add("RETURN_COSTING");
        }
        if (s == PricingRequestStatus.COSTED && actsFor && user.can(OrderPermissions.QUOTES, Action.CREATE)) {
            actions.add("DRAW_QUOTE");
        }
        boolean quoteDraft = quote != null && ("DRAFT".equals(quote.status())
                || "CHANGES_REQUESTED".equals(quote.status()));
        if (actsFor && user.can(OrderPermissions.PRICING_REQUESTS, Action.CREATE) && (s.revisable()
                || s == PricingRequestStatus.QUOTED && quoteDraft)) {
            actions.add("REVISE");
        }
        if (actsFor && user.can(OrderPermissions.PRICING_REQUESTS, Action.UPDATE) && s.cancellable()) {
            actions.add("CANCEL");
        }
        if ((s == PricingRequestStatus.COSTED || s == PricingRequestStatus.QUOTED) && !openRouteChange
                && user.can(OrderPermissions.ROUTE_CHANGES, Action.CREATE)) {
            actions.add("ASK_ROUTE_CHANGE");
        }
        return actions;
    }

    /** {@code map}'s value of {@code key}; null for a null key, which an immutable map refuses to look up. */
    static <V> V at(Map<UUID, V> map, UUID key) {
        return key == null ? null : map.get(key);
    }

    // ---- pieces -----------------------------------------------------------------------------------------------------

    /** Per SKU: its carton's measures, its product name, its design. One read per kind. */
    record Measures(Map<UUID, UomConversion> cartons, Map<String, CustomerSku> skus, Map<String, SkuDesign> designs) {

        BigDecimal volumeOf(PricingRequestLine line) {
            UomConversion carton = cartons.get(line.uomConversionId());
            if (carton == null || carton.lengthCm() == null || carton.widthCm() == null || carton.heightCm() == null) {
                return null;
            }
            return carton.lengthCm().multiply(carton.widthCm()).multiply(carton.heightCm())
                    .divide(MILLION, 6, RoundingMode.HALF_UP);
        }

        BigDecimal weightOf(PricingRequestLine line) {
            UomConversion carton = cartons.get(line.uomConversionId());
            return carton == null ? null : carton.weightKg();
        }
    }

    Measures measures(List<PricingRequestLine> lines) {
        List<String> skus = lines.stream().map(PricingRequestLine::sku).distinct().toList();
        Map<UUID, UomConversion> cartons = new HashMap<>();
        units.conversionsOf(skus.stream().map(Sku::new).toList()).values()
                .forEach(list -> list.forEach(u -> cartons.put(u.id(), u)));
        return new Measures(cartons, customerSkus.findAll(skus), skuDesigns.ofSkus(skus));
    }

    List<PricingRequestViews.Line> lines(List<PricingRequestLine> lines, Measures measures) {
        return lines.stream().map(l -> {
            CustomerSku sku = measures.skus().get(l.sku());
            SkuDesign design = measures.designs().get(l.sku());
            return new PricingRequestViews.Line(l.id(), l.lineNo(), l.sku(), l.customerSkuId(),
                    sku == null ? null : sku.name(), sku == null ? null : sku.sourceSku(),
                    l.designId() != null ? l.designId() : design == null ? null : design.designId(),
                    design == null ? null : design.name(), design == null ? null : design.previewUrl(),
                    l.unitsPerCarton(), l.cartons(), (long) l.cartons() * l.unitsPerCarton(), l.batchCartons(),
                    l.amendsOrderLineId());
        }).toList();
    }

    /** Per batch over every line: cartons, and m³ and kg when every line with cartons in it has a measured carton. */
    static List<Batch> batches(PricingRequest r, Measures measures) {
        List<Batch> batches = new ArrayList<>();
        for (int k = 0; k < r.batchCount(); k++) {
            int cartons = 0;
            BigDecimal volume = BigDecimal.ZERO;
            BigDecimal weight = BigDecimal.ZERO;
            for (PricingRequestLine line : r.lines()) {
                int n = line.batchCartons().get(k);
                cartons += n;
                volume = add(volume, multiply(measures.volumeOf(line), n));
                weight = add(weight, multiply(measures.weightOf(line), n));
            }
            batches.add(new Batch(k + 1, cartons, scale(volume), scale(weight)));
        }
        return batches;
    }

    static BigDecimal multiply(BigDecimal each, int count) {
        return count == 0 ? BigDecimal.ZERO : each == null ? null : each.multiply(BigDecimal.valueOf(count));
    }

    static BigDecimal add(BigDecimal a, BigDecimal b) {
        return a == null || b == null ? null : a.add(b);
    }

    static BigDecimal scale(BigDecimal m) {
        return m == null ? null : m.setScale(3, RoundingMode.HALF_UP);
    }

    static int totalCartons(PricingRequest r) {
        return r.lines().stream().mapToInt(PricingRequestLine::cartons).sum();
    }

    PricingRequestViews.Route route(PricingRequest r, PricingRoute route, Map<UUID, WarehouseView> warehouseViews,
                                    Map<UUID, ProducerRef> producerRefs, boolean producersShown,
                                    Map<UUID, String> names) {
        WarehouseView warehouse = warehouseViews.get(route.warehouseId());
        List<PricingRequestViews.RouteLine> lines = r.lines().stream()
                .map(l -> new PricingRequestViews.RouteLine(l.id(), l.sku(), producersShown
                        ? route.producerOf(l.id()).map(producerRefs::get).orElse(null) : null))
                .toList();
        return new PricingRequestViews.Route(route.routeNo(), route.cause().name(),
                warehouse == null ? new WarehouseRef(route.warehouseId(), null, null, null) : warehouseRef(warehouse),
                route.productionNote(), lines, user(route.lockedBy(), names), route.lockedAt());
    }

    List<PricingRequestViews.RouteVersion> routeHistory(PricingRequest r, Map<UUID, WarehouseView> warehouseViews,
                                                        Map<UUID, String> names) {
        return r.routes().stream().map(route -> {
            WarehouseView warehouse = warehouseViews.get(route.warehouseId());
            return new PricingRequestViews.RouteVersion(route.routeNo(), route.cause().name(),
                    warehouse == null ? null : warehouse.name(), route.lockedAt(), user(route.lockedBy(), names),
                    route.routeChangeRequestId());
        }).toList();
    }

    Map<UUID, ProducerRef> producerRefs(Collection<UUID> producerIds) {
        Map<UUID, ProducerRef> refs = new HashMap<>();
        for (UUID id : new LinkedHashSet<>(producerIds)) {
            producers.findById(id).ifPresent(p -> refs.put(id, producerRef(p)));
        }
        return refs;
    }

    static ProducerRef producerRef(Producer p) {
        return new ProducerRef(p.id(), p.code(), p.name(), p.address());
    }

    static WarehouseRef warehouseRef(WarehouseView w) {
        return new WarehouseRef(w.id(), w.prefix(), w.name(), w.address());
    }

    static DeliveryAddress address(PricingDeliveryAddress a) {
        return new DeliveryAddress(a.addressId(), a.recipientName(), a.phone(), a.line1(), a.line2(), a.wardCode(),
                a.wardName(), a.provinceCode(), a.provinceName(), a.countryCode(), a.toQuoteAddress().addressLine());
    }

    Map<UUID, String> names(Collection<UUID> userIds) {
        List<UUID> ids = userIds.stream().filter(Objects::nonNull).distinct().toList();
        return ids.isEmpty() ? Map.of() : identity.displayNames(ids);
    }

    static UserRef user(UUID id, Map<UUID, String> names) {
        return id == null ? null : new UserRef(id, names.get(id));
    }

    private Map<UUID, CustomerDesign> projectsOf(List<PricingRequest> requests) {
        List<UUID> ids = requests.stream().map(PricingRequest::projectId).filter(Objects::nonNull).distinct().toList();
        return ids.isEmpty() ? Map.of() : projects.projects(ids);
    }

    private static Set<UUID> ids(List<PricingRequest> requests) {
        Set<UUID> ids = new LinkedHashSet<>();
        requests.forEach(r -> ids.add(r.id()));
        return ids;
    }

    /** The project's name, for a draft. */
    Optional<String> projectName(UUID projectId) {
        return projectId == null ? Optional.empty() : projects.project(projectId).map(CustomerDesign::name);
    }
}
