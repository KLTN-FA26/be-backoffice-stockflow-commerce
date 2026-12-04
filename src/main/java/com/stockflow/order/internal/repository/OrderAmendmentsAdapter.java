package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.domain.OrderAmendments;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.util.List;
import java.util.UUID;

/**
 * {@link OrderAmendments} in SQL on {@code ordering.order_amendment}: rows are inserted once and never changed
 * ({@code tg_order_amendment_kept}). JDBC, not JPA: the insert must reach the database before the order's lines are
 * flushed, and a plain statement says so where an entity would wait for Hibernate's flush order.
 */
@Repository
class OrderAmendmentsAdapter implements OrderAmendments {

    private final NamedParameterJdbcTemplate jdbc;

    OrderAmendmentsAdapter(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void record(Amendment amendment, String summary) {
        jdbc.update("""
                INSERT INTO ordering.order_amendment (id, order_id, supplement_quote_id, contract_id, contract_revision,
                    total_before, total_after, summary, applied_at, applied_by)
                VALUES (:id, :order, :quote, :contract, :revision, :before, :after, CAST(:summary AS jsonb), :at, :by)""",
                new MapSqlParameterSource().addValue("id", amendment.id()).addValue("order", amendment.orderId())
                        .addValue("quote", amendment.supplementQuoteId()).addValue("contract", amendment.contractId())
                        .addValue("revision", amendment.contractRevision())
                        .addValue("before", amendment.totalBefore()).addValue("after", amendment.totalAfter())
                        .addValue("summary", summary).addValue("at", Timestamp.from(amendment.appliedAt()))
                        .addValue("by", amendment.appliedBy()));
    }

    @Override
    public boolean applied(UUID supplementQuoteId) {
        Boolean found = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM ordering.order_amendment "
                + "WHERE supplement_quote_id = :quote)", new MapSqlParameterSource("quote", supplementQuoteId),
                Boolean.class);
        return Boolean.TRUE.equals(found);
    }

    @Override
    public List<Amendment> of(UUID orderId) {
        return jdbc.query("""
                SELECT a.id, a.order_id, a.supplement_quote_id, q.quote_number, a.contract_id, a.contract_revision,
                       a.total_before, a.total_after, a.applied_at, a.applied_by
                  FROM ordering.order_amendment a
                  JOIN ordering.quote q ON q.id = a.supplement_quote_id
                 WHERE a.order_id = :order
                 ORDER BY a.applied_at, a.id""", new MapSqlParameterSource("order", orderId),
                (rs, n) -> new Amendment(rs.getObject("id", UUID.class), rs.getObject("order_id", UUID.class),
                        rs.getObject("supplement_quote_id", UUID.class), rs.getString("quote_number"),
                        rs.getObject("contract_id", UUID.class), (Integer) rs.getObject("contract_revision"),
                        rs.getBigDecimal("total_before"), rs.getBigDecimal("total_after"),
                        rs.getTimestamp("applied_at").toInstant(), rs.getObject("applied_by", UUID.class)));
    }
}
