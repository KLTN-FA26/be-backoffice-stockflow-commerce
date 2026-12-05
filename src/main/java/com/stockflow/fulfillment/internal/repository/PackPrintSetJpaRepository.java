package com.stockflow.fulfillment.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.fulfillment.internal.entity.PackPrintSetJpaEntity;

import java.util.List;
import java.util.UUID;

/** The prints of each check session's set (XUAT3-KT). */
public interface PackPrintSetJpaRepository extends BaseJpaRepository<PackPrintSetJpaEntity> {

    /** Every print of the session's set, oldest first (the print history the station shows). */
    List<PackPrintSetJpaEntity> findByPackIdOrderByPrintedAtAscIdAsc(UUID packId);
}
