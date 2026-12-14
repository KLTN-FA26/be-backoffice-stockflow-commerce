package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.CustomerSummary;
import com.stockflow.fulfillment.internal.entity.DispatchLoadJpaEntity;
import com.stockflow.fulfillment.internal.entity.ShipmentJpaEntity;
import com.stockflow.fulfillment.internal.entity.TrackingMilestoneJpaEntity;
import com.stockflow.fulfillment.internal.repository.DispatchLoadJpaRepository;
import com.stockflow.fulfillment.internal.repository.ShipmentJpaRepository;
import com.stockflow.fulfillment.internal.repository.TrackingMilestoneJpaRepository;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderSummary;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * How the goods of a customer's own order travel, vehicle by vehicle (3-6; kltn-docs 17 BR-27, §5.2 "theo dõi giao
 * hàng"; 09 §4.5 step 3, BR-05, BR-51): for each vehicle that left with goods of the order - each shipment on one
 * vehicle since BR-56 (11/12/2026), or, on a plan confirmed before, part of a shipment spread over several (the legacy
 * "LP-3" model) -, as soon as it leaves, and still once it is back - the trip code, the plate and the driver's name
 * (never a carrier's: none is kept, decision NC-7), the journey's milestones with their times, and each of the order's
 * shipments on it with its outcome and when (delivered, not delivered, back).
 * The milestones the customer sees are "Xe đã rời kho" (DEPARTED) and "Đã tới nơi" (ARRIVED) of the order's own
 * shipments - never another order's stop, never "Về kho" (RETURNED, the warehouse's business); a trip of before shows
 * the PICKED_UP / IN_TRANSIT typed then, at the carrier's time, and its waybill number. A vehicle with no milestone
 * shows none: the shipments' outcomes are the journey.
 *
 * <p>The customer is the one signed in, resolved here; another customer's order, or none, is 404 either way. Never the
 * driver, the waybill files or the proof of delivery (17 BR-27: asked of Sales through the chat).</p>
 */
@Service
@Transactional(readOnly = true)
public class OrderShippingTracking {

    /**
     * A milestone of the journey: DEPARTED at the moment the driver tapped it, ARRIVED of one of the order's shipments
     * ({@code shipmentCode}), or PICKED_UP / IN_TRANSIT of before at the carrier's time.
     */
    public record Milestone(String milestone, Instant at,
                            @com.fasterxml.jackson.annotation.JsonInclude(
                                    com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String shipmentCode) { }

    /** What the customer sees of the journey (BR-05, BR-51): not RETURNED. */
    private static final Set<String> SHOWN = Set.of("DEPARTED", "ARRIVED", "PICKED_UP", "IN_TRANSIT");

    /**
     * One of the order's shipments on the vehicle and where it stands. Delivered with exceptions (P5, 09 §4.3 step 4):
     * the cartons received and those not (refused or missing) - counts only, never a photo, a proof or an incident
     * (09 §2); null otherwise.
     */
    public record ShipmentProgress(String shipmentCode, String status, Instant outcomeAt,
                                   @com.fasterxml.jackson.annotation.JsonInclude(
                                           com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                                   Integer receivedCartons,
                                   @com.fasterxml.jackson.annotation.JsonInclude(
                                           com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                                   Integer notReceivedCartons) { }

    /**
     * One vehicle with goods of the order: the trip code (09 BR-24), the plate and the driver's name as copied onto the
     * trip (XR-2; BR-05: what the customer sees, never the driver's phone); a trip of before has its waybill number and
     * no driver.
     */
    public record Vehicle(String loadCode, String waybillNo, String vehiclePlate,
                          Instant handedOverAt, List<Milestone> milestones, List<ShipmentProgress> shipments,
                          String driverName) { }

    private final CustomerService customers;
    private final OrderService orders;
    private final ShipmentJpaRepository shipments;
    private final DispatchLoadJpaRepository loads;
    private final TrackingMilestoneJpaRepository milestones;
    private final com.stockflow.fulfillment.internal.repository.DispatchLoadPackageJpaRepository loaded;
    private final com.stockflow.fulfillment.internal.repository.DispatchLoadShipmentJpaRepository members;
    private final DeliveryRecords deliveries;

    public OrderShippingTracking(CustomerService customers, OrderService orders, ShipmentJpaRepository shipments,
                                 DispatchLoadJpaRepository loads,
                                 TrackingMilestoneJpaRepository milestones,
                                 com.stockflow.fulfillment.internal.repository.DispatchLoadPackageJpaRepository loaded,
                                 com.stockflow.fulfillment.internal.repository.DispatchLoadShipmentJpaRepository members,
                                 DeliveryRecords deliveries) {
        this.deliveries = deliveries;
        this.customers = customers;
        this.orders = orders;
        this.shipments = shipments;
        this.loads = loads;
        this.milestones = milestones;
        this.loaded = loaded;
        this.members = members;
    }

    /**
     * The vehicles of one of the signed-in customer's own orders, in the order they left.
     *
     * @throws BusinessException {@code CUSTOMER_NOT_FOUND} for a sign-in without a customer; {@code NOT_FOUND} for
     *         another customer's order or none
     */
    public List<Vehicle> vehicles(UUID orderId, CurrentUser user) {
        CustomerSummary customer = customers.findByUserId(user.userId())
                .orElseThrow(() -> new BusinessException(ErrorCode.CUSTOMER_NOT_FOUND));
        OrderSummary order = orders.findById(orderId).filter(o -> customer.customerId().equals(o.customerId()))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No order with id " + orderId));
        Map<UUID, ShipmentJpaEntity> ofOrder = shipments.findByOrderIdOrderByReadyAtAscIdAsc(order.orderId()).stream()
                .collect(Collectors.toMap(ShipmentJpaEntity::getId, Function.identity(), (a, b) -> a,
                        LinkedHashMap::new));
        if (ofOrder.isEmpty()) {
            return List.of();
        }
        // The vehicles carrying the order's shipments (one each since BR-56; several for a legacy LP-3 shipment): each
        // trip's manifest - since the handover stopped scanning parcels (04/12/2026) it is the only record of a legacy
        // shipment on every vehicle but its last - plus the parcels scanned onto a load before that, and the one each shipment that left records (a
        // shipment of the parcel era has no parcel rows on a load).
        Map<UUID, Set<UUID>> shipmentsByLoad = new LinkedHashMap<>();
        members.findByShipmentIdInAndActiveTrue(ofOrder.keySet()).forEach(m -> shipmentsByLoad
                .computeIfAbsent(m.getLoadId(), k -> new java.util.LinkedHashSet<>()).add(m.getShipmentId()));
        loaded.findByShipmentIdInAndActiveTrue(ofOrder.keySet()).forEach(p -> shipmentsByLoad
                .computeIfAbsent(p.getLoadId(), k -> new java.util.LinkedHashSet<>()).add(p.getShipmentId()));
        ofOrder.values().stream().filter(s -> s.getLoadId() != null).forEach(s -> shipmentsByLoad
                .computeIfAbsent(s.getLoadId(), k -> new java.util.LinkedHashSet<>()).add(s.getId()));
        List<DispatchLoadJpaEntity> left = loads.findByIdIn(shipmentsByLoad.keySet()).stream()
                .filter(l -> l.getStatus().hasLeft() && l.getDispatchedAt() != null)
                .sorted(Comparator.comparing(DispatchLoadJpaEntity::getDispatchedAt)
                        .thenComparing(DispatchLoadJpaEntity::getId)).toList();
        if (left.isEmpty()) {
            return List.of();
        }
        Map<UUID, List<Milestone>> journeys = new LinkedHashMap<>();
        milestones.findByLoadIdInOrderByRecordedAtAscIdAsc(left.stream().map(DispatchLoadJpaEntity::getId).toList())
                .stream()
                .filter(m -> SHOWN.contains(m.getMilestone()))
                .filter(m -> m.getShipmentId() == null || ofOrder.containsKey(m.getShipmentId()))
                .sorted(Comparator.comparing(TrackingMilestoneJpaEntity::happenedAt)
                        .thenComparing(TrackingMilestoneJpaEntity::getId))
                .forEach(m -> journeys.computeIfAbsent(m.getLoadId(), k -> new java.util.ArrayList<>())
                        .add(new Milestone(m.getMilestone(), m.happenedAt(), m.getShipmentId() == null ? null
                                : ofOrder.get(m.getShipmentId()).getCode())));
        Map<UUID, DeliveryRecords.StopRecord> records = deliveries.stopRecords(ofOrder.values().stream()
                .filter(s -> s.getStatus() == com.stockflow.fulfillment.internal.domain.ShipmentStatus
                        .DELIVERED_WITH_EXCEPTIONS).map(ShipmentJpaEntity::getId).toList());
        return left.stream().map(load -> new Vehicle(load.getCode(), load.getWaybillNo(), load.getVehiclePlate(), load.getDispatchedAt(),
                journeys.getOrDefault(load.getId(), List.of()),
                shipmentsByLoad.get(load.getId()).stream().map(ofOrder::get).filter(Objects::nonNull)
                        .map(s -> {
                            DeliveryRecords.StopRecord r = records.get(s.getId());
                            return new ShipmentProgress(s.getCode(), s.getStatus().name(), s.getOutcomeAt(),
                                    r == null ? null : r.receivedCartons(),
                                    r == null ? null : r.refusedCartons() + r.missingCartons());
                        }).toList(),
                load.getDriverUserId() == null ? null : load.getDriverName()))
                .toList();
    }
}
