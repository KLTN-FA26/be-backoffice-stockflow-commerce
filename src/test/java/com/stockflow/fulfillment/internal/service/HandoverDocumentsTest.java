package com.stockflow.fulfillment.internal.service;

import com.stockflow.support.TripAssignments;
import com.stockflow.common.domain.Money;
import com.stockflow.fulfillment.internal.domain.DispatchLoad;
import com.stockflow.fulfillment.internal.domain.LoadPlan;
import com.stockflow.fulfillment.internal.domain.PackageStatus;
import com.stockflow.fulfillment.internal.domain.Shipment;
import com.stockflow.fulfillment.internal.domain.ShipmentStatus;
import com.stockflow.fulfillment.internal.entity.DispatchLoadDocumentPrintJpaEntity;
import com.stockflow.fulfillment.internal.entity.DispatchLoadJpaEntity;
import com.stockflow.fulfillment.internal.entity.LoadPlanJpaEntity;
import com.stockflow.fulfillment.internal.entity.PackageJpaEntity;
import com.stockflow.fulfillment.internal.entity.ShipmentJpaEntity;
import com.stockflow.fulfillment.internal.domain.LoadStatus;
import com.stockflow.fulfillment.internal.repository.DispatchLoadDocumentConfirmationJpaRepository;
import com.stockflow.fulfillment.internal.repository.DispatchLoadDocumentPrintItemJpaRepository;
import com.stockflow.fulfillment.internal.repository.DispatchLoadDocumentPrintJpaRepository;
import com.stockflow.fulfillment.internal.repository.PackageJpaRepository;
import com.stockflow.fulfillment.internal.repository.ParcelContents;
import com.stockflow.fulfillment.internal.repository.ShipmentJpaRepository;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.OrderSummary;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static com.stockflow.fulfillment.internal.service.FulfillmentFixtures.NOW;
import static com.stockflow.fulfillment.internal.service.FulfillmentFixtures.WAREHOUSE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What a vehicle's handover document pack says and when it stops being true (kltn-docs 09 BR-37, decision XUAT4-INLAI):
 * the documents in page order, and the SHA-256 of the shipments, the parcels placed on the vehicle, the delivery
 * addresses, the driver, the plate and the waybill number - changed by any of them, and by nothing else (a label printed
 * again changes no paper of the pack).
 */
class HandoverDocumentsTest {

    private final ShipmentJpaRepository shipments = mock(ShipmentJpaRepository.class);
    private final PackageJpaRepository packages = mock(PackageJpaRepository.class);
    private final ParcelContents parcelContents = mock(ParcelContents.class);
    private final OrderService orders = mock(OrderService.class);
    private final DispatchLoadDocumentPrintJpaRepository prints = mock(DispatchLoadDocumentPrintJpaRepository.class);
    private final DispatchLoadDocumentPrintItemJpaRepository items = mock(DispatchLoadDocumentPrintItemJpaRepository.class);
    private final HandoverDocuments docs = new HandoverDocuments(shipments, packages, parcelContents, orders,
            mock(IdentityService.class), prints, items, mock(DispatchLoadDocumentConfirmationJpaRepository.class));

    private final UUID by = UUID.randomUUID();
    private FulfillmentFixtures.PlannedPlan planned;
    private LoadPlan plan;
    private LoadPlan.Vehicle vehicle;
    private PlanVehicles.PlanOfLoad ctx;

    /** Two orders - 'SO-0002' first in the list, 'SO-0001' second - each with a shipment and its placed parcel. */
    private record Setup(ShipmentJpaEntity s2, ShipmentJpaEntity s1a, OrderSummary order1, OrderSummary order2) { }

    private Setup setup;
    private DispatchLoad load;
    private DispatchLoad.Crew crew;
    private DispatchLoadJpaEntity header;

    @BeforeEach
    void aBookedVehicle() {
        planned = FulfillmentFixtures.plannedPlan(2, 1);
        plan = planned.plan();
        plan.confirm(planned.dispatcher(), NOW, planned.cartons());
        vehicle = plan.activeVehicles().getFirst();
        LoadPlanJpaEntity planHeader = new LoadPlanJpaEntity(plan.snapshot());
        ctx = new PlanVehicles.PlanOfLoad(planHeader, plan, vehicle);

        UUID order1 = UUID.randomUUID();
        UUID order2 = UUID.randomUUID();
        ShipmentJpaEntity s2 = shipment(order2, "SO-0002-S1");
        ShipmentJpaEntity s1a = shipment(order1, "SO-0001-S1");
        setup = new Setup(s2, s1a, order("SO-0001", order1, "1 Đường A"), order("SO-0002", order2, "2 Đường B"));
        when(orders.findById(order1)).thenReturn(Optional.of(setup.order1()));
        when(orders.findById(order2)).thenReturn(Optional.of(setup.order2()));
        load = DispatchLoad.planFullTruckload(UUID.randomUUID(), "LD-0001", UUID.randomUUID(), WAREHOUSE, vehicle.id());
        for (ShipmentJpaEntity row : List.of(s2, s1a)) {
            load.addShipment(new DispatchLoad.ShipmentFacts(row.getId(), row.getCode(), WAREHOUSE,
                    ShipmentStatus.READY_TO_DISPATCH, null), by, NOW);
        }
        crew = TripAssignments.crew("51C-123.45", "Tai", "0912000001");
        load.assign(crew, null, by, NOW);
        header = new DispatchLoadJpaEntity(load.snapshot());
        header.apply(load.snapshot());
        // The plan's two parcels, one per shipment, placed on the vehicle.
        List<UUID> placed = new ArrayList<>(vehicle.placements().stream().map(LoadPlan.Placed::packageId).toList());
        List<PackageJpaEntity> parcels = new ArrayList<>();
        List<ShipmentJpaEntity> rows = List.of(s2, s1a);
        for (int i = 0; i < placed.size(); i++) {
            PackageJpaEntity parcel = new PackageJpaEntity(placed.get(i), UUID.randomUUID(), i + 1, "SO-C" + (i + 1));
            FulfillmentFixtures.applyCarton(parcel, PackageStatus.SEALED, rows.get(i).getId(), new BigDecimal("10"),
                    new BigDecimal("40"), new BigDecimal("30"), new BigDecimal("25"));
            parcels.add(parcel);
        }
        when(shipments.findByIdIn(any())).thenReturn(rows);
        when(packages.findByShipmentIdIn(any())).thenReturn(parcels);
    }

    private ShipmentJpaEntity shipment(UUID orderId, String code) {
        Shipment s = Shipment.ready(UUID.randomUUID(), code, orderId, UUID.randomUUID(), WAREHOUSE, null, 1, null, by, NOW);
        return FulfillmentFixtures.row(s);
    }

    private static OrderSummary order(String number, UUID id, String line1) {
        var address = new OrderSummary.AddressSummary("Công ty", "0901", line1, null, "01", "Phường 1", "79",
                "Thành phố Hồ Chí Minh", "VN", null);
        return new OrderSummary(id, number, UUID.randomUUID(), OrderStatus.PACKED, Money.vnd(1), List.of(), NOW, null,
                null, null, null, null, null, address, null, WAREHOUSE, NOW, null);
    }

    private HandoverDocuments.Contents contents() {
        return docs.contents(header, load, ctx);
    }

    @Test
    @DisplayName("the contents: shipments by order number, each with the parcels the plan placed on this vehicle, by label "
            + "code")
    void theContents() {
        var contents = contents();

        assertThat(contents.shipments()).extracting(s -> s.shipment().getCode())
                .containsExactly("SO-0001-S1", "SO-0002-S1");
        assertThat(contents.shipments()).allSatisfy(s -> assertThat(s.parcels()).hasSize(1));
        assertThat(contents.orders()).extracting(OrderSummary::orderNumber).containsExactly("SO-0001", "SO-0002");
        assertThat(contents.parcels()).hasSize(2);
    }

    @Test
    @DisplayName("a parcel the plan did not place on this vehicle is not on the pack")
    void onlyWhatThePlanPlacedHere() {
        PackageJpaEntity elsewhere = new PackageJpaEntity(UUID.randomUUID(), UUID.randomUUID(), 9, "SO-C9");
        FulfillmentFixtures.applyCarton(elsewhere, PackageStatus.SEALED, setup.s2().getId(), new BigDecimal("10"),
                new BigDecimal("40"), new BigDecimal("30"), new BigDecimal("25"));
        List<PackageJpaEntity> all = new ArrayList<>(packages.findByShipmentIdIn(List.of()));
        all.add(elsewhere);
        when(packages.findByShipmentIdIn(any())).thenReturn(all);

        assertThat(contents().parcels()).extracting(PackageJpaEntity::getLabelCode).doesNotContain("SO-C9");
    }

    @Test
    @DisplayName("the pack's documents in page order: a voucher per order by number, the manifest, a delivery note per "
            + "shipment by order number then code, the loading sheet - each with the code the screen names it by")
    void theDocuments() {
        var found = docs.documents(contents());

        assertThat(found).extracting(HandoverDocuments.Doc::kind).containsExactly("ISSUE_VOUCHER", "ISSUE_VOUCHER",
                "MANIFEST", "DELIVERY_NOTE", "DELIVERY_NOTE", "LOADING_SHEET");
        assertThat(found).extracting(HandoverDocuments.Doc::refCode).containsExactly("LD-0001/SO-0001",
                "LD-0001/SO-0002", "LD-0001", "SO-0001-S1", "SO-0002-S1",
                plan.code() + " #" + vehicle.seq());
        assertThat(found.get(0).key()).isEqualTo("ISSUE_VOUCHER:" + setup.order1().orderId());
        assertThat(found.get(2).key()).isEqualTo("MANIFEST");
        assertThat(found.get(3).key()).isEqualTo("DELIVERY_NOTE:" + setup.s1a().getId());
        assertThat(found.get(5).key()).isEqualTo("LOADING_SHEET");
        assertThat(found).extracting(HandoverDocuments.Doc::key).doesNotHaveDuplicates();
    }

    @Test
    @DisplayName("the hash is a SHA-256 in hex, the same for the same vehicle read twice")
    void theHashIsStable() {
        String first = docs.hash(contents());

        assertThat(first).matches("[0-9a-f]{64}");
        assertThat(docs.hash(contents())).isEqualTo(first);
    }

    @Test
    @DisplayName("a shipment taken off, a parcel removed, a delivery address, the driver, the plate or the waybill number "
            + "changed: the hash differs - printing a label again does not")
    void whatChangesThePaper() {
        String before = docs.hash(contents());

        // A shipment withdrawn from the manifest.
        DispatchLoad fewer = DispatchLoad.restore(load.snapshot());
        fewer.withdrawShipment(setup.s2().getId(), "removed", NOW);
        assertThat(docs.hash(docs.contents(header, fewer, ctx))).as("a shipment taken off").isNotEqualTo(before);

        // A parcel no longer shipping (removed as damaged).
        List<PackageJpaEntity> parcels = new ArrayList<>(packages.findByShipmentIdIn(List.of()));
        PackageJpaEntity removed = parcels.getFirst();
        FulfillmentFixtures.applyCarton(removed, PackageStatus.TO_CHECK, removed.getShipmentId(), null, null, null, null);
        assertThat(docs.hash(contents())).as("a parcel off the vehicle").isNotEqualTo(before);
        FulfillmentFixtures.applyCarton(removed, PackageStatus.SEALED, removed.getShipmentId(), new BigDecimal("10"),
                new BigDecimal("40"), new BigDecimal("30"), new BigDecimal("25"));
        assertThat(docs.hash(contents())).as("and back").isEqualTo(before);

        // A delivery address.
        UUID orderId = setup.order1().orderId();
        when(orders.findById(orderId)).thenReturn(Optional.of(order("SO-0001", orderId, "9 Đường Khác")));
        assertThat(docs.hash(contents())).as("an address").isNotEqualTo(before);
        when(orders.findById(orderId)).thenReturn(Optional.of(setup.order1()));

        // Assigned again (BR-37, XR-2): another driver, another vehicle - even under the same name or plate - or the
        // driver's phone copied anew.
        DispatchLoad otherDriver = DispatchLoad.restore(load.snapshot());
        otherDriver.assign(new DispatchLoad.Crew(crew.vehicleId(), crew.vehiclePlate(), UUID.randomUUID(), "Hùng",
                crew.driverPhone()), null, by, NOW);
        assertThat(docs.hash(docs.contents(header, otherDriver, ctx))).as("the driver").isNotEqualTo(before);
        DispatchLoad sameName = DispatchLoad.restore(load.snapshot());
        sameName.assign(new DispatchLoad.Crew(crew.vehicleId(), crew.vehiclePlate(), UUID.randomUUID(),
                crew.driverName(), crew.driverPhone()), null, by, NOW);
        assertThat(docs.hash(docs.contents(header, sameName, ctx))).as("another driver of the same name")
                .isNotEqualTo(before);
        DispatchLoad replated = DispatchLoad.restore(load.snapshot());
        replated.assign(new DispatchLoad.Crew(UUID.randomUUID(), "51D-999.99", crew.driverUserId(),
                crew.driverName(), crew.driverPhone()), null, by, NOW);
        String replatedHash = docs.hash(docs.contents(header, replated, ctx));
        assertThat(replatedHash).as("the plate").isNotEqualTo(before);
        DispatchLoad samePlate = DispatchLoad.restore(load.snapshot());
        samePlate.assign(new DispatchLoad.Crew(UUID.randomUUID(), crew.vehiclePlate(), crew.driverUserId(),
                crew.driverName(), crew.driverPhone()), null, by, NOW);
        assertThat(docs.hash(docs.contents(header, samePlate, ctx))).as("another vehicle under the same plate")
                .isNotEqualTo(before);
        DispatchLoad rephoned = DispatchLoad.restore(load.snapshot());
        rephoned.assign(new DispatchLoad.Crew(crew.vehicleId(), crew.vehiclePlate(), crew.driverUserId(),
                crew.driverName(), "0912999999"), null, by, NOW);
        assertThat(docs.hash(docs.contents(header, rephoned, ctx))).as("the driver's phone").isNotEqualTo(before);
        DispatchLoad again = DispatchLoad.restore(load.snapshot());
        assertThat(again.assign(crew, null, by, NOW.plusSeconds(60))).as("the same crew again").isFalse();
        assertThat(docs.hash(docs.contents(header, again, ctx))).as("changes nothing").isEqualTo(before);

        // A label printed again: the label version is not part of it.
        PackageJpaEntity relabelled = packages.findByShipmentIdIn(List.of()).getFirst();
        FulfillmentFixtures.applyCarton(relabelled, PackageStatus.SEALED, relabelled.getShipmentId(),
                new BigDecimal("10"), new BigDecimal("40"), new BigDecimal("30"), new BigDecimal("25"));
        relabelled.applyCarton(PackageStatus.LABELED, NOW, by, NOW, by, 7, new BigDecimal("10"), new BigDecimal("40"),
                new BigDecimal("30"), new BigDecimal("25"), null, true, relabelled.getShipmentId(), null, null, null,
                null);
        assertThat(docs.hash(contents())).as("a label printed again").isEqualTo(before);
    }

    @Test
    @DisplayName("the labels still to print: a carton labelled the old way, named by its newest label code")
    void labelsToReprint() {
        assertThat(docs.labelsToReprint(contents())).isEmpty();
        PackageJpaEntity legacy = packages.findByShipmentIdIn(List.of()).get(1);
        legacy.applyCarton(PackageStatus.LABELED, NOW, by, NOW, by, 2, new BigDecimal("10"), new BigDecimal("40"),
                new BigDecimal("30"), new BigDecimal("25"), null, true, legacy.getShipmentId(), null, null, null, null,
                null, null, null, true);
        // The parcel is a repack-style row (no pick line) in this fixture: only a carton is asked about.
        org.springframework.test.util.ReflectionTestUtils.setField(legacy, "pickLineId", UUID.randomUUID());

        assertThat(docs.labelsToReprint(contents())).containsExactly(legacy.getLabelCode() + "-V2");
    }

    @Test
    @DisplayName("the screen's pack: none while nothing was printed; once printed the print's documents; current while the "
            + "load hashes to it, outdated after a change; a vehicle that left is current as it was and reads no contents")
    void thePackOnTheScreen() {
        UUID loadId = header.getId();
        when(prints.findFirstByLoadIdOrderByPrintedAtDescIdDesc(loadId)).thenReturn(Optional.empty());
        assertThat(docs.pack(loadId, LoadStatus.ASSIGNED, this::contents)).isEmpty();

        var print = new DispatchLoadDocumentPrintJpaEntity(UUID.randomUUID(), loadId, NOW, by,
                LoadStatus.ASSIGNED, docs.hash(contents()));
        when(prints.findFirstByLoadIdOrderByPrintedAtDescIdDesc(loadId)).thenReturn(Optional.of(print));
        when(items.findByPrintIdOrderBySeqAsc(print.getId())).thenReturn(List.of());
        assertThat(docs.pack(loadId, LoadStatus.ASSIGNED, this::contents)).get()
                .satisfies(p -> {
                    assertThat(p.printId()).isEqualTo(print.getId());
                    assertThat(p.current()).isTrue();
                });

        UUID orderId = setup.order1().orderId();
        when(orders.findById(orderId)).thenReturn(Optional.of(order("SO-0001", orderId, "9 Đường Khác")));
        assertThat(docs.pack(loadId, LoadStatus.ASSIGNED, this::contents)).get()
                .satisfies(p -> assertThat(p.current()).isFalse());

        assertThat(docs.pack(loadId, LoadStatus.DISPATCHED, () -> {
            throw new AssertionError("a vehicle that left reads no contents");
        })).get().satisfies(p -> assertThat(p.current()).isTrue());
    }
}
