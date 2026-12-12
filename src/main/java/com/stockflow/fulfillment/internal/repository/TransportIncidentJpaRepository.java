package com.stockflow.fulfillment.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.fulfillment.internal.entity.TransportIncidentJpaEntity;

import java.util.List;
import java.util.UUID;

/** Transport incidents (09 §4.3 step 9, BR-53), per trip in the order recorded. */
public interface TransportIncidentJpaRepository extends BaseJpaRepository<TransportIncidentJpaEntity> {

    List<TransportIncidentJpaEntity> findByLoadIdOrderByRecordedAtAscIdAsc(UUID loadId);
}
