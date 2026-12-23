package com.stockflow.order;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.inventory.spi.PrintingWorkshops;
import com.stockflow.order.internal.domain.ProductionOrder;
import com.stockflow.order.internal.domain.ProductionOrderStatus;
import com.stockflow.order.internal.service.PlateSetService;
import com.stockflow.order.internal.service.ProductionOrderLabels;
import com.stockflow.order.internal.service.ProductionOrderService.WorkshopChoice;
import com.stockflow.order.internal.service.ProductionScheduleService;
import com.stockflow.order.internal.service.WorkshopOptionsService;
import com.stockflow.order.internal.service.WorkshopService;
import com.stockflow.procurement.internal.service.GoodsReceipts;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PlateSetRows;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.ProductionReceivables;
import com.stockflow.support.WarehousePrints;
import org.assertj.core.api.AbstractThrowableAssert;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A warehouse with two workshops (owner decision 2026-12-22, ADR-0023; design
 * {@code docs/superpowers/specs/2026-12-22-workshops-in-a-warehouse-design.md} §5): the coordinator says which workshop
 * makes which cartons, what one was given is never made again by the other, each prints only what it can, and each keeps
 * its own plates. Every order here is 20 cartons of each SKU, 12 in batch 1 and 8 in batch 2, nothing in stock.
 */
@IntegrationTest
@Import(PostgresContainer.class)
@TestPropertySource(properties = {"stockflow.upload-inspection.enabled=false",
        "stockflow.notification.email.customer.enabled=false"})
class SeveralWorkshopsIntegrationTest extends ProductionOrderDispatchFixtures {

    @Autowired WorkshopService workshops;
    @Autowired WorkshopOptionsService options;
    @Autowired ProductionOrderLabels labels;
    @Autowired ProductionScheduleService schedule;
    @Autowired PlateSetService plateSets;
    @Autowired PrintingWorkshops printingWorkshops;
    @Autowired GoodsReceipts receipts;

    /** The test's own warehouse: {@code screens} prints by screen, {@code offsets} by dry offset. */
    private Warehouse place;
    private UUID screens;
    private UUID offsets;

    @BeforeEach
    void twoWorkshops() {
        place = warehouse();
        tx.executeWithoutResult(s -> {
            screens = WarehousePrints.only(jdbc, place.id(), "SCREEN");
            offsets = WarehousePrints.another(jdbc, place.id(), "Xưởng offset", "DRY_OFFSET");
        });
    }

    // ---- fixtures ---------------------------------------------------------------------------------------------------

    /** Another SKU of the customer, whose design was approved to be printed by dry offset (the fixtures' is screen). */
    private IssuedSku offsetSku() throws Exception {
        IssuedSku issued = issueSku();
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");   // a snapshot never changes
            jdbc.update("UPDATE design.design_snapshot SET print_method_code = 'DRY_OFFSET', print_rule = "
                    + "jsonb_set(print_rule, '{methodCode}', '\"DRY_OFFSET\"') WHERE id = ?", issued.snapshotId());
        });
        return issued;
    }

    private UUID line(UUID orderId, IssuedSku of) {
        return jdbc.queryForObject("SELECT id FROM ordering.order_line WHERE order_id = ? AND sku = ?", UUID.class,
                orderId, of.sku());
    }

    private ProductionOrder drawUp(UUID orderId, int batch, UUID workshop, Map<UUID, Integer> cartons) {
        return productionOrders.drawUp(orderId, batch, new WorkshopChoice(workshop, cartons), coordinator);
    }

    /** Batch 1's 12 cartons at both workshops: both print by screen here. */
    private UUID screenOrder() {
        tx.executeWithoutResult(s -> jdbc.update("INSERT INTO ordering.workshop_print_method (workshop_id, "
                + "print_method_id) SELECT ?, id FROM product.print_methods WHERE code = 'SCREEN'", offsets));
        return confirmedOrder(place);
    }

    /** Sent and printing, its print sample waived. */
    private ProductionOrder printing(ProductionOrder draft) {
        ProductionOrder waived = productionOrders.edit(draft.id(), draft.version(), new ProductionOrder.Draft(
                draft.needByDate(), draft.note(), false, "Mẫu đã duyệt trên file in", null));
        ProductionOrder sent = productionOrders.send(waived.id(), waived.version(), coordinator);
        ProductionOrder accepted = productionOrders.accept(sent.id(), sent.version(), today.plusDays(10), null,
                coordinator);
        return productionOrders.startProduction(accepted.id(), accepted.version(), null, coordinator);
    }

    private UUID holder(UUID set) {
        return jdbc.queryForObject("SELECT holder_workshop_id FROM ordering.plate_set WHERE id = ?", UUID.class, set);
    }

    private static UUID plates(ProductionOrder order) {
        return order.lines().getFirst().plateSetId();
    }

    private static AbstractThrowableAssert<?, ?> refused(ErrorCode code, ThrowingCallable call) {
        return assertThatThrownBy(call).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.errorCode()).isEqualTo(code));
    }

    // ---- what each is given -------------------------------------------------------------------------------------------

    @Test
    @DisplayName("a mixed batch needs a choice, each workshop is given what it prints, both are handed over and received: "
            + "nothing is made twice")
    void aMixedBatchIsSplitAndReceived() throws Exception {
        IssuedSku byOffset = offsetSku();
        UUID orderId = confirmedOrder(place, List.of(sku, byOffset));
        UUID screenLine = line(orderId, sku);
        UUID offsetLine = line(orderId, byOffset);

        refused(ErrorCode.WORKSHOP_CHOICE_REQUIRED, () -> drawUp(orderId, 1, null, Map.of()));
        refused(ErrorCode.WORKSHOP_CHOICE_REQUIRED, () -> drawUp(orderId, 1, screens, Map.of()));
        refused(ErrorCode.WORKSHOP_CHOICE_REQUIRED, () -> drawUp(orderId, 1, null, Map.of(screenLine, 12)));
        refused(ErrorCode.WORKSHOP_CANNOT_PRINT, () -> drawUp(orderId, 1, screens,
                Map.of(screenLine, 12, offsetLine, 12)));
        refused(ErrorCode.PRODUCTION_ORDER_EXCEEDS_SHORTAGE, () -> drawUp(orderId, 1, screens, Map.of(screenLine, 13)));
        refused(ErrorCode.VALIDATION_FAILED, () -> drawUp(orderId, 1, screens, Map.of(UUID.randomUUID(), 1)));
        refused(ErrorCode.WORKSHOP_NOT_FOUND, () -> drawUp(orderId, 1, WarehousePrints.workshopOf(jdbc, a.id()),
                Map.of(screenLine, 12)));

        assertThat(options.ofBatch(orderId, 1)).extracting(WorkshopOptionsService.Option::workshopId)
                .containsExactlyInAnyOrder(screens, offsets);
        assertThat(options.ofBatch(orderId, 1)).filteredOn(o -> o.workshopId().equals(offsets)).singleElement()
                .satisfies(o -> assertThat(o.lines()).extracting(WorkshopOptionsService.LineOption::orderLineId,
                        WorkshopOptionsService.LineOption::lackingCartons, WorkshopOptionsService.LineOption::printable)
                        .containsExactlyInAnyOrder(org.assertj.core.groups.Tuple.tuple(screenLine, 12, false),
                                org.assertj.core.groups.Tuple.tuple(offsetLine, 12, true)));

        ProductionOrder atScreens = drawUp(orderId, 1, screens, Map.of(screenLine, 12));
        ProductionOrder atOffsets = drawUp(orderId, 1, offsets, Map.of(offsetLine, 12));
        refused(ErrorCode.PRODUCTION_ORDER_NOTHING_SHORT, () -> drawUp(orderId, 1, screens, Map.of(screenLine, 1)));
        assertThat(options.ofBatch(orderId, 1)).allSatisfy(o -> assertThat(o.lines()).isEmpty());

        String dock = dock();
        UUID clerk = coordinator;
        for (ProductionOrder made : List.of(printing(atScreens), printing(atOffsets))) {
            UUID line = made.lines().getFirst().id();
            GoodsReceipts.ReceiptView handed = receipts.handOver(new GoodsReceipts.HandOver(made.id(),
                    List.of(new GoodsReceipts.HandedOver(line, 12)), null), coordinator);
            assertThat(handed.workshopId()).isEqualTo(made.workshopId());
            assertThat(handed.workshopName()).isEqualTo(made.workshopName());
            receipts.replaceLines(handed.id(), List.of(GoodsReceipts.NewLine.ofProductionOrderLine(line, dock,
                    ProductionReceivables.newCartons(12))));
            receipts.confirm(handed.id(), clerk);
            assertThat(reread(made.id()).status()).isEqualTo(ProductionOrderStatus.RECEIVED);
        }
        assertThat(options.ofBatch(orderId, 2)).filteredOn(o -> o.workshopId().equals(screens)).singleElement()
                .satisfies(o -> assertThat(o.lines()).filteredOn(l -> l.orderLineId().equals(screenLine))
                        .singleElement().satisfies(l -> {
                            assertThat(l.lackingCartons()).isEqualTo(8);
                            assertThat(l.keepsPlates()).as("made for every run: nobody keeps them").isFalse();
                            assertThat(l.lastPrintedAt()).isNotNull();
                        }));
        assertThat(printingWorkshops.workshopsOf(List.of(atScreens.id(), atOffsets.id(), UUID.randomUUID())))
                .hasSize(2).hasEntrySatisfying(atOffsets.id(), w -> {
                    assertThat(w.id()).isEqualTo(offsets);
                    assertThat(w.name()).isEqualTo("Xưởng offset");
                });
    }

    /** A receiving area of the test's warehouse. */
    private String dock() {
        String code = place.code() + "-RCV01";
        UUID location = Identifiers.newId();
        tx.executeWithoutResult(s -> {
            jdbc.update("INSERT INTO warehouse.storage_location (id, warehouse_id, kind, location_code, is_pickable, "
                    + "is_putaway_target, status) VALUES (?, ?, 'AREA', ?, FALSE, FALSE, 'ACTIVE')", location,
                    place.id(), code);
            jdbc.update("INSERT INTO warehouse.area (id, warehouse_id, location_id, code, type, name, x, y, width, "
                    + "length, rotation, is_obstacle, status) VALUES (?, ?, ?, 'RCV01', 'RECEIVING', 'Dock', 20, 20, 5, "
                    + "5, 0, FALSE, 'ACTIVE')", Identifiers.newId(), place.id(), location);
        });
        return code;
    }

    @Test
    @DisplayName("one line split over two workshops, both drawing up at once: together never more than it lacks")
    void twoDrawUpsAtOnce() throws Exception {
        UUID orderId = screenOrder();
        UUID line = line(orderId, sku);
        CyclicBarrier together = new CyclicBarrier(2);
        List<Callable<ErrorCode>> attempts = List.of(screens, offsets).stream().<Callable<ErrorCode>>map(w -> () -> {
            together.await();
            try {
                drawUp(orderId, 1, w, Map.of(line, 8));
                return null;
            } catch (BusinessException refused) {
                return refused.errorCode();
            }
        }).toList();
        List<ErrorCode> outcomes = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            for (Future<ErrorCode> outcome : pool.invokeAll(attempts)) {
                outcomes.add(outcome.get());
            }
        }
        assertThat(outcomes).containsExactlyInAnyOrder(null, ErrorCode.PRODUCTION_ORDER_EXCEEDS_SHORTAGE);

        ProductionOrder rest = drawUp(orderId, 1, offsets, Map.of(line, 4));
        assertThat(productionOrders.list(null, offsets, null, orderId, false, 0, 20, null).items())
                .extracting(ProductionOrder::id).contains(rest.id()).allSatisfy(id -> assertThat(
                        reread(id).workshopId()).isEqualTo(offsets));
        assertThat(schedule.schedule(place.id(), offsets, null, null, false, 50).productionOrders())
                .extracting(p -> p.production().productionOrderId()).contains(rest.id());
        assertThat(schedule.schedule(place.id(), UUID.randomUUID(), null, null, false, 50).productionOrders()).isEmpty();
    }

    @Test
    @DisplayName("a draft goes to another workshop when edited - of its warehouse, in use, printing every line; once sent, "
            + "it keeps the workshop and its name, whatever the workshop is called later")
    void aDraftChangesItsWorkshop() {
        UUID orderId = screenOrder();
        ProductionOrder draft = drawUp(orderId, 1, screens, Map.of(line(orderId, sku), 12));
        refused(ErrorCode.WORKSHOP_NOT_FOUND, () -> edit(draft, WarehousePrints.workshopOf(jdbc, a.id())));

        ProductionOrder moved = edit(draft, offsets);
        assertThat(moved.workshopId()).isEqualTo(offsets);
        assertThat(moved.workshopName()).as("copied when sent").isNull();
        ProductionOrder sent = productionOrders.send(moved.id(), moved.version(), coordinator);
        assertThat(sent.workshopName()).isEqualTo("Xưởng offset");

        WorkshopService.Shown now = workshops.get(offsets);
        workshops.change(offsets, now.workshop().version(), new com.stockflow.order.internal.domain.Workshop.Details(
                "Xưởng mới", null, null, 14, now.workshop().printMethods()));
        assertThat(reread(sent.id()).workshopName()).isEqualTo("Xưởng offset");
        refused(ErrorCode.PRODUCTION_ORDER_STATUS_INVALID, () -> edit(reread(sent.id()), screens));
    }

    private ProductionOrder edit(ProductionOrder draft, UUID workshop) {
        return productionOrders.edit(draft.id(), draft.version(), new ProductionOrder.Draft(draft.needByDate(),
                draft.note(), draft.sampleApprovalRequired(), null, null, coordinator, workshop));
    }

    @Test
    @DisplayName("a workshop taken out of use: its draft is not sent and nothing new goes to it; what was sent goes on; with "
            + "one workshop left nothing is to be chosen; with none the warehouse prints nothing")
    void takenOutOfUse() {
        UUID orderId = screenOrder();
        UUID line = line(orderId, sku);
        ProductionOrder sent = productionOrders.send(drawUp(orderId, 1, offsets, Map.of(line, 5)).id(), 0L, coordinator);
        ProductionOrder draft = drawUp(orderId, 1, offsets, Map.of(line, 3));

        WorkshopService.Shown out = workshops.deactivate(offsets, workshops.get(offsets).workshop().version());
        assertThat(out.workshop().active()).isFalse();
        assertThat(workshops.usageOf(offsets).drafts()).isEqualTo(1);
        assertThat(workshops.usageOf(offsets).printing()).isEqualTo(1);

        refused(ErrorCode.WORKSHOP_INACTIVE, () -> productionOrders.send(draft.id(), draft.version(), coordinator));
        refused(ErrorCode.WORKSHOP_INACTIVE, () -> drawUp(orderId, 1, offsets, Map.of(line, 1)));
        assertThat(productionOrders.accept(sent.id(), sent.version(), today.plusDays(10), null, coordinator).status())
                .isEqualTo(ProductionOrderStatus.ACCEPTED);
        ProductionOrder rest = drawUp(orderId, 1, null, Map.of());
        assertThat(rest.workshopId()).as("the only one in use").isEqualTo(screens);
        assertThat(rest.lines()).singleElement().satisfies(l -> assertThat(l.cartons()).isEqualTo(4));

        workshops.deactivate(screens, workshops.get(screens).workshop().version());
        refused(ErrorCode.WAREHOUSE_CANNOT_PRINT, () -> drawUp(orderId, 2, null, Map.of()));
    }

    // ---- plates --------------------------------------------------------------------------------------------------------

    @Test
    @DisplayName("the workshop keeps the plates: another of the same warehouse prints with them moved to it, or with new "
            + "ones of its own")
    void platesMoveBetweenWorkshopsOfAWarehouse() {
        UUID set = tx.execute(s -> PlateSetRows.notMade(jdbc, sku.sku()));
        UUID orderId = screenOrder();
        UUID line = line(orderId, sku);
        ProductionOrder first = printing(drawUp(orderId, 1, screens, Map.of(line, 5)));
        assertThat(plates(first)).isEqualTo(set);
        assertThat(holder(set)).isEqualTo(screens);

        ProductionOrder second = drawUp(orderId, 1, offsets, Map.of(line, 7));
        assertThat(plates(second)).isEqualTo(set);
        var shown = labels.of(List.of(second), null).plate(set);
        assertThat(shown.holderDiffers(offsets)).as("same warehouse, another workshop").isTrue();
        assertThat(shown.inUseElsewhere(offsets)).as("the first run is still open").isTrue();
        assertThat(shown.inUseElsewhere(screens)).isFalse();
        printing(second);
        assertThat(holder(set)).as("moved as its printing starts").isEqualTo(offsets);
        assertThat(options.ofBatch(orderId, 2)).allSatisfy(o -> assertThat(o.lines()).singleElement()
                .satisfies(l -> assertThat(l.keepsPlates()).isEqualTo(o.workshopId().equals(offsets))));

        ProductionOrder third = drawUp(orderId, 2, screens, Map.of(line, 8));
        ProductionOrder own = productionOrders.edit(third.id(), third.version(), new ProductionOrder.Draft(
                third.needByDate(), third.note(), third.sampleApprovalRequired(), null, Map.of(line,
                new ProductionOrder.LineEdit(8, null, ProductionOrder.PlateAction.NEW_AT_PRODUCER,
                        new BigDecimal("900000"))), coordinator));
        UUID fresh = plates(own);
        assertThat(fresh).isNotEqualTo(set);
        printing(own);
        assertThat(holder(fresh)).isEqualTo(screens);
        assertThat(holder(set)).as("each workshop its own set").isEqualTo(offsets);
        assertThat(plateSets.keptBy(List.of(sku.sku())).get(sku.sku())).containsExactlyInAnyOrder(screens, offsets);
        assertThat(plateSets.holdersOf(List.of(sku.sku())).get(sku.sku())).containsExactly(place.id());
    }

    // ---- the order's warehouse changes ---------------------------------------------------------------------------------

    @Test
    @DisplayName("the order goes to another warehouse: its drafts go to the only workshop there; where there are several "
            + "they are cancelled and named, and drawn up again")
    void draftsFollowTheWarehouseOrAreCancelled() {
        UUID orderId = confirmedOrder(a);
        ProductionOrder draft = productionOrders.drawUp(orderId, 1, WorkshopChoice.NONE, coordinator);

        assertThat(shippingWarehouses.choose(orderId, place.id(), coordinator).cancelledProductionOrders())
                .containsExactly(draft.code());
        ProductionOrder cancelled = reread(draft.id());
        assertThat(cancelled.status()).isEqualTo(ProductionOrderStatus.CANCELLED);
        assertThat(cancelled.receivingWarehouseId()).as("kept as it was").isEqualTo(a.id());

        UUID line = line(orderId, sku);
        ProductionOrder again = drawUp(orderId, 1, screens, Map.of(line, 12));
        assertThat(shippingWarehouses.choose(orderId, a.id(), coordinator).cancelledProductionOrders()).isEmpty();
        assertThat(reread(again.id()).workshopId()).isEqualTo(WarehousePrints.workshopOf(jdbc, a.id()));
        assertThat(reread(again.id()).receivingWarehouseId()).isEqualTo(a.id());
    }
}
