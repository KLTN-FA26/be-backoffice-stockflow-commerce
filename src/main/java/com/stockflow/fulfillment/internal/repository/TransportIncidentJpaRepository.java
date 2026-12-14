package com.stockflow.fulfillment.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.fulfillment.internal.entity.TransportIncidentJpaEntity;

import java.util.List;
import java.util.UUID;

/** Transport incidents (09 §4.3 step 9, BR-53), per trip in the order recorded. */
public interface TransportIncidentJpaRepository extends BaseJpaRepository<TransportIncidentJpaEntity> {

    List<TransportIncidentJpaEntity> findByLoadIdOrderByRecordedAtAscIdAsc(UUID loadId);

    /**
     * P6: the cartons of a standing incident other than {@code kept} taken off it - its list replaced
     * ({@code tg_transport_incident_coverage} checks BR-53 at commit).
     */
    @org.springframework.data.jpa.repository.Modifying(flushAutomatically = true)
    @org.springframework.data.jpa.repository.Query(value = "DELETE FROM fulfillment.transport_incident_package "
            + "WHERE incident_id = :incidentId AND package_id NOT IN (:kept)", nativeQuery = true)
    int removePackagesExcept(@org.springframework.data.repository.query.Param("incidentId") UUID incidentId,
                             @org.springframework.data.repository.query.Param("kept") java.util.Collection<UUID> kept);

    /** P6: a carton added to a standing incident's list; one already on it is left. */
    @org.springframework.data.jpa.repository.Modifying(flushAutomatically = true)
    @org.springframework.data.jpa.repository.Query(value = "INSERT INTO fulfillment.transport_incident_package "
            + "(incident_id, package_id) VALUES (:incidentId, :packageId) ON CONFLICT DO NOTHING", nativeQuery = true)
    int addPackage(@org.springframework.data.repository.query.Param("incidentId") UUID incidentId,
                   @org.springframework.data.repository.query.Param("packageId") UUID packageId);
}
