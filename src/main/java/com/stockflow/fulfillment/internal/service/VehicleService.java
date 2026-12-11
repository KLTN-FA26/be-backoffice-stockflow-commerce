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
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.contracts.VehicleTransferred;
import com.stockflow.fulfillment.internal.entity.DispatchLoadJpaEntity;
import com.stockflow.fulfillment.internal.entity.VehicleChangeJpaEntity;
import com.stockflow.fulfillment.internal.entity.VehicleJpaEntity;
import com.stockflow.fulfillment.internal.entity.VehicleTypeJpaEntity;
import com.stockflow.fulfillment.internal.repository.DispatchLoadJpaRepository;
import com.stockflow.fulfillment.internal.repository.VehicleChangeJpaRepository;
import com.stockflow.fulfillment.internal.repository.VehicleJpaRepository;
import com.stockflow.fulfillment.internal.repository.VehicleTypeJpaRepository;
import com.stockflow.warehouse.api.WarehouseService;
import com.stockflow.warehouse.api.WarehouseView;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * See {@link Vehicles}. The rules are the table's too ({@code uk_vehicle_plate_key}, {@code ck_vehicle_*}); they are
 * checked here first for a readable answer, each field error with a code of its own ({@code error.VEHICLE_*}).
 *
 * <p>Scope: a warehouse-bound caller sees and changes only the vehicles of the warehouses they are assigned to; one of
 * another warehouse is answered as not found, so its plate is not disclosed. A transfer is checked against the
 * vehicle's warehouse only: the manager sends it to a warehouse they need not be assigned to.</p>
 *
 * <p>A vehicle on a trip ASSIGNED or DISPATCHED (kltn-docs 09 BR-49, XR-2) keeps what the trip was assigned with: it is
 * not sent to maintenance, stopped, moved to another warehouse or given another type ({@code VEHICLE_ON_TRIP}, naming
 * the trip; {@code tg_vehicle_on_trip} says it again). Its plate and note may still be corrected: the trip keeps the
 * plate it copied.</p>
 */
@Service
@Transactional
class VehicleService implements Vehicles {

    private static final Set<String> STATUSES = Set.of(AVAILABLE, MAINTENANCE, INACTIVE);
    /** As typed: letters, digits, spaces, dots and dashes, starting with a letter or digit ("29C-123.45"). */
    private static final Pattern PLATE = Pattern.compile("^[A-Z0-9][A-Z0-9 .-]{3,19}$");
    /** What makes a plate unique: its letters and digits ({@code ck_vehicle_plate_key}). */
    private static final Pattern PLATE_KEY = Pattern.compile("^[A-Z0-9]{5,12}$");
    private static final int MAX_TEXT = 500;
    private static final SortWhitelist SORT = SortWhitelist.of("plate", "status", "createdAt").withDefaultUpdated();

    private final VehicleJpaRepository vehicles;
    private final VehicleChangeJpaRepository changes;
    private final VehicleTypeJpaRepository types;
    private final WarehouseService warehouses;
    private final ApplicationEventPublisher publisher;
    private final DispatchLoadJpaRepository trips;

    VehicleService(VehicleJpaRepository vehicles, VehicleChangeJpaRepository changes, VehicleTypeJpaRepository types,
                   WarehouseService warehouses, ApplicationEventPublisher publisher, DispatchLoadJpaRepository trips) {
        this.vehicles = vehicles;
        this.changes = changes;
        this.types = types;
        this.warehouses = warehouses;
        this.publisher = publisher;
        this.trips = trips;
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<VehicleView> list(UUID warehouseId, UUID vehicleTypeId, String status, String search,
                                          int page, int size, String sort) {
        Specification<VehicleJpaEntity> spec = Specs.all();
        Specification<VehicleJpaEntity> scope = WarehouseScope.warehousesIn("warehouseId");
        if (scope != null) {
            spec = spec.and(scope);
        }
        if (warehouseId != null) {
            spec = spec.and(Specs.eq("warehouseId", warehouseId));
        }
        if (vehicleTypeId != null) {
            spec = spec.and(Specs.eq("vehicleTypeId", vehicleTypeId));
        }
        if (status != null && !status.isBlank()) {
            spec = spec.and(Specs.eq("status", status(status, "status")));
        }
        if (search != null && !search.isBlank()) {
            Specification<VehicleJpaEntity> byPlate = Specs.contains("plate", search.trim());
            String key = plateKey(search.trim().toUpperCase(Locale.ROOT));
            spec = spec.and(key.isEmpty() ? byPlate : byPlate.or(Specs.contains("plateKey", key)));
        }
        var rows = vehicles.findAll(spec, Pages.of(page, size, SORT.parse(sort)));
        Names names = names(rows.getContent().stream().map(VehicleJpaEntity::getVehicleTypeId).toList(),
                rows.getContent().stream().map(VehicleJpaEntity::getWarehouseId).toList());
        return Pages.toResponse(rows, row -> view(row, names));
    }

    @Override
    @Transactional(readOnly = true)
    public VehicleView get(UUID id) {
        return view(require(id));
    }

    @Override
    @Transactional(readOnly = true)
    public List<FleetRow> fleet(UUID warehouseId) {
        Optional<AssignedWarehouses> restriction = WarehouseScope.restriction();
        List<VehicleJpaRepository.FleetCount> counts;
        if (warehouseId != null) {
            WarehouseScope.requireWarehouse(warehouseId);
            counts = vehicles.countIn(List.of(warehouseId));
        } else if (restriction.isPresent()) {
            counts = restriction.get().ids().isEmpty() ? List.of() : vehicles.countIn(restriction.get().ids());
        } else {
            counts = vehicles.countAll();
        }
        Map<List<UUID>, int[]> byKey = new LinkedHashMap<>();
        for (VehicleJpaRepository.FleetCount c : counts) {
            int[] n = byKey.computeIfAbsent(List.of(c.getWarehouseId(), c.getVehicleTypeId()), k -> new int[3]);
            int at = switch (c.getStatus()) {
                case AVAILABLE -> 0;
                case MAINTENANCE -> 1;
                default -> 2;
            };
            n[at] += Math.toIntExact(c.getVehicles());
        }
        Names names = names(byKey.keySet().stream().map(k -> k.get(1)).toList(),
                byKey.keySet().stream().map(k -> k.get(0)).toList());
        return byKey.entrySet().stream().map(e -> {
            WarehouseView w = names.warehouses().get(e.getKey().get(0));
            VehicleTypeJpaEntity t = names.types().get(e.getKey().get(1));
            int[] n = e.getValue();
            return new FleetRow(e.getKey().get(0), w == null ? null : w.prefix(), w == null ? null : w.name(),
                    e.getKey().get(1), t == null ? null : t.getCode(), t == null ? null : t.getName(),
                    t == null ? null : t.getKind(), n[0], n[1], n[2]);
        }).sorted(Comparator.comparing(FleetRow::warehouseCode, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(FleetRow::vehicleTypeCode, Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();
    }

    @Override
    public VehicleView create(SaveVehicle vehicle, CurrentUser actor) {
        if (vehicle.warehouseId() == null) {
            throw invalid("warehouseId", "VEHICLE_WAREHOUSE_REQUIRED", "required");
        }
        WarehouseScope.requireWarehouse(vehicle.warehouseId());
        requireActiveWarehouse(vehicle.warehouseId(), "warehouseId");
        VehicleJpaEntity row = new VehicleJpaEntity(Identifiers.newId(), vehicle.warehouseId());
        fill(row, vehicle, AVAILABLE);
        return save(row, "CREATED", null, null, actor);
    }

    @Override
    public VehicleView update(UUID id, SaveVehicle vehicle, CurrentUser actor) {
        VehicleJpaEntity row = require(id);
        if (vehicle.warehouseId() != null && !vehicle.warehouseId().equals(row.getWarehouseId())) {
            throw invalid("warehouseId", "VEHICLE_WAREHOUSE_BY_TRANSFER",
                    "a vehicle changes warehouse only by a transfer");
        }
        requireVersion(row, vehicle.version());
        String status = row.getStatus();
        UUID type = row.getVehicleTypeId();
        fill(row, vehicle, row.getStatus());
        if (!AVAILABLE.equals(row.getStatus()) && !row.getStatus().equals(status)
                || !Objects.equals(type, row.getVehicleTypeId())) {
            requireNotOnTrip(row);
        }
        return save(row, "UPDATED", null, null, actor);
    }

    @Override
    public VehicleView changeStatus(UUID id, String status, Long version, CurrentUser actor) {
        VehicleJpaEntity row = require(id);
        requireVersion(row, version);
        if (status == null || status.isBlank()) {
            throw invalid("status", "VEHICLE_STATUS_INVALID", "AVAILABLE, MAINTENANCE or INACTIVE");
        }
        String target = status(status, "status");
        if (!AVAILABLE.equals(target) && !target.equals(row.getStatus())) {
            requireNotOnTrip(row);
        }
        row.changeStatus(target);
        return save(row, "STATUS", null, null, actor);
    }

    @Override
    public VehicleView transfer(UUID id, UUID toWarehouseId, String reason, Long version, CurrentUser actor) {
        VehicleJpaEntity row = require(id);
        requireVersion(row, version);
        List<FieldError> problems = new ArrayList<>();
        String why = trimmed(reason);
        if (why == null || why.length() > MAX_TEXT) {
            problems.add(field("reason", "VEHICLE_TRANSFER_REASON_INVALID", "required, at most 500 characters"));
        }
        if (toWarehouseId == null) {
            problems.add(field("toWarehouseId", "VEHICLE_WAREHOUSE_REQUIRED", "required"));
        } else if (toWarehouseId.equals(row.getWarehouseId())) {
            problems.add(field("toWarehouseId", "VEHICLE_TRANSFER_SAME_WAREHOUSE",
                    "the vehicle already belongs to this warehouse"));
        }
        if (!problems.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Invalid vehicle transfer", problems);
        }
        requireActiveWarehouse(toWarehouseId, "toWarehouseId");
        requireNotOnTrip(row);
        UUID from = row.getWarehouseId();
        row.moveTo(toWarehouseId);
        UUID changeId = Identifiers.newId();
        VehicleView moved = save(row, changeId, "TRANSFERRED", from, why, actor);
        publisher.publishEvent(new VehicleTransferred(Identifiers.newId(), row.getId(), row.getPlate(), from,
                toWarehouseId, changeId, Instant.now()));
        return moved;
    }

    @Override
    @Transactional(readOnly = true)
    public List<VehicleChangeView> history(UUID id) {
        require(id);
        List<VehicleChangeJpaEntity> rows = changes.findByVehicleIdOrderByCreatedAtDescIdDesc(id);
        Set<UUID> warehouseIds = new HashSet<>();
        rows.forEach(r -> {
            warehouseIds.add(r.getWarehouseId());
            if (r.getFromWarehouseId() != null) {
                warehouseIds.add(r.getFromWarehouseId());
            }
        });
        Names names = names(rows.stream().map(VehicleChangeJpaEntity::getVehicleTypeId).toList(), warehouseIds);
        return rows.stream().map(r -> new VehicleChangeView(r.getId(), r.getKind(), r.getPlate(),
                r.getVehicleTypeId(), names.typeCode(r.getVehicleTypeId()), r.getWarehouseId(),
                names.warehouseCode(r.getWarehouseId()), r.getFromWarehouseId(),
                r.getFromWarehouseId() == null ? null : names.warehouseCode(r.getFromWarehouseId()), r.getStatus(),
                r.getNote(), r.getReason(), r.getCreatedBy(), r.getCreatedAt())).toList();
    }

    /** PUT is a full replace: plate and type required, a note left out is cleared, a missing status kept. */
    private void fill(VehicleJpaEntity row, SaveVehicle vehicle, String defaultStatus) {
        List<FieldError> problems = new ArrayList<>();
        String plate = vehicle.plate() == null ? ""
                : vehicle.plate().trim().replaceAll("\\s+", " ").toUpperCase(Locale.ROOT);
        String key = plateKey(plate);
        if (!PLATE.matcher(plate).matches() || !PLATE_KEY.matcher(key).matches()) {
            problems.add(field("plate", "VEHICLE_PLATE_INVALID",
                    "4-20 letters, digits, spaces, dots or dashes, with 5 to 12 letters and digits"));
        }
        String status = vehicle.status() == null || vehicle.status().isBlank() ? defaultStatus
                : vehicle.status().trim().toUpperCase(Locale.ROOT);
        if (!STATUSES.contains(status)) {
            problems.add(field("status", "VEHICLE_STATUS_INVALID", "AVAILABLE, MAINTENANCE or INACTIVE"));
        }
        String note = trimmed(vehicle.note());
        if (note != null && note.length() > MAX_TEXT) {
            problems.add(field("note", "VEHICLE_NOTE_TOO_LONG", "at most 500 characters"));
        }
        if (vehicle.vehicleTypeId() == null) {
            problems.add(field("vehicleTypeId", "VEHICLE_TYPE_REQUIRED", "required"));
        }
        if (!problems.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Invalid vehicle", problems);
        }
        VehicleTypeJpaEntity type = types.findById(vehicle.vehicleTypeId())
                .orElseThrow(() -> new BusinessException(ErrorCode.VEHICLE_TYPE_NOT_FOUND));
        // A type retired may stay on the vehicles that have it, but no vehicle is put on it anew.
        if (!type.isActive() && !type.getId().equals(row.getVehicleTypeId())) {
            throw new BusinessException(ErrorCode.VEHICLE_TYPE_INACTIVE,
                    "Vehicle type " + type.getCode() + " is no longer in use");
        }
        if ("CONTAINER".equals(type.getKind())) {
            throw invalid("vehicleTypeId", "VEHICLE_TYPE_NOT_FOR_FLEET",
                    "a container is not one of the company's vehicles; choose a truck or a pickup");
        }
        vehicles.findByPlateKey(key).filter(other -> !other.getId().equals(row.getId())).ifPresent(other -> {
            throw plateTaken(plate);
        });
        row.apply(plate, key, type.getId(), status, note);
    }

    private VehicleView save(VehicleJpaEntity row, String kind, UUID fromWarehouseId, String reason,
                             CurrentUser actor) {
        return save(row, Identifiers.newId(), kind, fromWarehouseId, reason, actor);
    }

    private VehicleView save(VehicleJpaEntity row, UUID changeId, String kind, UUID fromWarehouseId, String reason,
                             CurrentUser actor) {
        VehicleJpaEntity saved;
        try {
            saved = vehicles.saveAndFlush(row);
        } catch (DataIntegrityViolationException raced) {
            // Two declarations of one plate passed the check together: the unique key is the net, same 409.
            if (isViolationOf(raced, "uk_vehicle_plate_key")) {
                throw plateTaken(row.getPlate());
            }
            throw raced;
        }
        changes.save(new VehicleChangeJpaEntity(changeId, saved, kind, fromWarehouseId, reason,
                actor == null ? null : actor.userId()));
        return view(saved);
    }

    /** One of another warehouse is "not found" to a warehouse-bound caller (its plate is not disclosed). */
    private VehicleJpaEntity require(UUID id) {
        VehicleJpaEntity row = vehicles.findById(id)
                .orElseThrow(() -> new BusinessException(ErrorCode.VEHICLE_NOT_FOUND));
        Optional<AssignedWarehouses> restriction = WarehouseScope.restriction();
        if (restriction.isPresent() && !restriction.get().ids().contains(row.getWarehouseId())) {
            throw new BusinessException(ErrorCode.VEHICLE_NOT_FOUND);
        }
        return row;
    }

    /** 09 BR-49 (XR-2): a vehicle on a trip not back yet stays as the trip needs it. */
    private void requireNotOnTrip(VehicleJpaEntity row) {
        trips.findByVehicleIdInAndStatusIn(List.of(row.getId()), LoadAssignments.ON_TRIP).stream().findFirst()
                .ifPresent(trip -> {
                    throw onTrip(row.getPlate(), trip);
                });
    }

    private static BusinessException onTrip(String plate, DispatchLoadJpaEntity trip) {
        return new BusinessException(ErrorCode.VEHICLE_ON_TRIP, "Vehicle %s is on trip %s".formatted(plate,
                trip.getCode()), List.of(), Map.of("loadId", trip.getId().toString(), "loadCode", trip.getCode()));
    }

    private void requireActiveWarehouse(UUID warehouseId, String field) {
        WarehouseView warehouse = warehouses.findWarehouse(warehouseId)
                .orElseThrow(() -> new BusinessException(ErrorCode.WAREHOUSE_NOT_FOUND));
        if (!warehouse.active()) {
            throw invalid(field, "VEHICLE_WAREHOUSE_INACTIVE", "the warehouse is not active");
        }
    }

    private static void requireVersion(VehicleJpaEntity row, Long version) {
        if (version == null || version != row.getVersion()) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK,
                    "Vehicle %s changed meanwhile; reload it".formatted(row.getPlate()));
        }
    }

    private VehicleView view(VehicleJpaEntity row) {
        return view(row, names(List.of(row.getVehicleTypeId()), List.of(row.getWarehouseId())));
    }

    private static VehicleView view(VehicleJpaEntity row, Names names) {
        VehicleTypeJpaEntity t = names.types().get(row.getVehicleTypeId());
        WarehouseView w = names.warehouses().get(row.getWarehouseId());
        return new VehicleView(row.getId(), row.getPlate(), row.getVehicleTypeId(), t == null ? null : t.getCode(),
                t == null ? null : t.getName(), t == null ? null : t.getKind(), row.getWarehouseId(),
                w == null ? null : w.prefix(), w == null ? null : w.name(), row.getStatus(), row.getNote(),
                row.getVersion(), row.getCreatedAt(), row.getLastModifiedAt());
    }

    /** The types and warehouses a page names, read once each. */
    private record Names(Map<UUID, VehicleTypeJpaEntity> types, Map<UUID, WarehouseView> warehouses) {
        String typeCode(UUID id) {
            VehicleTypeJpaEntity t = types.get(id);
            return t == null ? null : t.getCode();
        }

        String warehouseCode(UUID id) {
            WarehouseView w = warehouses.get(id);
            return w == null ? null : w.prefix();
        }
    }

    private Names names(java.util.Collection<UUID> typeIds, java.util.Collection<UUID> warehouseIds) {
        Set<UUID> t = typeIds.stream().filter(Objects::nonNull).collect(Collectors.toSet());
        Set<UUID> w = warehouseIds.stream().filter(Objects::nonNull).collect(Collectors.toSet());
        Map<UUID, VehicleTypeJpaEntity> typeRows = t.isEmpty() ? Map.of()
                : types.findAllById(t).stream().collect(Collectors.toMap(VehicleTypeJpaEntity::getId,
                        Function.identity()));
        return new Names(typeRows, w.isEmpty() ? Map.of() : warehouses.findWarehouses(w));
    }

    /** The letters and digits of a plate, what makes it unique: "29C-123.45" is "29C12345". */
    static String plateKey(String plate) {
        return plate == null ? "" : plate.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "");
    }

    private static String status(String raw, String field) {
        String status = raw.trim().toUpperCase(Locale.ROOT);
        if (!STATUSES.contains(status)) {
            throw invalid(field, "VEHICLE_STATUS_INVALID", "AVAILABLE, MAINTENANCE or INACTIVE");
        }
        return status;
    }

    private static BusinessException plateTaken(String plate) {
        return new BusinessException(ErrorCode.VEHICLE_PLATE_TAKEN, "Plate %s is already declared".formatted(plate));
    }

    private static BusinessException invalid(String field, String code, String rule) {
        return new BusinessException(ErrorCode.VALIDATION_FAILED, "Invalid vehicle " + field,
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
