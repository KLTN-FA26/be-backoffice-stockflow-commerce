package com.stockflow.fulfillment.internal.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.DataScopeContext;
import com.stockflow.contracts.VehicleTransferred;
import com.stockflow.fulfillment.internal.entity.VehicleChangeJpaEntity;
import com.stockflow.fulfillment.internal.entity.VehicleJpaEntity;
import com.stockflow.fulfillment.internal.entity.VehicleTypeJpaEntity;
import com.stockflow.fulfillment.internal.repository.VehicleChangeJpaRepository;
import com.stockflow.fulfillment.internal.repository.VehicleJpaRepository;
import com.stockflow.fulfillment.internal.repository.VehicleTypeJpaRepository;
import com.stockflow.warehouse.api.WarehouseService;
import com.stockflow.warehouse.api.WarehouseView;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;

/** The company's vehicles by warehouse (kltn-docs 09 BR-48; XR-1 and the owner's transfer decisions of 10/12/2026). */
class VehicleServiceTest {

    private static final UUID HCM = UUID.randomUUID();
    private static final UUID HAN = UUID.randomUUID();
    private static final UUID CLOSED = UUID.randomUUID();

    private final VehicleJpaRepository vehicles = mock(VehicleJpaRepository.class);
    private final VehicleChangeJpaRepository changes = mock(VehicleChangeJpaRepository.class);
    private final VehicleTypeJpaRepository types = mock(VehicleTypeJpaRepository.class);
    private final WarehouseService warehouses = mock(WarehouseService.class);
    private final ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
    private final com.stockflow.fulfillment.internal.repository.DispatchLoadJpaRepository trips =
            mock(com.stockflow.fulfillment.internal.repository.DispatchLoadJpaRepository.class);
    private final VehicleService service = new VehicleService(vehicles, changes, types, warehouses, publisher, trips);

    private final CurrentUser actor = FulfillmentFixtures.user();
    private final List<VehicleChangeJpaEntity> logged = new ArrayList<>();
    private VehicleTypeJpaEntity truck;
    private VehicleTypeJpaEntity container;

    @BeforeEach
    void catalogues() {
        truck = type("TRUCK-5T", "TRUCK");
        container = type("20DC", "CONTAINER");
        Map<UUID, WarehouseView> all = Map.of(
                HCM, new WarehouseView(HCM, "HCM", "Kho Hồ Chí Minh", "HCM", true),
                HAN, new WarehouseView(HAN, "HAN", "Kho Hà Nội", "HN", true),
                CLOSED, new WarehouseView(CLOSED, "OLD", "Kho cũ", "-", false));
        when(warehouses.findWarehouse(any())).thenAnswer(call -> Optional.ofNullable(all.get(call.<UUID>getArgument(0))));
        when(warehouses.findWarehouses(anyCollection())).thenAnswer(call -> call.<Collection<UUID>>getArgument(0)
                .stream().filter(all::containsKey).collect(Collectors.toMap(Function.identity(), all::get)));
        when(types.findAllById(any())).thenReturn(List.of(truck, container));
        when(vehicles.findByPlateKey(any())).thenReturn(Optional.empty());
        when(vehicles.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));
        when(changes.save(any())).thenAnswer(call -> {
            logged.add(call.getArgument(0));
            return call.getArgument(0);
        });
    }

    @AfterEach
    void noScope() {
        DataScopeContext.clear();
    }

    private VehicleTypeJpaEntity type(String code, String kind) {
        VehicleTypeJpaEntity t = new VehicleTypeJpaEntity(UUID.randomUUID(), code);
        t.apply(code, kind, 6000, 2400, 2400, 0, null, null, new BigDecimal("5000"), "ACTIVE");
        when(types.findById(t.getId())).thenReturn(Optional.of(t));
        return t;
    }

    private VehicleJpaEntity existing(String plate, UUID warehouseId) {
        VehicleJpaEntity v = new VehicleJpaEntity(UUID.randomUUID(), warehouseId);
        v.apply(plate, VehicleService.plateKey(plate), truck.getId(), Vehicles.AVAILABLE, null);
        when(vehicles.findById(v.getId())).thenReturn(Optional.of(v));
        return v;
    }

    private static BusinessException refusal(Runnable call) {
        try {
            call.run();
        } catch (BusinessException e) {
            return e;
        }
        throw new AssertionError("not refused");
    }

    @Nested
    @DisplayName("declaring a vehicle")
    class Declaring {

        @Test
        @DisplayName("the plate is kept as typed, upper-cased, and is unique on its letters and digits; the log says CREATED")
        void declares() {
            var view = service.create(new Vehicles.SaveVehicle("  29c-123.45 ", truck.getId(), HCM, null, " xe mới ",
                    null), actor);

            assertThat(view.plate()).isEqualTo("29C-123.45");
            assertThat(view.status()).isEqualTo(Vehicles.AVAILABLE);
            assertThat(view.note()).isEqualTo("xe mới");
            assertThat(view.warehouseCode()).isEqualTo("HCM");
            assertThat(view.vehicleTypeCode()).isEqualTo("TRUCK-5T");
            verify(vehicles).findByPlateKey("29C12345");
            assertThat(logged).singleElement().satisfies(c -> {
                assertThat(c.getKind()).isEqualTo("CREATED");
                assertThat(c.getChangedByUserId()).isEqualTo(actor.userId());
            });
        }

        @Test
        @DisplayName("the same plate written another way is 409 VEHICLE_PLATE_TAKEN")
        void plateTaken() {
            VehicleJpaEntity other = existing("29C-123.45", HAN);
            when(vehicles.findByPlateKey("29C12345")).thenReturn(Optional.of(other));

            assertThat(refusal(() -> service.create(new Vehicles.SaveVehicle("29C 12345", truck.getId(), HCM, null,
                    null, null), actor)).errorCode()).isEqualTo(ErrorCode.VEHICLE_PLATE_TAKEN);
            verify(vehicles, never()).saveAndFlush(any());
        }

        @Test
        @DisplayName("a container is not one of the company's vehicles")
        void noContainer() {
            BusinessException e = refusal(() -> service.create(new Vehicles.SaveVehicle("29C-123.45",
                    container.getId(), HCM, null, null, null), actor));

            assertThat(e.fieldErrors()).extracting(f -> f.code()).containsExactly("VEHICLE_TYPE_NOT_FOR_FLEET");
        }

        @Test
        @DisplayName("a plate of too few letters and digits, or of other signs, is refused with the field")
        void plateShape() {
            for (String plate : List.of("29-1", "29C/12345", "")) {
                BusinessException e = refusal(() -> service.create(new Vehicles.SaveVehicle(plate, truck.getId(), HCM,
                        null, null, null), actor));
                assertThat(e.fieldErrors()).extracting(f -> f.code()).contains("VEHICLE_PLATE_INVALID");
            }
        }

        @Test
        @DisplayName("not at a warehouse that is not active")
        void activeWarehouse() {
            BusinessException e = refusal(() -> service.create(new Vehicles.SaveVehicle("29C-123.45", truck.getId(),
                    CLOSED, null, null, null), actor));

            assertThat(e.fieldErrors()).extracting(f -> f.code()).containsExactly("VEHICLE_WAREHOUSE_INACTIVE");
        }

        @Test
        @DisplayName("a warehouse-bound manager declares at their own warehouses only")
        void ownWarehouseOnly() {
            DataScopeContext.set(DataScope.WAREHOUSE, FulfillmentFixtures.userOf(HAN));

            assertThat(refusal(() -> service.create(new Vehicles.SaveVehicle("29C-123.45", truck.getId(), HCM, null,
                    null, null), actor)).errorCode()).isEqualTo(ErrorCode.OUT_OF_DATA_SCOPE);
            verify(vehicles, never()).saveAndFlush(any());
        }
    }

    @Nested
    @DisplayName("changing a vehicle")
    class Changing {

        @Test
        @DisplayName("the warehouse is not changed by an update: that is a transfer")
        void notTheWarehouse() {
            VehicleJpaEntity v = existing("29C-123.45", HCM);

            BusinessException e = refusal(() -> service.update(v.getId(), new Vehicles.SaveVehicle("29C-123.45",
                    truck.getId(), HAN, null, null, 0L), actor));

            assertThat(e.fieldErrors()).extracting(f -> f.code()).containsExactly("VEHICLE_WAREHOUSE_BY_TRANSFER");
        }

        @Test
        @DisplayName("an update on a version not read is 409 OPTIMISTIC_LOCK")
        void staleVersion() {
            VehicleJpaEntity v = existing("29C-123.45", HCM);

            assertThat(refusal(() -> service.changeStatus(v.getId(), "MAINTENANCE", 7L, actor)).errorCode())
                    .isEqualTo(ErrorCode.OPTIMISTIC_LOCK);
        }

        @Test
        @DisplayName("a status change is logged as STATUS")
        void status() {
            VehicleJpaEntity v = existing("29C-123.45", HCM);

            var view = service.changeStatus(v.getId(), "maintenance", 0L, actor);

            assertThat(view.status()).isEqualTo(Vehicles.MAINTENANCE);
            assertThat(logged).singleElement().extracting(VehicleChangeJpaEntity::getKind).isEqualTo("STATUS");
        }

        @Test
        @DisplayName("another warehouse's vehicle is not found to a warehouse-bound caller")
        void otherWarehouseHidden() {
            VehicleJpaEntity v = existing("29C-123.45", HCM);
            DataScopeContext.set(DataScope.WAREHOUSE, FulfillmentFixtures.userOf(HAN));

            assertThat(refusal(() -> service.get(v.getId())).errorCode()).isEqualTo(ErrorCode.VEHICLE_NOT_FOUND);
        }
    }

    @Nested
    @DisplayName("a vehicle on a trip ASSIGNED or DISPATCHED (09 BR-49, XR-2)")
    class OnATrip {

        private VehicleJpaEntity onTrip() {
            VehicleJpaEntity v = existing("29C-123.45", HCM);
            var trip = mock(com.stockflow.fulfillment.internal.entity.DispatchLoadJpaEntity.class);
            when(trip.getId()).thenReturn(UUID.randomUUID());
            when(trip.getCode()).thenReturn("SFC-HCM-261211-001-4");
            when(trips.findByVehicleIdInAndStatusIn(List.of(v.getId()), LoadAssignments.ON_TRIP))
                    .thenReturn(List.of(trip));
            return v;
        }

        @Test
        @DisplayName("is not sent to maintenance or stopped, by the status call or a full update: VEHICLE_ON_TRIP naming "
                + "the trip; nothing is saved")
        void staysAvailable() {
            VehicleJpaEntity v = onTrip();

            BusinessException e = refusal(() -> service.changeStatus(v.getId(), "MAINTENANCE", 0L, actor));
            assertThat(e.errorCode()).isEqualTo(ErrorCode.VEHICLE_ON_TRIP);
            assertThat(e.details()).containsEntry("loadCode", "SFC-HCM-261211-001-4");
            assertThat(refusal(() -> service.update(v.getId(), new Vehicles.SaveVehicle("29C-123.45", truck.getId(),
                    null, "INACTIVE", null, 0L), actor)).errorCode()).isEqualTo(ErrorCode.VEHICLE_ON_TRIP);
            verify(vehicles, never()).saveAndFlush(any());
        }

        @Test
        @DisplayName("is not moved to another warehouse: VEHICLE_ON_TRIP, nothing published")
        void staysAtItsWarehouse() {
            VehicleJpaEntity v = onTrip();

            assertThat(refusal(() -> service.transfer(v.getId(), HAN, "Điều xe", 0L, actor)).errorCode())
                    .isEqualTo(ErrorCode.VEHICLE_ON_TRIP);
            assertThat(v.getWarehouseId()).isEqualTo(HCM);
            verify(publisher, never()).publishEvent(any(Object.class));
        }

        @Test
        @DisplayName("may still have its note corrected, or be set AVAILABLE again")
        void noteAndAvailable() {
            VehicleJpaEntity v = onTrip();

            assertThat(service.update(v.getId(), new Vehicles.SaveVehicle("29C-123.45", truck.getId(), null, null,
                    "lốp mới", 0L), actor).note()).isEqualTo("lốp mới");
            assertThat(service.changeStatus(v.getId(), "AVAILABLE", 0L, actor).status()).isEqualTo(Vehicles.AVAILABLE);
        }
    }

    @Nested
    @DisplayName("moving a vehicle to another warehouse (one step)")
    class Transferring {

        @Test
        @DisplayName("it belongs to the destination at once, keeps its status, is logged with where from and why, "
                + "and the destination hears of it")
        void moves() {
            VehicleJpaEntity v = existing("29C-123.45", HCM);
            v.changeStatus(Vehicles.MAINTENANCE);

            var view = service.transfer(v.getId(), HAN, "  Điều xe ra Bắc ", 0L, actor);

            assertThat(view.warehouseId()).isEqualTo(HAN);
            assertThat(view.status()).isEqualTo(Vehicles.MAINTENANCE);
            VehicleChangeJpaEntity change = logged.get(0);
            assertThat(change.getKind()).isEqualTo("TRANSFERRED");
            assertThat(change.getFromWarehouseId()).isEqualTo(HCM);
            assertThat(change.getWarehouseId()).isEqualTo(HAN);
            assertThat(change.getReason()).isEqualTo("Điều xe ra Bắc");
            ArgumentCaptor<VehicleTransferred> event = ArgumentCaptor.forClass(VehicleTransferred.class);
            verify(publisher).publishEvent(event.capture());
            assertThat(event.getValue().fromWarehouseId()).isEqualTo(HCM);
            assertThat(event.getValue().toWarehouseId()).isEqualTo(HAN);
            assertThat(event.getValue().changeId()).isEqualTo(change.getId());
        }

        @Test
        @DisplayName("the source's manager may send it to a warehouse they are not assigned to")
        void toAnotherManagersWarehouse() {
            VehicleJpaEntity v = existing("29C-123.45", HCM);
            DataScopeContext.set(DataScope.WAREHOUSE, FulfillmentFixtures.userOf(HCM));

            assertThat(service.transfer(v.getId(), HAN, "Điều xe", 0L, actor).warehouseId()).isEqualTo(HAN);
        }

        @Test
        @DisplayName("no reason, or the same warehouse, is refused with both fields; nothing is published")
        void refused() {
            VehicleJpaEntity v = existing("29C-123.45", HCM);

            BusinessException e = refusal(() -> service.transfer(v.getId(), HCM, " ", 0L, actor));

            assertThat(e.fieldErrors()).extracting(f -> f.code())
                    .containsExactlyInAnyOrder("VEHICLE_TRANSFER_REASON_INVALID", "VEHICLE_TRANSFER_SAME_WAREHOUSE");
            verify(publisher, never()).publishEvent(any(Object.class));
        }

        @Test
        @DisplayName("not to a warehouse that is not active")
        void activeDestination() {
            VehicleJpaEntity v = existing("29C-123.45", HCM);

            BusinessException e = refusal(() -> service.transfer(v.getId(), CLOSED, "Điều xe", 0L, actor));

            assertThat(e.fieldErrors()).extracting(f -> f.code()).containsExactly("VEHICLE_WAREHOUSE_INACTIVE");
            assertThat(v.getWarehouseId()).isEqualTo(HCM);
        }
    }

    @Test
    @DisplayName("the plate key is the letters and digits of the plate")
    void plateKey() {
        assertThat(VehicleService.plateKey("29c-123.45")).isEqualTo("29C12345");
        assertThat(VehicleService.plateKey("51D 678.90")).isEqualTo("51D67890");
    }
}
