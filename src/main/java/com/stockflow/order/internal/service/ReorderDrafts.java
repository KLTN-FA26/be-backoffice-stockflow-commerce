package com.stockflow.order.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.design.api.CustomerDesign;
import com.stockflow.design.api.CustomerDesigns;
import com.stockflow.design.api.SkuDesign;
import com.stockflow.design.api.SkuDesigns;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderLine;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.PricingRequestRepository;
import com.stockflow.product.api.CustomerSkus;
import com.stockflow.product.api.ProductService;
import com.stockflow.product.api.Purchasability;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * "Đặt lại" on the storefront: what a new quote request would hold if it asked again for what one of the customer's
 * orders held. Read only - the customer edits it and sends it through the one creation path there is
 * ({@code POST /design-projects/{projectId}/quote-request-lines}), so nothing here can create a request the design
 * module would refuse, and nothing bypasses its checks.
 *
 * <p>A quote request asks for designs of one project, by the carton. So each order line is traced to its design and
 * the project the design is in now ({@link SkuDesigns}), lines are grouped by project, and two lines of one design
 * become one line with their cartons added (a request names each design once). A line that can no longer be asked for
 * is kept, marked with why, so the customer sees what is missing instead of a shorter list: an ordinary SKU (no design,
 * so no quote request), a SKU no longer the customer's or not active, a product or variant not on sale, a design not
 * approved any more.</p>
 *
 * <p>The delivery address and the batch count come from the pricing request the order was priced from, when there is
 * one; otherwise the address is left out (the request then takes the customer's default delivery address) and the
 * batch count is how many batches the order's lines were split over.</p>
 */
@Service
@Transactional(readOnly = true)
public class ReorderDrafts {

    /** The design statuses a quote request takes for a re-order: the same design as before, approved. */
    private static final Set<String> REQUESTABLE_DESIGN = Set.of("APPROVED");

    private final OrderRepository orders;
    private final PricingRequestRepository pricingRequests;
    private final SkuDesigns skuDesigns;
    private final CustomerDesigns designs;
    private final CustomerSkus customerSkus;
    private final ProductService products;

    ReorderDrafts(OrderRepository orders, PricingRequestRepository pricingRequests, SkuDesigns skuDesigns,
                  CustomerDesigns designs, CustomerSkus customerSkus, ProductService products) {
        this.orders = orders;
        this.pricingRequests = pricingRequests;
        this.skuDesigns = skuDesigns;
        this.designs = designs;
        this.customerSkus = customerSkus;
        this.products = products;
    }

    /** Why a line cannot be asked for again. */
    public enum Blocked {
        /** Not printed to one of the customer's designs: a quote request asks for designs only. */
        NO_DESIGN,
        /** The SKU is no longer the customer's own active SKU (blocked or obsolete). */
        SKU_NOT_ACTIVE,
        /** The product or the variant it is printed on is not on sale now. */
        PRODUCT_NOT_AVAILABLE,
        /** The design is no longer approved. */
        DESIGN_NOT_APPROVED
    }

    public record Line(String sku, String designName, UUID designId, UUID designSnapshotId, int cartons,
                       Integer unitsPerCarton, Blocked blocked, String purchasability) {
        public boolean requestable() { return blocked == null; }
    }

    public record Project(UUID projectId, String projectName, String projectStatus, List<Line> lines) { }

    public record Draft(UUID orderId, UUID deliveryAddressId, int desiredBatchCount, List<Project> projects,
                        List<Line> withoutProject) { }

    /**
     * @throws BusinessException {@code NOT_FOUND} for an order that is not this customer's, or that they cannot see yet
     *         (a DRAFT one), alike
     */
    public Draft of(UUID customerId, UUID orderId) {
        Order order = orders.findById(new OrderId(orderId))
                .filter(found -> Objects.equals(found.customerId(), customerId))
                .filter(found -> found.status() != OrderStatus.DRAFT)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No order with id " + orderId));
        List<OrderLine> lines = order.lines().stream().filter(l -> l.cartons() != null && l.cartons() > 0).toList();
        List<String> skus = lines.stream().map(l -> l.sku().code()).distinct().toList();
        Map<String, SkuDesign> byDesign = skuDesigns.ofSkus(skus);
        Set<String> active = customerSkus.activeOwnedBy(customerId, skus);
        Map<String, Purchasability> sale = products.purchasability(skus);
        Map<UUID, CustomerDesign> designById = new LinkedHashMap<>();
        byDesign.values().stream().map(SkuDesign::designId).filter(Objects::nonNull).distinct()
                .forEach(id -> designs.design(id).ifPresent(d -> designById.put(id, d)));
        Map<UUID, CustomerDesign> projects = designs.projects(byDesign.values().stream().map(SkuDesign::projectId)
                .filter(Objects::nonNull).distinct().toList());

        // One line per design (its cartons added), or per SKU for a line with no design; order of first appearance.
        Map<String, Line> merged = new LinkedHashMap<>();
        Map<String, UUID> projectOf = new LinkedHashMap<>();
        for (OrderLine line : lines) {
            String sku = line.sku().code();
            SkuDesign design = byDesign.get(sku);
            String key = design == null || design.designId() == null ? "sku:" + sku : "design:" + design.designId();
            Line next = lineOf(line, design, designById, active, sale);
            merged.merge(key, next, (a, b) -> new Line(a.sku(), a.designName(), a.designId(), a.designSnapshotId(),
                    a.cartons() + b.cartons(), a.unitsPerCarton(), a.blocked() != null ? a.blocked() : b.blocked(),
                    a.purchasability()));
            if (design != null && design.projectId() != null) projectOf.putIfAbsent(key, design.projectId());
        }
        Map<UUID, List<Line>> grouped = new LinkedHashMap<>();
        List<Line> withoutProject = new ArrayList<>();
        merged.forEach((key, line) -> {
            UUID project = projectOf.get(key);
            if (project == null) withoutProject.add(line);
            else grouped.computeIfAbsent(project, p -> new ArrayList<>()).add(line);
        });
        List<Project> groups = grouped.entrySet().stream().map(entry -> {
            CustomerDesign project = projects.get(entry.getKey());
            String name = project != null ? project.name() : nameFrom(byDesign.values(), entry.getKey());
            return new Project(entry.getKey(), name, project == null ? null : project.status(),
                    List.copyOf(entry.getValue()));
        }).toList();

        var priced = order.pricingRequestId() == null ? null
                : pricingRequests.findById(order.pricingRequestId()).orElse(null);
        UUID address = priced == null || priced.address() == null ? null : priced.address().addressId();
        int batches = priced != null ? priced.batchCount()
                : Math.max(1, lines.stream().map(OrderLine::batchCartons).filter(Objects::nonNull)
                        .mapToInt(List::size).max().orElse(1));
        return new Draft(order.id().value(), address, Math.min(batches, 20), groups, List.copyOf(withoutProject));
    }

    private static Line lineOf(OrderLine line, SkuDesign design, Map<UUID, CustomerDesign> designById,
                               Set<String> active, Map<String, Purchasability> sale) {
        String sku = line.sku().code();
        Purchasability purchasability = sale.get(sku);
        Blocked blocked;
        if (design == null || design.designId() == null) {
            blocked = Blocked.NO_DESIGN;
        } else if (!active.contains(sku)) {
            blocked = Blocked.SKU_NOT_ACTIVE;
        } else if (purchasability != null && purchasability != Purchasability.PURCHASABLE) {
            blocked = Blocked.PRODUCT_NOT_AVAILABLE;
        } else {
            CustomerDesign current = designById.get(design.designId());
            blocked = current == null || !REQUESTABLE_DESIGN.contains(current.status())
                    ? Blocked.DESIGN_NOT_APPROVED : null;
        }
        return new Line(sku, design == null ? null : design.name(), design == null ? null : design.designId(),
                design == null ? line.designSnapshotId() : design.designSnapshotId(), line.cartons(),
                line.unitsPerCarton(), blocked, purchasability == null ? null : purchasability.name());
    }

    private static String nameFrom(Collection<SkuDesign> designs, UUID projectId) {
        return designs.stream().filter(d -> projectId.equals(d.projectId())).map(SkuDesign::projectName)
                .filter(Objects::nonNull).findFirst().orElse(null);
    }
}
