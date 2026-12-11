package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.fulfillment.internal.domain.DispatchLoad;
import com.stockflow.fulfillment.internal.entity.DispatchLoadJpaEntity;
import com.stockflow.fulfillment.internal.entity.DriverProfileJpaEntity;
import com.stockflow.fulfillment.internal.entity.VehicleJpaEntity;
import com.stockflow.fulfillment.internal.repository.DispatchLoadJpaRepository;
import com.stockflow.fulfillment.internal.repository.DriverProfileJpaRepository;
import com.stockflow.fulfillment.internal.repository.LoadAssignmentJpaRepository;
import com.stockflow.fulfillment.internal.repository.VehicleJpaRepository;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.identity.api.StaffAccount;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Who may drive a trip and with what (kltn-docs 09 BR-42, BR-48, BR-49; XR-2; owner decisions q2, q3, q5): a vehicle of
 * the trip's warehouse, of its plan vehicle's type and AVAILABLE; a driver whose profile is ACTIVE there and whose
 * account is an active DRIVER still assigned to it; neither on another trip not back yet. The table's own checks are
 * {@code tools/db/qa/99_load_assignment.sql}'s.
 */
class LoadAssignmentsTest {

    private static final UUID HCM = UUID.randomUUID();
    private static final UUID HAN = UUID.randomUUID();
    private static final UUID TRUCK = UUID.randomUUID();
    private static final UUID PICKUP = UUID.randomUUID();

    private final VehicleJpaRepository vehicles = mock(VehicleJpaRepository.class);
    private final DriverProfileJpaRepository profiles = mock(DriverProfileJpaRepository.class);
    private final DispatchLoadJpaRepository loads = mock(DispatchLoadJpaRepository.class);
    private final IdentityService identity = mock(IdentityService.class);
    private final AvailableDrivers available = new AvailableDrivers(profiles, identity);
    private final LoadAssignments assignments = new LoadAssignments(vehicles, profiles, loads,
            mock(LoadAssignmentJpaRepository.class), identity, available);

    private DispatchLoadJpaEntity trip;
    private VehicleJpaEntity truck;
    private DriverProfileJpaEntity profile;
    private UUID driver;

    @BeforeEach
    void aTripOfHcm() {
        trip = header(UUID.randomUUID(), "SFC-HCM-261211-001-4");
        truck = vehicle(HCM, TRUCK, Vehicles.AVAILABLE, "51C-123.45");
        driver = UUID.randomUUID();
        profile = profile(driver, HCM, Drivers.ACTIVE);
        account(driver, true, HCM);
        when(loads.findByVehicleIdInAndStatusIn(anyCollection(), any())).thenReturn(List.of());
        when(loads.findByDriverUserIdInAndStatusIn(anyCollection(), any())).thenReturn(List.of());
    }

    private static DispatchLoadJpaEntity header(UUID id, String code) {
        DispatchLoad load = DispatchLoad.planFullTruckload(id, code, UUID.randomUUID(), HCM, UUID.randomUUID());
        DispatchLoadJpaEntity header = new DispatchLoadJpaEntity(load.snapshot());
        header.apply(load.snapshot());
        return header;
    }

    private VehicleJpaEntity vehicle(UUID warehouse, UUID type, String status, String plate) {
        VehicleJpaEntity v = new VehicleJpaEntity(UUID.randomUUID(), warehouse);
        v.apply(plate, plate.replaceAll("[^A-Z0-9]", ""), type, status, null);
        when(vehicles.findById(v.getId())).thenReturn(Optional.of(v));
        return v;
    }

    private DriverProfileJpaEntity profile(UUID userId, UUID warehouse, String status) {
        DriverProfileJpaEntity p = new DriverProfileJpaEntity(UUID.randomUUID(), userId, warehouse, status);
        p.apply("C", "0912000001", null);
        when(profiles.findByUserId(userId)).thenReturn(Optional.of(p));
        return p;
    }

    private void account(UUID userId, boolean active, UUID... warehouses) {
        when(identity.staffAccounts(List.of(userId))).thenReturn(Map.of(userId,
                new StaffAccount(userId, "taixe", "Nguyễn Văn Tài", active, List.of(warehouses))));
        when(identity.isActiveUserWithAnyRole(eq(userId), any(String[].class))).thenReturn(active);
    }

    private ErrorCode refusal(UUID vehicleId, UUID driverUserId) {
        try {
            assignments.requireEligible(trip, TRUCK, vehicleId, driverUserId);
        } catch (BusinessException e) {
            return e.errorCode();
        }
        throw new AssertionError("not refused");
    }

    @Test
    @DisplayName("an eligible crew comes back as what the trip copies: the plate, the account's name, the profile's phone")
    void eligible() {
        DispatchLoad.Crew crew = assignments.requireEligible(trip, TRUCK, truck.getId(), driver);

        assertThat(crew).isEqualTo(new DispatchLoad.Crew(truck.getId(), "51C-123.45", driver, "Nguyễn Văn Tài",
                "0912000001"));
    }

    @Test
    @DisplayName("a vehicle of another warehouse, of another type than the plan's, in maintenance or unknown: "
            + "LOAD_VEHICLE_NOT_ELIGIBLE")
    void vehicleNotEligible() {
        assertThat(refusal(vehicle(HAN, TRUCK, Vehicles.AVAILABLE, "29C-1").getId(), driver))
                .isEqualTo(ErrorCode.LOAD_VEHICLE_NOT_ELIGIBLE);
        assertThat(refusal(vehicle(HCM, PICKUP, Vehicles.AVAILABLE, "51C-2").getId(), driver))
                .isEqualTo(ErrorCode.LOAD_VEHICLE_NOT_ELIGIBLE);
        assertThat(refusal(vehicle(HCM, TRUCK, Vehicles.MAINTENANCE, "51C-3").getId(), driver))
                .isEqualTo(ErrorCode.LOAD_VEHICLE_NOT_ELIGIBLE);
        assertThat(refusal(UUID.randomUUID(), driver)).isEqualTo(ErrorCode.LOAD_VEHICLE_NOT_ELIGIBLE);
    }

    @Test
    @DisplayName("a driver stopped, of another warehouse, whose account lost the warehouse (\"Lệch kho\") or is not "
            + "active, or with no profile: LOAD_DRIVER_NOT_ELIGIBLE")
    void driverNotEligible() {
        UUID stopped = UUID.randomUUID();
        profile(stopped, HCM, Drivers.INACTIVE);
        account(stopped, true, HCM);
        assertThat(refusal(truck.getId(), stopped)).isEqualTo(ErrorCode.LOAD_DRIVER_NOT_ELIGIBLE);

        UUID elsewhere = UUID.randomUUID();
        profile(elsewhere, HAN, Drivers.ACTIVE);
        account(elsewhere, true, HAN, HCM);
        assertThat(refusal(truck.getId(), elsewhere)).isEqualTo(ErrorCode.LOAD_DRIVER_NOT_ELIGIBLE);

        UUID mismatch = UUID.randomUUID();
        profile(mismatch, HCM, Drivers.ACTIVE);
        account(mismatch, true, HAN);
        assertThat(refusal(truck.getId(), mismatch)).isEqualTo(ErrorCode.LOAD_DRIVER_NOT_ELIGIBLE);

        UUID locked = UUID.randomUUID();
        profile(locked, HCM, Drivers.ACTIVE);
        account(locked, false, HCM);
        assertThat(refusal(truck.getId(), locked)).isEqualTo(ErrorCode.LOAD_DRIVER_NOT_ELIGIBLE);

        UUID none = UUID.randomUUID();
        when(profiles.findByUserId(none)).thenReturn(Optional.empty());
        account(none, true, HCM);
        assertThat(refusal(truck.getId(), none)).isEqualTo(ErrorCode.LOAD_DRIVER_NOT_ELIGIBLE);
    }

    @Test
    @DisplayName("BR-49 (q3): a vehicle or a driver on another trip ASSIGNED or DISPATCHED is busy, naming that trip; "
            + "the trip's own crew is not busy (assigned again)")
    void busy() {
        DispatchLoadJpaEntity other = header(UUID.randomUUID(), "SFC-HCM-261211-002-2");
        when(loads.findByVehicleIdInAndStatusIn(List.of(truck.getId()), LoadAssignments.ON_TRIP))
                .thenReturn(List.of(other));
        try {
            assignments.requireEligible(trip, TRUCK, truck.getId(), driver);
            throw new AssertionError("not refused");
        } catch (BusinessException e) {
            assertThat(e.errorCode()).isEqualTo(ErrorCode.LOAD_VEHICLE_BUSY);
            assertThat(e.details()).containsEntry("loadCode", "SFC-HCM-261211-002-2");
        }

        when(loads.findByVehicleIdInAndStatusIn(List.of(truck.getId()), LoadAssignments.ON_TRIP))
                .thenReturn(List.of(trip));
        when(loads.findByDriverUserIdInAndStatusIn(List.of(driver), LoadAssignments.ON_TRIP))
                .thenReturn(List.of(other));
        assertThat(refusal(truck.getId(), driver)).isEqualTo(ErrorCode.LOAD_DRIVER_BUSY);

        when(loads.findByDriverUserIdInAndStatusIn(List.of(driver), LoadAssignments.ON_TRIP))
                .thenReturn(List.of(trip));
        assertThat(assignments.requireEligible(trip, TRUCK, truck.getId(), driver).vehicleId())
                .isEqualTo(truck.getId());
    }

    @Test
    @DisplayName("the screen's flag reads the handover's rule without throwing: an eligible driver is, one stopped since "
            + "is not; a trip with no driver account (of before) is not flagged")
    void driverStillEligible() {
        org.springframework.test.util.ReflectionTestUtils.setField(trip, "driverUserId", driver);
        assertThat(assignments.driverStillEligible(trip)).isTrue();
        profile.changeStatus(Drivers.INACTIVE);
        assertThat(assignments.driverStillEligible(trip)).isFalse();
        assertThat(assignments.driverStillEligible(header(UUID.randomUUID(), "LD-20261204-0001"))).isTrue();
    }

    @Test
    @DisplayName("no vehicle or no driver named: VALIDATION_FAILED naming both")
    void missing() {
        assertThat(refusal(null, null)).isEqualTo(ErrorCode.VALIDATION_FAILED);
    }

    @Test
    @DisplayName("the form: the warehouse's AVAILABLE vehicles of the type and its eligible drivers, each busy one with "
            + "the trip holding it")
    void theForm() {
        when(vehicles.findByWarehouseIdAndVehicleTypeIdAndStatusOrderByPlateAsc(HCM, TRUCK, Vehicles.AVAILABLE))
                .thenReturn(List.of(truck));
        DispatchLoadJpaEntity other = header(UUID.randomUUID(), "SFC-HCM-261211-002-2");
        org.springframework.test.util.ReflectionTestUtils.setField(other, "vehicleId", truck.getId());
        when(loads.findByVehicleIdInAndStatusIn(List.of(truck.getId()), LoadAssignments.ON_TRIP))
                .thenReturn(List.of(other));
        when(profiles.findByWarehouseIdAndStatus(HCM, Drivers.ACTIVE)).thenReturn(List.of(profile));
        when(identity.staffAccounts(anyCollection())).thenReturn(Map.of(driver,
                new StaffAccount(driver, "taixe", "Nguyễn Văn Tài", true, List.of(HCM))));

        assertThat(assignments.vehicles(trip, TRUCK)).singleElement().satisfies(v -> {
            assertThat(v.plate()).isEqualTo("51C-123.45");
            assertThat(v.busyLoadCode()).isEqualTo("SFC-HCM-261211-002-2");
        });
        assertThat(assignments.drivers(trip)).singleElement().satisfies(d -> {
            assertThat(d.name()).isEqualTo("Nguyễn Văn Tài");
            assertThat(d.phone()).isEqualTo("0912000001");
            assertThat(d.licenseClass()).isEqualTo("C");
            assertThat(d.busyLoadId()).isNull();
        });
    }
}
