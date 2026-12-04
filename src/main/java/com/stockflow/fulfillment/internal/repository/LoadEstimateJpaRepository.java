package com.stockflow.fulfillment.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.fulfillment.internal.entity.LoadEstimateJpaEntity;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Load estimates (SCRUM-287 PR EST): at most one CURRENT per source and delivery batch, the whole order being one more
 * key ({@code uk_load_estimate_current}, HOP-DONG-API-2 LE). A single-row read therefore always names the part it reads
 * - the whole order ({@code DeliveryBatchIdIsNull}) or one batch - since an order may hold a CURRENT estimate of each.
 */
public interface LoadEstimateJpaRepository extends BaseJpaRepository<LoadEstimateJpaEntity> {

    /** The whole order's estimate in this status (CURRENT: at most one). */
    Optional<LoadEstimateJpaEntity> findBySourceTypeAndSourceIdAndDeliveryBatchIdIsNullAndStatus(String sourceType,
                                                                                                UUID sourceId,
                                                                                                String status);

    /** The estimate of one delivery batch of the source in this status (CURRENT: at most one). */
    Optional<LoadEstimateJpaEntity> findBySourceTypeAndSourceIdAndDeliveryBatchIdAndStatus(String sourceType,
                                                                                          UUID sourceId,
                                                                                          UUID deliveryBatchId,
                                                                                          String status);

    /** Every estimate of the source in this status: the whole order's and every batch's. */
    List<LoadEstimateJpaEntity> findAllBySourceTypeAndSourceIdAndStatus(String sourceType, UUID sourceId,
                                                                        String status);

    /** The batches of the source that have an estimate in this status, without loading the estimates. */
    @Query("select distinct e.deliveryBatchId from LoadEstimateJpaEntity e where e.sourceType = :sourceType"
            + " and e.sourceId = :sourceId and e.status = :status and e.deliveryBatchId is not null")
    List<UUID> findBatchIdsBySourceAndStatus(@Param("sourceType") String sourceType, @Param("sourceId") UUID sourceId,
                                             @Param("status") String status);

    /**
     * The whole-order rows of these sources in this status, in one statement: a load plan compares all its orders at
     * once, with the whole order's estimate only.
     */
    List<LoadEstimateJpaEntity> findAllBySourceTypeAndSourceIdInAndDeliveryBatchIdIsNullAndStatus(
            String sourceType, Collection<UUID> sourceIds, String status);

    /**
     * The whole order's newest estimate, whatever its status: the one a warehouse change left behind is named by it
     * (role screens W-5). The id breaks a tie of two rows stored in the same instant (ids are time-ordered).
     */
    Optional<LoadEstimateJpaEntity> findFirstBySourceTypeAndSourceIdAndDeliveryBatchIdIsNullOrderByCreatedAtDescIdDesc(
            String sourceType, UUID sourceId);

    /** The same, of one delivery batch of the source. */
    Optional<LoadEstimateJpaEntity> findFirstBySourceTypeAndSourceIdAndDeliveryBatchIdOrderByCreatedAtDescIdDesc(
            String sourceType, UUID sourceId, UUID deliveryBatchId);

    /**
     * Serialises the transactions that store an estimate of this source (key {@code ORDER:<orderId>}) or of one of its
     * delivery batches (key {@code ORDER:<orderId>:<batchId>}) until they end, so two people
     * estimating the same order at once both succeed, one after the other, the later superseding the earlier - instead
     * of the second insert failing on the one-current index. Wrapped in a sub-select because
     * {@code pg_advisory_xact_lock} returns {@code void}.
     */
    @Query(value = "SELECT 1 FROM (SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))) AS locked",
            nativeQuery = true)
    Integer lockSource(@Param("key") String key);
}
