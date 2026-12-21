package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.domain.TaxRatePeriod;
import com.stockflow.order.internal.domain.TaxRatePeriods;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * {@code ordering.tax_rate_period} in plain SQL, as {@link TaxRateRepositoryAdapter} reads it: a handful of rows with
 * no entity of their own, joining the caller's transaction. Nothing caches the rates, so a write is seen by the next
 * {@code onDay}.
 */
@Repository
class TaxRatePeriodRepositoryAdapter implements TaxRatePeriods {

    private static final String COLUMNS = "id, tax_class, rate, valid_from, valid_to, note";

    private static final RowMapper<TaxRatePeriod> ROW = (rs, n) -> new TaxRatePeriod(
            rs.getObject("id", UUID.class), rs.getString("tax_class"), rs.getBigDecimal("rate"),
            rs.getObject("valid_from", java.time.LocalDate.class), rs.getObject("valid_to", java.time.LocalDate.class),
            rs.getString("note"));

    private final JdbcTemplate jdbc;

    TaxRatePeriodRepositoryAdapter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Map<String, BigDecimal> classRates() {
        Map<String, BigDecimal> rates = new LinkedHashMap<>();
        jdbc.query("SELECT tax_class, rate FROM ordering.tax_rate ORDER BY tax_class",
                row -> { rates.put(row.getString(1), row.getBigDecimal(2)); });
        return rates;
    }

    @Override
    public List<TaxRatePeriod> all() {
        return jdbc.query("SELECT " + COLUMNS + " FROM ordering.tax_rate_period ORDER BY tax_class, valid_from", ROW);
    }

    @Override
    public List<TaxRatePeriod> ofClass(String taxClass) {
        return jdbc.query("SELECT " + COLUMNS + " FROM ordering.tax_rate_period WHERE tax_class = ? "
                + "ORDER BY valid_from", ROW, taxClass);
    }

    @Override
    public Optional<TaxRatePeriod> findForUpdate(UUID id) {
        return jdbc.query("SELECT " + COLUMNS + " FROM ordering.tax_rate_period WHERE id = ? FOR UPDATE", ROW, id)
                .stream().findFirst();
    }

    @Override
    public void insert(TaxRatePeriod period, String createdBy) {
        jdbc.update("""
                INSERT INTO ordering.tax_rate_period (id, tax_class, rate, valid_from, valid_to, note, created_by)
                VALUES (?, ?, ?, ?, ?, ?, ?)""",
                period.id(), period.taxClass(), period.rate(), Date.valueOf(period.validFrom()),
                Date.valueOf(period.validTo()), period.note(), createdBy);
    }

    @Override
    public void update(TaxRatePeriod period) {
        jdbc.update("""
                UPDATE ordering.tax_rate_period
                   SET tax_class = ?, rate = ?, valid_from = ?, valid_to = ?, note = ?
                 WHERE id = ?""",
                period.taxClass(), period.rate(), Date.valueOf(period.validFrom()), Date.valueOf(period.validTo()),
                period.note(), period.id());
    }

    @Override
    public void delete(UUID id) {
        jdbc.update("DELETE FROM ordering.tax_rate_period WHERE id = ?", id);
    }
}
