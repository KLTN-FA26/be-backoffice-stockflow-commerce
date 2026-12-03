package com.stockflow.fulfillment.internal.service;

import com.stockflow.fulfillment.internal.entity.PackJpaEntity;
import com.stockflow.fulfillment.internal.entity.ShipmentJpaEntity;
import com.stockflow.fulfillment.internal.repository.LoadPlanJpaRepository;
import com.stockflow.fulfillment.internal.repository.LoadPlanPackageJpaRepository;
import com.stockflow.fulfillment.internal.repository.PackJpaRepository;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * What a screen needs beside a shipment (FE #61): the fulfillment task its cartons were checked in - where their
 * shipping labels are reprinted. (It also gave the order's currency for the COD amounts, which went with COD.)
 */
@Component
class ShipmentContext {

    /** The load plan a shipment is in (any of its parcels held by a live plan). */
    record PlanRef(UUID planId, String planCode) { }

    private final PackJpaRepository packs;
    private final LoadPlanPackageJpaRepository planMembers;
    private final LoadPlanJpaRepository plans;

    ShipmentContext(PackJpaRepository packs, LoadPlanPackageJpaRepository planMembers, LoadPlanJpaRepository plans) {
        this.packs = packs;
        this.planMembers = planMembers;
        this.plans = plans;
    }

    /**
     * Shipment id → the load plan holding its parcels now (09 BR-09: a parcel is in one live plan at a time); absent for
     * a shipment in none. The order page links to it.
     */
    Map<UUID, PlanRef> loadPlans(Collection<ShipmentJpaEntity> shipments) {
        var ids = shipments.stream().map(ShipmentJpaEntity::getId).collect(Collectors.toSet());
        if (ids.isEmpty()) {
            return Map.of();
        }
        Map<UUID, UUID> planOf = new HashMap<>();
        planMembers.findByShipmentIdInAndActiveTrue(ids).forEach(m -> planOf.putIfAbsent(m.getShipmentId(), m.getLoadPlanId()));
        if (planOf.isEmpty()) {
            return Map.of();
        }
        Map<UUID, String> codes = new HashMap<>();
        plans.findAllById(Set.copyOf(planOf.values())).forEach(p -> codes.put(p.getId(), p.getCode()));
        Map<UUID, PlanRef> out = new HashMap<>();
        planOf.forEach((shipment, plan) -> out.put(shipment, new PlanRef(plan, codes.get(plan))));
        return out;
    }

    /** Shipment id → task id (the pick its pack belongs to); absent for a shipment made without a pack. */
    Map<UUID, UUID> tasks(Collection<ShipmentJpaEntity> shipments) {
        var packIds = shipments.stream().map(ShipmentJpaEntity::getPackId).filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<UUID, UUID> pickOfPack = packIds.isEmpty() ? Map.of() : packs.findAllById(packIds).stream()
                .collect(Collectors.toMap(PackJpaEntity::getId, PackJpaEntity::getPickId));
        Map<UUID, UUID> tasks = new HashMap<>();
        shipments.forEach(s -> {
            if (s.getPackId() != null && pickOfPack.containsKey(s.getPackId())) {
                tasks.put(s.getId(), pickOfPack.get(s.getPackId()));
            }
        });
        return tasks;
    }
}
