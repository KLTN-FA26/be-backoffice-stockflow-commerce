package com.stockflow.order.internal.repository;

import com.stockflow.common.id.Identifiers;
import com.stockflow.order.internal.domain.BandSnapshot;
import com.stockflow.order.internal.domain.MarginPair;
import com.stockflow.order.internal.domain.PriceZone;
import com.stockflow.order.internal.domain.QuotePriceReviews;
import org.springframework.data.domain.AuditorAware;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * {@link QuotePriceReviews} in SQL: a review is written once when opened, with its lines, and once when closed; never
 * deleted, its lines never changed ({@code tg_quote_price_review_line_append_only}).
 */
@Repository
class QuotePriceReviewsAdapter implements QuotePriceReviews {

    private static final String COLUMNS = "id, quote_id, revision, outcome, submitted_at, submitted_by, due_at, "
            + "below_cost, decided_at, decided_by, reason, note_to_sales";

    private final JdbcTemplate jdbc;
    private final AuditorAware<String> auditor;

    QuotePriceReviewsAdapter(JdbcTemplate jdbc, AuditorAware<String> auditor) {
        this.jdbc = jdbc;
        this.auditor = auditor;
    }

    @Override
    public Review open(UUID quoteId, int revision, List<Line> lines, UUID by, Instant at, Instant dueAt) {
        UUID id = Identifiers.newId();
        boolean belowCost = lines.stream().anyMatch(line -> line.zone() == PriceZone.BELOW_COST);
        jdbc.update("""
                INSERT INTO ordering.quote_price_review (id, quote_id, revision, outcome, submitted_at, submitted_by,
                    due_at, below_cost, note_to_sales, version, created_at, created_by)
                VALUES (?, ?, ?, 'PENDING', ?, ?, ?, ?, FALSE, 0, ?, ?)""",
                id, quoteId, revision, Timestamp.from(at), by, Timestamp.from(dueAt), belowCost, Timestamp.from(at),
                auditor.getCurrentAuditor().orElse(null));
        jdbc.batchUpdate("""
                INSERT INTO ordering.quote_price_review_line (id, review_id, kind, line_no, sku, min_cartons, price,
                    unit_cost, floor_price, suggested_price, min_markup_percent, target_markup_percent, band_layer,
                    cost_sheet_id, price_zone, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""", lines, lines.size(), (ps, line) -> {
            ps.setObject(1, Identifiers.newId());
            ps.setObject(2, id);
            ps.setString(3, line.kind().name());
            ps.setInt(4, line.lineNo());
            ps.setString(5, line.sku());
            ps.setObject(6, line.minCartons());
            ps.setBigDecimal(7, line.price());
            ps.setBigDecimal(8, line.unitCost());
            ps.setBigDecimal(9, line.floorPrice());
            ps.setBigDecimal(10, line.suggestedPrice());
            ps.setBigDecimal(11, line.pair() == null ? null : line.pair().minPercent());
            ps.setBigDecimal(12, line.pair() == null ? null : line.pair().targetPercent());
            ps.setString(13, line.bandLayer() == null ? null : line.bandLayer().name());
            ps.setObject(14, line.costSheetId());
            ps.setString(15, line.zone().name());
            ps.setTimestamp(16, Timestamp.from(at));
        });
        return new Review(id, quoteId, revision, Outcome.PENDING, at, by, dueAt, belowCost, null, null, null, false);
    }

    @Override
    public Optional<Review> pending(UUID quoteId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM ordering.quote_price_review WHERE quote_id = ? "
                + "AND outcome = 'PENDING'", (r, n) -> review(r), quoteId).stream().findFirst();
    }

    @Override
    public Optional<Review> latest(UUID quoteId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM ordering.quote_price_review WHERE quote_id = ? "
                + "ORDER BY submitted_at DESC, id DESC LIMIT 1", (r, n) -> review(r), quoteId).stream().findFirst();
    }

    @Override
    public List<Line> lines(UUID reviewId) {
        return jdbc.query("""
                SELECT kind, line_no, sku, min_cartons, price, unit_cost, floor_price, suggested_price,
                       min_markup_percent, target_markup_percent, band_layer, cost_sheet_id, price_zone
                  FROM ordering.quote_price_review_line
                 WHERE review_id = ?
                 ORDER BY kind, line_no, min_cartons NULLS FIRST""", (r, n) -> line(r), reviewId);
    }

    @Override
    public void close(UUID reviewId, Outcome outcome, UUID by, Instant at, String reason, boolean noteToSales) {
        if (outcome == Outcome.PENDING) {
            throw new IllegalArgumentException("A review is closed approved, rejected or withdrawn");
        }
        int closed = jdbc.update("""
                UPDATE ordering.quote_price_review
                   SET outcome = ?, decided_by = ?, decided_at = ?, reason = ?, note_to_sales = ?,
                       version = version + 1, last_modified_at = ?, last_modified_by = ?
                 WHERE id = ? AND outcome = 'PENDING'""",
                outcome.name(), by, Timestamp.from(at), reason, noteToSales && reason != null, Timestamp.from(at),
                auditor.getCurrentAuditor().orElse(null), reviewId);
        if (closed != 1) {
            throw new IllegalStateException("Price review " + reviewId + " was not waiting");
        }
    }

    private static Review review(ResultSet r) throws SQLException {
        Timestamp decided = r.getTimestamp(9);
        return new Review(r.getObject(1, UUID.class), r.getObject(2, UUID.class), r.getInt(3),
                Outcome.valueOf(r.getString(4)), r.getTimestamp(5).toInstant(), r.getObject(6, UUID.class),
                r.getTimestamp(7).toInstant(), r.getBoolean(8), decided == null ? null : decided.toInstant(),
                r.getObject(10, UUID.class), r.getString(11), r.getBoolean(12));
    }

    private static Line line(ResultSet r) throws SQLException {
        BigDecimal min = r.getBigDecimal(9);
        String layer = r.getString(11);
        return new Line(Kind.valueOf(r.getString(1)), r.getInt(2), r.getString(3), r.getObject(4, Integer.class),
                r.getBigDecimal(5), r.getBigDecimal(6), r.getBigDecimal(7), r.getBigDecimal(8),
                min == null ? null : new MarginPair(min, r.getBigDecimal(10)),
                layer == null ? null : BandSnapshot.Layer.valueOf(layer), r.getObject(12, UUID.class),
                PriceZone.valueOf(r.getString(13)));
    }
}
