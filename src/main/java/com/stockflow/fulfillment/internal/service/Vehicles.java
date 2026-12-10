package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.security.CurrentUser;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The company's own vehicles, each kept by one warehouse (kltn-docs 09 BR-48; open-questions XR-1). Read by whoever
 * reads vehicle types, of their own warehouses when they are warehouse-bound; declared, changed and moved by the
 * warehouse manager of the vehicle's warehouse. Every change is logged.
 *
 * <p>A move to another warehouse is one step (owner decision 10/12/2026): the vehicle belongs to the destination at
 * once and keeps its status; a reason is required and the destination's managers are told. The driver does not move
 * with it: drivers are a list of their own, and a vehicle and a driver meet only on a load (XR-2).</p>
 *
 * <p>Not yet checked: that a vehicle on a load not yet back is neither moved nor taken out of service (09 BR-48
 * assumption) - loads do not name a vehicle of this list until vehicles are assigned to them (XR-2).</p>
 */
public interface Vehicles {

    String AVAILABLE = "AVAILABLE";
    String MAINTENANCE = "MAINTENANCE";
    String INACTIVE = "INACTIVE";

    record VehicleView(UUID id, String plate, UUID vehicleTypeId, String vehicleTypeCode, String vehicleTypeName,
                       String vehicleTypeKind, UUID warehouseId, String warehouseCode, String warehouseName,
                       String status, String note, long version, Instant createdAt, Instant lastModifiedAt) { }

    /** One change of the log, newest first; {@code fromWarehouse*} and {@code reason} on a transfer only. */
    record VehicleChangeView(UUID id, String kind, String plate, UUID vehicleTypeId, String vehicleTypeCode,
                             UUID warehouseId, String warehouseCode, UUID fromWarehouseId, String fromWarehouseCode,
                             String status, String note, String reason, String changedBy, Instant changedAt) { }

    /** How many vehicles of a type a warehouse has, by status: what "kho nào có xe nào" shows. */
    record FleetRow(UUID warehouseId, String warehouseCode, String warehouseName, UUID vehicleTypeId,
                    String vehicleTypeCode, String vehicleTypeName, String vehicleTypeKind, int available,
                    int maintenance, int inactive) { }

    /**
     * @param warehouseId create: required, the warehouse that keeps it; update: optional, and if given it must be the
     *                    current one (a vehicle changes warehouse only by {@link #transfer})
     * @param status      AVAILABLE / MAINTENANCE / INACTIVE; null keeps the current one (AVAILABLE on create)
     * @param note        optional, cleared when left out on update (full replace)
     * @param version     required to change an existing vehicle (optimistic lock); ignored on create
     */
    record SaveVehicle(String plate, UUID vehicleTypeId, UUID warehouseId, String status, String note, Long version) { }

    /**
     * Paged, the one changed last first; every filter optional; {@code search} in the plate, typed with or without its
     * dashes and dots; {@code sort} {@code plate}, {@code status} or {@code createdAt}.
     */
    PageResponse<VehicleView> list(UUID warehouseId, UUID vehicleTypeId, String status, String search, int page,
                                   int size, String sort);

    /** @throws com.stockflow.common.error.BusinessException {@code VEHICLE_NOT_FOUND}, also for another warehouse's */
    VehicleView get(UUID id);

    /** The fleet by warehouse and type, of one warehouse or of every warehouse the caller sees. */
    List<FleetRow> fleet(UUID warehouseId);

    /**
     * @throws com.stockflow.common.error.BusinessException {@code VEHICLE_PLATE_TAKEN}; {@code VEHICLE_TYPE_NOT_FOUND};
     *         {@code VEHICLE_TYPE_INACTIVE}; {@code WAREHOUSE_NOT_FOUND}; {@code VALIDATION_FAILED}
     */
    VehicleView create(SaveVehicle vehicle, CurrentUser actor);

    /** A full replace of plate, type, status and note. */
    VehicleView update(UUID id, SaveVehicle vehicle, CurrentUser actor);

    VehicleView changeStatus(UUID id, String status, Long version, CurrentUser actor);

    /**
     * Moves the vehicle to another active warehouse, in one step.
     *
     * @throws com.stockflow.common.error.BusinessException {@code VALIDATION_FAILED} (same warehouse, no reason, an
     *         inactive destination); {@code WAREHOUSE_NOT_FOUND}; {@code OPTIMISTIC_LOCK}
     */
    VehicleView transfer(UUID id, UUID toWarehouseId, String reason, Long version, CurrentUser actor);

    List<VehicleChangeView> history(UUID id);
}
