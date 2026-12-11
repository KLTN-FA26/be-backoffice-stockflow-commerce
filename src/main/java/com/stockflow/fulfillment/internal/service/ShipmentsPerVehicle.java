package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.id.Identifiers;
import com.stockflow.fulfillment.internal.domain.LoadPlan;
import com.stockflow.fulfillment.internal.domain.Shipment;
import com.stockflow.fulfillment.internal.entity.PackageJpaEntity;
import com.stockflow.fulfillment.internal.entity.ShipmentJpaEntity;
import com.stockflow.fulfillment.internal.repository.PackageJpaRepository;
import com.stockflow.fulfillment.internal.repository.ShipmentJpaRepository;
import com.stockflow.order.api.OrderSummary;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.UUID;

/**
 * <b>One shipment per vehicle</b> (kltn-docs 09 §4.2 step 5, BR-15, BR-56; owner decision XR-7, 11/12/2026): when a
 * load plan is confirmed, every shipment whose parcels the plan placed on more than one vehicle is split so that each
 * vehicle carries whole shipments only. The shipment keeps the parcels of its first vehicle (the lowest seq); for each
 * other vehicle its parcels there become a new shipment of the same order, check session (so the same delivery batch)
 * and warehouse, READY_TO_DISPATCH, with the next free code {@code <order number>-S<n>} and a note naming the shipment
 * it came from. A shipping carton's label names neither the shipment nor n/N (team plan 4C-6), so nothing is reprinted.
 *
 * <p>Why: the driver records the result, the proof of delivery and each carton's outcome per shipment (09 BR-50); a
 * shipment spread over several vehicles (the "LP-3" model, handed over only at its last vehicle) left the first
 * vehicle unable to record anything until the last one left, and could be delivered, partly refused and failed at
 * once. A plan reopened or cancelled afterwards leaves the split shipments as they are: smaller shipments of the same
 * order; confirmed again, a shipment spread over vehicles again is split again.</p>
 *
 * <p>Two steps around the plan's own write, in the confirmation's transaction and lock order (the plan's row, then the
 * leaving shipments' rows in id order - both taken by {@code LoadPlanService.confirm} - then the parcels' rows):
 * {@link #split} writes the new shipments and moves the plan's members to them, the caller stores the plan, then
 * {@link #moveParcels} moves the parcels' rows. The database lets a parcel held by a plan change shipment only to the
 * one its plan member already names (tg_package_in_load_plan, V20270330000100), and a member only to a waiting shipment
 * of the same order (tg_load_plan_package_check). Parcels the plan left behind stay with the original shipment: they
 * are split off at the plan's first handover, as before ({@link LeftBehindParcels}).</p>
 */
@Component
class ShipmentsPerVehicle {

    private static final Logger log = LoggerFactory.getLogger(ShipmentsPerVehicle.class);

    /** What {@link #split} made: per new shipment, the parcels that move to it. */
    record Split(Map<UUID, List<UUID>> parcelsOf) {

        static final Split NONE = new Split(Map.of());

        Split {
            parcelsOf = Map.copyOf(parcelsOf);
        }

        boolean isEmpty() {
            return parcelsOf.isEmpty();
        }
    }

    private final ShipmentJpaRepository shipments;
    private final PackageJpaRepository packages;
    private final ShipmentTimeline timeline;
    private final LoadPlanParcels parcels;

    ShipmentsPerVehicle(ShipmentJpaRepository shipments, PackageJpaRepository packages, ShipmentTimeline timeline,
                        LoadPlanParcels parcels) {
        this.shipments = shipments;
        this.packages = packages;
        this.timeline = timeline;
        this.parcels = parcels;
    }

    /**
     * Step 1, on a plan just confirmed and not yet stored: the shipments spread over several of its vehicles are split
     * (written, announced READY_TO_DISPATCH) and the plan's members of the parcels that move name their new shipment.
     *
     * @param locked the plan's leaving shipments, locked by the caller, by id
     * @return the parcels to move once the plan is stored; {@link Split#NONE} when every shipment is on one vehicle
     */
    Split split(LoadPlan plan, Map<UUID, ShipmentJpaEntity> locked, UUID by, Instant at) {
        Map<UUID, SortedMap<Integer, List<UUID>>> spanning = new TreeMap<>(plan.shipmentsSpanningVehicles());
        if (spanning.isEmpty()) {
            return Split.NONE;
        }
        List<ShipmentJpaEntity> rows = new ArrayList<>();
        spanning.keySet().forEach(id -> {
            ShipmentJpaEntity row = locked.get(id);
            if (row == null) {
                throw new IllegalStateException("Shipment %s of load plan %s was not locked before its split"
                        .formatted(id, plan.code()));
            }
            rows.add(row);
        });
        Map<UUID, OrderSummary> orders = parcels.ordersOf(rows);
        Map<UUID, List<UUID>> moves = new LinkedHashMap<>();
        for (ShipmentJpaEntity row : rows) {
            SortedMap<Integer, List<UUID>> byVehicle = spanning.get(row.getId());
            OrderSummary order = orders.get(row.getOrderId());
            String orderNumber = order != null ? order.orderNumber() : row.getCode().replaceFirst("-S\\d+$", "");
            int staying = (int) packages.findByShipmentIdOrderByPackageNoAsc(row.getId()).stream()
                    .filter(p -> p.getStatus().ships()).count();
            Shipment stays = row.toDomain();
            int first = byVehicle.firstKey();
            for (Map.Entry<Integer, List<UUID>> vehicle : byVehicle.tailMap(first + 1).entrySet()) {
                List<UUID> moving = List.copyOf(vehicle.getValue());
                staying -= moving.size();
                Shipment own = stays.splitOff(Identifiers.newId(), nextCode(orderNumber, row.getOrderId()),
                        Identifiers.newId(), moving.size(), staying, ("Split off shipment %s at the confirmation of "
                                + "load plan %s: its cartons on vehicle %d (one shipment per vehicle)")
                                .formatted(row.getCode(), plan.code(), vehicle.getKey()), by, at);
                shipments.saveAndFlush(ShipmentJpaEntity.of(own));
                timeline.record(own, null, order, orderNumber, null);
                plan.moveToShipment(moving, own.id());
                moves.put(own.id(), moving);
                log.info("Load plan {}: {} carton(s) of shipment {} on vehicle {} split off as shipment {}",
                        plan.code(), moving.size(), row.getCode(), vehicle.getKey(), own.code());
            }
            row.apply(stays);
            shipments.saveAndFlush(row);
        }
        return new Split(moves);
    }

    /** Step 2, once the plan is stored: each parcel follows its plan member to its new shipment. */
    void moveParcels(Split split) {
        if (split.isEmpty()) {
            return;
        }
        split.parcelsOf().forEach((shipmentId, ids) -> {
            for (PackageJpaEntity parcel : packages.findAllById(ids)) {
                parcel.moveToShipment(shipmentId);
                packages.save(parcel);
            }
        });
        packages.flush();
    }

    /** The order's next shipment code not yet taken (uk_shipment_code): its shipment count plus one, or later. */
    private String nextCode(String orderNumber, UUID orderId) {
        long n = shipments.countByOrderId(orderId) + 1;
        while (shipments.existsByCode(orderNumber + "-S" + n)) {
            n++;
        }
        return orderNumber + "-S" + n;
    }
}
