package com.stockflow.order.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.order.internal.domain.PlatePrice;
import com.stockflow.order.internal.entity.PlatePriceJpaEntity;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** The plate price list: a handful of rows per print method. */
public interface PlatePriceJpaRepository extends BaseJpaRepository<PlatePriceJpaEntity> {

    /**
     * The prices of {@code methodCodes}. A projection, not the entities: read under the price lock it must be what is
     * stored now, never a row the transaction loaded before it held the lock.
     */
    @Query("select new com.stockflow.order.internal.domain.PlatePrice(p.id, p.methodCode, p.printProductTypeId, "
            + "p.unitPrice) from PlatePriceJpaEntity p where p.methodCode in :methodCodes")
    List<PlatePrice> pricesOf(@Param("methodCodes") Collection<String> methodCodes);

    /** The method of one price, to take its lock before the row is read; empty when there is no such price. */
    @Query("select p.methodCode from PlatePriceJpaEntity p where p.id = :id")
    Optional<String> methodCodeOf(@Param("id") UUID id);

    /** The method's general price ({@code uk_plate_price_key}: at most one). */
    Optional<PlatePriceJpaEntity> findByMethodCodeAndPrintProductTypeIdIsNull(String methodCode);

    /** The method's price for one print product type. */
    Optional<PlatePriceJpaEntity> findByMethodCodeAndPrintProductTypeId(String methodCode, UUID printProductTypeId);
}
