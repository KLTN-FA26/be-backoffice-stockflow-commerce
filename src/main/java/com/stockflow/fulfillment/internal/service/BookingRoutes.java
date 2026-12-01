package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.fulfillment.internal.domain.DispatchLoad;
import com.stockflow.fulfillment.internal.domain.LoadStatus;
import com.stockflow.fulfillment.internal.entity.CarrierJpaEntity;
import com.stockflow.fulfillment.internal.entity.CarrierPickupPointJpaEntity;
import com.stockflow.fulfillment.internal.entity.DispatchLoadJpaEntity;
import com.stockflow.fulfillment.internal.entity.ShipmentJpaEntity;
import com.stockflow.fulfillment.internal.repository.CarrierBookingJpaRepository;
import com.stockflow.fulfillment.internal.repository.DispatchLoadStore;
import com.stockflow.fulfillment.internal.repository.ShipmentJpaRepository;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderSummary;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * What an API carrier is sent for a load: the pickup point and the drop-offs in the dispatcher's order (kltn-docs 09
 * §4.2 step 6, BR-29). One builder for both callers, so the price shown before booking (BR-30) is the price of exactly
 * what the booking then sends: the booking ({@link CarrierBookingService}) and the estimate preview
 * ({@link CarrierEstimatePreview}).
 *
 * <p>In two steps, as the booking always checked them: {@link #plannedVehicle} (the load may be booked, its plan is
 * confirmed, the carrier picks up at its warehouse), then {@link #route} (nothing left to scan off, every shipment once,
 * every drop-off in the pickup's province). The booking looks its service code up in between, so a load failing both
 * says the same thing it said before. Read-only; called inside the caller's transaction.</p>
 */
@Component
class BookingRoutes {

    private final PlanVehicles planVehicles;
    private final CarrierBookingJpaRepository bookings;
    private final DispatchLoadStore store;
    private final ShipmentJpaRepository shipments;
    private final OrderService orders;

    BookingRoutes(PlanVehicles planVehicles, CarrierBookingJpaRepository bookings, DispatchLoadStore store,
                  ShipmentJpaRepository shipments, OrderService orders) {
        this.planVehicles = planVehicles;
        this.bookings = bookings;
        this.store = store;
        this.shipments = shipments;
        this.orders = orders;
    }

    /**
     * The load's planned vehicle and the carrier's pickup point at its warehouse.
     *
     * @param vehicleTypeId the vehicle type the load plan put the load on: the one booked (BR-30)
     */
    record PlannedVehicle(CarrierPickupPointJpaEntity pickup, UUID vehicleTypeId, String vehicleTypeCode) { }

    /**
     * The route and the stops as the booking row records them.
     *
     * @param stops {@code seq}, {@code shipmentId}, {@code shipmentCode}, {@code address} per drop-off
     */
    record Route(List<CarrierBookingGateway.Stop> points, List<Map<String, Object>> stops) { }

    PlannedVehicle plannedVehicle(DispatchLoadJpaEntity header, CarrierJpaEntity carrier) {
        WarehouseScope.requireWarehouse(header.getWarehouseId());
        if (!carrier.isActive()) {
            throw new BusinessException(ErrorCode.CARRIER_INACTIVE,
                    "Carrier %s is no longer in use".formatted(carrier.getCode()));
        }
        if (header.getStatus() != LoadStatus.PLANNED || header.getLoadPlanVehicleId() == null) {
            throw new BusinessException(ErrorCode.INVALID_LOAD_TRANSITION, ("Load %s is %s: a vehicle is booked "
                    + "through the carrier's API from PLANNED - cancel the booking first").formatted(header.getCode(),
                    header.getStatus()));
        }
        PlanVehicles.PlanOfLoad ctx = planVehicles.read(header);
        PlanVehicles.requireConfirmed(ctx);
        CarrierPickupPointJpaEntity pickup = bookings.pickupPoint(carrier.getId(), header.getWarehouseId())
                .orElseThrow(() -> new BusinessException(ErrorCode.CARRIER_PICKUP_NOT_CONFIGURED, ("Carrier %s has no "
                        + "pickup point at this warehouse").formatted(carrier.getCode())));
        return new PlannedVehicle(pickup, ctx.vehicle().spec().typeId(), ctx.vehicle().spec().code());
    }

    /**
     * @param stopShipmentIds the dispatcher's order of the drop-offs; null: the manifest's order
     */
    Route route(DispatchLoadJpaEntity header, CarrierJpaEntity carrier, CarrierPickupPointJpaEntity pickup,
                List<UUID> stopShipmentIds) {
        DispatchLoad load = store.load(header);
        if (!load.pendingUnloads().isEmpty()) {
            // RTM-LOADCANCEL2: parcels of the truck the carrier called off are scanned off before an order is placed.
            throw new BusinessException(ErrorCode.LOAD_UNLOAD_PENDING, ("Load %s still has %d parcel(s) to scan off "
                    + "the vehicle before it is booked again").formatted(header.getCode(), load.pendingUnloads().size()));
        }
        List<UUID> manifest = load.activeShipments();
        if (manifest.isEmpty()) {
            throw new BusinessException(ErrorCode.LOAD_EMPTY,
                    "Load %s has no shipment on its manifest".formatted(header.getCode()));
        }
        List<UUID> order = stopShipmentIds == null ? manifest : stopShipmentIds;
        if (order.size() != manifest.size() || !new HashSet<>(order).equals(new HashSet<>(manifest))) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "The stops are the load's shipments, each once",
                    List.of(FieldError.of("stopShipmentIds", "exactly the shipments on the manifest")));
        }
        Map<UUID, ShipmentJpaEntity> rows = shipments.findByIdIn(new HashSet<>(order)).stream()
                .collect(Collectors.toMap(ShipmentJpaEntity::getId, Function.identity()));
        List<CarrierBookingGateway.Stop> points = new ArrayList<>();
        points.add(new CarrierBookingGateway.Stop(pickup.getAddress(), pickup.getContactName(),
                pickup.getContactPhone(), null, pickup.getGeo()));
        List<Map<String, Object>> stops = new ArrayList<>();
        int seq = 1;
        for (UUID shipmentId : order) {
            ShipmentJpaEntity shipment = rows.get(shipmentId);
            OrderSummary sold = orders.findById(shipment.getOrderId()).orElseThrow(() -> new BusinessException(
                    ErrorCode.NOT_FOUND, "No order for shipment " + shipment.getCode()));
            OrderSummary.AddressSummary address = sold.shippingAddress();
            if (address == null || !pickup.getProvinceCode().equals(address.provinceCode())) {
                throw new BusinessException(ErrorCode.CARRIER_STOP_OUT_OF_AREA, ("Shipment %s goes outside province "
                        + "%s, where carrier %s picks up: choose another carrier for this vehicle (E24)")
                        .formatted(shipment.getCode(), pickup.getProvinceCode(), carrier.getCode()),
                        List.of(FieldError.of("shipmentCode", shipment.getCode())));
            }
            String line = Stream.of(address.line1(), address.line2(), address.wardName(), address.provinceName())
                    .filter(part -> part != null && !part.isBlank()).collect(Collectors.joining(", "));
            String recipient = address.recipientName() != null ? address.recipientName() : sold.contactName();
            String phone = address.phone() != null ? address.phone() : sold.contactPhone();
            points.add(new CarrierBookingGateway.Stop(line, recipient, phone, shipment.getCode(), address.geo()));
            Map<String, Object> stop = new LinkedHashMap<>();
            stop.put("seq", seq++);
            stop.put("shipmentId", shipment.getId().toString());
            stop.put("shipmentCode", shipment.getCode());
            stop.put("address", line);
            stops.add(stop);
        }
        return new Route(List.copyOf(points), stops);
    }
}
