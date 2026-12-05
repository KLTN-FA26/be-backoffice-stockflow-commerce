package com.stockflow.payment.internal.repository;

import com.stockflow.payment.internal.domain.RefundMatches;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

/**
 * {@link RefundMatches} in SQL. The reference is compared as 15 BR-03 spells it - upper case, every whitespace character
 * removed - the way {@code payment_receipt.reference_normalized} is generated and {@code PaymentReceipt.normalize}
 * states; the expression indexes ({@code ix_bank_transaction_out_waiting_reference},
 * {@code ix_refund_record_reference_normalized}) carry exactly that expression.
 */
@Repository
class RefundMatchesAdapter implements RefundMatches {

    private static final String SPELLED = "upper(regexp_replace(%s, '\\s', '', 'g'))";

    private final NamedParameterJdbcTemplate jdbc;

    RefundMatchesAdapter(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<UUID> outgoingWaitingFor(String reference, BigDecimal amount) {
        if (reference == null || reference.isBlank() || amount == null) {
            return Optional.empty();
        }
        return jdbc.queryForList("""
                SELECT b.id FROM payment.bank_transaction b
                 WHERE b.direction = 'OUT' AND b.status IN ('RECEIVED', 'NEEDS_REVIEW')
                   AND %s = %s AND b.amount = :amount
                 ORDER BY b.transaction_at, b.id
                 LIMIT 1""".formatted(SPELLED.formatted("b.bank_reference"), SPELLED.formatted(":reference")),
                new MapSqlParameterSource("reference", reference).addValue("amount", amount), UUID.class)
                .stream().findFirst();
    }

    @Override
    public Optional<UUID> unmatchedRefundFor(String reference, BigDecimal amount) {
        if (reference == null || reference.isBlank() || amount == null) {
            return Optional.empty();
        }
        return jdbc.queryForList("""
                SELECT r.id FROM payment.refund_record r
                 WHERE r.status = 'RECORDED' AND %s = %s AND r.amount = :amount
                   AND NOT EXISTS (SELECT 1 FROM payment.bank_transaction b WHERE b.refund_record_id = r.id)
                 ORDER BY r.recorded_at, r.id
                 LIMIT 1""".formatted(SPELLED.formatted("r.reference"), SPELLED.formatted(":reference")),
                new MapSqlParameterSource("reference", reference).addValue("amount", amount), UUID.class)
                .stream().findFirst();
    }

    @Override
    public boolean isMatched(UUID refundRecordId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM payment.bank_transaction WHERE refund_record_id = :id)",
                new MapSqlParameterSource("id", refundRecordId), Boolean.class));
    }
}
