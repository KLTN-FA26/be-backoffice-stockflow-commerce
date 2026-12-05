package com.stockflow.fulfillment.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.fulfillment.internal.entity.PackageLabelPrintJpaEntity;

import java.util.List;
import java.util.UUID;

/** The print history of shipping cartons' labels ({@code fulfillment.package_label_print}). */
public interface PackageLabelPrintJpaRepository extends BaseJpaRepository<PackageLabelPrintJpaEntity> {

    List<PackageLabelPrintJpaEntity> findByPackageIdOrderByLabelVersionAsc(UUID packageId);

    /** Every version issued of these cartons' labels: when each version was issued (one row per version). */
    List<PackageLabelPrintJpaEntity> findByPackageIdIn(java.util.Collection<UUID> packageIds);

    List<PackageLabelPrintJpaEntity> findByPackageIdInAndReason(java.util.Collection<UUID> packageIds, String reason);
}
