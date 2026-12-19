package com.stockflow.order.internal.repository;

import com.stockflow.common.persistence.BaseJpaRepository;
import com.stockflow.order.internal.entity.OrderAddressChangeJpaEntity;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** The changes of an order's delivery address (WF04 G2), always read for one order, oldest first. */
public interface OrderAddressChangeJpaRepository extends BaseJpaRepository<OrderAddressChangeJpaEntity> {

    List<OrderAddressChangeJpaEntity> findByOrderIdOrderByChangedAtAscIdAsc(UUID orderId);

    /**
     * Accounting's worklist (owner decision 18/12/2026): the changes after signing whose surcharge is still to enter,
     * oldest first - the partial index {@code ix_order_address_change_surcharge_pending}; none of a cancelled order,
     * which takes no surcharge (decision of 19/12/2026).
     */
    @Query("SELECT c FROM OrderAddressChangeJpaEntity c WHERE c.contractSigned = true AND c.surchargeEnteredAt IS NULL "
            + "AND NOT EXISTS (SELECT 1 FROM OrderJpaEntity o WHERE o.id = c.orderId "
            + "AND o.status = com.stockflow.order.api.OrderStatus.CANCELLED) "
            + "ORDER BY c.changedAt ASC, c.id ASC")
    List<OrderAddressChangeJpaEntity> findSurchargePending(Pageable page);

    /**
     * The Accountant's entry: the surcharge columns from not entered to entered, once - the one UPDATE
     * {@code tg_order_address_change_surcharge_entry} lets through. Answers the rows written: 0 when it was entered
     * meanwhile.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            UPDATE ordering.order_address_change
               SET surcharge = :surcharge, surcharge_tax_rate = CAST(:rate AS numeric),
                   surcharge_tax_amount = CAST(:tax AS numeric), fee_installment_id = CAST(:item AS uuid),
                   surcharge_entered_at = :at, surcharge_entered_by = :by,
                   version = version + 1, last_modified_at = :at, last_modified_by = CAST(:by AS varchar)
             WHERE id = :id AND contract_signed AND surcharge_entered_at IS NULL""", nativeQuery = true)
    int enterSurcharge(@Param("id") UUID id, @Param("surcharge") BigDecimal surcharge, @Param("rate") BigDecimal rate,
                       @Param("tax") BigDecimal tax, @Param("item") UUID item, @Param("by") UUID by,
                       @Param("at") Instant at);
}
