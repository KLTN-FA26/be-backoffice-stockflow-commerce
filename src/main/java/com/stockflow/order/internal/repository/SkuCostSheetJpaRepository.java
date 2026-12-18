package com.stockflow.order.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.order.internal.entity.SkuCostSheetJpaEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The cost sheets (ADR-0021). The breaks are fetched explicitly by the reads that need them ({@code left join fetch}),
 * never one statement per sheet; a paged list pages the sheets alone and fetches the breaks of the page with
 * {@link #findWithBreaks}.
 *
 * <p>The readers "of a SKU" read the SKU-level sheets only ({@code pricingRequestId is null}): since the quote rework
 * (V20270421000300) a SKU also has one sheet in force per pricing request, which is that request's cost and no one
 * else's. They are the legacy cost flow's until it goes (L2); a request's sheets are {@link #findActiveOfRequest}.</p>
 */
public interface SkuCostSheetJpaRepository extends BaseJpaRepository<SkuCostSheetJpaEntity> {

    /**
     * {@code cost-sheet:<sku>} until the transaction ends (KE-HOACH 5.2): two Accountants saving a sheet of one SKU at
     * once queue here, and the second supersedes the first's sheet rather than both superseding the same older one.
     * Wrapped in a sub-select because {@code pg_advisory_xact_lock} returns {@code void}.
     */
    @Query(value = "SELECT 1 FROM (SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))) AS locked",
            nativeQuery = true)
    Integer lockKey(@Param("key") String key);

    /** One sheet under {@code FOR UPDATE}: the first read of a SKU band's change (KE-HOACH 5.2). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from SkuCostSheetJpaEntity s where s.id = :id")
    Optional<SkuCostSheetJpaEntity> findByIdForUpdate(@Param("id") UUID id);

    /** The sheets with their breaks, in no particular order. */
    @Query("select distinct s from SkuCostSheetJpaEntity s left join fetch s.breaks where s.id in :ids")
    List<SkuCostSheetJpaEntity> findWithBreaks(@Param("ids") Collection<UUID> ids);

    /** The sheets in force of {@code skus}, with their breaks. */
    @Query("select distinct s from SkuCostSheetJpaEntity s left join fetch s.breaks "
            + "where s.sku in :skus and s.status = 'ACTIVE' and s.pricingRequestId is null")
    List<SkuCostSheetJpaEntity> findActiveWithBreaks(@Param("skus") Collection<String> skus);

    /** Every sheet of a SKU with its breaks, of every pricing request and of none, newest first. */
    @Query("select distinct s from SkuCostSheetJpaEntity s left join fetch s.breaks where s.sku = :sku "
            + "order by s.enteredAt desc, s.id desc")
    List<SkuCostSheetJpaEntity> findAllOfSkuWithBreaks(@Param("sku") String sku);

    /**
     * The SKU of a sheet, read as a value: what a write needs to take {@code cost-sheet:<sku>} before it reads the row
     * itself {@code FOR UPDATE} (a row already in the persistence context would not be refreshed by the lock).
     */
    @Query("select s.sku from SkuCostSheetJpaEntity s where s.id = :id")
    Optional<String> findSkuOf(@Param("id") UUID id);

    /** The pricing request a sheet costs a line of, read as a value (as {@link #findSkuOf}); empty for none. */
    @Query("select s.pricingRequestId from SkuCostSheetJpaEntity s where s.id = :id")
    Optional<UUID> findRequestOf(@Param("id") UUID id);

    /** Every sheet of {@code skus} with its breaks, of every pricing request and of none, newest first. */
    @Query("select distinct s from SkuCostSheetJpaEntity s left join fetch s.breaks where s.sku in :skus "
            + "order by s.enteredAt desc, s.id desc")
    List<SkuCostSheetJpaEntity> findAllOfSkusWithBreaks(@Param("skus") Collection<String> skus);

    /** The sheets in force of {@code skus}, of every pricing request, with their breaks. */
    @Query("select distinct s from SkuCostSheetJpaEntity s left join fetch s.breaks "
            + "where s.sku in :skus and s.status = 'ACTIVE'")
    List<SkuCostSheetJpaEntity> findInForceOfSkusWithBreaks(@Param("skus") Collection<String> skus);

    /** The SKUs and ids of the sheets in force: the candidates a filter by print product type or layer narrows. */
    @Query("select s.id, s.sku from SkuCostSheetJpaEntity s where s.status = 'ACTIVE' and s.pricingRequestId is null")
    List<Object[]> findActiveIdsAndSkus();

    /** The sheets in force of pricing request {@code requestId}, one per line's SKU, with their breaks. */
    @Query("select distinct s from SkuCostSheetJpaEntity s left join fetch s.breaks "
            + "where s.pricingRequestId = :requestId and s.status = 'ACTIVE'")
    List<SkuCostSheetJpaEntity> findActiveOfRequest(@Param("requestId") UUID requestId);

    /** Every sheet of pricing request {@code requestId}, in force or not, with its breaks, newest first: its history. */
    @Query("select distinct s from SkuCostSheetJpaEntity s left join fetch s.breaks "
            + "where s.pricingRequestId = :requestId order by s.enteredAt desc, s.id desc")
    List<SkuCostSheetJpaEntity> findAllOfRequest(@Param("requestId") UUID requestId);
}
