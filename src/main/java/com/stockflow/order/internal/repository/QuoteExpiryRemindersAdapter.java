package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.domain.QuoteExpiryReminders;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * One data-modifying statement on {@code ix_quote_sent_validity}: the due quotes are picked and their reminder rows
 * inserted together, and only the rows this statement inserted come back. A revision another run reminded meanwhile
 * meets the key ({@code pk_quote_expiry_reminder}) and is left out, so it is never told twice.
 */
@Repository
class QuoteExpiryRemindersAdapter implements QuoteExpiryReminders {

    private final NamedParameterJdbcTemplate jdbc;

    QuoteExpiryRemindersAdapter(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<Reminded> markDue(Instant now, Instant validUntilBy, Instant sentBy, int limit) {
        return jdbc.query("""
                        WITH due AS (
                            SELECT q.id, q.quote_number, q.customer_id, q.revision, q.valid_until
                              FROM ordering.quote q
                             WHERE q.status = 'SENT'
                               AND q.valid_until > :now AND q.valid_until <= :validUntilBy
                               AND q.sent_at <= :sentBy
                               AND NOT EXISTS (SELECT 1 FROM ordering.quote_expiry_reminder r
                                                WHERE r.quote_id = q.id AND r.revision = q.revision)
                             ORDER BY q.valid_until, q.id
                             LIMIT :limit),
                        marked AS (
                            INSERT INTO ordering.quote_expiry_reminder (quote_id, revision, valid_until, reminded_at)
                            SELECT id, revision, valid_until, :now FROM due
                            ON CONFLICT (quote_id, revision) DO NOTHING
                            RETURNING quote_id, revision)
                        SELECT d.id, d.quote_number, d.customer_id, d.revision, d.valid_until
                          FROM due d
                          JOIN marked m ON m.quote_id = d.id AND m.revision = d.revision
                         ORDER BY d.valid_until, d.id""",
                new MapSqlParameterSource()
                        .addValue("now", Timestamp.from(now))
                        .addValue("validUntilBy", Timestamp.from(validUntilBy))
                        .addValue("sentBy", Timestamp.from(sentBy))
                        .addValue("limit", limit),
                (rs, n) -> new Reminded(rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, UUID.class),
                        rs.getInt(4), rs.getTimestamp(5).toInstant()));
    }
}
