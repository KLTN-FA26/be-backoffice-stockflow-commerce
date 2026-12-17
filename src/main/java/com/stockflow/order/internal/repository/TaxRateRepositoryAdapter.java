package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.domain.TaxRates;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;

/**
 * {@code ordering.tax_rate} and its periods ({@code ordering.tax_rate_period}, WF-05 E2). Plain SQL: a small read that
 * joins the caller's transaction. (The SKU's production history it also read went with B2.5: a plate fee is decided by
 * the SKU's plate sets.)
 */
@Repository
class TaxRateRepositoryAdapter implements TaxRates {

    private final JdbcTemplate jdbc;

    TaxRateRepositoryAdapter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Map<String, BigDecimal> onDay(LocalDate day) {
        Map<String, BigDecimal> rates = new HashMap<>();
        // At most one period covers a day (ex_tax_rate_period_overlap), so the join never doubles a class.
        jdbc.query("""
                SELECT r.tax_class, COALESCE(p.rate, r.rate)
                  FROM ordering.tax_rate r
                  LEFT JOIN ordering.tax_rate_period p
                    ON p.tax_class = r.tax_class AND ? BETWEEN p.valid_from AND p.valid_to""",
                row -> { rates.put(row.getString(1), row.getBigDecimal(2)); }, java.sql.Date.valueOf(day));
        return rates;
    }
}
