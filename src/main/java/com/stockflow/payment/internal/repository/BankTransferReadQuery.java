package com.stockflow.payment.internal.repository;

import com.stockflow.payment.internal.domain.BankEvidence.Summary;
import com.stockflow.payment.internal.domain.BankEvidence.CustomerTransfer;

import com.stockflow.common.api.PageResponse;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Collection;
import java.util.UUID;

/** Separate staff aggregation and customer projection keep internal review evidence out of portal answers. */
@Repository
@Transactional(readOnly = true)
public class BankTransferReadQuery {
    private final NamedParameterJdbcTemplate jdbc;

    public BankTransferReadQuery(NamedParameterJdbcTemplate jdbc) { this.jdbc = jdbc; }

    public Summary summary(Collection<String> statuses, Instant from, Instant to, BigDecimal amount) {
        var params = new MapSqlParameterSource();
        String where = " WHERE true";
        if (!statuses.isEmpty()) { where += " AND status IN (:statuses)"; params.addValue("statuses", statuses); }
        if (from != null) { where += " AND transaction_at >= :from"; params.addValue("from", java.sql.Timestamp.from(from)); }
        if (to != null) { where += " AND transaction_at < :to"; params.addValue("to", java.sql.Timestamp.from(to)); }
        if (amount != null) { where += " AND amount = :amount"; params.addValue("amount", amount); }
        return jdbc.queryForObject("SELECT count(*), coalesce(sum(amount), 0) FROM payment.bank_transaction" + where,
                params, (rs, n) -> new Summary(rs.getLong(1), rs.getBigDecimal(2), "VND"));
    }

    public PageResponse<CustomerTransfer> mine(UUID customerId, UUID orderId, UUID installmentId, int page, int size) {
        var params = new MapSqlParameterSource("customer", customerId).addValue("limit", size)
                .addValue("offset", (long) page * size);
        String from = """
                 FROM payment.bank_transaction b
                 LEFT JOIN payment.installment i ON i.id = b.installment_id AND i.customer_id = :customer
                 LEFT JOIN payment.payment_receipt r ON r.id = b.receipt_id AND r.customer_id = :customer
                WHERE b.customer_id = :customer
                  AND (b.status = 'APPLIED' OR (b.status = 'NEEDS_REVIEW' AND i.id IS NOT NULL))
                """;
        if (orderId != null) {
            from += " AND (i.order_id = :order OR EXISTS (SELECT 1 FROM payment.payment_receipt_line l JOIN payment.installment x ON x.id = l.installment_id WHERE l.receipt_id = b.receipt_id AND x.customer_id = :customer AND x.order_id = :order))";
            params.addValue("order", orderId);
        }
        if (installmentId != null) {
            from += " AND (i.id = :installment OR EXISTS (SELECT 1 FROM payment.payment_receipt_line l JOIN payment.installment x ON x.id = l.installment_id WHERE l.receipt_id = b.receipt_id AND x.customer_id = :customer AND x.id = :installment))";
            params.addValue("installment", installmentId);
        }
        long count = jdbc.queryForObject("SELECT count(*)" + from, params, Long.class);
        var rows = jdbc.query("""
                SELECT b.id, b.transaction_at, b.amount, b.content, b.bank_reference,
                       CASE WHEN b.status = 'APPLIED' THEN 'RECORDED' ELSE 'UNDER_REVIEW' END AS status,
                       i.seq, i.name, i.contract_number, i.order_number, r.reference
                """ + from + " ORDER BY b.transaction_at DESC, b.id DESC LIMIT :limit OFFSET :offset", params,
                (rs, n) -> new CustomerTransfer(rs.getObject("id", UUID.class),
                        rs.getTimestamp("transaction_at").toInstant(), rs.getBigDecimal("amount"),
                        rs.getString("content"), rs.getString("bank_reference"), rs.getString("status"),
                        rs.getObject("seq", Integer.class), rs.getString("name"), rs.getString("contract_number"),
                        rs.getString("order_number"), rs.getString("reference"), java.util.List.of()));
        return PageResponse.of(rows, page, size, count);
    }
}
