package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.document.DocumentParts;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.fulfillment.internal.entity.DispatchLoadJpaEntity;
import com.stockflow.fulfillment.internal.entity.PackageJpaEntity;
import com.stockflow.fulfillment.internal.repository.DispatchLoadJpaRepository;
import com.stockflow.fulfillment.internal.repository.ParcelContents;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.product.api.ProductService;
import com.stockflow.warehouse.api.WarehouseService;
import com.stockflow.warehouse.api.WarehouseView;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The stock-issue voucher (phiếu xuất kho, Mẫu số 02 - VT; {@link IssueVoucherDocument}) of one order on one vehicle
 * (kltn-docs 09 BR-38, decision XUAT-02VT-SO: one per order per vehicle), put together as the delivery note is: from
 * the shipments of the order on the vehicle's manifest and the cartons the plan placed on it - what is on the vehicle,
 * not what the order holds - with the names of the SKUs from the catalogue, the contract and the delivery batch the
 * delivery note names, the carrier, the plate and the driver, the warehouse, and whoever prints it.
 *
 * <p>Printable at any time for a load that carries the order (a booked vehicle with its driver still to be named prints
 * the line to write it on); the pack ({@link DocumentPackService}) prints it once the vehicle's facts are known. 404
 * {@code LOAD_NOT_FOUND}; 404 {@code NOT_FOUND} for an order not on the vehicle; the caller's warehouses only
 * ({@code OUT_OF_DATA_SCOPE}). The accountant has no access to it and Sales see it nowhere in an order's delivery
 * documents (decisions XUAT-KETOAN, XUAT-DOC-SALES): it is read with the shipments' permission, a warehouse paper.</p>
 *
 * <p>The price (decision 05/12/2026, 09 BR-38): the contract's selling price per unit before VAT, the amount of what is
 * on this vehicle and the total are drawn only for a caller holding
 * {@code fulfillment-issue-voucher-prices:READ} ({@link #mayPrice}); both ways in - this voucher and the handover
 * pack, which draws it for whoever prints the pack - go through {@link #render}, so the rule is one. The pack's content
 * hash does not read prices, so who prints it never changes whether a print is current.</p>
 */
@Service
@Transactional(readOnly = true)
public class IssueVoucherService {

    /** The PDF and the name it is offered under (ASCII). */
    public record Pdf(String fileName, byte[] content) {
    }

    private static final ZoneId VIETNAM = ZoneId.of("Asia/Ho_Chi_Minh");

    private final DispatchLoadJpaRepository loads;
    private final PlanVehicles planVehicles;
    private final com.stockflow.fulfillment.internal.repository.DispatchLoadStore store;
    private final HandoverDocuments documents;
    private final DeliveryNoteService deliveryNotes;
    private final WarehouseService warehouses;
    private final ProductService products;
    private final ParcelContents contents;
    private final IdentityService identities;
    private final IssueVoucherDocument document;
    private final Clock clock;

    @SuppressWarnings("java:S107")
    IssueVoucherService(DispatchLoadJpaRepository loads, PlanVehicles planVehicles,
                        com.stockflow.fulfillment.internal.repository.DispatchLoadStore store,
                        HandoverDocuments documents, DeliveryNoteService deliveryNotes,
                        WarehouseService warehouses, ProductService products, ParcelContents contents,
                        IdentityService identities, IssueVoucherDocument document, Clock clock) {
        this.loads = loads;
        this.planVehicles = planVehicles;
        this.store = store;
        this.documents = documents;
        this.deliveryNotes = deliveryNotes;
        this.warehouses = warehouses;
        this.products = products;
        this.contents = contents;
        this.identities = identities;
        this.document = document;
        this.clock = clock;
    }

    /** The voucher of {@code orderId} on the vehicle, printed by {@code actor}. */
    public Pdf voucher(UUID loadId, UUID orderId, CurrentUser actor) {
        DispatchLoadJpaEntity header = loads.findById(loadId)
                .orElseThrow(() -> new BusinessException(ErrorCode.LOAD_NOT_FOUND));
        WarehouseScope.requireWarehouse(header.getWarehouseId());
        HandoverDocuments.Contents onVehicle = documents.contents(header, store.load(header),
                header.getLoadPlanVehicleId() == null ? null : planVehicles.read(header));
        OrderSummary order = onVehicle.orders().stream().filter(o -> o.orderId().equals(orderId)).findFirst()
                .filter(o -> onVehicle.shipments().stream().anyMatch(s -> s.order() != null
                        && s.order().orderId().equals(orderId) && !s.parcels().isEmpty()))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND,
                        "Order %s has no carton on load %s".formatted(orderId, header.getCode())));
        byte[] content = render(onVehicle, order, nameOf(actor.userId()), LocalDate.ofInstant(clock.instant(), VIETNAM),
                mayPrice(actor));
        return new Pdf("phieu-xuat-kho-%s.pdf".formatted(HandoverDocuments.voucherNumber(header.getCode(), order)
                .replace('/', '-')), content);
    }

    /** Whether {@code actor} sees the price on the voucher: {@code fulfillment-issue-voucher-prices:READ}. */
    static boolean mayPrice(CurrentUser actor) {
        return actor.can(FulfillmentPermissions.ISSUE_VOUCHER_PRICES, Action.READ);
    }

    /**
     * The voucher of {@code order} drawn from what is on the vehicle; the pack draws one for each order.
     *
     * @param withPrice draw the contract price, the amounts and the total; false leaves them blank
     */
    byte[] render(HandoverDocuments.Contents onVehicle, OrderSummary order, String preparedBy, LocalDate printedOn,
                  boolean withPrice) {
        ResourceBundle t = DocumentParts.bundle();
        DispatchLoadJpaEntity header = onVehicle.header();
        List<HandoverDocuments.OnBoard> ofOrder = onVehicle.shipments().stream()
                .filter(s -> s.order() != null && s.order().orderId().equals(order.orderId())
                        && !s.parcels().isEmpty()).toList();
        List<PackageJpaEntity> parcels = ofOrder.stream().flatMap(s -> s.parcels().stream()).toList();
        Map<UUID, ParcelContents.Carton> cartons = contents.cartons(parcels.stream().map(PackageJpaEntity::getId)
                .toList());
        // One line per SKU, in code order; its carton specification and lots under its name (WF04: no per-carton
        // detail, the paper says how many cartons of what, and the total under the table).
        List<CartonTypes.Carton> held = new ArrayList<>();
        parcels.forEach(p -> {
            ParcelContents.Carton carton = cartons.get(p.getId());
            if (carton != null) {
                held.add(new CartonTypes.Carton(carton.sku(), carton.lot(), carton.units(), p.getWeightKg(),
                        p.getLengthCm(), p.getWidthCm(), p.getHeightCm()));
            }
        });
        List<CartonTypes.Type> types = CartonTypes.group(held);
        Map<String, List<CartonTypes.Type>> bySku = new TreeMap<>();
        types.forEach(type -> bySku.computeIfAbsent(type.sku(), sku -> new ArrayList<>()).add(type));
        Map<String, BigDecimal> prices = withPrice ? pricesOf(order) : Map.of();
        Map<String, String> names = bySku.isEmpty() ? Map.of() : products.variantNamesOf(bySku.keySet());
        String unit = t.getString("document.unit.piece");
        List<IssueVoucherDocument.Line> lines = new ArrayList<>();
        bySku.forEach((sku, ofSku) -> {
            Set<String> lots = new java.util.TreeSet<>();
            ofSku.forEach(type -> lots.addAll(type.lots()));
            String spec = t.getString("issue-voucher.pdf.spec").formatted(CartonTypes.packed(t, ofSku));
            if (!lots.isEmpty()) {
                spec += "; " + t.getString("issue-voucher.pdf.lot").formatted(String.join(", ", lots));
            }
            lines.add(new IssueVoucherDocument.Line(DocumentParts.filled(names.get(sku)) ? names.get(sku) : sku, sku,
                    unit, ofSku.stream().mapToLong(CartonTypes.Type::units).sum(), List.of(spec), prices.get(sku)));
        });
        CartonTypes.Totals totals = CartonTypes.total(types);
        WarehouseView warehouse = warehouses.findWarehouse(header.getWarehouseId()).orElse(null);
        List<String> attachments = List.of(
                t.getString("issue-voucher.pdf.attachment.deliveryNote").formatted(ofOrder.stream()
                        .map(s -> s.shipment().getCode()).collect(Collectors.joining(", "))),
                t.getString("issue-voucher.pdf.attachment.manifest").formatted(header.getCode()));
        // NC-4: the 02-VT "bộ phận" is the vehicle: "Xe <plate>".
        String department = DocumentParts.filled(header.getVehiclePlate())
                ? t.getString("issue-voucher.pdf.department").formatted(header.getVehiclePlate()) : "";
        return document.render(new IssueVoucherDocument.Facts(HandoverDocuments.voucherNumber(header.getCode(), order),
                printedOn, header.getDriverName(), department, reason(t, order, ofOrder), warehouse == null ? ""
                : warehouse.name(), warehouse == null ? null : warehouse.address(), lines, attachments, preparedBy,
                totals.cartons(), totals.kg()));
    }

    /**
     * The selling price per unit before VAT of each SKU of the order, as its contract fixed it (the order's lines carry
     * it). A SKU the order holds on two lines at two prices has no single price to print: it is left out.
     */
    private static Map<String, BigDecimal> pricesOf(OrderSummary order) {
        Map<String, Set<BigDecimal>> distinct = new java.util.HashMap<>();
        order.lines().stream().filter(l -> l.unitPrice() != null).forEach(l -> distinct
                .computeIfAbsent(l.sku(), k -> new LinkedHashSet<>()).add(l.unitPrice().amount().stripTrailingZeros()));
        Map<String, BigDecimal> prices = new java.util.HashMap<>();
        distinct.forEach((sku, set) -> {
            if (set.size() == 1) {
                prices.put(sku, set.iterator().next());
            }
        });
        return prices;
    }

    /**
     * "Xuất bán theo đơn hàng …, hợp đồng số …, đợt giao …": the contract and the batches the order's shipments on this
     * vehicle belong to, as the delivery note names them; without a delivery schedule the order alone.
     */
    private String reason(ResourceBundle t, OrderSummary order, List<HandoverDocuments.OnBoard> ofOrder) {
        Set<Integer> batches = new java.util.TreeSet<>();
        String contract = null;
        for (HandoverDocuments.OnBoard s : ofOrder) {
            var reference = deliveryNotes.batchOf(s.shipment(), order);
            if (reference.isPresent()) {
                contract = contract == null ? reference.get().contractNumber() : contract;
                batches.add(reference.get().seq());
            }
        }
        if (contract == null) {
            return t.getString("issue-voucher.pdf.reason.order").formatted(order.orderNumber());
        }
        return t.getString("issue-voucher.pdf.reason.batch").formatted(order.orderNumber(), contract,
                batches.stream().map(String::valueOf).collect(Collectors.joining(", ")));
    }

    /** The display name of a user, or null when unknown (the paper then leaves a line for the name). */
    String nameOf(UUID userId) {
        return userId == null ? null : identities.displayNames(List.of(userId)).get(userId);
    }
}
