package com.stockflow.design.internal.repository;

import com.stockflow.design.internal.entity.DesignSnapshotJpaEntity;
import com.stockflow.common.persistence.BaseJpaRepository;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/** Snapshot evidence. Legacy snapshots are not eligible for new workflow confirmation replay. */
public interface DesignSnapshotJpaRepository extends BaseJpaRepository<DesignSnapshotJpaEntity> {

    @Query("select s from DesignSnapshotJpaEntity s where s.draftId = :draftId and s.confirmedBy is not null and s.artifactId is not null")
    java.util.Optional<DesignSnapshotJpaEntity> findByDraftId(@Param("draftId") UUID draftId);

    boolean existsByDraftId(UUID draftId);

    /** A snapshot's id and its design's, without its layout. */
    interface SnapshotOf {
        UUID getDraftId();

        UUID getId();
    }

    /** The approved snapshots of {@code draftIds}' designs - the same eligibility as {@link #findByDraftId}. */
    @Query("select s.draftId as draftId, s.id as id from DesignSnapshotJpaEntity s where s.draftId in :draftIds "
            + "and s.confirmedBy is not null and s.artifactId is not null")
    List<SnapshotOf> snapshotsOf(@Param("draftIds") Collection<UUID> draftIds);

    /** {@link SnapshotOf} with what the snapshot froze of the print, and its print file's rule fingerprint. */
    interface ConfirmedPrintOf extends SnapshotOf {
        String getPrintMethodCode();

        String getPrintLayout();

        int getColourCount();

        int getPlateCount();

        String getOverLimitReason();

        String getPrintRule();

        String getRuleFingerprint();
    }

    /**
     * {@link #snapshotsOf} with the print each froze (owner item 8), in the same one statement: the fingerprint is the
     * snapshot's print file's ({@code artifact_id}), the rule approval checked it against.
     */
    @Query("select s.draftId as draftId, s.id as id, s.printMethodCode as printMethodCode, "
            + "s.printLayout as printLayout, s.colourCount as colourCount, s.plateCount as plateCount, "
            + "s.overLimitReason as overLimitReason, s.printRule as printRule, a.printRuleFingerprint as ruleFingerprint "
            + "from DesignSnapshotJpaEntity s left join DesignArtifactJpaEntity a on a.id = s.artifactId "
            + "where s.draftId in :draftIds and s.confirmedBy is not null and s.artifactId is not null")
    List<ConfirmedPrintOf> confirmedPrintsOf(@Param("draftIds") Collection<UUID> draftIds);

    /**
     * Every snapshot of {@code draftIds}' designs, approved or not: each may have been issued a customer SKU, and a
     * question about the SKUs a design ever had (a quote naming it, DESIGN_ON_LIVE_QUOTE) must see all of them.
     */
    @Query("select s.draftId as draftId, s.id as id from DesignSnapshotJpaEntity s where s.draftId in :draftIds")
    List<SnapshotOf> allSnapshotsOf(@Param("draftIds") Collection<UUID> draftIds);

    /**
     * The customer-confirmed snapshots of one customer (the same eligibility {@code DesignService.verifySnapshot}
     * applies: confirmed by the owner, with a primary artifact), newest first.
     */
    @Query(value = "select s from DesignSnapshotJpaEntity s where s.confirmedBy is not null and s.artifactId is not null"
            + " and s.draftId in (select d.id from DesignDraftJpaEntity d where d.customerId = :customerId)"
            + " order by s.confirmedAt desc, s.id desc",
            countQuery = "select count(s) from DesignSnapshotJpaEntity s where s.confirmedBy is not null"
            + " and s.artifactId is not null"
            + " and s.draftId in (select d.id from DesignDraftJpaEntity d where d.customerId = :customerId)")
    Page<DesignSnapshotJpaEntity> findConfirmedOfCustomer(@Param("customerId") UUID customerId, Pageable pageable);

    /** The same, narrowed to designs of these products. */
    @Query(value = "select s from DesignSnapshotJpaEntity s where s.confirmedBy is not null and s.artifactId is not null"
            + " and s.draftId in (select d.id from DesignDraftJpaEntity d where d.customerId = :customerId"
            + " and d.productId in :productIds)"
            + " order by s.confirmedAt desc, s.id desc",
            countQuery = "select count(s) from DesignSnapshotJpaEntity s where s.confirmedBy is not null"
            + " and s.artifactId is not null"
            + " and s.draftId in (select d.id from DesignDraftJpaEntity d where d.customerId = :customerId"
            + " and d.productId in :productIds)")
    Page<DesignSnapshotJpaEntity> findConfirmedOfCustomer(@Param("customerId") UUID customerId,
                                                          @Param("productIds") Collection<UUID> productIds,
                                                          Pageable pageable);

    /** The products a customer has confirmed designs for: the candidates a SKU filter is checked against. */
    @Query("select distinct d.productId from DesignDraftJpaEntity d where d.customerId = :customerId and exists"
            + " (select 1 from DesignSnapshotJpaEntity s where s.draftId = d.id and s.confirmedBy is not null"
            + " and s.artifactId is not null)")
    List<UUID> confirmedProductsOfCustomer(@Param("customerId") UUID customerId);
}
