package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.id.Identifiers;
import com.stockflow.fulfillment.internal.domain.DispatchLoad;
import com.stockflow.fulfillment.internal.domain.LoadStatus;
import com.stockflow.fulfillment.internal.domain.ShippingLabelCode;
import com.stockflow.fulfillment.internal.entity.DispatchLoadDocumentConfirmationJpaEntity;
import com.stockflow.fulfillment.internal.entity.DispatchLoadDocumentPrintItemJpaEntity;
import com.stockflow.fulfillment.internal.entity.DispatchLoadDocumentPrintJpaEntity;
import com.stockflow.fulfillment.internal.entity.DispatchLoadJpaEntity;
import com.stockflow.fulfillment.internal.entity.PackageJpaEntity;
import com.stockflow.fulfillment.internal.entity.ShipmentJpaEntity;
import com.stockflow.fulfillment.internal.repository.DispatchLoadDocumentConfirmationJpaRepository;
import com.stockflow.fulfillment.internal.repository.DispatchLoadDocumentPrintItemJpaRepository;
import com.stockflow.fulfillment.internal.repository.DispatchLoadDocumentPrintJpaRepository;
import com.stockflow.fulfillment.internal.repository.PackageJpaRepository;
import com.stockflow.fulfillment.internal.repository.ParcelContents;
import com.stockflow.fulfillment.internal.repository.ShipmentJpaRepository;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderSummary;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * What a vehicle's handover document pack says, and the record that it was printed (kltn-docs 09 §4.2 steps 7-8,
 * BR-18, BR-37; owner decisions 04/12/2026): the documents of the pack in page order, the hash of the load's content
 * they were printed for, the prints and the ticks.
 *
 * <p>The pack is one PDF printed when the vehicle is booked and its driver, plate and waybill number are known: a
 * phiếu xuất kho (02-VT) per order, the manifest, a delivery note per shipment and the loading sheet. The handover
 * confirms <b>the latest print</b>, and only while it is still current: {@link #hash} is a SHA-256 of what the paper
 * states - the shipments on the manifest, the parcels the plan placed on the vehicle for them, each order's delivery
 * address, the driver, the plate and the waybill number. A shipment taken off, a carton removed, an address, driver,
 * plate or waybill changed, and the paper in the driver's hand is no longer what the system holds: the pack is
 * outdated and printed again. Label versions are not in it - printing a carton's label again changes no paper of the
 * pack (XUAT4-INLAI); a carton whose label waits to be printed again blocks the pack and the handover on its own
 * ({@code LABEL_REPRINT_NEEDED}).</p>
 *
 * <p>Read-only except {@link #record} and {@link #confirm}, which the callers run under the load's row lock.</p>
 */
@Component
class HandoverDocuments {

    static final String ISSUE_VOUCHER = "ISSUE_VOUCHER";
    static final String MANIFEST = "MANIFEST";
    static final String DELIVERY_NOTE = "DELIVERY_NOTE";
    static final String LOADING_SHEET = "LOADING_SHEET";

    /** One document of the pack: the key the handover ticks it by, its kind and the code the screen names it by. */
    record Doc(String key, String kind, String refCode) {
    }

    /** One shipment on the vehicle with its order and the parcels the plan placed on this vehicle for it. */
    record OnBoard(ShipmentJpaEntity shipment, OrderSummary order, List<PackageJpaEntity> parcels) {
    }

    /**
     * What is on the vehicle now: its active shipments - by order number, then shipment code - each with the sealed
     * parcels placed on this vehicle (by label code), and the orders.
     */
    record Contents(DispatchLoadJpaEntity header, DispatchLoad load, PlanVehicles.PlanOfLoad ctx,
                    List<OnBoard> shipments) {

        /** The parcels on the vehicle, every shipment's. */
        List<PackageJpaEntity> parcels() {
            return shipments.stream().flatMap(s -> s.parcels().stream()).toList();
        }

        /** The orders on the vehicle, by order number then id, each once. */
        List<OrderSummary> orders() {
            Map<UUID, OrderSummary> byId = new LinkedHashMap<>();
            shipments.stream().filter(s -> s.order() != null).forEach(s -> byId.putIfAbsent(s.order().orderId(),
                    s.order()));
            return byId.values().stream().sorted(ORDER_ORDER).toList();
        }
    }

    /** What the screen shows of the latest print. */
    record Pack(UUID printId, Instant printedAt, UUID printedBy, String printedByName, boolean current,
                List<Doc> documents) {
    }

    private static final Comparator<OrderSummary> ORDER_ORDER = Comparator
            .comparing(OrderSummary::orderNumber, Comparator.nullsLast(Comparator.<String>naturalOrder()))
            .thenComparing(OrderSummary::orderId);

    private final ShipmentJpaRepository shipments;
    private final PackageJpaRepository packages;
    private final ParcelContents contents;
    private final OrderService orders;
    private final IdentityService identities;
    private final DispatchLoadDocumentPrintJpaRepository prints;
    private final DispatchLoadDocumentPrintItemJpaRepository items;
    private final DispatchLoadDocumentConfirmationJpaRepository confirmations;

    @SuppressWarnings("java:S107")
    HandoverDocuments(ShipmentJpaRepository shipments, PackageJpaRepository packages, ParcelContents contents,
                      OrderService orders, IdentityService identities,
                      DispatchLoadDocumentPrintJpaRepository prints,
                      DispatchLoadDocumentPrintItemJpaRepository items,
                      DispatchLoadDocumentConfirmationJpaRepository confirmations) {
        this.shipments = shipments;
        this.packages = packages;
        this.contents = contents;
        this.orders = orders;
        this.identities = identities;
        this.prints = prints;
        this.items = items;
        this.confirmations = confirmations;
    }

    // ------------------------------------------------------------------ what is on the vehicle

    /** The vehicle's contents as the plan placed them; {@code ctx} is the load's plan (null for a load of no plan). */
    Contents contents(DispatchLoadJpaEntity header, DispatchLoad load, PlanVehicles.PlanOfLoad ctx) {
        List<UUID> active = load.activeShipments();
        Map<UUID, ShipmentJpaEntity> rows = active.isEmpty() ? Map.of() : shipments.findByIdIn(active).stream()
                .collect(Collectors.toMap(ShipmentJpaEntity::getId, Function.identity()));
        Set<UUID> placedHere = ctx == null ? Set.of() : ctx.placedHere();
        Map<UUID, List<PackageJpaEntity>> parcels = active.isEmpty() ? Map.of()
                : packages.findByShipmentIdIn(active).stream().filter(p -> p.getStatus().ships())
                        .filter(p -> placedHere.contains(p.getId()))
                        .sorted(Comparator.comparing(PackageJpaEntity::getLabelCode))
                        .collect(Collectors.groupingBy(PackageJpaEntity::getShipmentId));
        Map<UUID, OrderSummary> orderById = new HashMap<>();
        rows.values().stream().map(ShipmentJpaEntity::getOrderId).distinct().forEach(id ->
                orders.findById(id).ifPresent(order -> orderById.put(id, order)));
        List<OnBoard> onBoard = active.stream().map(rows::get).filter(Objects::nonNull)
                .map(row -> new OnBoard(row, orderById.get(row.getOrderId()), parcels.getOrDefault(row.getId(),
                        List.of())))
                .sorted(Comparator.comparing((OnBoard s) -> s.order() == null ? null : s.order().orderNumber(),
                                Comparator.nullsLast(Comparator.<String>naturalOrder()))
                        .thenComparing(s -> s.shipment().getCode()))
                .toList();
        return new Contents(header, load, ctx, onBoard);
    }

    /** What each parcel holds: its SKU, units and lot, from the pick line that took the carton whole. */
    Map<UUID, ParcelContents.Carton> cartonsOf(Iterable<PackageJpaEntity> parcels) {
        List<UUID> ids = new ArrayList<>();
        parcels.forEach(p -> ids.add(p.getId()));
        return contents.cartons(ids);
    }

    // ------------------------------------------------------------------ what the paper says

    /**
     * The SHA-256, in hex, of what the pack states: the shipments on the manifest, the parcels placed on the vehicle
     * for them, each order's delivery address, the driver, the plate and the waybill number (of before); for a trip
     * assigned (XR-2) also the vehicle, the driver's account and phone, so assigning it again outdates the pack (BR-37).
     * Label versions are not part of it.
     */
    String hash(Contents c) {
        StringBuilder text = new StringBuilder();
        text.append("shipments:").append(c.shipments().stream().map(s -> s.shipment().getId().toString()).sorted()
                .collect(Collectors.joining(","))).append('\n');
        text.append("parcels:").append(c.parcels().stream().map(p -> p.getId().toString()).sorted()
                .collect(Collectors.joining(","))).append('\n');
        // The delivery address of each order, as the papers print it, by order id.
        new TreeSet<>(c.shipments().stream().map(s -> s.shipment().getOrderId()).toList()).forEach(orderId -> {
            OrderSummary order = c.shipments().stream().filter(s -> s.shipment().getOrderId().equals(orderId))
                    .map(OnBoard::order).filter(Objects::nonNull).findFirst().orElse(null);
            text.append("address:").append(orderId).append('=').append(addressOf(order)).append('\n');
        });
        DispatchLoad.Snapshot s = c.load().snapshot();
        text.append("driver:").append(nullToEmpty(s.driverName())).append('\n');
        text.append("plate:").append(nullToEmpty(s.vehiclePlate())).append('\n');
        text.append("waybill:").append(nullToEmpty(s.waybillNo())).append('\n');
        // XR-2 (P1a A5, BR-37): the vehicle and the driver assigned, and the phone copied - another assignment means
        // another paper even under the same plate or name. Left out for a trip of before, whose hashes stay as printed.
        if (s.assignment() != null) {
            text.append("vehicle:").append(s.assignment().vehicleId()).append('\n');
            text.append("driverUser:").append(s.assignment().driverUserId()).append('\n');
            text.append("phone:").append(nullToEmpty(s.driverPhone())).append('\n');
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("Every Java platform has SHA-256", impossible);
        }
    }

    private static String addressOf(OrderSummary order) {
        OrderSummary.AddressSummary a = order == null ? null : order.shippingAddress();
        if (a == null) {
            return "";
        }
        return String.join("|", nullToEmpty(a.recipientName()), nullToEmpty(a.phone()), nullToEmpty(a.line1()),
                nullToEmpty(a.line2()), nullToEmpty(a.wardName()), nullToEmpty(a.provinceName()));
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    /**
     * The documents of the pack, in page order: the vouchers by order number, the manifest, the delivery notes (a
     * shipment with a parcel on this vehicle) by order number then shipment code, the loading sheet.
     */
    List<Doc> documents(Contents c) {
        List<Doc> docs = new ArrayList<>();
        String loadCode = c.load().code();
        for (OrderSummary order : c.orders()) {
            docs.add(new Doc(ISSUE_VOUCHER + ":" + order.orderId(), ISSUE_VOUCHER, voucherNumber(loadCode, order)));
        }
        docs.add(new Doc(MANIFEST, MANIFEST, loadCode));
        c.shipments().stream().filter(s -> !s.parcels().isEmpty()).forEach(s -> docs.add(new Doc(
                DELIVERY_NOTE + ":" + s.shipment().getId(), DELIVERY_NOTE, s.shipment().getCode())));
        if (c.ctx() != null && c.ctx().vehicle() != null) {
            docs.add(new Doc(LOADING_SHEET, LOADING_SHEET, "%s #%d".formatted(c.ctx().plan().code(),
                    c.ctx().vehicle().seq())));
        }
        return docs;
    }

    /** The voucher's number, "{load code}/{order number}": one voucher per order per vehicle (decision XUAT-02VT-SO). */
    static String voucherNumber(String loadCode, OrderSummary order) {
        return loadCode + "/" + order.orderNumber();
    }

    /**
     * The label codes still to be printed again of the cartons on the vehicle, newest version each (09 BR-18,
     * LC-REPRINT-XE): a carton labelled the old way. One place states what "needs its label printed again" means for
     * the handover, so the label rules of the carton check station change it here only.
     */
    List<String> labelsToReprint(Contents c) {
        return c.parcels().stream().filter(PackageJpaEntity::isCarton).filter(PackageJpaEntity::isLegacyLabel)
                .map(p -> ShippingLabelCode.format(p.getLabelCode(), Math.max(1, p.getLabelVersion()))).sorted()
                .toList();
    }

    // ------------------------------------------------------------------ prints and ticks

    Optional<DispatchLoadDocumentPrintJpaEntity> latestPrint(UUID loadId) {
        return prints.findFirstByLoadIdOrderByPrintedAtDescIdDesc(loadId);
    }

    List<Doc> documentsOf(UUID printId) {
        return items.findByPrintIdOrderBySeqAsc(printId).stream()
                .map(i -> new Doc(i.getDocKey(), i.getKind(), i.getRefCode())).toList();
    }

    /**
     * The latest print for the load's screen: who printed it, and whether the load still hashes to it. Once the load
     * left the paper is what it was, so no content is read ({@code contents} is asked only for a load not dispatched).
     */
    Optional<Pack> pack(UUID loadId, LoadStatus status, java.util.function.Supplier<Contents> contents) {
        return latestPrint(loadId).map(print -> {
            boolean current = status == LoadStatus.DISPATCHED || print.getContentHash().equals(hash(contents.get()));
            String name = identities.displayNames(List.of(print.getPrintedBy())).get(print.getPrintedBy());
            return new Pack(print.getId(), print.getPrintedAt(), print.getPrintedBy(), name, current,
                    documentsOf(print.getId()));
        });
    }

    /** Writes a print and its documents; the caller holds the load's row lock. */
    DispatchLoadDocumentPrintJpaEntity record(UUID loadId, LoadStatus status, String hash, UUID by, Instant at,
                                              List<Doc> docs) {
        DispatchLoadDocumentPrintJpaEntity print = prints.saveAndFlush(new DispatchLoadDocumentPrintJpaEntity(
                Identifiers.newId(), loadId, at, by, status, hash));
        List<DispatchLoadDocumentPrintItemJpaEntity> rows = new ArrayList<>();
        int seq = 0;
        for (Doc doc : docs) {
            rows.add(new DispatchLoadDocumentPrintItemJpaEntity(Identifiers.newId(), print.getId(), ++seq, doc.key(),
                    doc.kind(), doc.refCode()));
        }
        items.saveAllAndFlush(rows);
        return print;
    }

    /** One tick per document of the print, with who and when. */
    void confirm(UUID printId, Set<String> docKeys, UUID by, Instant at) {
        confirmations.saveAllAndFlush(new TreeSet<>(docKeys).stream().map(key ->
                new DispatchLoadDocumentConfirmationJpaEntity(Identifiers.newId(), printId, key, by, at)).toList());
    }
}
