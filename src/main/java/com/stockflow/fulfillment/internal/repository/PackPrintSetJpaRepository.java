package com.stockflow.fulfillment.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.fulfillment.internal.entity.PackPrintSetJpaEntity;

import java.util.Optional;
import java.util.UUID;

/** The prints of each check session's set (XUAT3-KT). */
public interface PackPrintSetJpaRepository extends BaseJpaRepository<PackPrintSetJpaEntity> {

    /** The latest print of the session's set, if it was ever printed. */
    Optional<PackPrintSetJpaEntity> findFirstByPackIdOrderByPrintedAtDescIdDesc(UUID packId);
}
