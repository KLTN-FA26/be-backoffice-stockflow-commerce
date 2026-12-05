package com.stockflow.payment.internal.repository;

import com.stockflow.payment.api.AccountingReadModel.DebtEvent;
import com.stockflow.payment.api.AccountingReadModel.DebtKind;
import com.stockflow.payment.api.AccountingReadModel.Forecast;
import com.stockflow.payment.api.AccountingReadModel.PaidLine;
import com.stockflow.payment.api.AccountingReadModel.Receipt;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Payment-schema-only reads. Customer and recorder identities are resolved by their owning module's API. */
@Repository
public class AccountingEvidenceQuery {
    private final NamedParameterJdbcTemplate jdbc;
    private final BankEvidenceQuery bank;

    AccountingEvidenceQuery(NamedParameterJdbcTemplate jdbc, BankEvidenceQuery bank) {
        this.jdbc = jdbc;
        this.bank = bank;
    }

    public List<Receipt> receipts(LocalDate from, LocalDate to, UUID customerId, String status) {
        var params = new MapSqlParameterSource("from", from).addValue("to", to);
        String filter = "";
        if (customerId != null) {
            params.addValue("customer", customerId);
            filter += " AND customer_id = :customer";
        }
        if (status != null) {
            params.addValue("status", status);
            filter += " AND status = :status";
        }
        List<Receipt> receipts = jdbc.query("""
                SELECT id, received_on, reference, customer_id, amount, currency, recorded_by, status, voided_at
                  FROM payment.payment_receipt
                 WHERE received_on BETWEEN :from AND :to %s
                 ORDER BY received_on, reference, id
                """.formatted(filter), params, (rs, n) -> new Receipt(rs.getObject("id", UUID.class),
                rs.getObject("received_on", LocalDate.class), rs.getString("reference"),
                rs.getObject("customer_id", UUID.class), rs.getBigDecimal("amount"), rs.getString("currency"),
                "UNSPECIFIED", null, null, List.of(), rs.getObject("recorded_by", UUID.class), rs.getString("status"),
                rs.getTimestamp("voided_at") == null ? null : rs.getTimestamp("voided_at").toInstant()));
        if (receipts.isEmpty()) return receipts;
        var ids = receipts.stream().map(Receipt::id).toList();
        Map<UUID, List<PaidLine>> lines = new HashMap<>();
        jdbc.query("""
                SELECT l.receipt_id, i.id, i.seq, i.name, i.contract_number, i.order_number, l.amount
                  FROM payment.payment_receipt_line l JOIN payment.installment i ON i.id = l.installment_id
                 WHERE l.receipt_id IN (:ids) ORDER BY l.receipt_id, i.seq, i.id
                """, Map.of("ids", ids), rs -> {
            lines.computeIfAbsent(rs.getObject("receipt_id", UUID.class), ignored -> new ArrayList<>())
                    .add(new PaidLine(rs.getObject("id", UUID.class), rs.getInt("seq"), rs.getString("name"),
                            rs.getString("contract_number"), rs.getString("order_number"), rs.getBigDecimal("amount")));
        });
        var origins = bank.origins(ids);
        return receipts.stream().map(r -> {
            var origin = origins.get(r.id());
            return new Receipt(r.id(), r.receivedOn(), r.reference(), r.customerId(), r.amount(), r.currency(),
                    origin == null ? "UNSPECIFIED" : "SEPAY", origin == null ? null : origin.providerTransactionId(),
                    origin == null ? null : origin.bankReference(), lines.getOrDefault(r.id(), List.of()),
                    r.recordedBy(), r.status(), r.voidedAt());
        }).toList();
    }

    public List<Forecast> forecast(LocalDate today) {
        return jdbc.query("""
                SELECT currency,
                       COALESCE(SUM(amount-paid_amount-reduced_amount) FILTER
                         (WHERE reached_at IS NOT NULL AND due_date BETWEEN :today AND :seven),0) AS seven,
                       COALESCE(SUM(amount-paid_amount-reduced_amount) FILTER
                         (WHERE reached_at IS NOT NULL AND due_date BETWEEN :today AND :thirty),0) AS thirty,
                       COALESCE(SUM(amount-paid_amount-reduced_amount) FILTER
                         (WHERE milestone='BEFORE_DELIVERY' AND due_date IS NULL),0) AS waiting,
                       COUNT(*) FILTER (WHERE reached_at IS NOT NULL AND due_date <= :today) AS due,
                       COUNT(*) FILTER (WHERE reached_at IS NOT NULL AND due_date < :today) AS overdue
                  FROM payment.installment
                 WHERE status NOT IN ('PAID','CANCELLED') AND amount-paid_amount-reduced_amount > 0
                 GROUP BY currency ORDER BY currency
                """, new MapSqlParameterSource("today", today).addValue("seven", today.plusDays(6))
                .addValue("thirty", today.plusDays(29)), (rs, n) -> new Forecast(rs.getString("currency"),
                rs.getBigDecimal("seven"), rs.getBigDecimal("thirty"), rs.getBigDecimal("waiting"),
                rs.getLong("due"), rs.getLong("overdue")));
    }

    /**
     * The same dates as CustomerLedgerQuery: reached_at, received_on, settled_at, refunded_on; additionally retain
     * receipt voids and installment cancellations. No audit timestamp is substituted for a missing milestone date.
     */
    public List<DebtEvent> debtEvents(UUID customerId) {
        String scope = customerId == null ? "" : " WHERE i.customer_id = :customer";
        String owner = customerId == null ? "" : " WHERE customer_id = :customer";
        return jdbc.query("""
                WITH items AS (SELECT i.* FROM payment.installment i %s), events AS (
                  SELECT i.reached_at AT TIME ZONE 'Asia/Ho_Chi_Minh' AS moment, i.id::text AS key,
                         i.id AS installment_id, i.currency, 'CHARGE' AS kind, i.contract_number AS reference,
                         i.contract_number, i.order_number, i.seq::integer, i.name, i.amount,
                         i.milestone <> 'BEFORE_DELIVERY' AS affects_owed,
                         CASE WHEN i.reached_at IS NULL THEN 'Milestone not reached; no dated charge retained'
                              ELSE NULL END AS note
                    FROM items i WHERE i.reached_at IS NOT NULL
                  UNION ALL
                  SELECT r.received_on::timestamp, r.id::text || i.id::text, i.id, i.currency, 'RECEIPT',
                         r.reference, i.contract_number, i.order_number, i.seq, i.name, l.amount,
                         i.milestone <> 'BEFORE_DELIVERY',
                         CASE WHEN i.milestone='BEFORE_DELIVERY' THEN 'Outside K3 total owed (before delivery)'
                              ELSE 'Early payments reduce owed when the installment is reached' END
                    FROM payment.payment_receipt r JOIN payment.payment_receipt_line l ON l.receipt_id=r.id
                    JOIN items i ON i.id=l.installment_id
                  UNION ALL
                  SELECT r.voided_at AT TIME ZONE 'Asia/Ho_Chi_Minh', r.id::text || i.id::text, i.id, i.currency,
                         'RECEIPT_VOIDED', r.reference, i.contract_number, i.order_number, i.seq, i.name, l.amount,
                         i.milestone <> 'BEFORE_DELIVERY', NULL
                    FROM payment.payment_receipt r JOIN payment.payment_receipt_line l ON l.receipt_id=r.id
                    JOIN items i ON i.id=l.installment_id WHERE r.status='VOIDED'
                  UNION ALL
                  SELECT s.settled_at AT TIME ZONE 'Asia/Ho_Chi_Minh', s.id::text || i.id::text, i.id, i.currency,
                         'REDUCTION', s.kind, i.contract_number, i.order_number, i.seq, i.name, r.amount,
                         i.milestone <> 'BEFORE_DELIVERY', NULL
                    FROM payment.installment_reduction r JOIN payment.order_settlement s ON s.id=r.settlement_id
                    JOIN items i ON i.id=r.installment_id
                  UNION ALL
                  SELECT i.cancelled_at AT TIME ZONE 'Asia/Ho_Chi_Minh', i.id::text, i.id, i.currency,
                         'CANCELLED', i.contract_number, i.contract_number, i.order_number, i.seq, i.name,
                         i.amount, i.milestone <> 'BEFORE_DELIVERY', NULL
                    FROM items i WHERE i.status='CANCELLED'
                  UNION ALL
                  SELECT settled_at AT TIME ZONE 'Asia/Ho_Chi_Minh', id::text, NULL::uuid, currency,
                         'SETTLEMENT', kind, contract_number, order_number, NULL::integer, kind,
                         refundable_amount, false, 'Informational: debt changes through reductions and fee items'
                    FROM payment.order_settlement %s
                  UNION ALL
                  SELECT refunded_on::timestamp, id::text, NULL::uuid, currency, 'REFUND', reference,
                         NULL::varchar, order_number, NULL::integer, reference, amount, false,
                         'Informational: refund settles refundable money, not K3 installment debt'
                    FROM payment.refund_record %s %s status='RECORDED'
                ) SELECT CAST(moment AS date) AS day, * FROM events ORDER BY moment NULLS LAST, kind, key
                """.formatted(scope, owner, owner, owner.isEmpty() ? "WHERE" : "AND"),
                new MapSqlParameterSource("customer", customerId), (rs, n) -> new DebtEvent(
                        rs.getObject("day", LocalDate.class), rs.getString("key"),
                        rs.getObject("installment_id", UUID.class), rs.getString("currency"),
                        DebtKind.valueOf(rs.getString("kind")), rs.getString("reference"),
                        rs.getString("contract_number"), rs.getString("order_number"),
                        rs.getObject("seq", Integer.class), rs.getString("name"), rs.getBigDecimal("amount"),
                        rs.getBoolean("affects_owed"), rs.getString("note")));
    }
}
