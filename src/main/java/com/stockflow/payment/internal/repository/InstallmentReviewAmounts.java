package com.stockflow.payment.internal.repository;

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** Only an unambiguous persisted installment hint is shown; queued transfers never count as payments. */
@Repository
public class InstallmentReviewAmounts {
    private final NamedParameterJdbcTemplate jdbc;

    InstallmentReviewAmounts(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true)
    public Map<UUID, BigDecimal> of(Collection<UUID> ids) {
        if (ids.isEmpty()) return Map.of();
        Map<UUID, BigDecimal> amounts = new HashMap<>();
        jdbc.query("""
                SELECT installment_id, sum(amount) AS received FROM payment.bank_transaction
                 WHERE status = 'NEEDS_REVIEW' AND installment_id IN (:ids)
                 GROUP BY installment_id
                """, Map.of("ids", ids), rs -> {
                    amounts.put(rs.getObject("installment_id", UUID.class), rs.getBigDecimal("received"));
                });
        return amounts;
    }
}
