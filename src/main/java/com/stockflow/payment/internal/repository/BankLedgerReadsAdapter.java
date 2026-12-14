package com.stockflow.payment.internal.repository;

import com.stockflow.payment.internal.domain.BankLedger;
import com.stockflow.payment.internal.domain.BankLedgerEntry;
import com.stockflow.payment.internal.domain.BankLedgerReads;
import com.stockflow.payment.internal.domain.BankTransactionStatus;
import com.stockflow.payment.internal.domain.BankTransfer;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * {@link BankLedgerReads} in SQL, one statement a figure, every value bound.
 *
 * <p>The account is compared as the bank feed compares it ({@code BankTransactionService}: every whitespace character
 * aside), and a transaction SePay gave no account for belongs to it. The order is the time the bank booked a transaction,
 * then the order it was kept: SePay's seconds-resolution times tie, and UUIDv7 ids follow the time they were made.</p>
 */
@Repository
class BankLedgerReadsAdapter implements BankLedgerReads {

    private static final String ACCOUNT =
            "(CAST(:account AS text) IS NULL OR b.account_number IS NULL OR "
                    + "regexp_replace(b.account_number, '\\s', '', 'g') = CAST(:account AS text))";

    /** The manual receipts' one predicate: the count, the sum and the list are all this. */
    // P8 (TT-16): an offset receipt is no money of the bank account - not in the ledger.
    private static final String MANUAL = """
            r.status = 'RECORDED' AND r.currency = 'VND' AND r.kind = 'BANK'
               AND r.received_on BETWEEN CAST(:from AS date) AND CAST(:to AS date)
               AND NOT EXISTS (SELECT 1 FROM payment.bank_transaction b WHERE b.receipt_id = r.id)""";

    private final NamedParameterJdbcTemplate jdbc;

    BankLedgerReadsAdapter(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<BankLedgerEntry> entries(String account, Instant from, Instant to, int limit) {
        return jdbc.query("""
                SELECT b.id, b.transaction_at, b.provider_transaction_id, b.content,
                       NULLIF(btrim(b.raw ->> 'gateway'), '') AS gateway, b.bank_reference,
                       NULLIF(btrim(b.raw ->> 'subAccount'), '') AS sub_account, b.direction, b.amount,
                       b.balance_after, b.status, b.receipt_id, pr.reference AS receipt_reference,
                       b.refund_record_id, rr.reference AS refund_reference,
                       COALESCE(rr.order_number,
                                (SELECT string_agg(DISTINCT i.order_number, ', ' ORDER BY i.order_number)
                                   FROM payment.payment_receipt_line l
                                   JOIN payment.installment i ON i.id = l.installment_id
                                  WHERE l.receipt_id = b.receipt_id)) AS order_number,
                       COALESCE(pr.customer_id, rr.customer_id, b.customer_id) AS customer_id
                  FROM payment.bank_transaction b
                  LEFT JOIN payment.payment_receipt pr ON pr.id = b.receipt_id
                  LEFT JOIN payment.refund_record rr ON rr.id = b.refund_record_id
                 WHERE %s AND b.transaction_at >= :from AND b.transaction_at < :to
                 ORDER BY b.transaction_at, b.id
                 LIMIT :limit""".formatted(ACCOUNT),
                new MapSqlParameterSource("account", account).addValue("from", Timestamp.from(from))
                        .addValue("to", Timestamp.from(to)).addValue("limit", limit),
                (rs, n) -> new BankLedgerEntry(rs.getObject("id", UUID.class),
                        rs.getTimestamp("transaction_at").toInstant(), rs.getString("provider_transaction_id"),
                        rs.getString("content"), rs.getString("gateway"), rs.getString("bank_reference"),
                        rs.getString("sub_account"), BankTransfer.Direction.valueOf(rs.getString("direction")),
                        rs.getBigDecimal("amount"), rs.getBigDecimal("balance_after"),
                        BankTransactionStatus.valueOf(rs.getString("status")), rs.getObject("receipt_id", UUID.class),
                        rs.getString("receipt_reference"), rs.getObject("refund_record_id", UUID.class),
                        rs.getString("refund_reference"), rs.getString("order_number"),
                        rs.getObject("customer_id", UUID.class)));
    }

    @Override
    public Flows flows(String account, Instant since, Instant before) {
        return jdbc.queryForObject("""
                SELECT COALESCE(SUM(b.amount) FILTER (WHERE b.direction = 'IN'), 0) AS money_in,
                       COALESCE(SUM(b.amount) FILTER (WHERE b.direction = 'OUT'), 0) AS money_out
                  FROM payment.bank_transaction b
                 WHERE %s AND b.transaction_at >= :since AND b.transaction_at < :before""".formatted(ACCOUNT),
                new MapSqlParameterSource("account", account).addValue("since", Timestamp.from(since))
                        .addValue("before", Timestamp.from(before)),
                (rs, n) -> new Flows(rs.getBigDecimal("money_in"), rs.getBigDecimal("money_out")));
    }

    @Override
    public BigDecimal sepayBalanceBefore(String account, Instant before) {
        return jdbc.query("""
                SELECT b.balance_after FROM payment.bank_transaction b
                 WHERE %s AND b.transaction_at < :before
                 ORDER BY b.transaction_at DESC, b.id DESC
                 LIMIT 1""".formatted(ACCOUNT),
                new MapSqlParameterSource("account", account).addValue("before", Timestamp.from(before)),
                (rs, n) -> rs.getBigDecimal("balance_after")).stream().findFirst().orElse(null);
    }

    @Override
    public BankLedger.ManualReceipts manualReceipts(LocalDate from, LocalDate to) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(r.amount), 0) AS amount, COUNT(*) AS n "
                + "FROM payment.payment_receipt r WHERE " + MANUAL, period(from, to),
                (rs, n) -> new BankLedger.ManualReceipts(rs.getLong("n"), rs.getBigDecimal("amount")));
    }

    @Override
    public ManualReceiptPage manualReceiptPage(LocalDate from, LocalDate to, int page, int size) {
        long total = manualReceipts(from, to).count();
        if (total == 0) {
            return new ManualReceiptPage(List.of(), 0);
        }
        List<ManualReceipt> rows = jdbc.query("""
                SELECT r.id, r.reference, r.received_on, r.amount, r.customer_id, r.note, r.recorded_by, r.recorded_at
                  FROM payment.payment_receipt r
                 WHERE %s
                 ORDER BY r.received_on DESC, r.recorded_at DESC, r.id
                 LIMIT :limit OFFSET :offset""".formatted(MANUAL),
                period(from, to).addValue("limit", size).addValue("offset", (long) page * size),
                (rs, n) -> new ManualReceipt(rs.getObject("id", UUID.class), rs.getString("reference"),
                        rs.getObject("received_on", LocalDate.class), rs.getBigDecimal("amount"),
                        rs.getObject("customer_id", UUID.class), rs.getString("note"),
                        rs.getObject("recorded_by", UUID.class), rs.getTimestamp("recorded_at").toInstant()));
        return new ManualReceiptPage(rows, total);
    }

    private static MapSqlParameterSource period(LocalDate from, LocalDate to) {
        return new MapSqlParameterSource("from", from).addValue("to", to);
    }
}
