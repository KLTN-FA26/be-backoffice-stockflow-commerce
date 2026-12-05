package com.stockflow.warehouse.api;

import java.util.Optional;
import java.util.UUID;

/**
 * THE public API of the warehouse module - the only package other modules may import.
 *
 * <p>Lookups (issue #18 D6), plus the one location this module creates on another module's behalf.
 * {@code warehouse.storage_location} is the target of foreign keys from procurement (goods receipt
 * lines, QC inspections), inventory (stock items, movements, adjustments, cycle counts) and
 * fulfillment (pick lines, move tasks), and ADR-0007 has
 * each of them check a reference in its service before writing it, with a real error code rather
 * than a foreign-key violation. Receiving, QC, putaway, picking and move tasks call these to do so:
 * by id when they already hold one, by code when a person scanned or typed it.</p>
 *
 * <p>A cycle count (SCRUM-162) asks two more: the shelves of a zone, to plan a count by zone, and locations by code
 * whatever their status, to tell bins from areas without dropping a blocked bin that still holds stock to count.</p>
 *
 * <p>Administering the map - warehouses, zones, shelves, areas, boundaries - is used by this
 * module's own controllers only and lives on the internal {@code WarehouseLayoutService} and its
 * siblings.</p>
 *
 * <p>Every method runs in the caller's transaction when there is one. None locks: a location's
 * status can change right after the lookup, as it can after any read; what a caller must not do is
 * skip {@link StorageLocationView#usable()} and look only at the location's own status.</p>
 */
public interface WarehouseService {

    /**
     * @param locationCode as scanned or typed - {@code hn-a01-2-03} finds {@code HN-A01-2-03}.
     *                     A {@code NON_STORAGE} area has no location and is never found.
     * @return empty when no location has this code, or the code is blank
     */
    Optional<StorageLocationView> findLocation(String locationCode);

    /** @return empty when no location has this id */
    Optional<StorageLocationView> findLocation(UUID locationId);

    /**
     * The locations with these ids, whatever their status, in one query - for a caller holding many ids (the trip
     * holds of a warehouse), which must not look them up one by one.
     *
     * @return one view per known id; an unknown id is absent
     */
    java.util.List<StorageLocationView> findLocationsById(java.util.Collection<UUID> locationIds);

    /** The storage areas of {@code type} in a warehouse, by location code. */
    java.util.List<StorageLocationView> areasOf(UUID warehouseId, StorageLocationView.AreaType type);

    /**
     * The STAGING area cartons of {@code warehouseId} are picked to (kltn-docs 07 §4.1, 20 §4.9): {@code requested} when
     * it is an active staging area of that warehouse, else - none requested - the warehouse's only active one. Asked
     * where a destination is chosen: opening a pick task, and releasing an order (decided 2026-12-04).
     *
     * @throws com.stockflow.common.error.BusinessException 422 {@code STAGING_AREA_INVALID}: the code is not an active
     *         staging area of the warehouse, or none is named and the warehouse has none or several
     */
    default String stagingArea(UUID warehouseId, String requested) {
        if (requested != null && !requested.isBlank()) {
            return findLocation(requested.trim())
                    .filter(view -> view.areaType() == StorageLocationView.AreaType.STAGING)
                    .filter(view -> warehouseId.equals(view.warehouseId()) && view.usable())
                    .map(StorageLocationView::locationCode)
                    .orElseThrow(() -> new com.stockflow.common.error.BusinessException(
                            com.stockflow.common.error.ErrorCode.STAGING_AREA_INVALID,
                            "%s is not an active staging area of the warehouse".formatted(requested.trim()),
                            java.util.List.of(com.stockflow.common.api.FieldError.of("stagingLocationCode",
                                    "must be an active staging area of the warehouse"))));
        }
        java.util.List<String> areas = areasOf(warehouseId, StorageLocationView.AreaType.STAGING).stream()
                .filter(StorageLocationView::usable).map(StorageLocationView::locationCode).toList();
        if (areas.size() != 1) {
            throw new com.stockflow.common.error.BusinessException(
                    com.stockflow.common.error.ErrorCode.STAGING_AREA_INVALID, areas.isEmpty()
                    ? "The warehouse has no active staging area" : "The warehouse has %d active staging areas; name one"
                            .formatted(areas.size()),
                    java.util.List.of(com.stockflow.common.api.FieldError.of("stagingLocationCode", areas.isEmpty()
                            ? "the warehouse has no active staging area" : "name one of " + String.join(", ", areas))));
        }
        return areas.get(0);
    }

    /**
     * The location codes of every storage area of {@code type}, in every warehouse, whatever their status. Inventory
     * leaves the stock standing in a {@code STAGING} area out of available to promise with these (kltn-docs 20 BR-20):
     * staging areas are a handful of locations, so the set is small, and asking for it beats a cross-schema join.
     */
    java.util.Set<String> areaLocationCodes(StorageLocationView.AreaType type);

    /**
     * The locations among {@code locationCodes} a picker may take stock from right now: flagged pickable
     * ({@code is_pickable}, module 06 BR-12) and usable, i.e. their effective status is ACTIVE. Each maps to its
     * warehouse. A code that is unknown, not pickable or not usable is absent. Allocation (SCRUM-152) chooses bins
     * from these only, so an order is never allocated stock in a receiving area, a quarantine area or a blocked bin.
     */
    java.util.Map<String, UUID> pickableLocations(java.util.Collection<String> locationCodes);

    /**
     * The point of a warehouse's address (D146): where the road distance of a shipping fee starts. Set once with the
     * address and never moved, so a distance or an estimate priced from it stays true.
     *
     * @return empty for an unknown warehouse, or one registered before whose address has not been set once yet
     */
    Optional<com.stockflow.common.domain.GeoPoint> addressPoint(UUID warehouseId);

    /** @return empty when no warehouse has this id; a goods receipt receives into one (SCRUM-390) */
    Optional<WarehouseView> findWarehouse(UUID warehouseId);

    /**
     * Whether a warehouse has this prefix, in either case: what a location code starts with (docs 06 BR-13). Lets a
     * reader tell a location code of another warehouse from a code that is no location at all ({@code EVAL-CUP-12OZ}),
     * before refusing the first as out of scope.
     */
    boolean isWarehousePrefix(String prefix);

    /**
     * The warehouses with these ids, by id, in one query - for a list or a detail that names the warehouse beside its
     * id (code and name), so a screen needs neither the warehouse list nor {@code warehouse-warehouses:READ} to show
     * it. Null ids are ignored; an unknown id is absent from the map.
     */
    java.util.Map<UUID, WarehouseView> findWarehouses(java.util.Collection<UUID> warehouseIds);

    /**
     * 4B-7 (kltn-docs 17 §4.2 step 2): every ACTIVE warehouse, by code - the warehouses an order may ship from, which
     * Sales chooses among.
     */
    java.util.List<WarehouseView> activeWarehouses();

    /**
     * The own codes of the shelves in a zone ({@code A01}, not {@code HCM-A01}), sorted. A cycle count planned by
     * zone (SCRUM-162) counts the bins of these shelves: a zone is a group of shelves this module owns, while a
     * shelf code is part of every bin's location code ({@code <prefix>-<shelf>-<level>-<bin>}), so the count can
     * select stock by code prefix without asking for every bin.
     *
     * @return empty for an unknown zone, a zone of another warehouse, or one with no shelves - a caller planning in
     *         {@code warehouseId} must never be handed another warehouse's shelf codes
     */
    java.util.List<String> shelfCodesOf(UUID warehouseId, UUID zoneId);

    /**
     * The locations with these codes, whatever their status, in one query. Unlike {@link #pickableLocations} a
     * blocked or inactive location is returned: a cycle count must still count the stock sitting in a bin nobody
     * may pick from, and it asks here only which codes are bins and which are areas.
     *
     * @param locationCodes exact codes as stored (upper case)
     * @return one view per known code; an unknown code is absent
     */
    java.util.List<StorageLocationView> findLocations(java.util.Collection<String> locationCodes);

    /**
     * The bins a putaway may go to in a warehouse (SCRUM-92): bins flagged as putaway targets whose bin, shelf and
     * warehouse are all ACTIVE (the same rule as {@link StorageLocationView#usable()}), never an area, by location
     * code, each with its size and load limit. There is no storage class any more (kltn-docs 06, decided
     * 2026-11-05): which bins a carton fits is the caller's to decide from the carton's dimensions.
     *
     * @return empty for an unknown warehouse or when no bin qualifies
     */
    java.util.List<PutawayCandidate> putawayCandidates(UUID warehouseId);

    /**
     * One location judged by the rule of {@link #putawayCandidates}, for a bin the clerk chose by hand: one indexed
     * read instead of the warehouse's whole list.
     *
     * @return empty when {@code locationCode} is not a putaway candidate in the warehouse
     */
    java.util.Optional<PutawayCandidate> putawayCandidate(UUID warehouseId, String locationCode);
}
