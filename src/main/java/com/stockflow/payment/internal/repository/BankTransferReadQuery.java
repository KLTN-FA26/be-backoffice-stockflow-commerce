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

/**
 * Separate staff aggregation and customer projection keep internal review evidence out of portal answers. The customer
 * projection ({@link #mine}) lists only transfers recorded as that customer's receipt (APPLIED, receipt RECORDED);
 * money still under review is never shown there.
 */
@Repository
@Transactional(readOnly = true)
public class BankTransferReadQuery {
    private final NamedParameterJdbcTemplate jdbc;

    public BankTransferReadQuery(NamedParameterJdbcTemplate jdbc) { this.jdbc = jdbc; }

    /**
     * The count and total of the list's filter, with the list's own condition. {@code direction} is the list's: IN by
     * default at the controller, so "money in" never adds a transfer going out (matched to a refund, kltn-docs 15
     * BR-27); null is both ways.
     */
    public Summary summary(Collection<String> statuses, com.stockflow.payment.internal.domain.BankTransfer.Direction direction,
                           Instant from, Instant to, BigDecimal amount) {
        var params = new MapSqlParameterSource();
        String where = " WHERE true";
        if (direction != null) { where += " AND direction = :direction"; params.addValue("direction", direction.name()); }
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
        // Money coming in only: a transfer going out (a refund paid back) is APPLIED to a refund record with no
        // receipt, and is never the customer's transfer - the join already drops it, the direction says so plainly.
        // Only money that became the customer's own receipt: an APPLIED transfer whose receipt is theirs and still
        // RECORDED. The transfer's customer_id / installment_id are hints (a code someone typed, the payer an earlier
        // receipt named) and are never what decides who may read a transfer's memo and reference: a transfer back in
        // the queue after a void, or one another payer's typed code points at, is shown to nobody.
        String from = """
                 FROM payment.bank_transaction b
                 JOIN payment.payment_receipt r ON r.id = b.receipt_id AND r.customer_id = :customer
                                               AND r.status = 'RECORDED'
                WHERE b.status = 'APPLIED' AND b.direction = 'IN' AND b.receipt_id IS NOT NULL
                """;
        if (orderId != null) {
            from += " AND EXISTS (SELECT 1 FROM payment.payment_receipt_line l JOIN payment.installment x ON x.id = l.installment_id WHERE l.receipt_id = r.id AND x.order_id = :order)";
            params.addValue("order", orderId);
        }
        if (installmentId != null) {
            from += " AND EXISTS (SELECT 1 FROM payment.payment_receipt_line l WHERE l.receipt_id = r.id AND l.installment_id = :installment)";
            params.addValue("installment", installmentId);
        }
        long count = jdbc.queryForObject("SELECT count(*)" + from, params, Long.class);
        var rows = jdbc.query("""
                SELECT b.id, b.transaction_at, b.amount, b.content, b.bank_reference,
                       'RECORDED' AS status,
                       r.reference
                """ + from + " ORDER BY b.transaction_at DESC, b.id DESC LIMIT :limit OFFSET :offset", params,
                (rs, n) -> new CustomerTransfer(rs.getObject("id", UUID.class),
                        rs.getTimestamp("transaction_at").toInstant(), rs.getBigDecimal("amount"),
                        rs.getString("content"), rs.getString("bank_reference"), rs.getString("status"),
                        null, null, null, null, rs.getString("reference"), java.util.List.of()));
        return PageResponse.of(rows, page, size, count);
    }
}
