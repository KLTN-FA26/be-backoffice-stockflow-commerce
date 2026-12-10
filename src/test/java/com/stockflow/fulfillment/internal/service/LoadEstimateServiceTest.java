package com.stockflow.fulfillment.internal.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.domain.Money;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.error.NotFoundException;
import com.stockflow.common.security.DataScope;
import com.stockflow.fulfillment.internal.domain.loadplanning.SelectionMode;
import com.stockflow.fulfillment.internal.entity.LoadEstimateJpaEntity;
import com.stockflow.fulfillment.internal.entity.VehicleTypeJpaEntity;
import com.stockflow.fulfillment.internal.repository.LoadEstimateJpaRepository;
import com.stockflow.fulfillment.internal.repository.VehicleTypeJpaRepository;
import com.stockflow.inventory.api.HoldView;
import com.stockflow.inventory.api.InventoryService;
import com.stockflow.inventory.api.PackagingRequest;
import com.stockflow.inventory.api.PackagingSpec;
import com.stockflow.inventory.api.PackagingSpecResolver;
import com.stockflow.inventory.api.RuleLevel;
import com.stockflow.order.api.DeliveryBatchEstimates;
import com.stockflow.order.api.OrderHoldState;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.support.WithCurrentUser;
import com.stockflow.warehouse.api.WarehouseService;
import com.stockflow.warehouse.api.WarehouseView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static com.stockflow.fulfillment.internal.service.FulfillmentFixtures.NOW;
import static com.stockflow.fulfillment.internal.service.FulfillmentFixtures.OTHER_WAREHOUSE;
import static com.stockflow.fulfillment.internal.service.FulfillmentFixtures.WAREHOUSE;
import static com.stockflow.fulfillment.internal.service.FulfillmentFixtures.refusal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Load estimates (kltn-docs 09 §4.2 and the design's LP2 rules): an estimate is read, planned outside any transaction
 * and stored under the order's lock, refused when the order changed meanwhile; a line without a size or weight blocks
 * only itself, and all lines blocked is a 422 naming the items to complete. An estimate belongs to the order's shipping
 * warehouse (role screens W-3..W-6): read, stored and superseded against it.
 */
class LoadEstimateServiceTest {

    private final LoadEstimateJpaRepository estimates = mock(LoadEstimateJpaRepository.class);
    private final VehicleTypeJpaRepository vehicleTypes = mock(VehicleTypeJpaRepository.class);
    /** BR-12 (XR-1): the AVAILABLE vehicles by type at the plan's warehouse; a test puts its own. */
    private final java.util.Map<java.util.UUID, Integer> fleetCounts = new java.util.HashMap<>();
    private final AvailableVehicles availableVehicles = new AvailableVehicles(null) {
        @Override
        public java.util.Map<java.util.UUID, Integer> byType(java.util.UUID warehouseId) {
            return fleetCounts;
        }
    };
    private final OrderService orders = mock(OrderService.class);
    private final DeliveryBatchEstimates batches = mock(DeliveryBatchEstimates.class);
    private final WarehouseService warehouses = mock(WarehouseService.class);
    private final PackagingSpecResolver packaging = mock(PackagingSpecResolver.class);
    private final InventoryService inventory = mock(InventoryService.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final LoadEstimateService service = new LoadEstimateService(estimates, vehicleTypes, availableVehicles, orders, batches,
            packaging, inventory, warehouses, json, transactions, Duration.ofSeconds(2), Duration.ofSeconds(12));

    private final UUID orderId = UUID.randomUUID();
    private final UUID lineId = UUID.randomUUID();
    private final UUID truckId = UUID.randomUUID();
    private final UUID itemId = UUID.randomUUID();
    private VehicleTypeJpaEntity truck;

    @BeforeEach
    void anOrderToEstimate() {
        when(transactions.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        truck = new VehicleTypeJpaEntity(truckId, "TRUCK-5T");
        truck.apply("Truck 5t", "TRUCK", 6000, 2400, 2400, 0, null, null, new BigDecimal("5000"), "ACTIVE");
        fleetCounts.put(truck.getId(), 3);
        when(vehicleTypes.findAll(any(org.springframework.data.domain.Sort.class))).thenReturn(List.of(truck));
        when(vehicleTypes.findById(truckId)).thenReturn(Optional.of(truck));
        when(orders.findById(orderId)).thenReturn(Optional.of(order(OrderStatus.READY_TO_FULFILL, WAREHOUSE, 10, 0, 0)));
        when(orders.lockedStatus(orderId)).thenReturn(Optional.of(OrderStatus.READY_TO_FULFILL));
        when(orders.shippingWarehouseId(orderId)).thenReturn(Optional.of(WAREHOUSE));
        when(packaging.resolveAll(any())).thenAnswer(call -> {
            List<PackagingRequest> asked = call.getArgument(0);
            return asked.stream().map(r -> resolved(r.sku().code(), r.quantity(), 600, 400, 300, "2.5")).toList();
        });
        when(estimates.saveAndFlush(any())).thenAnswer(call -> {
            LoadEstimateJpaEntity row = call.getArgument(0);
            when(estimates.findById(row.getId())).thenReturn(Optional.of(row));
            return row;
        });
        when(estimates.findAllBySourceTypeAndSourceIdAndStatus(any(), any(), any())).thenReturn(List.of());
    }

    private OrderSummary order(OrderStatus status, UUID warehouse, int quantity, int shipped, int closed) {
        var line = new OrderSummary.LineSummary(lineId, "CUP-12OZ", quantity, Money.vnd(1000), Money.vnd(1000L * quantity),
                List.of());
        var progress = new OrderSummary.LineProgress(lineId, shipped, 0, closed);
        var lifecycle = new OrderSummary.Lifecycle(null, null, null, null, null, null, null, null, null,
                BigDecimal.ZERO, BigDecimal.ZERO, List.of(progress), List.of());
        return new OrderSummary(orderId, "SO-0001", UUID.randomUUID(), status, Money.vnd(1000L * quantity), List.of(line),
                NOW, null, null, null, null, null, null, null, null, warehouse, warehouse == null ? null : NOW,
                null, lifecycle);
    }

    private PackagingSpec resolved(String sku, int quantity, int length, int width, int height, String kg) {
        return new PackagingSpec(sku, itemId, quantity, PackagingSpec.Status.RESOLVED, RuleLevel.LARGEST_PACKING_UNIT, "EA", 1,
                quantity, null, new PackagingSpec.CartonSpec(length, width, height, new BigDecimal(kg), true), 1,
                List.of(), null);
    }

    private PackagingSpec unresolved(String sku, int quantity, List<String> fields) {
        return new PackagingSpec(sku, itemId, quantity, PackagingSpec.Status.MISSING, null, null, 0, 0, null, null, 0,
                List.of(), new PackagingSpec.SpecMissing("PACKAGING_MISSING", fields, "missing"));
    }

    private LoadEstimates.CreateEstimate create() {
        return new LoadEstimates.CreateEstimate(List.of(new LoadEstimates.Source(LoadEstimates.SourceType.ORDER, orderId)),
                null, List.of(truckId), null);
    }

    @Test
    @DisplayName("a solver budget that is not positive is refused at start-up")
    void budgetMustBePositive() {
        assertThatThrownBy(() -> new LoadEstimateService(estimates, vehicleTypes, availableVehicles, orders, batches, packaging, inventory,
                warehouses, json, transactions, Duration.ZERO, Duration.ofSeconds(12)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LoadEstimateService(estimates, vehicleTypes, availableVehicles, orders, batches, packaging, inventory,
                warehouses, json, transactions, null, Duration.ofSeconds(12)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Nested
    @DisplayName("one source at a time")
    class Sources {

        @Test
        @DisplayName("no source, two sources, or a source without its type or id is VALIDATION_FAILED on 'sources'")
        void exactlyOne() {
            var one = new LoadEstimates.Source(LoadEstimates.SourceType.ORDER, orderId);
            List<List<LoadEstimates.Source>> bads = new ArrayList<>();
            bads.add(null);
            bads.add(List.of());
            bads.add(List.of(one, one));
            bads.add(java.util.Collections.singletonList(null));
            bads.add(List.of(new LoadEstimates.Source(null, orderId)));
            bads.add(List.of(new LoadEstimates.Source(LoadEstimates.SourceType.ORDER, null)));
            for (List<LoadEstimates.Source> bad : bads) {
                var thrown = refusal(() -> service.create(new LoadEstimates.CreateEstimate(bad, null, null, null)));
                assertThat(thrown.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
                assertThat(thrown.fieldErrors()).extracting(f -> f.field()).containsExactly("sources");
            }
        }

        @Test
        @DisplayName("RTM-LPGROUP: filler lines are ticked only with PRIORITY_FILL, and only lines of the order")
        void fillerLinesOnlyWithTheirMode() {
            var source = List.of(new LoadEstimates.Source(LoadEstimates.SourceType.ORDER, orderId));
            var other = refusal(() -> service.create(new LoadEstimates.CreateEstimate(source, null, List.of(truckId),
                    SelectionMode.SINGLE_TYPE, List.of(lineId))));
            assertThat(other.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
            assertThat(other.fieldErrors()).extracting(f -> f.code()).containsExactly("FILL_NOT_IN_MODE");
            var unknown = refusal(() -> service.create(new LoadEstimates.CreateEstimate(source, null, List.of(truckId),
                    SelectionMode.PRIORITY_FILL, List.of(UUID.randomUUID()))));
            assertThat(unknown.fieldErrors()).extracting(f -> f.code()).containsExactly("FILL_LINE_UNKNOWN");
            verify(estimates, never()).saveAndFlush(any());

            var view = service.create(new LoadEstimates.CreateEstimate(source, null, List.of(truckId),
                    SelectionMode.PRIORITY_FILL, List.of(lineId)));
            assertThat(view.selectionMode()).isEqualTo(SelectionMode.PRIORITY_FILL);
        }
    }

    @Nested
    @DisplayName("what an order may be estimated for")
    class Eligibility {

        @Test
        @DisplayName("an order that does not exist is not found")
        void unknownOrder() {
            when(orders.findById(orderId)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.create(create())).isInstanceOf(NotFoundException.class);
        }

        @Test
        @DisplayName("a draft, held or already shipped order is LOAD_ESTIMATE_SOURCE_NOT_ELIGIBLE")
        void statusMustAllowAnEstimate() {
            for (OrderStatus bad : List.of(OrderStatus.DRAFT, OrderStatus.PENDING_PAYMENT, OrderStatus.ON_HOLD,
                    OrderStatus.SHIPPED, OrderStatus.CANCELLED)) {
                when(orders.findById(orderId)).thenReturn(Optional.of(order(bad, WAREHOUSE, 10, 0, 0)));

                assertThat(refusal(() -> service.create(create())).errorCode()).as("%s", bad)
                        .isEqualTo(ErrorCode.LOAD_ESTIMATE_SOURCE_NOT_ELIGIBLE);
            }
        }

        @Test
        @DisplayName("an order whose units are all shipped or closed has nothing left to ship")
        void nothingLeft() {
            when(orders.findById(orderId)).thenReturn(Optional.of(order(OrderStatus.PARTIALLY_FULFILLED, WAREHOUSE, 10, 6, 4)));

            var thrown = refusal(() -> service.create(create()));

            assertThat(thrown.errorCode()).isEqualTo(ErrorCode.LOAD_ESTIMATE_SOURCE_NOT_ELIGIBLE);
            assertThat(thrown.getMessage()).contains("nothing left to ship");
        }

        @Test
        @DisplayName("only what is left is estimated: ordered less shipped less closed")
        void remainingUnits() {
            when(orders.findById(orderId)).thenReturn(Optional.of(order(OrderStatus.PARTIALLY_FULFILLED, WAREHOUSE, 10, 3, 2)));
            when(orders.lockedStatus(orderId)).thenReturn(Optional.of(OrderStatus.PARTIALLY_FULFILLED));

            var view = service.create(create());

            assertThat(view.lines()).singleElement().satisfies(l -> assertThat(l.quantity()).isEqualTo(5));
        }

        @Test
        @DisplayName("a warehouse the caller is not assigned to is OUT_OF_DATA_SCOPE")
        void outOfScope() {
            WithCurrentUser.run(FulfillmentFixtures.userOf(OTHER_WAREHOUSE), DataScope.WAREHOUSE, () ->
                    assertThat(refusal(() -> service.create(create())).errorCode()).isEqualTo(ErrorCode.OUT_OF_DATA_SCOPE));
        }

        @Test
        @DisplayName("a released order is estimated at its own warehouse; naming another is VALIDATION_FAILED")
        void releasedOrderHasItsWarehouse() {
            var thrown = refusal(() -> service.create(new LoadEstimates.CreateEstimate(
                    List.of(new LoadEstimates.Source(LoadEstimates.SourceType.ORDER, orderId)), OTHER_WAREHOUSE,
                    List.of(truckId), null)));

            assertThat(thrown.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
            assertThat(thrown.fieldErrors()).extracting(f -> f.field()).containsExactly("warehouseId");
        }

        @Test
        @DisplayName("09 §4.0 step 1 (RTM-ESTWH): an order whose shipping warehouse is not chosen yet is "
                + "LOAD_ESTIMATE_WAREHOUSE_NOT_CHOSEN, whatever warehouse the caller names; once chosen it is the "
                + "estimate's, and another named is refused")
        void confirmedOrderNeedsAWarehouse() {
            when(orders.findById(orderId)).thenReturn(Optional.of(order(OrderStatus.CONFIRMED, null, 10, 0, 0)));
            when(orders.lockedStatus(orderId)).thenReturn(Optional.of(OrderStatus.CONFIRMED));
            when(orders.shippingWarehouseId(orderId)).thenReturn(Optional.empty());
            var source = List.of(new LoadEstimates.Source(LoadEstimates.SourceType.ORDER, orderId));

            assertThat(refusal(() -> service.create(new LoadEstimates.CreateEstimate(source, null, List.of(truckId),
                    null))).errorCode()).isEqualTo(ErrorCode.LOAD_ESTIMATE_WAREHOUSE_NOT_CHOSEN);
            assertThat(refusal(() -> service.create(new LoadEstimates.CreateEstimate(source, WAREHOUSE,
                    List.of(truckId), null))).errorCode()).isEqualTo(ErrorCode.LOAD_ESTIMATE_WAREHOUSE_NOT_CHOSEN);
            verify(estimates, never()).saveAndFlush(any());

            when(orders.shippingWarehouseId(orderId)).thenReturn(Optional.of(WAREHOUSE));
            assertThat(refusal(() -> service.create(new LoadEstimates.CreateEstimate(source, OTHER_WAREHOUSE,
                    List.of(truckId), null))).fieldErrors()).extracting(f -> f.code())
                    .containsExactly("WarehouseMismatch");
            assertThat(service.create(new LoadEstimates.CreateEstimate(source, null, List.of(truckId), null))
                    .warehouseId()).isEqualTo(WAREHOUSE);
        }

        @Test
        @DisplayName("an order that may not be estimated at all says so first, even with no shipping warehouse")
        void notEligibleBeforeNoWarehouse() {
            when(orders.findById(orderId)).thenReturn(Optional.of(order(OrderStatus.DRAFT, null, 10, 0, 0)));

            assertThat(refusal(() -> service.create(create())).errorCode())
                    .isEqualTo(ErrorCode.LOAD_ESTIMATE_SOURCE_NOT_ELIGIBLE);
        }
    }

    @Nested
    @DisplayName("the vehicle types the plan may use")
    class VehicleTypes {

        @Test
        @DisplayName("none given means every active type; none active is VALIDATION_FAILED")
        void defaultsToTheActiveTypes() {
            var source = List.of(new LoadEstimates.Source(LoadEstimates.SourceType.ORDER, orderId));
            assertThat(service.create(new LoadEstimates.CreateEstimate(source, null, null, null)).vehicleTypeIds())
                    .containsExactly(truckId);

            truck.apply("Truck 5t", "TRUCK", 6000, 2400, 2400, 0, null, null, new BigDecimal("5000"), "INACTIVE");
            fleetCounts.put(truck.getId(), 3);
            var thrown = refusal(() -> service.create(new LoadEstimates.CreateEstimate(source, null, List.of(), null)));
            assertThat(thrown.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
            assertThat(thrown.fieldErrors()).extracting(f -> f.field()).containsExactly("vehicleTypeIds");
        }

        @Test
        @DisplayName("a chosen type that does not exist is VEHICLE_TYPE_NOT_FOUND; an INACTIVE one VEHICLE_TYPE_INACTIVE, not silently left out")
        void chosenTypesAreCheckedNotDropped() {
            var source = List.of(new LoadEstimates.Source(LoadEstimates.SourceType.ORDER, orderId));
            UUID unknown = UUID.randomUUID();
            when(vehicleTypes.findById(unknown)).thenReturn(Optional.empty());
            assertThat(refusal(() -> service.create(new LoadEstimates.CreateEstimate(source, null, List.of(unknown), null)))
                    .errorCode()).isEqualTo(ErrorCode.VEHICLE_TYPE_NOT_FOUND);

            truck.apply("Truck 5t", "TRUCK", 6000, 2400, 2400, 0, null, null, new BigDecimal("5000"), "INACTIVE");
            fleetCounts.put(truck.getId(), 3);
            assertThat(refusal(() -> service.create(new LoadEstimates.CreateEstimate(source, null, List.of(truckId), null)))
                    .errorCode()).isEqualTo(ErrorCode.VEHICLE_TYPE_INACTIVE);
        }
    }

    @Nested
    @DisplayName("lines without a size or weight (LP2-3)")
    class MissingPackaging {

        @Test
        @DisplayName("when no line can be measured the estimate is LOAD_ESTIMATE_PACKAGING_MISSING, one field error per item to complete")
        void allLinesBlocked() {
            org.mockito.Mockito.doReturn(List.of(unresolved("CUP-12OZ", 10, List.of("weightKg")))).when(packaging).resolveAll(any());

            var thrown = refusal(() -> service.create(create()));

            assertThat(thrown.errorCode()).isEqualTo(ErrorCode.LOAD_ESTIMATE_PACKAGING_MISSING);
            assertThat(thrown.fieldErrors()).singleElement().satisfies(f -> {
                assertThat(f.field()).isEqualTo("inventoryItems[" + itemId + "]");
                assertThat(f.message()).contains("CUP-12OZ").contains("weightKg").contains(lineId.toString());
            });
            verify(estimates, never()).saveAndFlush(any());
        }

        @Test
        @DisplayName("a carton with a zero side is blocked like a missing one")
        void zeroSideIsBlocked() {
            org.mockito.Mockito.doReturn(List.of(resolved("CUP-12OZ", 10, 0, 400, 300, "2.5"))).when(packaging).resolveAll(any());

            assertThat(refusal(() -> service.create(create())).errorCode())
                    .isEqualTo(ErrorCode.LOAD_ESTIMATE_PACKAGING_MISSING);
        }

        @Test
        @DisplayName("with one line measurable and one not, the estimate is stored incomplete and names the blocked line")
        void oneLineBlocked() {
            UUID other = UUID.randomUUID();
            var lineA = new OrderSummary.LineSummary(lineId, "CUP-12OZ", 10, Money.vnd(1000), Money.vnd(10_000), List.of());
            var lineB = new OrderSummary.LineSummary(other, "LID-90", 10, Money.vnd(100), Money.vnd(1_000), List.of());
            OrderSummary base = order(OrderStatus.READY_TO_FULFILL, WAREHOUSE, 10, 0, 0);
            when(orders.findById(orderId)).thenReturn(Optional.of(new OrderSummary(orderId, "SO-0001", base.customerId(),
                    OrderStatus.READY_TO_FULFILL, base.total(), List.of(lineA, lineB), NOW, null, null, null, null, null,
                    null, null, null, WAREHOUSE, NOW, null, base.lifecycle())));
            org.mockito.Mockito.doReturn(List.of(resolved("CUP-12OZ", 10, 600, 400, 300, "2.5"),
                    unresolved("LID-90", 10, List.of("lengthCm", "weightKg")))).when(packaging).resolveAll(any());

            var view = service.create(create());

            assertThat(view.incomplete()).isTrue();
            assertThat(view.missing()).singleElement().satisfies(m -> {
                assertThat(m.sku()).isEqualTo("LID-90");
                assertThat(m.missingFields()).containsExactly("lengthCm", "weightKg");
            });
            assertThat(view.lines()).extracting(LoadEstimates.EstimateLine::sku).containsExactly("CUP-12OZ");
        }
    }

    @Nested
    @DisplayName("planning and storing")
    class Storing {

        @Test
        @DisplayName("the planner places the cartons; the estimate is stored CURRENT and read back as stored")
        void storesTheEstimate() {
            var view = service.create(create());

            assertThat(view.status()).isEqualTo("CURRENT");
            assertThat(view.sourceType()).isEqualTo(LoadEstimates.SourceType.ORDER);
            assertThat(view.selectionMode()).isEqualTo(SelectionMode.SINGLE_TYPE);
            assertThat(view.lines()).singleElement().satisfies(l -> {
                assertThat(l.quantity()).isEqualTo(10);
                assertThat(l.cartons()).isEqualTo(10);
                assertThat(l.weightKg()).isEqualByComparingTo("2.5");
                assertThat(l.dimsMm().l()).isEqualTo(600);
            });
            assertThat(view.vehicles()).isNotEmpty();
            assertThat(view.unplaced()).isEmpty();
            assertThat(view.meta().seed()).isZero();
            assertThat(view.meta().placedBoxes()).isEqualTo(10);
            assertThat(view.incomplete()).isFalse();
            verify(estimates).lockSource("ORDER:" + orderId);
        }

        @Test
        @DisplayName("an earlier current estimate of the source is superseded first")
        void supersedesTheCurrentOne() {
            LoadEstimateJpaEntity earlier = new LoadEstimateJpaEntity(UUID.randomUUID(), "ORDER", orderId, WAREHOUSE,
                    json.createArrayNode(), "SINGLE_TYPE", json.createArrayNode(), json.createObjectNode(),
                    json.createArrayNode(), json.createArrayNode());
            when(estimates.findBySourceTypeAndSourceIdAndDeliveryBatchIdIsNullAndStatus("ORDER", orderId, "CURRENT"))
                    .thenReturn(Optional.of(earlier));

            service.create(create());

            assertThat(earlier.getStatus()).isEqualTo("SUPERSEDED");
            verify(estimates).saveAllAndFlush(List.of(earlier));
        }

        @Test
        @DisplayName("an order that became ineligible while it was planned is refused and nothing is saved")
        void orderChangedStatusMeanwhile() {
            when(orders.lockedStatus(orderId)).thenReturn(Optional.of(OrderStatus.CANCELLED));

            var thrown = refusal(() -> service.create(create()));

            assertThat(thrown.errorCode()).isEqualTo(ErrorCode.LOAD_ESTIMATE_SOURCE_NOT_ELIGIBLE);
            assertThat(thrown.getMessage()).contains("nothing was saved");
            verify(estimates, never()).saveAndFlush(any());
        }

        @Test
        @DisplayName("an order that vanished while it was planned is refused too")
        void orderVanished() {
            when(orders.lockedStatus(orderId)).thenReturn(Optional.empty());

            assertThat(refusal(() -> service.create(create())).errorCode())
                    .isEqualTo(ErrorCode.LOAD_ESTIMATE_SOURCE_NOT_ELIGIBLE);
        }

        @Test
        @DisplayName("an order shipped in part or released elsewhere while it was planned is refused: estimate again")
        void orderChangedMeanwhile() {
            when(orders.findById(orderId)).thenReturn(
                    Optional.of(order(OrderStatus.READY_TO_FULFILL, WAREHOUSE, 10, 0, 0)),
                    Optional.of(order(OrderStatus.READY_TO_FULFILL, WAREHOUSE, 10, 4, 0)));

            var thrown = refusal(() -> service.create(create()));

            assertThat(thrown.errorCode()).isEqualTo(ErrorCode.LOAD_ESTIMATE_SOURCE_NOT_ELIGIBLE);
            assertThat(thrown.getMessage()).contains("changed while it was estimated");

            when(orders.findById(orderId)).thenReturn(
                    Optional.of(order(OrderStatus.READY_TO_FULFILL, WAREHOUSE, 10, 0, 0)),
                    Optional.of(order(OrderStatus.READY_TO_FULFILL, OTHER_WAREHOUSE, 10, 0, 0)));
            assertThat(refusal(() -> service.create(create())).errorCode())
                    .isEqualTo(ErrorCode.LOAD_ESTIMATE_SOURCE_NOT_ELIGIBLE);
        }

        @Test
        @DisplayName("B2: a CONFIRMED order whose shipping warehouse Sales changed while it was planned is refused "
                + "under its row lock and nothing is saved: no CURRENT estimate of the old warehouse")
        void shippingWarehouseChangedMeanwhile() {
            when(orders.findById(orderId)).thenReturn(Optional.of(order(OrderStatus.CONFIRMED, null, 10, 0, 0)));
            when(orders.lockedStatus(orderId)).thenReturn(Optional.of(OrderStatus.CONFIRMED));
            // Read while planning: WAREHOUSE; read again under the order's lock: the warehouse Sales changed it to.
            when(orders.shippingWarehouseId(orderId)).thenReturn(Optional.of(WAREHOUSE),
                    Optional.of(OTHER_WAREHOUSE));

            var thrown = refusal(() -> service.create(create()));

            assertThat(thrown.errorCode()).isEqualTo(ErrorCode.LOAD_ESTIMATE_SOURCE_NOT_ELIGIBLE);
            assertThat(thrown.getMessage()).contains("shipping warehouse changed");
            verify(estimates, never()).saveAndFlush(any());
            verify(estimates, never()).saveAllAndFlush(any());
        }

        @Test
        @DisplayName("a carton too big for every vehicle is unplaced, not an error")
        void oversizeCartonIsUnplaced() {
            org.mockito.Mockito.doReturn(List.of(resolved("CUP-12OZ", 10, 9000, 400, 300, "2.5"))).when(packaging).resolveAll(any());

            var view = service.create(create());

            assertThat(view.unplaced()).isNotEmpty();
            assertThat(view.meta().unplacedBoxes()).isEqualTo(10);
        }
    }

    @Nested
    @DisplayName("reading estimates back")
    class Reading {

        private LoadEstimateJpaEntity row() {
            return new LoadEstimateJpaEntity(UUID.randomUUID(), "ORDER", orderId, WAREHOUSE, json.valueToTree(List.of(truckId)),
                    "FEWEST_VEHICLES", json.createArrayNode(), json.createObjectNode(), json.createArrayNode(),
                    json.createArrayNode());
        }

        @Test
        @DisplayName("an estimate that does not exist is LOAD_ESTIMATE_NOT_FOUND; one of another warehouse is OUT_OF_DATA_SCOPE")
        void get() {
            UUID unknown = UUID.randomUUID();
            when(estimates.findById(unknown)).thenReturn(Optional.empty());
            assertThat(refusal(() -> service.get(unknown)).errorCode()).isEqualTo(ErrorCode.LOAD_ESTIMATE_NOT_FOUND);

            LoadEstimateJpaEntity row = row();
            when(estimates.findById(row.getId())).thenReturn(Optional.of(row));
            assertThat(service.get(row.getId()).selectionMode()).isEqualTo(SelectionMode.FEWEST_VEHICLES);
            WithCurrentUser.run(FulfillmentFixtures.userOf(OTHER_WAREHOUSE), DataScope.WAREHOUSE, () ->
                    assertThat(refusal(() -> service.get(row.getId())).errorCode()).isEqualTo(ErrorCode.OUT_OF_DATA_SCOPE));
        }

        private LoadEstimateJpaEntity rowAt(UUID warehouse) {
            return new LoadEstimateJpaEntity(UUID.randomUUID(), "ORDER", orderId, warehouse,
                    json.valueToTree(List.of(truckId)), "SINGLE_TYPE", json.createArrayNode(), json.createObjectNode(),
                    json.createArrayNode(), json.createArrayNode());
        }

        @Test
        @DisplayName("W-4: a CURRENT estimate of another warehouse is no current estimate (404), and the scope is the "
                + "order's shipping warehouse: its manager is told 'none', the old warehouse's manager is refused")
        void currentIsOfTheShippingWarehouse() {
            LoadEstimateJpaEntity old = rowAt(OTHER_WAREHOUSE);
            when(estimates.findBySourceTypeAndSourceIdAndDeliveryBatchIdIsNullAndStatus("ORDER", orderId, "CURRENT")).thenReturn(Optional.of(old));

            assertThat(refusal(() -> service.current(LoadEstimates.SourceType.ORDER, orderId)).errorCode())
                    .isEqualTo(ErrorCode.LOAD_ESTIMATE_NOT_FOUND);
            WithCurrentUser.run(FulfillmentFixtures.userOf(WAREHOUSE), DataScope.WAREHOUSE, () ->
                    assertThat(refusal(() -> service.current(LoadEstimates.SourceType.ORDER, orderId)).errorCode())
                            .isEqualTo(ErrorCode.LOAD_ESTIMATE_NOT_FOUND));
            WithCurrentUser.run(FulfillmentFixtures.userOf(OTHER_WAREHOUSE), DataScope.WAREHOUSE, () ->
                    assertThat(refusal(() -> service.current(LoadEstimates.SourceType.ORDER, orderId)).errorCode())
                            .isEqualTo(ErrorCode.OUT_OF_DATA_SCOPE));

            when(orders.shippingWarehouseId(orderId)).thenReturn(Optional.empty());
            assertThat(refusal(() -> service.current(LoadEstimates.SourceType.ORDER, orderId)).errorCode())
                    .as("an unknown order, or one with no shipping warehouse, has none")
                    .isEqualTo(ErrorCode.LOAD_ESTIMATE_NOT_FOUND);
        }

        @Test
        @DisplayName("W-5: the order state names the current estimate of the shipping warehouse, else the newest "
                + "estimate of another one as stale, with that warehouse's code and name and no figures")
        void orderState() {
            when(estimates.findBySourceTypeAndSourceIdAndDeliveryBatchIdIsNullAndStatus("ORDER", orderId, "CURRENT")).thenReturn(Optional.empty());
            when(estimates.findFirstBySourceTypeAndSourceIdAndDeliveryBatchIdIsNullOrderByCreatedAtDescIdDesc("ORDER", orderId))
                    .thenReturn(Optional.empty());
            var none = service.orderState(orderId);
            assertThat(none.shippingWarehouseId()).isEqualTo(WAREHOUSE);
            assertThat(none.current()).isNull();
            assertThat(none.stale()).isNull();

            LoadEstimateJpaEntity old = rowAt(OTHER_WAREHOUSE);
            old.supersede();
            when(estimates.findFirstBySourceTypeAndSourceIdAndDeliveryBatchIdIsNullOrderByCreatedAtDescIdDesc("ORDER", orderId))
                    .thenReturn(Optional.of(old));
            when(warehouses.findWarehouse(OTHER_WAREHOUSE)).thenReturn(Optional.of(new WarehouseView(OTHER_WAREHOUSE,
                    "HN", "North warehouse", "somewhere", true)));
            var stale = service.orderState(orderId);
            assertThat(stale.current()).isNull();
            assertThat(stale.stale()).isEqualTo(new LoadEstimates.StaleEstimate(old.getId(), OTHER_WAREHOUSE, "HN",
                    "North warehouse", old.getCreatedAt(), old.getCreatedBy()));

            LoadEstimateJpaEntity mine = rowAt(WAREHOUSE);
            mine.supersede();
            when(estimates.findFirstBySourceTypeAndSourceIdAndDeliveryBatchIdIsNullOrderByCreatedAtDescIdDesc("ORDER", orderId))
                    .thenReturn(Optional.of(mine));
            assertThat(service.orderState(orderId).stale()).as("the newest is of the shipping warehouse: nothing "
                    + "stale to name").isNull();

            LoadEstimateJpaEntity current = rowAt(WAREHOUSE);
            when(estimates.findBySourceTypeAndSourceIdAndDeliveryBatchIdIsNullAndStatus("ORDER", orderId, "CURRENT"))
                    .thenReturn(Optional.of(current));
            var withCurrent = service.orderState(orderId);
            assertThat(withCurrent.current().id()).isEqualTo(current.getId());
            assertThat(withCurrent.stale()).isNull();
        }

        @Test
        @DisplayName("W-5: an unknown order is NOT_FOUND, one with no shipping warehouse "
                + "LOAD_ESTIMATE_WAREHOUSE_NOT_CHOSEN, one shipping from another warehouse than the caller's "
                + "OUT_OF_DATA_SCOPE")
        void orderStateRefusals() {
            WithCurrentUser.run(FulfillmentFixtures.userOf(OTHER_WAREHOUSE), DataScope.WAREHOUSE, () ->
                    assertThat(refusal(() -> service.orderState(orderId)).errorCode())
                            .isEqualTo(ErrorCode.OUT_OF_DATA_SCOPE));

            when(orders.shippingWarehouseId(orderId)).thenReturn(Optional.empty());
            when(orders.holdStates(List.of(orderId))).thenReturn(List.of(new OrderHoldState(orderId,
                    OrderStatus.CONFIRMED, null)));
            assertThat(refusal(() -> service.orderState(orderId)).errorCode())
                    .isEqualTo(ErrorCode.LOAD_ESTIMATE_WAREHOUSE_NOT_CHOSEN);

            when(orders.holdStates(List.of(orderId))).thenReturn(List.of());
            assertThatThrownBy(() -> service.orderState(orderId)).isInstanceOf(NotFoundException.class);
        }

        @Test
        @DisplayName("currentOfOrders reads every order's CURRENT row in one statement, and nothing for no order")
        void currentOfOrders() {
            LoadEstimateJpaEntity row = rowAt(OTHER_WAREHOUSE);
            when(estimates.findAllBySourceTypeAndSourceIdInAndDeliveryBatchIdIsNullAndStatus("ORDER", java.util.Set.of(orderId), "CURRENT"))
                    .thenReturn(List.of(row));

            assertThat(service.currentOfOrders(List.of(orderId))).containsOnlyKeys(orderId)
                    .allSatisfy((id, view) -> assertThat(view.warehouseId()).as("no scope, no warehouse filter: "
                            + "the caller keeps its own warehouse's").isEqualTo(OTHER_WAREHOUSE));
            assertThat(service.currentOfOrders(List.of())).isEmpty();
        }

        @Test
        @DisplayName("the current estimate needs its source type and id, and exists")
        void current() {
            assertThat(refusal(() -> service.current(null, orderId)).fieldErrors()).extracting(f -> f.field())
                    .containsExactly("sourceType");
            assertThat(refusal(() -> service.current(LoadEstimates.SourceType.ORDER, null)).fieldErrors())
                    .extracting(f -> f.field()).containsExactly("sourceId");

            when(estimates.findBySourceTypeAndSourceIdAndDeliveryBatchIdIsNullAndStatus("ORDER", orderId, "CURRENT")).thenReturn(Optional.empty());
            assertThat(refusal(() -> service.current(LoadEstimates.SourceType.ORDER, orderId)).errorCode())
                    .isEqualTo(ErrorCode.LOAD_ESTIMATE_NOT_FOUND);

            LoadEstimateJpaEntity row = row();
            when(estimates.findBySourceTypeAndSourceIdAndDeliveryBatchIdIsNullAndStatus("ORDER", orderId, "CURRENT")).thenReturn(Optional.of(row));
            assertThat(service.current(LoadEstimates.SourceType.ORDER, orderId).id()).isEqualTo(row.getId());
        }
    }

    @Nested
    @DisplayName("a change of shipping warehouse (W-3)")
    class WarehouseChange {

        private LoadEstimateJpaEntity currentAt(UUID warehouse) {
            return new LoadEstimateJpaEntity(UUID.randomUUID(), "ORDER", orderId, warehouse, json.createArrayNode(),
                    "SINGLE_TYPE", json.createArrayNode(), json.createObjectNode(), json.createArrayNode(),
                    json.createArrayNode());
        }

        @Test
        @DisplayName("the source's advisory lock first, then every CURRENT estimate of another warehouse superseded")
        void supersedesUnderTheSourceLock() {
            LoadEstimateJpaEntity old = currentAt(OTHER_WAREHOUSE);
            when(estimates.findAllBySourceTypeAndSourceIdAndStatus("ORDER", orderId, "CURRENT")).thenReturn(List.of(old));

            assertThat(service.supersedeAwayFrom(orderId, WAREHOUSE)).isEqualTo(1);

            assertThat(old.getStatus()).isEqualTo("SUPERSEDED");
            var order = inOrder(estimates);
            order.verify(estimates).lockSource("ORDER:" + orderId);
            order.verify(estimates).findAllBySourceTypeAndSourceIdAndStatus("ORDER", orderId, "CURRENT");
            order.verify(estimates).saveAll(List.of(old));
        }

        @Test
        @DisplayName("an estimate already of the new warehouse is never superseded; a repeated event finds nothing")
        void sparesTheNewWarehouse() {
            LoadEstimateJpaEntity fresh = currentAt(WAREHOUSE);
            when(estimates.findAllBySourceTypeAndSourceIdAndStatus("ORDER", orderId, "CURRENT")).thenReturn(List.of(fresh));

            assertThat(service.supersedeAwayFrom(orderId, WAREHOUSE)).isZero();
            assertThat(service.supersedeAwayFrom(orderId, WAREHOUSE)).isZero();

            assertThat(fresh.getStatus()).isEqualTo("CURRENT");
        }

        @Test
        @DisplayName("an event handled after the order moved back: the estimate of the warehouse it ships from now is "
                + "spared too; that later change's own event supersedes the rest")
        void sparesTheWarehouseItShipsFromNow() {
            UUID third = UUID.randomUUID();
            LoadEstimateJpaEntity now = currentAt(OTHER_WAREHOUSE);
            when(orders.shippingWarehouseId(orderId)).thenReturn(Optional.of(OTHER_WAREHOUSE));
            when(estimates.findAllBySourceTypeAndSourceIdAndStatus("ORDER", orderId, "CURRENT")).thenReturn(List.of(now));

            assertThat(service.supersedeAwayFrom(orderId, third)).isZero();
            assertThat(now.getStatus()).isEqualTo("CURRENT");
        }

        @Test
        @DisplayName("nothing about the warehouse change reads the order's lock or the planner")
        void touchesNothingElse() {
            when(estimates.findAllBySourceTypeAndSourceIdAndStatus("ORDER", orderId, "CURRENT")).thenReturn(List.of());

            service.supersedeAwayFrom(orderId, WAREHOUSE);

            verify(orders, never()).lockedStatus(any());
            verifyNoInteractions(packaging, vehicleTypes, inventory);
        }
    }

    @Nested
    @DisplayName("the trial estimate (LP2-9): nothing is stored")
    class Trial {

        /** A line of boxes of 1 kg each. */
        private LoadEstimates.TrialLine line(int l, int w, int h, int quantity) {
            return weighed(l, w, h, quantity, BigDecimal.valueOf(quantity), false);
        }

        private LoadEstimates.TrialLine weighed(int l, int w, int h, int quantity, BigDecimal totalKg, boolean fill) {
            return new LoadEstimates.TrialLine("Box", "G1", l, w, h, quantity, totalKg, true, fill);
        }

        private LoadEstimates.TrialEstimate trial(LoadEstimates.TrialLine... lines) {
            return new LoadEstimates.TrialEstimate(List.of(lines), List.of(truckId), null);
        }

        private LoadEstimates.TrialEstimate trial(SelectionMode mode, LoadEstimates.TrialLine... lines) {
            return new LoadEstimates.TrialEstimate(List.of(lines), List.of(truckId), mode);
        }

        @Test
        @DisplayName("loads the boxes on the chosen type and persists nothing: no estimate row, no order read")
        void plansAndStoresNothing() {
            var view = service.trial(trial(line(600, 400, 300, 12), line(500, 500, 500, 4)));

            assertThat(view.vehicles()).hasSize(1);
            assertThat(view.vehicles().get(0).boxes()).hasSize(16);
            assertThat(view.unplaced()).isEmpty();
            assertThat(view.vehicleTypeIds()).containsExactly(truckId);
            assertThat(view.selectionMode()).isEqualTo(SelectionMode.SINGLE_TYPE);
            assertThat(view.meta().placedBoxes()).isEqualTo(16);
            verify(estimates, never()).save(any());
            verify(estimates, never()).saveAndFlush(any());
            verify(estimates, never()).saveAllAndFlush(any());
            verify(estimates, never()).lockSource(any());
            org.mockito.Mockito.verifyNoInteractions(orders, packaging, warehouses);
        }

        @Test
        @DisplayName("WF4-TRIAL-EST: each box weighs its line's total over its quantity, and the payload is checked")
        void payloadIsChecked() {
            // One 100 kg truck; 20 boxes weighing 200 kg in all, 10 kg each: only 10 fit its payload.
            truck.apply("Truck 100kg", "TRUCK", 6000, 2400, 2400, 0, null, null, new BigDecimal("100"),
                    "ACTIVE");
            fleetCounts.put(truck.getId(), 1);

            var view = service.trial(trial(weighed(600, 400, 300, 20, new BigDecimal("200"), false)));

            assertThat(view.vehicles()).singleElement().satisfies(v -> {
                assertThat(v.boxes()).hasSize(10);
                assertThat(v.boxes()).allSatisfy(b -> assertThat(b.weightKg()).isEqualByComparingTo("10"));
                assertThat(v.usedWeightKg()).isEqualByComparingTo("100");
            });
            assertThat(view.unplaced()).singleElement().satisfies(u -> assertThat(u.quantity()).isEqualTo(10));
        }

        @Test
        @DisplayName("a box heavier than every payload is TOO_HEAVY")
        void tooHeavy() {
            var view = service.trial(trial(weighed(600, 400, 300, 2, new BigDecimal("20000"), false)));

            assertThat(view.vehicles()).isEmpty();
            assertThat(view.unplaced()).singleElement()
                    .satisfies(u -> assertThat(u.reason().name()).isEqualTo("TOO_HEAVY"));
        }

        @Test
        @DisplayName("the total weight is shared out exactly, and a gram over 3 000 boxes still weighs something")
        void boxWeight() {
            assertThat(LoadEstimateService.boxWeight(new BigDecimal("1"), 3)).isEqualByComparingTo("0.333333333");
            assertThat(LoadEstimateService.boxWeight(new BigDecimal("0.001"), 3_000)).isPositive();
            assertThat(LoadEstimateService.boxWeight(new BigDecimal("1E-12"), 3_000)).isPositive();
        }

        @Test
        @DisplayName("the 'Hàng chèn' flag is read in PRIORITY_FILL only: elsewhere every line is main cargo")
        void fillOnlyInPriorityFill() {
            // Only fill cargo: in PRIORITY_FILL it never opens a vehicle; in any other mode it is cargo like any.
            var fill = weighed(500, 500, 500, 3, new BigDecimal("3"), true);

            var priority = service.trial(trial(SelectionMode.PRIORITY_FILL, fill));
            var single = service.trial(trial(SelectionMode.SINGLE_TYPE, fill));

            assertThat(priority.selectionMode()).isEqualTo(SelectionMode.PRIORITY_FILL);
            assertThat(priority.vehicles()).isEmpty();
            assertThat(priority.unplaced()).singleElement().satisfies(u -> {
                assertThat(u.quantity()).isEqualTo(3);
                assertThat(u.reason().name()).isEqualTo("NO_SPACE");
            });
            assertThat(single.vehicles()).singleElement().satisfies(v -> assertThat(v.boxes()).hasSize(3));
        }

        @Test
        @DisplayName("KEEP_LINES: a sheet row is a line, its boxes ride in one vehicle")
        void keepLinesByRow() {
            truck.apply("Truck 5t", "TRUCK", 6000, 2400, 2400, 0, null, null, new BigDecimal("5000"),
                    "ACTIVE");
            fleetCounts.put(truck.getId(), 3);
            // 2 x 2 x 6 = 24 cubes a truck; rows of 14 and 14 cannot share one.
            var view = service.trial(trial(SelectionMode.KEEP_LINES,
                    weighed(1000, 1000, 1000, 14, new BigDecimal("140"), false),
                    weighed(1000, 1000, 1000, 14, new BigDecimal("140"), false)));

            assertThat(view.selectionMode()).isEqualTo(SelectionMode.KEEP_LINES);
            assertThat(view.unplaced()).isEmpty();
            assertThat(view.vehicles()).hasSize(2).allSatisfy(v -> assertThat(v.boxes()).hasSize(14));
        }

        @Test
        @DisplayName("the same carton cap as an estimate: more than 3 000 boxes is 422 LOAD_ESTIMATE_TOO_MANY_CARTONS")
        void cartonCap() {
            assertThat(EstimateCartons.MAX_BOXES).isEqualTo(3_000);

            var thrown = refusal(() -> service.trial(trial(line(100, 100, 100, 2_000), line(100, 100, 100, 1_001))));

            assertThat(thrown.errorCode()).isEqualTo(ErrorCode.LOAD_ESTIMATE_TOO_MANY_CARTONS);
            verify(estimates, never()).saveAndFlush(any());
        }

        @Test
        @DisplayName("a huge quantity does not overflow the cap")
        void quantityDoesNotOverflow() {
            var thrown = refusal(() -> service.trial(trial(line(100, 100, 100, Integer.MAX_VALUE),
                    line(100, 100, 100, Integer.MAX_VALUE))));
            assertThat(thrown.errorCode()).isEqualTo(ErrorCode.LOAD_ESTIMATE_TOO_MANY_CARTONS);
        }

        @Test
        @DisplayName("no line, or a size, quantity or weight that is not positive, is VALIDATION_FAILED")
        void validation() {
            assertThat(refusal(() -> service.trial(new LoadEstimates.TrialEstimate(List.of(), List.of(), null)))
                    .errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
            for (var bad : List.of(line(0, 400, 300, 1), line(600, 0, 300, 1), line(600, 400, 0, 1),
                    line(600, 400, 300, 0), weighed(600, 400, 300, 1, BigDecimal.ZERO, false),
                    weighed(600, 400, 300, 1, null, false))) {
                var thrown = refusal(() -> service.trial(trial(bad)));
                assertThat(thrown.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
                assertThat(thrown.fieldErrors()).extracting(f -> f.field()).containsExactly("lines[0]");
            }
        }

        @Test
        @DisplayName("an inactive or unknown vehicle type is refused as for an estimate")
        void vehicleTypes() {
            truck.apply("Truck 5t", "TRUCK", 6000, 2400, 2400, 0, null, null, new BigDecimal("5000"),
                    "INACTIVE");
            fleetCounts.put(truck.getId(), 3);
            assertThat(refusal(() -> service.trial(trial(line(600, 400, 300, 1)))).errorCode())
                    .isEqualTo(ErrorCode.VEHICLE_TYPE_INACTIVE);
            var unknown = new LoadEstimates.TrialEstimate(List.of(line(600, 400, 300, 1)),
                    List.of(UUID.randomUUID()), null);
            assertThat(refusal(() -> service.trial(unknown)).errorCode()).isEqualTo(ErrorCode.VEHICLE_TYPE_NOT_FOUND);
        }

        @Test
        @DisplayName("a box too large for the vehicle is reported unplaced, not an error")
        void tooLarge() {
            var view = service.trial(trial(line(9000, 400, 300, 2)));

            assertThat(view.vehicles()).isEmpty();
            assertThat(view.unplaced()).singleElement().satisfies(u -> {
                assertThat(u.quantity()).isEqualTo(2);
                assertThat(u.reason().name()).isEqualTo("TOO_LARGE");
                assertThat(u.partName()).isEqualTo("Box");
            });
        }

        @Test
        @DisplayName("the name falls back to the group, then to the line number; a fixed box keeps its orientation")
        void namesAndRotation() {
            var view = service.trial(trial(
                    new LoadEstimates.TrialLine(null, " G9 ", 600, 400, 300, 1, BigDecimal.ONE, false, false),
                    new LoadEstimates.TrialLine(" ", null, 500, 500, 500, 1, BigDecimal.ONE, true, false)));

            var boxes = view.vehicles().get(0).boxes();
            assertThat(boxes).extracting(b -> b.partName()).containsExactlyInAnyOrder("G9", "Line 2");
            assertThat(boxes).filteredOn(b -> b.partName().equals("G9")).singleElement().satisfies(b -> {
                assertThat(b.rotatable()).isFalse();
                assertThat(b.orientation()).isEqualTo("LWH");
            });
        }
    }

    @Nested
    @DisplayName("a line already allocated (09 §4.0 step 2, 07 BR-03; RTM 09A-84)")
    class AllocatedLines {

        private final UUID first = UUID.randomUUID();
        private final UUID second = UUID.randomUUID();
        private final UUID third = UUID.randomUUID();

        /** The order's line of {@code quantity} cartons (one unit each) holding the three reservations. */
        private void anOrderHolding(int quantity) {
            var line = new OrderSummary.LineSummary(lineId, "CUP-12OZ", quantity, Money.vnd(1000),
                    Money.vnd(1000L * quantity), List.of(first, second, third));
            var lifecycle = new OrderSummary.Lifecycle(null, null, null, null, null, null, null, null, null,
                    BigDecimal.ZERO, BigDecimal.ZERO, List.of(new OrderSummary.LineProgress(lineId, 0, 0, 0)),
                    List.of());
            when(orders.findById(orderId)).thenReturn(Optional.of(new OrderSummary(orderId, "SO-0001",
                    UUID.randomUUID(), OrderStatus.READY_TO_FULFILL, Money.vnd(1000L * quantity), List.of(line), NOW,
                    null, null, null, null, null, null, null, null, WAREHOUSE, NOW, null, lifecycle)));
        }

        private HoldView hold(UUID id, String lpn, HoldView.Status status) {
            return new HoldView(id, "CUP-12OZ", lpn == null ? null : "HCM-A01-1-A", null, 1, status, null, lpn,
                    lpn != null);
        }

        private List<String> labels(LoadEstimates.LoadEstimateView view) {
            return view.vehicles().stream().flatMap(v -> v.boxes().stream()).map(b -> b.label()).sorted().toList();
        }

        @Test
        @DisplayName("every unit allocated: one carton per allocated LPN, labelled with it; the packaging is not "
                + "asked again")
        void everyUnitAllocated() {
            anOrderHolding(3);
            when(inventory.holds(any())).thenReturn(List.of(hold(first, "LPN-0001", HoldView.Status.HELD),
                    hold(second, "LPN-0002", HoldView.Status.HELD), hold(third, "LPN-0003", HoldView.Status.HELD)));

            var view = service.create(create());

            assertThat(view.lines()).singleElement().satisfies(l -> assertThat(l.cartons()).isEqualTo(3));
            assertThat(labels(view)).containsExactly("LPN-0001", "LPN-0002", "LPN-0003");
            verify(packaging).resolveAll(any());
        }

        @Test
        @DisplayName("part allocated (a later delivery batch): the allocated LPNs, then the rest from the packaging")
        void partAllocated() {
            anOrderHolding(5);
            when(inventory.holds(any())).thenReturn(List.of(hold(first, "LPN-0001", HoldView.Status.HELD),
                    hold(second, "LPN-0002", HoldView.Status.HELD), hold(third, null, HoldView.Status.HELD)));

            var view = service.create(create());

            assertThat(view.lines()).singleElement().satisfies(l -> {
                assertThat(l.quantity()).isEqualTo(5);
                assertThat(l.cartons()).isEqualTo(5);
            });
            assertThat(labels(view)).containsExactly("CUP-12OZ", "CUP-12OZ", "CUP-12OZ", "LPN-0001", "LPN-0002");
        }

        @Test
        @DisplayName("a carton already picked, or a released hold, is not an allocated carton: the line counts from "
                + "its packaging")
        void pickedOrReleased() {
            anOrderHolding(3);
            when(inventory.holds(any())).thenReturn(List.of(hold(first, "LPN-0001", HoldView.Status.CONSUMED),
                    hold(second, "LPN-0002", HoldView.Status.RELEASED), hold(third, null, HoldView.Status.HELD)));

            var view = service.create(create());

            assertThat(view.lines()).singleElement().satisfies(l -> assertThat(l.cartons()).isEqualTo(3));
            assertThat(labels(view)).containsOnly("CUP-12OZ");
        }

        @Test
        @DisplayName("holds for more than the line still ships are not used: the line counts from its packaging")
        void moreHeldThanLeft() {
            anOrderHolding(2);
            when(inventory.holds(any())).thenReturn(List.of(hold(first, "LPN-0001", HoldView.Status.HELD),
                    hold(second, "LPN-0002", HoldView.Status.HELD), hold(third, "LPN-0003", HoldView.Status.HELD)));

            var view = service.create(create());

            assertThat(view.lines()).singleElement().satisfies(l -> assertThat(l.cartons()).isEqualTo(2));
            assertThat(labels(view)).containsOnly("CUP-12OZ");
        }
    }


    @Nested
    @DisplayName("a delivery batch (HOP-DONG-API-2 LE): estimated beside the whole order, under its own lock")
    class DeliveryBatch {

        private final UUID batchId = UUID.randomUUID();

        private LoadEstimates.CreateEstimate ofBatch() {
            return new LoadEstimates.CreateEstimate(List.of(new LoadEstimates.Source(LoadEstimates.SourceType.ORDER,
                    orderId, batchId)), null, List.of(truckId), null);
        }

        private void batch(String state, int units) {
            when(batches.batch(orderId, batchId)).thenReturn(Optional.of(new DeliveryBatchEstimates.BatchToEstimate(
                    batchId, 2, state, java.util.Map.of(lineId, units))));
        }

        private LoadEstimateJpaEntity row(UUID batch, Integer seq, UUID warehouse) {
            return new LoadEstimateJpaEntity(UUID.randomUUID(), "ORDER", orderId, batch, seq, warehouse,
                    json.createArrayNode(), "SINGLE_TYPE", json.createArrayNode(), json.createObjectNode(),
                    json.createArrayNode(), json.createArrayNode());
        }

        @Test
        @DisplayName("loads the batch's units only, is stored with the batch and its number under the batch's lock, "
                + "and supersedes the batch's current estimate - never the whole order's")
        void estimatesTheBatch() {
            batch("READY", 4);
            LoadEstimateJpaEntity earlier = row(batchId, 2, WAREHOUSE);
            when(estimates.findBySourceTypeAndSourceIdAndDeliveryBatchIdAndStatus("ORDER", orderId, batchId,
                    "CURRENT")).thenReturn(Optional.of(earlier));

            var view = service.create(ofBatch());

            assertThat(view.deliveryBatchId()).isEqualTo(batchId);
            assertThat(view.deliveryBatchSeq()).isEqualTo(2);
            assertThat(view.lines()).singleElement().satisfies(l -> assertThat(l.quantity()).as("the batch's 4 of "
                    + "the order's 10").isEqualTo(4));
            assertThat(earlier.getStatus()).isEqualTo("SUPERSEDED");
            verify(estimates).lockSource("ORDER:" + orderId + ":" + batchId);
            verify(estimates, never()).lockSource("ORDER:" + orderId);
            verify(estimates, never()).findBySourceTypeAndSourceIdAndDeliveryBatchIdIsNullAndStatus(any(), any(),
                    any());
        }

        @Test
        @DisplayName("a batch not of the order is DELIVERY_BATCH_NOT_FOUND; one handed over, delivered or closed is "
                + "LOAD_ESTIMATE_BATCH_NOT_ELIGIBLE")
        void onlyAnOpenBatchOfTheOrder() {
            when(batches.batch(orderId, batchId)).thenReturn(Optional.empty());
            assertThat(refusal(() -> service.create(ofBatch())).errorCode())
                    .isEqualTo(ErrorCode.DELIVERY_BATCH_NOT_FOUND);
            for (String state : List.of("IN_DELIVERY", "DELIVERED", "CLOSED")) {
                batch(state, 4);
                assertThat(refusal(() -> service.create(ofBatch())).errorCode()).as(state)
                        .isEqualTo(ErrorCode.LOAD_ESTIMATE_BATCH_NOT_ELIGIBLE);
            }
            verify(estimates, never()).saveAndFlush(any());
            batch("AWAITING_STOCK", 4);
            assertThat(service.create(ofBatch()).deliveryBatchId()).isEqualTo(batchId);
        }

        @Test
        @DisplayName("a batch handed over while it was planned is refused under the order's lock; one whose units "
                + "changed too; nothing is saved")
        void batchChangedMeanwhile() {
            when(batches.batch(orderId, batchId)).thenReturn(
                    Optional.of(new DeliveryBatchEstimates.BatchToEstimate(batchId, 2, "READY",
                            java.util.Map.of(lineId, 4))),
                    Optional.of(new DeliveryBatchEstimates.BatchToEstimate(batchId, 2, "IN_DELIVERY",
                            java.util.Map.of(lineId, 4))));
            assertThat(refusal(() -> service.create(ofBatch())).errorCode())
                    .isEqualTo(ErrorCode.LOAD_ESTIMATE_BATCH_NOT_ELIGIBLE);

            when(batches.batch(orderId, batchId)).thenReturn(
                    Optional.of(new DeliveryBatchEstimates.BatchToEstimate(batchId, 2, "READY",
                            java.util.Map.of(lineId, 4))),
                    Optional.of(new DeliveryBatchEstimates.BatchToEstimate(batchId, 2, "READY",
                            java.util.Map.of(lineId, 2))));
            assertThat(refusal(() -> service.create(ofBatch())).errorCode())
                    .isEqualTo(ErrorCode.LOAD_ESTIMATE_SOURCE_NOT_ELIGIBLE);
            verify(estimates, never()).saveAndFlush(any());
        }

        @Test
        @DisplayName("the current estimate and the order state are read per part: the batch's, not the whole order's")
        void readsPerBatch() {
            LoadEstimateJpaEntity ofBatch = row(batchId, 2, WAREHOUSE);
            when(estimates.findBySourceTypeAndSourceIdAndDeliveryBatchIdAndStatus("ORDER", orderId, batchId,
                    "CURRENT")).thenReturn(Optional.of(ofBatch));
            when(estimates.findBySourceTypeAndSourceIdAndDeliveryBatchIdIsNullAndStatus("ORDER", orderId, "CURRENT"))
                    .thenReturn(Optional.empty());

            assertThat(service.current(LoadEstimates.SourceType.ORDER, orderId, batchId).id())
                    .isEqualTo(ofBatch.getId());
            assertThat(refusal(() -> service.current(LoadEstimates.SourceType.ORDER, orderId)).errorCode())
                    .isEqualTo(ErrorCode.LOAD_ESTIMATE_NOT_FOUND);
            assertThat(service.orderState(orderId, batchId).current().deliveryBatchSeq()).isEqualTo(2);

            LoadEstimateJpaEntity old = row(batchId, 2, OTHER_WAREHOUSE);
            when(estimates.findBySourceTypeAndSourceIdAndDeliveryBatchIdAndStatus("ORDER", orderId, batchId,
                    "CURRENT")).thenReturn(Optional.of(old));
            when(estimates.findFirstBySourceTypeAndSourceIdAndDeliveryBatchIdOrderByCreatedAtDescIdDesc("ORDER",
                    orderId, batchId)).thenReturn(Optional.of(old));
            var stale = service.orderState(orderId, batchId);
            assertThat(stale.current()).as("a batch estimate of another warehouse is no current one").isNull();
            assertThat(stale.stale().estimateId()).isEqualTo(old.getId());
        }

        @Test
        @DisplayName("a load plan's reconciliation reads the whole order's estimates only")
        void currentOfOrdersIsWholeOrderOnly() {
            service.currentOfOrders(List.of(orderId));

            verify(estimates).findAllBySourceTypeAndSourceIdInAndDeliveryBatchIdIsNullAndStatus("ORDER",
                    java.util.Set.of(orderId), "CURRENT");
        }

        @Test
        @DisplayName("a warehouse change takes the order's lock, then each batch's in one order, before it reads, and "
                + "supersedes the batches' estimates of the old warehouse too")
        void warehouseChangeSupersedesBatchEstimates() {
            UUID secondBatch = UUID.randomUUID();
            LoadEstimateJpaEntity whole = row(null, null, OTHER_WAREHOUSE);
            LoadEstimateJpaEntity ofBatch = row(batchId, 1, OTHER_WAREHOUSE);
            LoadEstimateJpaEntity ofSecond = row(secondBatch, 2, WAREHOUSE);
            when(estimates.findBatchIdsBySourceAndStatus("ORDER", orderId, "CURRENT"))
                    .thenReturn(List.of(secondBatch, batchId));
            when(estimates.findAllBySourceTypeAndSourceIdAndStatus("ORDER", orderId, "CURRENT"))
                    .thenReturn(List.of(whole, ofBatch, ofSecond));

            assertThat(service.supersedeAwayFrom(orderId, WAREHOUSE)).isEqualTo(2);

            assertThat(whole.getStatus()).isEqualTo("SUPERSEDED");
            assertThat(ofBatch.getStatus()).isEqualTo("SUPERSEDED");
            assertThat(ofSecond.getStatus()).as("already of the new warehouse").isEqualTo("CURRENT");
            List<String> keys = java.util.stream.Stream.of(batchId, secondBatch)
                    .map(b -> "ORDER:" + orderId + ":" + b).sorted().toList();
            var order = inOrder(estimates);
            order.verify(estimates).lockSource("ORDER:" + orderId);
            order.verify(estimates).lockSource(keys.get(0));
            order.verify(estimates).lockSource(keys.get(1));
            order.verify(estimates).findAllBySourceTypeAndSourceIdAndStatus("ORDER", orderId, "CURRENT");
        }
    }
}
