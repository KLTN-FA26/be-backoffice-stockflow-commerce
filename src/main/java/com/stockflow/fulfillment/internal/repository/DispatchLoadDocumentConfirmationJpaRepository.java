package com.stockflow.fulfillment.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.fulfillment.internal.entity.DispatchLoadDocumentConfirmationJpaEntity;

import java.util.List;
import java.util.UUID;

/** The documents the warehouse ticked at a handover, per print. */
public interface DispatchLoadDocumentConfirmationJpaRepository
        extends BaseJpaRepository<DispatchLoadDocumentConfirmationJpaEntity> {

    List<DispatchLoadDocumentConfirmationJpaEntity> findByPrintId(UUID printId);
}
