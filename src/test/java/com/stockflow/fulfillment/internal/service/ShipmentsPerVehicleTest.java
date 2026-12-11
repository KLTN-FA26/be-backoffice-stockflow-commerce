package com.stockflow.fulfillment.internal.service;

import com.stockflow.fulfillment.internal.domain.LoadPlan;
import com.stockflow.fulfillment.internal.domain.PackageStatus;
import com.stockflow.fulfillment.internal.domain.Shipment;
import com.stockflow.fulfillment.internal.domain.ShipmentStatus;
import com.stockflow.fulfillment.internal.entity.PackageJpaEntity;
import com.stockflow.fulfillment.internal.entity.ShipmentJpaEntity;
import com.stockflow.fulfillment.internal.repository.PackageJpaRepository;
import com.stockflow.fulfillment.internal.repository.ShipmentJpaRepository;
import com.stockflow.fulfillment.internal.repository.ShipmentLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static com.stockflow.fulfillment.internal.service.FulfillmentFixtures.NOW;
import static com.stockflow.fulfillment.internal.service.FulfillmentFixtures.WAREHOUSE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * One shipment per vehicle (kltn-docs 09 §4.2 step 5, BR-15, BR-56; owner decision XR-7, 11/12/2026): a confirmed
 * plan's shipment placed on several vehicles keeps its first vehicle's cartons, and each other vehicle's cartons become
 * a new shipment waiting for dispatch; the plan's members and the cartons follow, and the left-behind split still runs
 * at the first handover.
 */
class ShipmentsPerVehicleTest {

    private final ShipmentJpaRepository shipments = mock(ShipmentJpaRepository.class);
    private final PackageJpaRepository packages = mock(PackageJpaRepository.class);
    private final ShipmentTimeline timeline = mock(ShipmentTimeline.class);
    private final LoadPlanParcels parcels = mock(LoadPlanParcels.class);
    private final ShipmentsPerVehicle perVehicle = new ShipmentsPerVehicle(shipments, packages, timeline, parcels);
    private final UUID by = UUID.randomUUID();

    private FulfillmentFixtures.PlannedPlan planned;
    private LoadPlan plan;
    private ShipmentJpaEntity row;
    private final List<PackageJpaEntity> cartons = new ArrayList<>();

    @BeforeEach
    void readsAsTheRepositoriesWould() {
        when(parcels.ordersOf(any())).thenReturn(Map.of());
        when(shipments.countByOrderId(any())).thenReturn(1L);
        when(packages.findByShipmentIdOrderByPackageNoAsc(any())).thenAnswer(call -> cartons.stream()
                .filter(p -> call.getArgument(0).equals(p.getShipmentId())).toList());
        when(packages.findAllById(any())).thenAnswer(call -> {
            Collection<UUID> ids = call.getArgument(0);
            return cartons.stream().filter(p -> ids.contains(p.getId())).toList();
        });
    }

    /** A plan of one shipment's {@code cubes} 1 m cubes on trucks holding two each, confirmed by the domain. */
    private void confirmed(int cubes, int trucks) {
        planned = FulfillmentFixtures.plannedPlan(cubes, trucks);
        plan = planned.plan();
        if (!plan.unplacedPackageIds().isEmpty()) {
            plan.acknowledgeUnplaced(planned.dispatcher(), NOW, null, planned.cartons());
        }
        plan.confirm(planned.dispatcher(), NOW, planned.cartons());
        Shipment shipment = Shipment.restore(new Shipment.Snapshot(planned.shipmentId(), "SO-0042-S1", UUID.randomUUID(),
                UUID.randomUUID(), WAREHOUSE, UUID.randomUUID(), cubes, false, null, ShipmentStatus.READY_TO_DISPATCH,
                NOW, null, null, null, null, null, null, null, null, null));
        row = ShipmentJpaEntity.of(shipment);
        int no = 1;
        for (LoadPlan.Member m : plan.members()) {
            PackageJpaEntity carton = new PackageJpaEntity(m.packageId(), UUID.randomUUID(), no, "PKG-" + no++);
            FulfillmentFixtures.applyCarton(carton, PackageStatus.SEALED, planned.shipmentId(), new BigDecimal("100"),
                    new BigDecimal("100"), new BigDecimal("100"), new BigDecimal("100"));
            cartons.add(carton);
        }
    }

    private Map<UUID, ShipmentJpaEntity> locked() {
        Map<UUID, ShipmentJpaEntity> out = new HashMap<>();
        out.put(row.getId(), row);
        return out;
    }

    private Set<UUID> placedOn(int seq) {
        return plan.requireVehicle(seq).placements().stream().map(LoadPlan.Placed::packageId)
                .collect(Collectors.toSet());
    }

    private UUID memberShipment(UUID packageId) {
        return plan.members().stream().filter(m -> m.packageId().equals(packageId)).findFirst().orElseThrow()
                .shipmentId();
    }

    private UUID cartonShipment(UUID packageId) {
        return cartons.stream().filter(p -> p.getId().equals(packageId)).findFirst().orElseThrow().getShipmentId();
    }

    /** The shipments written, in order: the new ones, then the one that kept its first vehicle. */
    private List<ShipmentJpaEntity> written(int times) {
        ArgumentCaptor<ShipmentJpaEntity> saved = ArgumentCaptor.forClass(ShipmentJpaEntity.class);
        verify(shipments, times(times)).saveAndFlush(saved.capture());
        return saved.getAllValues();
    }

    @Test
    @DisplayName("two vehicles: the shipment keeps vehicle 1's cartons, vehicle 2's become a new READY_TO_DISPATCH "
            + "shipment of the same order, check session and warehouse; the plan's members and the cartons follow")
    void twoVehicles() {
        confirmed(4, 2);

        ShipmentsPerVehicle.Split split = perVehicle.split(plan, locked(), by, NOW);
        perVehicle.moveParcels(split);

        List<ShipmentJpaEntity> saved = written(2);
        ShipmentJpaEntity own = saved.get(0);
        assertThat(saved.get(1)).isSameAs(row);
        assertThat(row.getPackageCount()).as("vehicle 1's two cartons").isEqualTo(2);
        assertThat(own.getPackageCount()).isEqualTo(2);
        assertThat(own.getStatus()).isEqualTo(ShipmentStatus.READY_TO_DISPATCH);
        assertThat(own.getOrderId()).isEqualTo(row.getOrderId());
        assertThat(own.getPackId()).as("the same check session, so the same delivery batch").isEqualTo(row.getPackId());
        assertThat(own.getWarehouseId()).isEqualTo(row.getWarehouseId());
        assertThat(own.getCode()).isEqualTo("SO-0042-S2");
        assertThat(own.getPartialNote()).contains("SO-0042-S1").contains(plan.code()).contains("vehicle 2");
        assertThat(split.parcelsOf()).containsOnlyKeys(own.getId());
        placedOn(1).forEach(id -> {
            assertThat(memberShipment(id)).isEqualTo(row.getId());
            assertThat(cartonShipment(id)).isEqualTo(row.getId());
        });
        placedOn(2).forEach(id -> {
            assertThat(memberShipment(id)).isEqualTo(own.getId());
            assertThat(cartonShipment(id)).isEqualTo(own.getId());
        });
        assertThat(plan.shipmentsSpanningVehicles()).as("each vehicle carries whole shipments").isEmpty();
        ArgumentCaptor<Shipment> announced = ArgumentCaptor.forClass(Shipment.class);
        verify(timeline).record(announced.capture(), eq(null), eq(null), eq("SO-0042"), eq(null));
        assertThat(announced.getValue().id()).isEqualTo(own.getId());
        verify(packages).flush();
    }

    @Test
    @DisplayName("three vehicles: two new shipments, numbered after the order's shipments, vehicles 2 and 3")
    void threeVehicles() {
        confirmed(6, 3);
        when(shipments.countByOrderId(row.getOrderId())).thenReturn(1L, 2L);

        perVehicle.moveParcels(perVehicle.split(plan, locked(), by, NOW));

        List<ShipmentJpaEntity> saved = written(3);
        assertThat(saved.get(0).getCode()).isEqualTo("SO-0042-S2");
        assertThat(saved.get(1).getCode()).isEqualTo("SO-0042-S3");
        assertThat(saved.get(0).getPackageCount()).isEqualTo(2);
        assertThat(saved.get(1).getPackageCount()).isEqualTo(2);
        assertThat(row.getPackageCount()).isEqualTo(2);
        placedOn(2).forEach(id -> assertThat(cartonShipment(id)).isEqualTo(saved.get(0).getId()));
        placedOn(3).forEach(id -> assertThat(cartonShipment(id)).isEqualTo(saved.get(1).getId()));
        placedOn(1).forEach(id -> assertThat(cartonShipment(id)).isEqualTo(row.getId()));
        assertThat(plan.shipmentsSpanningVehicles()).isEmpty();
    }

    @Test
    @DisplayName("a code already taken (a shipment cancelled in between) is skipped: uk_shipment_code never trips")
    void codeTakenIsSkipped() {
        confirmed(4, 2);
        when(shipments.existsByCode("SO-0042-S2")).thenReturn(true);

        perVehicle.split(plan, locked(), by, NOW);

        assertThat(written(2).get(0).getCode()).isEqualTo("SO-0042-S3");
    }

    @Test
    @DisplayName("a shipment wholly on one vehicle is not touched: nothing written, announced or moved")
    void wholeOnOneVehicle() {
        confirmed(2, 1);

        ShipmentsPerVehicle.Split split = perVehicle.split(plan, locked(), by, NOW);
        perVehicle.moveParcels(split);

        assertThat(split.isEmpty()).isTrue();
        verifyNoInteractions(shipments, packages, timeline);
        assertThat(row.getPackageCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("of two shipments, the one on several vehicles is split and the one wholly on vehicle 3 is untouched")
    void onlyTheSpreadShipmentIsSplit() {
        confirmed(6, 3);
        UUID other = UUID.randomUUID();
        // Vehicle 3 carries another shipment's cartons (as if the plan had two shipments from the start).
        plan.moveToShipment(placedOn(3), other);
        cartons.stream().filter(p -> placedOn(3).contains(p.getId())).forEach(p -> p.moveToShipment(other));

        perVehicle.moveParcels(perVehicle.split(plan, locked(), by, NOW));

        List<ShipmentJpaEntity> saved = written(2);
        assertThat(saved.get(1)).isSameAs(row);
        assertThat(saved).extracting(ShipmentJpaEntity::getId).doesNotContain(other);
        placedOn(3).forEach(id -> assertThat(cartonShipment(id)).isEqualTo(other));
        placedOn(2).forEach(id -> assertThat(cartonShipment(id)).isEqualTo(saved.get(0).getId()));
        assertThat(row.getPackageCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("left behind and split together: the left-behind carton stays with the shipment that kept vehicle 1, "
            + "and the first handover splits it off from that one")
    void leftBehindAndSplitTogether() {
        confirmed(5, 2);
        UUID leftOver = plan.members().stream().filter(m -> !m.active()).findFirst().orElseThrow().packageId();

        perVehicle.moveParcels(perVehicle.split(plan, locked(), by, NOW));

        assertThat(row.getPackageCount()).as("vehicle 1's two and the one left behind").isEqualTo(3);
        assertThat(cartonShipment(leftOver)).isEqualTo(row.getId());
        assertThat(memberShipment(leftOver)).isEqualTo(row.getId());

        // The first handover: the left-behind split, as DispatchService runs it.
        ShipmentLocks locks = mock(ShipmentLocks.class);
        when(locks.lock(Set.of(row.getId()))).thenReturn(List.of(row));
        new LeftBehindParcels(shipments, locks, packages, timeline, parcels).splitOff(plan, by, NOW);

        assertThat(row.getPackageCount()).as("vehicle 1's two").isEqualTo(2);
        assertThat(cartonShipment(leftOver)).isNotEqualTo(row.getId());
        placedOn(1).forEach(id -> assertThat(cartonShipment(id)).isEqualTo(row.getId()));
    }

    @Test
    @DisplayName("a plan reopened after its split keeps the split shipments: confirmed again with the same layout, "
            + "nothing more is split")
    void reopenKeepsTheSplit() {
        confirmed(4, 2);
        perVehicle.moveParcels(perVehicle.split(plan, locked(), by, NOW));
        UUID own = memberShipment(placedOn(2).iterator().next());
        org.mockito.Mockito.clearInvocations(shipments, packages, timeline);

        plan.reopen("a truck broke down", false, by, NOW);
        assertThat(memberShipment(placedOn(2).iterator().next())).as("still the shipment split off").isEqualTo(own);
        plan.confirm(by, NOW, planned.cartons());
        ShipmentsPerVehicle.Split again = perVehicle.split(plan, locked(), by, NOW);

        assertThat(again.isEmpty()).isTrue();
        verify(shipments, never()).saveAndFlush(any());
        verifyNoInteractions(timeline);
    }

    @Test
    @DisplayName("a shipment the caller did not lock is never split: the confirmation locks every leaving shipment first")
    void anUnlockedShipmentIsRefused() {
        confirmed(4, 2);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> perVehicle.split(plan, Map.of(), by, NOW))
                .isInstanceOf(IllegalStateException.class);
        verify(shipments, never()).saveAndFlush(any());
    }
}
