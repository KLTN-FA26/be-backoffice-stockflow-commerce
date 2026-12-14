package com.stockflow.fulfillment.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.fulfillment.internal.entity.DispatchLoadJpaEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Load headers (G4-2a). Every write to a load takes its row lock first, so two dispatchers on one load queue up. */
public interface DispatchLoadJpaRepository extends BaseJpaRepository<DispatchLoadJpaEntity> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select l from DispatchLoadJpaEntity l where l.id = :id")
    Optional<DispatchLoadJpaEntity> lockById(@Param("id") UUID id);

    Optional<DispatchLoadJpaEntity> findByRequestId(UUID requestId);

    /** The loads with these codes (the lines of a vehicle import name loads by code). */
    List<DispatchLoadJpaEntity> findByCodeIn(Collection<String> codes);

    /** The trip of a code ({@code uk_dispatch_load_code}): a trip code (BR-24) or an {@code LD-...} code of before. */
    Optional<DispatchLoadJpaEntity> findByCode(String code);

    /**
     * The id, code and warehouse of the loads with these codes, read without loading the entities: a row lock taken next
     * must read the loads fresh, not hand back copies already in the persistence context.
     */
    @Query("select l.id as id, l.code as code, l.warehouseId as warehouseId from DispatchLoadJpaEntity l "
            + "where l.code in :codes")
    List<LoadPlace> placesOfCodes(@Param("codes") Collection<String> codes);

    /** A load's id, code and warehouse, read without the entity. */
    interface LoadPlace {
        UUID getId();

        String getCode();

        UUID getWarehouseId();
    }

    /** The live (not cancelled) load holding this waybill number - there is at most one (uk_dispatch_load_waybill). */
    Optional<DispatchLoadJpaEntity> findFirstByWaybillNoAndStatusNot(String waybillNo,
            com.stockflow.fulfillment.internal.domain.LoadStatus status);

    /** What a load is, read without loading the entity (so a lock taken next reads it fresh). */
    interface LoadKey {
        UUID getWarehouseId();

        UUID getLoadPlanVehicleId();
    }

    @Query("select l.warehouseId as warehouseId, l.loadPlanVehicleId as loadPlanVehicleId "
            + "from DispatchLoadJpaEntity l where l.id = :id")
    Optional<LoadKey> findKeyById(@Param("id") UUID id);

    List<DispatchLoadJpaEntity> findByIdIn(Collection<UUID> ids);

    /** The loads opened for these load-plan vehicles (SCRUM-287 PR D), cancelled ones included. */
    List<DispatchLoadJpaEntity> findByLoadPlanVehicleIdIn(Collection<UUID> loadPlanVehicleIds);

    /** The trips holding any of these vehicles (09 BR-49: pass ASSIGNED and DISPATCHED). */
    List<DispatchLoadJpaEntity> findByVehicleIdInAndStatusIn(java.util.Collection<UUID> vehicleIds,
            java.util.Collection<com.stockflow.fulfillment.internal.domain.LoadStatus> statuses);

    /** A driver's trips in these statuses (the app's "Chuyến của tôi", 09 §2: ASSIGNED and DISPATCHED now). */
    List<DispatchLoadJpaEntity> findByDriverUserIdAndStatusIn(UUID driverUserId,
            java.util.Collection<com.stockflow.fulfillment.internal.domain.LoadStatus> statuses);

    /** A driver's trips back at the warehouse since {@code since}, the last back first (ix_dispatch_load_driver_completed). */
    List<DispatchLoadJpaEntity> findByDriverUserIdAndStatusAndCompletedAtGreaterThanEqualOrderByCompletedAtDescIdDesc(
            UUID driverUserId, com.stockflow.fulfillment.internal.domain.LoadStatus status, java.time.Instant since);

    /** The trips holding any of these drivers (09 BR-49: pass ASSIGNED and DISPATCHED). */
    List<DispatchLoadJpaEntity> findByDriverUserIdInAndStatusIn(java.util.Collection<UUID> driverUserIds,
            java.util.Collection<com.stockflow.fulfillment.internal.domain.LoadStatus> statuses);
}
