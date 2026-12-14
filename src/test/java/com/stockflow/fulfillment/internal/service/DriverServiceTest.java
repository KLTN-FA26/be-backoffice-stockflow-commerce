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
import com.stockflow.contracts.DriverTransferred;
import com.stockflow.fulfillment.internal.entity.DriverProfileChangeJpaEntity;
import com.stockflow.fulfillment.internal.entity.DriverProfileJpaEntity;
import com.stockflow.fulfillment.internal.repository.DriverProfileChangeJpaRepository;
import com.stockflow.fulfillment.internal.repository.DriverProfileJpaRepository;
import com.stockflow.identity.api.AssignableUser;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.identity.api.StaffAccount;
import com.stockflow.warehouse.api.WarehouseService;
import com.stockflow.warehouse.api.WarehouseView;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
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

/**
 * The driver profiles by warehouse (kltn-docs 09 BR-48; owner decisions 11/12/2026, impl-giao-p1-q3..q5): a DRIVER
 * account assigned to the warehouse gets one profile, changed, stopped with a reason and moved like a vehicle.
 */
class DriverServiceTest {

    private static final UUID HCM = UUID.randomUUID();
    private static final UUID HAN = UUID.randomUUID();
    private static final UUID DNI = UUID.randomUUID();
    private static final UUID CLOSED = UUID.randomUUID();
    /** The role the account must hold, as {@code Role.DRIVER.authority()}. */
    private static final String DRIVER = "DRIVER";

    private final DriverProfileJpaRepository profiles = mock(DriverProfileJpaRepository.class);
    private final DriverProfileChangeJpaRepository changes = mock(DriverProfileChangeJpaRepository.class);
    private final IdentityService identity = mock(IdentityService.class);
    private final WarehouseService warehouses = mock(WarehouseService.class);
    private final ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
    private final com.stockflow.fulfillment.internal.repository.DispatchLoadJpaRepository trips =
            mock(com.stockflow.fulfillment.internal.repository.DispatchLoadJpaRepository.class);
    private final DriverService service = new DriverService(profiles, changes, identity, warehouses, publisher, trips);

    private final CurrentUser actor = FulfillmentFixtures.user();
    private final List<DriverProfileChangeJpaEntity> logged = new ArrayList<>();
    private final Map<UUID, StaffAccount> accounts = new HashMap<>();

    @BeforeEach
    void world() {
        Map<UUID, WarehouseView> all = Map.of(
                HCM, new WarehouseView(HCM, "HCM", "Kho Hồ Chí Minh", "HCM", true),
                HAN, new WarehouseView(HAN, "HAN", "Kho Hà Nội", "HN", true),
                DNI, new WarehouseView(DNI, "DNI", "Kho Đồng Nai", "DN", true),
                CLOSED, new WarehouseView(CLOSED, "OLD", "Kho cũ", "-", false));
        when(warehouses.findWarehouse(any())).thenAnswer(call -> Optional.ofNullable(all.get(call.<UUID>getArgument(0))));
        when(warehouses.findWarehouses(anyCollection())).thenAnswer(call -> call.<Collection<UUID>>getArgument(0)
                .stream().filter(all::containsKey).collect(Collectors.toMap(Function.identity(), all::get)));
        when(identity.staffAccounts(anyCollection())).thenAnswer(call -> call.<Collection<UUID>>getArgument(0)
                .stream().filter(accounts::containsKey).distinct()
                .collect(Collectors.toMap(Function.identity(), accounts::get)));
        when(profiles.findByUserId(any())).thenReturn(Optional.empty());
        when(profiles.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));
        when(changes.save(any())).thenAnswer(call -> {
            logged.add(call.getArgument(0));
            return call.getArgument(0);
        });
    }

    @AfterEach
    void noScope() {
        DataScopeContext.clear();
    }

    /** An ACTIVE account holding DRIVER, assigned to {@code warehouseIds}. */
    private UUID driverAccount(String username, UUID... warehouseIds) {
        UUID id = UUID.randomUUID();
        accounts.put(id, new StaffAccount(id, username, "Nguyễn Văn " + username, true, List.of(warehouseIds)));
        when(identity.isActiveUserWithAnyRole(id, DRIVER)).thenReturn(true);
        return id;
    }

    private DriverProfileJpaEntity existing(UUID userId, UUID warehouseId) {
        DriverProfileJpaEntity p = new DriverProfileJpaEntity(UUID.randomUUID(), userId, warehouseId, Drivers.ACTIVE);
        p.apply("C", "0912345678", null);
        when(profiles.findById(p.getId())).thenReturn(Optional.of(p));
        return p;
    }

    private static Drivers.SaveDriver save(UUID userId, UUID warehouseId) {
        return new Drivers.SaveDriver(userId, warehouseId, "c", "0912 345.678", " tài xế mới ", null);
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
    @DisplayName("giving an account a profile")
    class Creating {

        @Test
        @DisplayName("an active DRIVER account of the warehouse: class upper-cased, phone without its separators, "
                + "ACTIVE, the account's names shown; the log says CREATED")
        void creates() {
            UUID user = driverAccount("tai1", HCM);

            var view = service.create(save(user, HCM), actor);

            assertThat(view.licenseClass()).isEqualTo("C");
            assertThat(view.phone()).isEqualTo("0912345678");
            assertThat(view.note()).isEqualTo("tài xế mới");
            assertThat(view.status()).isEqualTo(Drivers.ACTIVE);
            assertThat(view.username()).isEqualTo("tai1");
            assertThat(view.fullName()).isEqualTo("Nguyễn Văn tai1");
            assertThat(view.userActive()).isTrue();
            assertThat(view.warehouseCode()).isEqualTo("HCM");
            assertThat(view.warehouseMismatch()).isFalse();
            assertThat(logged).singleElement().satisfies(c -> {
                assertThat(c.getKind()).isEqualTo("CREATED");
                assertThat(c.getChangedByUserId()).isEqualTo(actor.userId());
                assertThat(c.getWarehouseId()).isEqualTo(HCM);
            });
        }

        @Test
        @DisplayName("an account that is not an active DRIVER is 409 DRIVER_USER_NOT_DRIVER")
        void notADriver() {
            UUID someone = UUID.randomUUID();
            accounts.put(someone, new StaffAccount(someone, "kho1", null, true, List.of(HCM)));

            assertThat(refusal(() -> service.create(save(someone, HCM), actor)).errorCode())
                    .isEqualTo(ErrorCode.DRIVER_USER_NOT_DRIVER);
            verify(profiles, never()).saveAndFlush(any());
        }

        @Test
        @DisplayName("a warehouse the account is not assigned to is 409 DRIVER_WAREHOUSE_NOT_ASSIGNED")
        void notAssigned() {
            UUID user = driverAccount("tai1", HAN);

            assertThat(refusal(() -> service.create(save(user, HCM), actor)).errorCode())
                    .isEqualTo(ErrorCode.DRIVER_WAREHOUSE_NOT_ASSIGNED);
            verify(profiles, never()).saveAndFlush(any());
        }

        @Test
        @DisplayName("an account that already has a profile, here or elsewhere, is 409 DRIVER_PROFILE_EXISTS")
        void onePerAccount() {
            UUID user = driverAccount("tai1", HCM, HAN);
            DriverProfileJpaEntity other = existing(user, HAN);
            when(profiles.findByUserId(user)).thenReturn(Optional.of(other));

            assertThat(refusal(() -> service.create(save(user, HCM), actor)).errorCode())
                    .isEqualTo(ErrorCode.DRIVER_PROFILE_EXISTS);
        }

        @Test
        @DisplayName("an unknown licence class and a malformed phone are refused field by field")
        void fields() {
            UUID user = driverAccount("tai1", HCM);
            for (String phone : List.of("12345", "09-12a45678", "+1234567890123456")) {
                BusinessException e = refusal(() -> service.create(new Drivers.SaveDriver(user, HCM, "A2", phone, null,
                        null), actor));
                assertThat(e.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
                assertThat(e.fieldErrors()).extracting(f -> f.code())
                        .containsExactlyInAnyOrder("DRIVER_LICENSE_CLASS_INVALID", "DRIVER_PHONE_INVALID");
            }
            assertThat(service.create(new Drivers.SaveDriver(user, HCM, "D2E", "+84912345678", null, null), actor)
                    .phone()).isEqualTo("+84912345678");
        }

        @Test
        @DisplayName("a warehouse-bound manager gives profiles at their own warehouses only")
        void ownWarehouseOnly() {
            UUID user = driverAccount("tai1", HCM);
            DataScopeContext.set(DataScope.WAREHOUSE, FulfillmentFixtures.userOf(HAN));

            assertThat(refusal(() -> service.create(save(user, HCM), actor)).errorCode())
                    .isEqualTo(ErrorCode.OUT_OF_DATA_SCOPE);
            verify(profiles, never()).saveAndFlush(any());
        }

        @Test
        @DisplayName("not at a warehouse that is not active")
        void activeWarehouse() {
            UUID user = driverAccount("tai1", CLOSED);

            assertThat(refusal(() -> service.create(save(user, CLOSED), actor)).fieldErrors())
                    .extracting(f -> f.code()).containsExactly("DRIVER_WAREHOUSE_INACTIVE");
        }
    }

    @Nested
    @DisplayName("candidates")
    class Candidates {

        @Test
        @DisplayName("the active DRIVER accounts of the warehouse, less those that have a profile")
        void lessTheProfiled() {
            UUID free = driverAccount("tai1", HCM);
            UUID taken = driverAccount("tai2", HCM);
            when(identity.assignableUsers(Set.of(DRIVER), HCM)).thenReturn(List.of(
                    new AssignableUser(free, "Nguyễn Văn tai1", List.of(DRIVER)),
                    new AssignableUser(taken, "Nguyễn Văn tai2", List.of(DRIVER))));
            when(profiles.userIdsAmong(any())).thenReturn(List.of(taken));

            assertThat(service.candidates(HCM)).containsExactly(new Drivers.Candidate(free, "tai1", "Nguyễn Văn tai1"));
        }

        @Test
        @DisplayName("of another warehouse than the manager's: refused")
        void scoped() {
            DataScopeContext.set(DataScope.WAREHOUSE, FulfillmentFixtures.userOf(HAN));

            assertThat(refusal(() -> service.candidates(HCM)).errorCode()).isEqualTo(ErrorCode.OUT_OF_DATA_SCOPE);
        }
    }

    @Nested
    @DisplayName("changing and stopping a profile")
    class Changing {

        @Test
        @DisplayName("a full replace of class, phone and note; the account and the warehouse stay")
        void updates() {
            UUID user = driverAccount("tai1", HCM);
            DriverProfileJpaEntity p = existing(user, HCM);

            var view = service.update(p.getId(), new Drivers.SaveDriver(UUID.randomUUID(), HAN, "CE", "0987654321",
                    null, 0L), actor);

            assertThat(view.licenseClass()).isEqualTo("CE");
            assertThat(view.userId()).isEqualTo(user);
            assertThat(view.warehouseId()).isEqualTo(HCM);
            assertThat(logged).singleElement().extracting(DriverProfileChangeJpaEntity::getKind).isEqualTo("UPDATED");
        }

        @Test
        @DisplayName("on a version not read: 409 OPTIMISTIC_LOCK")
        void staleVersion() {
            DriverProfileJpaEntity p = existing(driverAccount("tai1", HCM), HCM);

            assertThat(refusal(() -> service.changeStatus(p.getId(), "INACTIVE", "Nghỉ phép", 3L, actor)).errorCode())
                    .isEqualTo(ErrorCode.OPTIMISTIC_LOCK);
        }

        @Test
        @DisplayName("stopping needs a reason, which the log keeps with STATUS; putting back to work does not")
        void stops() {
            DriverProfileJpaEntity p = existing(driverAccount("tai1", HCM), HCM);

            assertThat(refusal(() -> service.changeStatus(p.getId(), "INACTIVE", "  ", 0L, actor)).fieldErrors())
                    .extracting(f -> f.code()).containsExactly("DRIVER_STATUS_REASON_REQUIRED");

            var view = service.changeStatus(p.getId(), "inactive", " Nghỉ việc ", 0L, actor);
            assertThat(view.status()).isEqualTo(Drivers.INACTIVE);
            assertThat(logged).singleElement().satisfies(c -> {
                assertThat(c.getKind()).isEqualTo("STATUS");
                assertThat(c.getReason()).isEqualTo("Nghỉ việc");
            });
            assertThat(service.changeStatus(p.getId(), "ACTIVE", null, 0L, actor).status()).isEqualTo(Drivers.ACTIVE);
        }

        @Test
        @DisplayName("another warehouse's profile is not found to a warehouse-bound caller")
        void otherWarehouseHidden() {
            DriverProfileJpaEntity p = existing(driverAccount("tai1", HCM), HCM);
            DataScopeContext.set(DataScope.WAREHOUSE, FulfillmentFixtures.userOf(HAN));

            assertThat(refusal(() -> service.get(p.getId())).errorCode()).isEqualTo(ErrorCode.DRIVER_NOT_FOUND);
            assertThat(refusal(() -> service.update(p.getId(), new Drivers.SaveDriver(null, null, "C", "0912345678",
                    null, 0L), actor)).errorCode()).isEqualTo(ErrorCode.DRIVER_NOT_FOUND);
        }

        @Test
        @DisplayName("a profile whose warehouse the System Admin took off the account is flagged, and an account "
                + "disabled since says so")
        void mismatch() {
            UUID user = driverAccount("tai1", HAN);
            DriverProfileJpaEntity p = existing(user, HCM);
            accounts.put(user, new StaffAccount(user, "tai1", null, false, List.of(HAN)));

            var view = service.get(p.getId());

            assertThat(view.warehouseMismatch()).isTrue();
            assertThat(view.assignedWarehouseIds()).containsExactly(HAN);
            assertThat(view.userActive()).isFalse();
            assertThat(view.fullName()).isEqualTo("tai1");
        }
    }

    @Nested
    @DisplayName("a driver on a trip ASSIGNED or DISPATCHED (09 BR-49, XR-2)")
    class OnATrip {

        private DriverProfileJpaEntity onTrip() {
            DriverProfileJpaEntity p = existing(driverAccount("tai1", HCM, HAN), HCM);
            var trip = mock(com.stockflow.fulfillment.internal.entity.DispatchLoadJpaEntity.class);
            when(trip.getId()).thenReturn(UUID.randomUUID());
            when(trip.getCode()).thenReturn("SFC-HCM-261211-001-4");
            when(trips.findByDriverUserIdInAndStatusIn(List.of(p.getUserId()), LoadAssignments.ON_TRIP))
                    .thenReturn(List.of(trip));
            return p;
        }

        @Test
        @DisplayName("is not stopped: DRIVER_ON_TRIP naming the trip, nothing saved or logged")
        void notStopped() {
            DriverProfileJpaEntity p = onTrip();

            BusinessException e = refusal(() -> service.changeStatus(p.getId(), "INACTIVE", "Nghỉ", 0L, actor));

            assertThat(e.errorCode()).isEqualTo(ErrorCode.DRIVER_ON_TRIP);
            assertThat(e.details()).containsEntry("loadCode", "SFC-HCM-261211-001-4");
            assertThat(p.getStatus()).isEqualTo(Drivers.ACTIVE);
            assertThat(logged).isEmpty();
        }

        @Test
        @DisplayName("is not moved to another warehouse: DRIVER_ON_TRIP, nothing published")
        void notMoved() {
            DriverProfileJpaEntity p = onTrip();

            assertThat(refusal(() -> service.transfer(p.getId(), HAN, "Điều ra Bắc", 0L, actor)).errorCode())
                    .isEqualTo(ErrorCode.DRIVER_ON_TRIP);
            assertThat(p.getWarehouseId()).isEqualTo(HCM);
            verify(publisher, never()).publishEvent(any(Object.class));
        }

        @Test
        @DisplayName("may still have the phone corrected (the trip keeps the one it copied)")
        void phone() {
            DriverProfileJpaEntity p = onTrip();

            assertThat(service.update(p.getId(), new Drivers.SaveDriver(null, null, "C", "0912000999", null, 0L),
                    actor).phone()).isEqualTo("0912000999");
        }
    }

    @Nested
    @DisplayName("moving a profile to another warehouse (one step)")
    class Transferring {

        @Test
        @DisplayName("to another warehouse of the account: at once, status kept, logged with where from and why, "
                + "and the destination hears of it")
        void moves() {
            DriverProfileJpaEntity p = existing(driverAccount("tai1", HCM, HAN), HCM);
            p.changeStatus(Drivers.INACTIVE);

            var view = service.transfer(p.getId(), HAN, "  Điều ra Bắc ", 0L, actor);

            assertThat(view.warehouseId()).isEqualTo(HAN);
            assertThat(view.status()).isEqualTo(Drivers.INACTIVE);
            DriverProfileChangeJpaEntity change = logged.get(0);
            assertThat(change.getKind()).isEqualTo("TRANSFERRED");
            assertThat(change.getFromWarehouseId()).isEqualTo(HCM);
            assertThat(change.getWarehouseId()).isEqualTo(HAN);
            assertThat(change.getReason()).isEqualTo("Điều ra Bắc");
            ArgumentCaptor<DriverTransferred> event = ArgumentCaptor.forClass(DriverTransferred.class);
            verify(publisher).publishEvent(event.capture());
            assertThat(event.getValue().fromWarehouseId()).isEqualTo(HCM);
            assertThat(event.getValue().toWarehouseId()).isEqualTo(HAN);
            assertThat(event.getValue().userId()).isEqualTo(p.getUserId());
            assertThat(event.getValue().changeId()).isEqualTo(change.getId());
        }

        @Test
        @DisplayName("the source's manager may send it to a warehouse they are not assigned to")
        void toAnotherManagersWarehouse() {
            DriverProfileJpaEntity p = existing(driverAccount("tai1", HCM, HAN), HCM);
            DataScopeContext.set(DataScope.WAREHOUSE, FulfillmentFixtures.userOf(HCM));

            assertThat(service.transfer(p.getId(), HAN, "Điều xe", 0L, actor).warehouseId()).isEqualTo(HAN);
        }

        @Test
        @DisplayName("not to a warehouse the account is not assigned to")
        void notAssigned() {
            DriverProfileJpaEntity p = existing(driverAccount("tai1", HCM, HAN), HCM);

            assertThat(refusal(() -> service.transfer(p.getId(), DNI, "Điều", 0L, actor)).errorCode())
                    .isEqualTo(ErrorCode.DRIVER_WAREHOUSE_NOT_ASSIGNED);
            assertThat(p.getWarehouseId()).isEqualTo(HCM);
            verify(publisher, never()).publishEvent(any(Object.class));
        }

        @Test
        @DisplayName("not to its own warehouse, and never without a reason; nothing is published")
        void refused() {
            DriverProfileJpaEntity p = existing(driverAccount("tai1", HCM, HAN), HCM);

            assertThat(refusal(() -> service.transfer(p.getId(), HCM, "Điều", 0L, actor)).errorCode())
                    .isEqualTo(ErrorCode.DRIVER_TRANSFER_SAME_WAREHOUSE);
            assertThat(refusal(() -> service.transfer(p.getId(), HAN, " ", 0L, actor)).fieldErrors())
                    .extracting(f -> f.code()).containsExactly("DRIVER_TRANSFER_REASON_INVALID");
            verify(publisher, never()).publishEvent(any(Object.class));
        }

        @Test
        @DisplayName("a manager of another warehouse cannot move it: not found")
        void sourceScope() {
            DriverProfileJpaEntity p = existing(driverAccount("tai1", HCM, HAN), HCM);
            DataScopeContext.set(DataScope.WAREHOUSE, FulfillmentFixtures.userOf(HAN));

            assertThat(refusal(() -> service.transfer(p.getId(), HAN, "Điều", 0L, actor)).errorCode())
                    .isEqualTo(ErrorCode.DRIVER_NOT_FOUND);
        }
    }

    @Test
    @DisplayName("names are searched without case or Vietnamese accents; the phone without its separators")
    void folding() {
        assertThat(DriverService.fold("Đỗ Văn TÀI")).isEqualTo("do van tai");
        assertThat(DriverService.phone(" 0912 345.678 ")).isEqualTo("0912345678");
        assertThat(DriverService.LICENSE_CLASSES).hasSize(12);
    }
}
