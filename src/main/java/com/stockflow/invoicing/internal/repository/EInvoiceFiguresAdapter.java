package com.stockflow.invoicing.internal.repository;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;

/**
 * The counts and sums behind {@code EInvoiceFigures}, one statement over {@code invoicing.einvoice}. The predicates are
 * the list's ({@code EInvoiceQueriesAdapter}): a warning is matched as a whole code of the comma-joined column, so each
 * count is what the list filtered the same way shows.
 */
@Repository
public class EInvoiceFiguresAdapter {

    /** What one read returns; the service adds the threshold it read with. */
    public record Counts(BigDecimal revenueExcludingTax, long issued, long stuck, long rejected, long issuedLate,
                         long signatureInvalid) {
    }

    private final NamedParameterJdbcTemplate jdbc;

    EInvoiceFiguresAdapter(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true)
    public Counts counts(LocalDate from, LocalDate to, Instant stuckBefore) {
        MapSqlParameterSource params = new MapSqlParameterSource("from", from).addValue("to", to)
                .addValue("stuckBefore", Timestamp.from(stuckBefore));
        return jdbc.queryForObject("""
                SELECT COALESCE(SUM(subtotal) FILTER (WHERE in_period AND status = 'ISSUED' AND currency = 'VND'), 0)
                           AS revenue,
                       COUNT(*) FILTER (WHERE in_period AND status = 'ISSUED') AS issued,
                       COUNT(*) FILTER (WHERE status = 'SUBMITTING' AND submitted_at < :stuckBefore) AS stuck,
                       COUNT(*) FILTER (WHERE status = 'REJECTED') AS rejected,
                       COUNT(*) FILTER (WHERE in_period AND status IN ('ISSUED', 'REPLACED')
                                        AND (',' || COALESCE(warnings, '') || ',') LIKE '%,ISSUED_LATE,%')
                           AS issued_late,
                       COUNT(*) FILTER (WHERE (',' || COALESCE(warnings, '') || ',') LIKE '%,SIGNATURE_INVALID,%')
                           AS signature_invalid
                  FROM (SELECT subtotal, status, currency, submitted_at, warnings,
                               issue_date BETWEEN CAST(:from AS date) AND CAST(:to AS date) AS in_period
                          FROM invoicing.einvoice) e""", params,
                (rs, n) -> new Counts(rs.getBigDecimal("revenue"), rs.getLong("issued"), rs.getLong("stuck"),
                        rs.getLong("rejected"), rs.getLong("issued_late"), rs.getLong("signature_invalid")));
    }
}
