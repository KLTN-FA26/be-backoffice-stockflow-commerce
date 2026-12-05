package com.stockflow.payment.internal.repository;

import com.stockflow.payment.internal.domain.BankEvidence.Match;
import com.stockflow.payment.internal.domain.BankEvidence.Origin;

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Evidence links use payment's own snapshots; no cross-schema join or per-row lookup is needed. */
@Repository
@Transactional(readOnly = true)
public class BankEvidenceQuery {
    private final NamedParameterJdbcTemplate jdbc;

    public BankEvidenceQuery(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Map<UUID, List<Match>> matches(Collection<UUID> transactionIds) {
        if (transactionIds.isEmpty()) return Map.of();
        Map<UUID, List<Match>> result = new java.util.HashMap<>();
        jdbc.query("""
                SELECT DISTINCT b.id, i.id AS installment_id, i.seq, i.name, i.contract_number,
                       i.order_id, i.order_number, i.customer_id
                  FROM payment.bank_transaction b
                  LEFT JOIN payment.payment_receipt_line l ON l.receipt_id = b.receipt_id
                  JOIN payment.installment i ON i.id = COALESCE(l.installment_id, b.installment_id)
                 WHERE b.id IN (:ids)
                 ORDER BY b.id, i.seq, i.id
                """, Map.of("ids", transactionIds), rs -> {
            UUID id = rs.getObject("id", UUID.class);
            result.computeIfAbsent(id, ignored -> new java.util.ArrayList<>()).add(new Match(
                    rs.getObject("installment_id", UUID.class), rs.getInt("seq"), rs.getString("name"),
                    rs.getString("contract_number"), rs.getObject("order_id", UUID.class),
                    rs.getString("order_number"), rs.getObject("customer_id", UUID.class)));
        });
        return result;
    }

    public Map<UUID, String> receiptNumbers(Collection<UUID> receiptIds) {
        if (receiptIds.isEmpty()) return Map.of();
        Map<UUID, String> result = new java.util.HashMap<>();
        jdbc.query("SELECT id, reference FROM payment.payment_receipt WHERE id IN (:ids)",
                Map.of("ids", receiptIds), rs -> { result.put(rs.getObject("id", UUID.class),
                        rs.getString("reference")); });
        return result;
    }

    public Map<UUID, Origin> origins(Collection<UUID> receiptIds) {
        if (receiptIds.isEmpty()) return Map.of();
        Map<UUID, Origin> result = new java.util.HashMap<>();
        jdbc.query("""
                SELECT o.receipt_id, b.id, b.provider_transaction_id, b.bank_reference
                  FROM payment.bank_receipt_origin o
                  JOIN payment.bank_transaction b ON b.id = o.bank_transaction_id WHERE o.receipt_id IN (:ids)
                """, Map.of("ids", receiptIds), rs -> { result.put(rs.getObject("receipt_id", UUID.class),
                new Origin(rs.getObject("id", UUID.class), rs.getString("provider_transaction_id"),
                        rs.getString("bank_reference"))); });
        return result;
    }
}
