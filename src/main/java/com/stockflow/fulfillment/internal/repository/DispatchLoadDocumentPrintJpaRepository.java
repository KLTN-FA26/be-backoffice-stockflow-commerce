package com.stockflow.fulfillment.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.fulfillment.internal.entity.DispatchLoadDocumentPrintJpaEntity;

import java.util.Optional;
import java.util.UUID;

/** The prints of a load's handover document pack, newest first (09 BR-37). */
public interface DispatchLoadDocumentPrintJpaRepository extends BaseJpaRepository<DispatchLoadDocumentPrintJpaEntity> {

    /** The latest print of the load: the one the handover confirms (printed last, the id breaking a tie). */
    Optional<DispatchLoadDocumentPrintJpaEntity> findFirstByLoadIdOrderByPrintedAtDescIdDesc(UUID loadId);

    long countByLoadId(UUID loadId);
}
