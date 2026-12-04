package com.stockflow.fulfillment.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.fulfillment.internal.entity.DispatchLoadDocumentPrintItemJpaEntity;

import java.util.List;
import java.util.UUID;

/** The documents of each print of a handover pack, in page order. */
public interface DispatchLoadDocumentPrintItemJpaRepository
        extends BaseJpaRepository<DispatchLoadDocumentPrintItemJpaEntity> {

    List<DispatchLoadDocumentPrintItemJpaEntity> findByPrintIdOrderBySeqAsc(UUID printId);
}
