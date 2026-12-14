package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.persistence.SortWhitelist;
import com.stockflow.common.persistence.Specs;
import com.stockflow.common.security.AssignedWarehouses;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.Role;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.contracts.DriverTransferred;
import com.stockflow.fulfillment.internal.entity.DispatchLoadJpaEntity;
import com.stockflow.fulfillment.internal.entity.DriverProfileChangeJpaEntity;
import com.stockflow.fulfillment.internal.entity.DriverProfileJpaEntity;
import com.stockflow.fulfillment.internal.repository.DispatchLoadJpaRepository;
import com.stockflow.fulfillment.internal.repository.DriverProfileChangeJpaRepository;
import com.stockflow.fulfillment.internal.repository.DriverProfileJpaRepository;
import com.stockflow.identity.api.AssignableUser;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.identity.api.StaffAccount;
import com.stockflow.warehouse.api.WarehouseService;
import com.stockflow.warehouse.api.WarehouseView;
import java.text.Normalizer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * See {@link Drivers}. The rules are the table's too ({@code uk_driver_profile_user}, {@code ck_driver_profile_*});
 * they are checked here first for a readable answer, each field error with a code of its own ({@code error.DRIVER_*}).
 * Whether the account is an ACTIVE driver and holds the warehouse spans two schemas, so it is checked here only, through
 * {@code identity :: api}.
 *
 * <p>Scope: a warehouse-bound caller sees and changes only the profiles of the warehouses they are assigned to; one of
 * another warehouse is answered as not found. A transfer is checked against the profile's warehouse only: the
 * destination need be one of the driver's warehouses, not the manager's.</p>
 *
 * <p>A driver on a trip ASSIGNED or DISPATCHED (kltn-docs 09 BR-49, XR-2) is neither stopped nor moved to another
 * warehouse ({@code DRIVER_ON_TRIP}, naming the trip; {@code tg_driver_profile_on_trip} says it again). The phone may
 * still be corrected: the trip keeps the one it copied.</p>
 */
@Service
@Transactional
class DriverService implements Drivers {

    /**
     * The role an account must hold to have a profile: a check on the account the profile is about, never on the
     * caller (who is checked by permission).
     */
    private static final String DRIVER_ROLE = Role.DRIVER.authority();
    private static final Set<String> STATUSES = Set.of(ACTIVE, INACTIVE);
    /** Road Traffic Order and Safety Law 2024 ({@code ck_driver_profile_license_class}). */
    static final List<String> LICENSE_CLASSES = List.of("B", "C1", "C", "D1", "D2", "D", "BE", "C1E", "CE", "D1E",
            "D2E", "DE");
    /** 8 to 15 digits, a leading + allowed ({@code ck_driver_profile_phone}). */
    private static final Pattern PHONE = Pattern.compile("^\\+?[0-9]{8,15}$");
    private static final int MAX_TEXT = 500;
    private static final SortWhitelist SORT = SortWhitelist.of("licenseClass", "phone", "status", "createdAt")
            .withDefaultUpdated();

    private final DriverProfileJpaRepository profiles;
    private final DriverProfileChangeJpaRepository changes;
    private final IdentityService identity;
    private final WarehouseService warehouses;
    private final ApplicationEventPublisher publisher;
    private final DispatchLoadJpaRepository trips;

    DriverService(DriverProfileJpaRepository profiles, DriverProfileChangeJpaRepository changes,
                  IdentityService identity, WarehouseService warehouses, ApplicationEventPublisher publisher,
                  DispatchLoadJpaRepository trips) {
        this.profiles = profiles;
        this.changes = changes;
        this.identity = identity;
        this.warehouses = warehouses;
        this.publisher = publisher;
        this.trips = trips;
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<DriverView> list(UUID warehouseId, String status, String licenseClass, String search,
                                         int page, int size, String sort) {
        Specification<DriverProfileJpaEntity> spec = Specs.all();
        Optional<AssignedWarehouses> restriction = WarehouseScope.restriction();
        Specification<DriverProfileJpaEntity> scope = WarehouseScope.warehousesIn("warehouseId");
        if (scope != null) {
            spec = spec.and(scope);
        }
        if (warehouseId != null) {
            spec = spec.and(Specs.eq("warehouseId", warehouseId));
        }
        if (status != null && !status.isBlank()) {
            spec = spec.and(Specs.eq("status", status(status)));
        }
        if (licenseClass != null && !licenseClass.isBlank()) {
            spec = spec.and(Specs.eq("licenseClass", licenseClass(licenseClass)));
        }
        if (search != null && !search.isBlank()) {
            spec = spec.and(matching(search.trim(), restriction));
        }
        var rows = profiles.findAll(spec, Pages.of(page, size, SORT.parse(sort)));
        Names names = names(rows.getContent());
        return Pages.toResponse(rows, row -> view(row, names));
    }

    @Override
    @Transactional(readOnly = true)
    public DriverView get(UUID id) {
        return view(require(id));
    }

    @Override
    @Transactional(readOnly = true)
    public List<DriverChangeView> history(UUID id) {
        require(id);
        List<DriverProfileChangeJpaEntity> rows = changes.findByDriverProfileIdOrderByCreatedAtDescIdDesc(id);
        Set<UUID> warehouseIds = new HashSet<>();
        rows.forEach(r -> {
            warehouseIds.add(r.getWarehouseId());
            if (r.getFromWarehouseId() != null) {
                warehouseIds.add(r.getFromWarehouseId());
            }
        });
        Map<UUID, WarehouseView> found = warehouseIds.isEmpty() ? Map.of() : warehouses.findWarehouses(warehouseIds);
        return rows.stream().map(r -> new DriverChangeView(r.getId(), r.getKind(), r.getWarehouseId(),
                code(found.get(r.getWarehouseId())), r.getFromWarehouseId(),
                r.getFromWarehouseId() == null ? null : code(found.get(r.getFromWarehouseId())), r.getLicenseClass(),
                r.getPhone(), r.getStatus(), r.getNote(), r.getReason(), r.getCreatedBy(), r.getCreatedAt())).toList();
    }

    @Override
    @Transactional(readOnly = true)
    public List<Candidate> candidates(UUID warehouseId) {
        if (warehouseId == null) {
            throw invalid("warehouseId", "DRIVER_WAREHOUSE_REQUIRED", "required");
        }
        WarehouseScope.requireWarehouse(warehouseId);
        List<AssignableUser> drivers = identity.assignableUsers(Set.of(DRIVER_ROLE), warehouseId);
        if (drivers.isEmpty()) {
            return List.of();
        }
        List<UUID> ids = drivers.stream().map(AssignableUser::userId).toList();
        Set<UUID> profiled = new HashSet<>(profiles.userIdsAmong(ids));
        List<UUID> open = ids.stream().filter(id -> !profiled.contains(id)).toList();
        Map<UUID, StaffAccount> accounts = open.isEmpty() ? Map.of() : identity.staffAccounts(open);
        return drivers.stream().filter(d -> !profiled.contains(d.userId())).map(d -> {
            StaffAccount account = accounts.get(d.userId());
            return new Candidate(d.userId(), account == null ? null : account.username(), d.displayName());
        }).toList();
    }

    @Override
    public DriverView create(SaveDriver driver, CurrentUser actor) {
        List<FieldError> problems = new ArrayList<>();
        if (driver.userId() == null) {
            problems.add(field("userId", "DRIVER_USER_REQUIRED", "required"));
        }
        if (driver.warehouseId() == null) {
            problems.add(field("warehouseId", "DRIVER_WAREHOUSE_REQUIRED", "required"));
        }
        Fields fields = fields(driver, problems);
        WarehouseScope.requireWarehouse(driver.warehouseId());
        requireActiveWarehouse(driver.warehouseId(), "warehouseId");
        if (!identity.isActiveUserWithAnyRole(driver.userId(), DRIVER_ROLE)) {
            throw new BusinessException(ErrorCode.DRIVER_USER_NOT_DRIVER,
                    "Account %s is not an active driver account".formatted(driver.userId()));
        }
        requireAssigned(driver.userId(), driver.warehouseId());
        if (profiles.findByUserId(driver.userId()).isPresent()) {
            throw profileExists(driver.userId());
        }
        DriverProfileJpaEntity row = new DriverProfileJpaEntity(Identifiers.newId(), driver.userId(),
                driver.warehouseId(), ACTIVE);
        row.apply(fields.licenseClass(), fields.phone(), fields.note());
        return save(row, Identifiers.newId(), "CREATED", null, null, actor);
    }

    @Override
    public DriverView update(UUID id, SaveDriver driver, CurrentUser actor) {
        DriverProfileJpaEntity row = require(id);
        requireVersion(row, driver.version());
        Fields fields = fields(driver, new ArrayList<>());
        row.apply(fields.licenseClass(), fields.phone(), fields.note());
        return save(row, Identifiers.newId(), "UPDATED", null, null, actor);
    }

    @Override
    public DriverView changeStatus(UUID id, String status, String reason, Long version, CurrentUser actor) {
        DriverProfileJpaEntity row = require(id);
        requireVersion(row, version);
        List<FieldError> problems = new ArrayList<>();
        String target = status == null ? "" : status.trim().toUpperCase(Locale.ROOT);
        if (!STATUSES.contains(target)) {
            problems.add(field("status", "DRIVER_STATUS_INVALID", "ACTIVE or INACTIVE"));
        }
        String why = trimmed(reason);
        if (why != null && why.length() > MAX_TEXT) {
            problems.add(field("reason", "DRIVER_REASON_TOO_LONG", "at most 500 characters"));
        } else if (why == null && INACTIVE.equals(target)) {
            problems.add(field("reason", "DRIVER_STATUS_REASON_REQUIRED", "required to stop a driver"));
        }
        if (!problems.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Invalid driver status", problems);
        }
        if (INACTIVE.equals(target) && !INACTIVE.equals(row.getStatus())) {
            requireNotOnTrip(row);
        }
        row.changeStatus(target);
        return save(row, Identifiers.newId(), "STATUS", null, why, actor);
    }

    @Override
    public DriverView transfer(UUID id, UUID toWarehouseId, String reason, Long version, CurrentUser actor) {
        DriverProfileJpaEntity row = require(id);
        requireVersion(row, version);
        List<FieldError> problems = new ArrayList<>();
        String why = trimmed(reason);
        if (why == null || why.length() > MAX_TEXT) {
            problems.add(field("reason", "DRIVER_TRANSFER_REASON_INVALID", "required, at most 500 characters"));
        }
        if (toWarehouseId == null) {
            problems.add(field("toWarehouseId", "DRIVER_WAREHOUSE_REQUIRED", "required"));
        }
        if (!problems.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Invalid driver transfer", problems);
        }
        if (row.getWarehouseId().equals(toWarehouseId)) {
            throw new BusinessException(ErrorCode.DRIVER_TRANSFER_SAME_WAREHOUSE,
                    "The driver already belongs to warehouse " + toWarehouseId);
        }
        requireActiveWarehouse(toWarehouseId, "toWarehouseId");
        requireAssigned(row.getUserId(), toWarehouseId);
        requireNotOnTrip(row);
        UUID from = row.getWarehouseId();
        row.moveTo(toWarehouseId);
        UUID changeId = Identifiers.newId();
        DriverView moved = save(row, changeId, "TRANSFERRED", from, why, actor);
        publisher.publishEvent(new DriverTransferred(Identifiers.newId(), row.getId(), row.getUserId(), from,
                toWarehouseId, changeId, Instant.now()));
        return moved;
    }

    /** The licence class, phone and note of a create or a full replace, checked together. */
    private Fields fields(SaveDriver driver, List<FieldError> problems) {
        String license = driver.licenseClass() == null ? "" : driver.licenseClass().trim().toUpperCase(Locale.ROOT);
        if (!LICENSE_CLASSES.contains(license)) {
            problems.add(field("licenseClass", "DRIVER_LICENSE_CLASS_INVALID", String.join(", ", LICENSE_CLASSES)));
        }
        String phone = phone(driver.phone());
        if (!PHONE.matcher(phone).matches()) {
            problems.add(field("phone", "DRIVER_PHONE_INVALID", "8 to 15 digits, a leading + allowed"));
        }
        String note = trimmed(driver.note());
        if (note != null && note.length() > MAX_TEXT) {
            problems.add(field("note", "DRIVER_NOTE_TOO_LONG", "at most 500 characters"));
        }
        if (!problems.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Invalid driver", problems);
        }
        return new Fields(license, phone, note);
    }

    private record Fields(String licenseClass, String phone, String note) { }

    private DriverView save(DriverProfileJpaEntity row, UUID changeId, String kind, UUID fromWarehouseId,
                            String reason, CurrentUser actor) {
        DriverProfileJpaEntity saved;
        try {
            saved = profiles.saveAndFlush(row);
        } catch (DataIntegrityViolationException raced) {
            // Two profiles for one account passed the check together: the unique key is the net, same 409.
            if (isViolationOf(raced, "uk_driver_profile_user")) {
                throw profileExists(row.getUserId());
            }
            throw raced;
        }
        changes.save(new DriverProfileChangeJpaEntity(changeId, saved, kind, fromWarehouseId, reason,
                actor == null ? null : actor.userId()));
        return view(saved);
    }

    /** One of another warehouse is "not found" to a warehouse-bound caller. */
    private DriverProfileJpaEntity require(UUID id) {
        DriverProfileJpaEntity row = profiles.findById(id)
                .orElseThrow(() -> new BusinessException(ErrorCode.DRIVER_NOT_FOUND));
        Optional<AssignedWarehouses> restriction = WarehouseScope.restriction();
        if (restriction.isPresent() && !restriction.get().ids().contains(row.getWarehouseId())) {
            throw new BusinessException(ErrorCode.DRIVER_NOT_FOUND);
        }
        return row;
    }

    /** 09 BR-49 (XR-2): a driver on a trip not back yet is neither stopped nor moved. */
    private void requireNotOnTrip(DriverProfileJpaEntity row) {
        trips.findByDriverUserIdInAndStatusIn(List.of(row.getUserId()), LoadAssignments.ON_TRIP).stream().findFirst()
                .ifPresent(trip -> {
                    throw onTrip(row.getUserId(), trip);
                });
    }

    private static BusinessException onTrip(UUID userId, DispatchLoadJpaEntity trip) {
        return new BusinessException(ErrorCode.DRIVER_ON_TRIP, "Driver %s is on trip %s".formatted(userId,
                trip.getCode()), List.of(), Map.of("loadId", trip.getId().toString(), "loadCode", trip.getCode()));
    }

    /** The profile's warehouse must be one the System Admin assigned the account to (owner decision q5). */
    private void requireAssigned(UUID userId, UUID warehouseId) {
        StaffAccount account = identity.staffAccounts(List.of(userId)).get(userId);
        if (account == null || !account.warehouseIds().contains(warehouseId)) {
            throw new BusinessException(ErrorCode.DRIVER_WAREHOUSE_NOT_ASSIGNED,
                    "Account %s is not assigned to warehouse %s".formatted(userId, warehouseId));
        }
    }

    private void requireActiveWarehouse(UUID warehouseId, String field) {
        WarehouseView warehouse = warehouses.findWarehouse(warehouseId)
                .orElseThrow(() -> new BusinessException(ErrorCode.WAREHOUSE_NOT_FOUND));
        if (!warehouse.active()) {
            throw invalid(field, "DRIVER_WAREHOUSE_INACTIVE", "the warehouse is not active");
        }
    }

    private static void requireVersion(DriverProfileJpaEntity row, Long version) {
        if (version == null || version != row.getVersion()) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK, "Driver profile changed meanwhile; reload it");
        }
    }

    /**
     * The search: the phone, or the account's full name or username. The names live in identity, so the accounts that
     * have a profile the caller may see are read once and matched here, case and accents ignored; a business has tens
     * of drivers, not thousands.
     */
    private Specification<DriverProfileJpaEntity> matching(String text, Optional<AssignedWarehouses> restriction) {
        List<UUID> userIds = restriction.isEmpty() ? profiles.allUserIds()
                : restriction.get().ids().isEmpty() ? List.of() : profiles.userIdsAt(restriction.get().ids());
        String wanted = fold(text);
        Set<UUID> named = userIds.isEmpty() ? Set.of() : identity.staffAccounts(userIds).values().stream()
                .filter(a -> fold(a.username()).contains(wanted)
                        || (a.fullName() != null && fold(a.fullName()).contains(wanted)))
                .map(StaffAccount::userId).collect(Collectors.toSet());
        String digits = phone(text);
        Specification<DriverProfileJpaEntity> byPhone = digits.matches("^\\+?[0-9]+$")
                ? Specs.contains("phone", digits) : Specs.none();
        return named.isEmpty() ? byPhone : byPhone.or(Specs.in("userId", named));
    }

    /** Lower case, without Vietnamese accents ("Đỗ Văn" is "do van"). */
    static String fold(String text) {
        if (text == null) {
            return "";
        }
        String lowered = text.trim().toLowerCase(Locale.ROOT).replace('đ', 'd');
        return Normalizer.normalize(lowered, Normalizer.Form.NFD).replaceAll("\\p{M}+", "");
    }

    private DriverView view(DriverProfileJpaEntity row) {
        return view(row, names(List.of(row)));
    }

    private static DriverView view(DriverProfileJpaEntity row, Names names) {
        StaffAccount account = names.accounts().get(row.getUserId());
        WarehouseView w = names.warehouses().get(row.getWarehouseId());
        boolean mismatch = account == null || !account.warehouseIds().contains(row.getWarehouseId());
        return new DriverView(row.getId(), row.getUserId(), account == null ? null : account.username(),
                account == null ? null : account.displayName(), account != null && account.active(),
                row.getWarehouseId(), code(w), w == null ? null : w.name(), mismatch,
                account == null ? List.of() : account.warehouseIds(), row.getLicenseClass(),
                row.getPhone(), row.getStatus(), row.getNote(), row.getVersion(), row.getCreatedAt(),
                row.getLastModifiedAt());
    }

    /** The accounts and warehouses a page names, read once each. */
    private record Names(Map<UUID, StaffAccount> accounts, Map<UUID, WarehouseView> warehouses) { }

    private Names names(Collection<DriverProfileJpaEntity> rows) {
        Set<UUID> users = rows.stream().map(DriverProfileJpaEntity::getUserId).filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Set<UUID> w = rows.stream().map(DriverProfileJpaEntity::getWarehouseId).filter(Objects::nonNull)
                .collect(Collectors.toSet());
        return new Names(users.isEmpty() ? Map.of() : identity.staffAccounts(users),
                w.isEmpty() ? Map.of() : warehouses.findWarehouses(w));
    }

    private static String code(WarehouseView w) {
        return w == null ? null : w.prefix();
    }

    /** A phone as stored: spaces, dots, dashes and brackets typed between the digits are dropped. */
    static String phone(String raw) {
        return raw == null ? "" : raw.trim().replaceAll("[\\s.()-]", "");
    }

    private static String status(String raw) {
        String status = raw.trim().toUpperCase(Locale.ROOT);
        if (!STATUSES.contains(status)) {
            throw invalid("status", "DRIVER_STATUS_INVALID", "ACTIVE or INACTIVE");
        }
        return status;
    }

    private static String licenseClass(String raw) {
        String license = raw.trim().toUpperCase(Locale.ROOT);
        if (!LICENSE_CLASSES.contains(license)) {
            throw invalid("licenseClass", "DRIVER_LICENSE_CLASS_INVALID", String.join(", ", LICENSE_CLASSES));
        }
        return license;
    }

    private static BusinessException profileExists(UUID userId) {
        return new BusinessException(ErrorCode.DRIVER_PROFILE_EXISTS,
                "Account %s already has a driver profile".formatted(userId));
    }

    private static BusinessException invalid(String field, String code, String rule) {
        return new BusinessException(ErrorCode.VALIDATION_FAILED, "Invalid driver " + field,
                List.of(field(field, code, rule)));
    }

    private static FieldError field(String field, String code, String rule) {
        return new FieldError(field, rule, code);
    }

    private static boolean isViolationOf(DataIntegrityViolationException ex, String constraint) {
        String message = ex.getMostSpecificCause().getMessage();
        return message != null && message.contains("\"" + constraint + "\"");
    }

    private static String trimmed(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
