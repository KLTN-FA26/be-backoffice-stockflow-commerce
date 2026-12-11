package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.security.CurrentUser;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The company's drivers, each with a profile kept by one warehouse (kltn-docs 09 §3 DriverProfile, BR-48;
 * open-questions XR-1; owner decisions 11/12/2026 on the board, impl-giao-p1-q3..q5). A driver is a staff account of
 * the role DRIVER that the System Admin created and assigned to warehouses; the warehouse manager gives it a profile at
 * one of those warehouses, changes it, stops it (INACTIVE) and moves it to another of them. Read by whoever reads the
 * vehicles, of their own warehouses when they are warehouse-bound. Every change is logged.
 *
 * <p>The profile names the account and never copies its name: the list reads it, with whether the account is still
 * ACTIVE and still assigned to the profile's warehouse ({@code warehouseMismatch}, "Lệch kho"), from
 * {@code identity :: api}, a page at a time.</p>
 *
 * <p>A driver on a trip ASSIGNED or DISPATCHED is neither stopped nor moved ({@code DRIVER_ON_TRIP}, 09 BR-49).</p>
 */
public interface Drivers {

    String ACTIVE = "ACTIVE";
    String INACTIVE = "INACTIVE";

    /**
     * @param warehouseMismatch the account is no longer assigned to the profile's warehouse (the System Admin took it
     *                          off): such a driver is not to be put on a load
     * @param assignedWarehouseIds the warehouses the account is assigned to: where a transfer may send the profile
     */
    record DriverView(UUID id, UUID userId, String username, String fullName, boolean userActive, UUID warehouseId,
                      String warehouseCode, String warehouseName, boolean warehouseMismatch,
                      List<UUID> assignedWarehouseIds, String licenseClass, String phone, String status, String note, long version, Instant createdAt,
                      Instant lastModifiedAt) { }

    /** One change of the log, newest first; {@code fromWarehouse*} on a transfer only. */
    record DriverChangeView(UUID id, String kind, UUID warehouseId, String warehouseCode, UUID fromWarehouseId,
                            String fromWarehouseCode, String licenseClass, String phone, String status, String note,
                            String reason, String changedBy, Instant changedAt) { }

    /** An account that may be given a profile at a warehouse. */
    record Candidate(UUID userId, String username, String fullName) { }

    /**
     * @param userId      create only: the DRIVER account; ignored on update (a profile keeps its account)
     * @param warehouseId create only: the warehouse that keeps the profile; ignored on update (use {@link #transfer})
     * @param note        optional, cleared when left out on update (full replace)
     * @param version     required to change an existing profile (optimistic lock); ignored on create
     */
    record SaveDriver(UUID userId, UUID warehouseId, String licenseClass, String phone, String note, Long version) { }

    /**
     * Paged, the one changed last first; every filter optional; {@code search} in the account's full name and username
     * (case and Vietnamese accents ignored) and in the phone number; {@code sort} {@code licenseClass}, {@code phone},
     * {@code status} or {@code createdAt}.
     */
    PageResponse<DriverView> list(UUID warehouseId, String status, String licenseClass, String search, int page,
                                  int size, String sort);

    /** @throws com.stockflow.common.error.BusinessException {@code DRIVER_NOT_FOUND}, also for another warehouse's */
    DriverView get(UUID id);

    /** The profile's log, newest first. */
    List<DriverChangeView> history(UUID id);

    /** The ACTIVE accounts of the role DRIVER assigned to {@code warehouseId} that have no profile yet, by name. */
    List<Candidate> candidates(UUID warehouseId);

    /**
     * @throws com.stockflow.common.error.BusinessException {@code DRIVER_USER_NOT_DRIVER}; {@code DRIVER_PROFILE_EXISTS};
     *         {@code DRIVER_WAREHOUSE_NOT_ASSIGNED}; {@code WAREHOUSE_NOT_FOUND}; {@code VALIDATION_FAILED}
     */
    DriverView create(SaveDriver driver, CurrentUser actor);

    /** A full replace of the licence class, the phone and the note. */
    DriverView update(UUID id, SaveDriver driver, CurrentUser actor);

    /**
     * ACTIVE or INACTIVE; a reason is required to stop a driver.
     *
     * @throws com.stockflow.common.error.BusinessException {@code DRIVER_ON_TRIP} to stop a driver on a trip not back
     */
    DriverView changeStatus(UUID id, String status, String reason, Long version, CurrentUser actor);

    /**
     * Moves the profile to another active warehouse the account is assigned to, in one step; checked against the
     * profile's own warehouse, the destination need not be one of the caller's.
     *
     * @throws com.stockflow.common.error.BusinessException {@code DRIVER_TRANSFER_SAME_WAREHOUSE}; {@code DRIVER_ON_TRIP};
     *         {@code DRIVER_WAREHOUSE_NOT_ASSIGNED}; {@code VALIDATION_FAILED} (no reason, an inactive destination);
     *         {@code WAREHOUSE_NOT_FOUND}; {@code OPTIMISTIC_LOCK}
     */
    DriverView transfer(UUID id, UUID toWarehouseId, String reason, Long version, CurrentUser actor);
}
