package com.stockflow.order.internal.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * The storage periods of plate sets already announced as ending ({@code ordering.plate_set_expiry_notice},
 * V20270420001700; B3.4). Plain JDBC: one row per set and period, nothing to map.
 */
@Repository
public class PlateSetExpiryNoticeQueries {

    private final JdbcTemplate jdbc;

    public PlateSetExpiryNoticeQueries(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Records that the period of set {@code plateSetId} ending on {@code keepUntil} is announced on {@code day}, at
     * {@code at}, in the caller's transaction.
     *
     * @return false when that period was announced already (by an earlier run, or a concurrent one that committed
     *         first): nothing is to be published for it
     */
    public boolean claim(UUID plateSetId, LocalDate keepUntil, LocalDate day, Instant at) {
        return jdbc.update("""
                INSERT INTO ordering.plate_set_expiry_notice (plate_set_id, keep_until, noticed_on, noticed_at)
                VALUES (?, ?, ?, ?) ON CONFLICT (plate_set_id, keep_until) DO NOTHING""",
                plateSetId, Date.valueOf(keepUntil), Date.valueOf(day), Timestamp.from(at)) == 1;
    }
}
