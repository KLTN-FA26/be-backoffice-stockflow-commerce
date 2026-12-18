package com.stockflow.order.internal.repository;

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * What the quote request progress reads of this module (B4.1), one statement per kind of fact whatever the size of the
 * request: the pricing request that answers it, the quote's head - never its lines, which the progress does not show -
 * and its latest price review.
 */
@Repository
public class QuoteRequestProgressQueries {

    /**
     * A quote's head.
     *
     * @param status       the stored status (a sent quote past {@code validUntil} is still SENT here)
     * @param priceReview  PENDING while the draft waits for its prices to be approved, else NONE
     */
    public record QuoteHead(UUID id, String quoteNumber, String status, int revision, Instant validUntil,
                            Instant sentAt, UUID salesOwnerId, Instant respondedAt, String priceReview) {
    }

    /**
     * A quote's latest price review: its revision, outcome and times.
     *
     * @param dueAt when the Sales Manager should have answered, as stored when it was submitted
     */
    public record ReviewHead(int revision, String outcome, Instant submittedAt, Instant decidedAt, Instant dueAt) {
    }

    /**
     * The pricing request that answers a design request, with the times the progress reads.
     *
     * @param routedAt when its current route was locked; null before
     */
    public record PricingHead(UUID id, String requestNumber, UUID rootId, String status, Instant confirmedAt,
                              Instant routeDueAt, Instant routedAt, Instant costDueAt, Instant costedAt,
                              Instant returnedAt) {
    }

    private static final String QUOTE = "SELECT id, quote_number, status, revision, valid_until, sent_at, "
            + "sales_owner_id, responded_at, price_review FROM ordering.quote ";

    private final NamedParameterJdbcTemplate jdbc;

    public QuoteRequestProgressQueries(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The quote's head; empty when there is none. */
    public Optional<QuoteHead> quote(UUID quoteId) {
        return jdbc.query(QUOTE + "WHERE id = :id", Map.of("id", quoteId), (rs, n) -> head(rs)).stream().findFirst();
    }

    /** The head of the quote drawn for {@code requestKey} (a quote's request id); empty when none was drawn. */
    public Optional<QuoteHead> quoteOfRequest(UUID requestKey) {
        return jdbc.query(QUOTE + "WHERE request_id = :key", Map.of("key", requestKey), (rs, n) -> head(rs))
                .stream().findFirst();
    }

    /** The quote's latest price review, whatever became of it; empty when it never had one. */
    public Optional<ReviewHead> latestReview(UUID quoteId) {
        return jdbc.query("""
                SELECT revision, outcome, submitted_at, decided_at, due_at FROM ordering.quote_price_review
                 WHERE quote_id = :id ORDER BY submitted_at DESC, id DESC LIMIT 1""", Map.of("id", quoteId),
                (rs, n) -> new ReviewHead(rs.getInt(1), rs.getString(2), instant(rs, 3), instant(rs, 4),
                        instant(rs, 5)))
                .stream().findFirst();
    }

    /**
     * When the quote last became a draft again (its history: reopened, taken back, merged - not its first drafting);
     * empty when it never did.
     */
    public Optional<Instant> lastBackToDraft(UUID quoteId) {
        Instant at = jdbc.query("""
                SELECT max(changed_at) FROM ordering.quote_status_history
                 WHERE quote_id = :id AND to_status = 'DRAFT' AND from_status IS NOT NULL""", Map.of("id", quoteId),
                rs -> rs.next() ? instant(rs, 1) : null);
        return Optional.ofNullable(at);
    }

    /**
     * The pricing request confirmed from design request {@code quoteRequestId} (D2): its newest revision still alive -
     * not cancelled, not superseded - else its newest; empty when none was confirmed.
     */
    public Optional<PricingHead> pricingOf(UUID quoteRequestId) {
        return jdbc.query("""
                SELECT r.id, r.request_number, r.root_id, r.status, r.confirmed_at, r.route_due_at,
                       (SELECT rt.locked_at FROM ordering.pricing_request_route rt WHERE rt.id = r.current_route_id),
                       r.cost_due_at, r.costed_at, r.returned_at
                  FROM ordering.pricing_request r
                 WHERE r.source_quote_request_id = :id
                 ORDER BY (r.status IN ('CANCELLED', 'SUPERSEDED')), r.confirmed_at DESC, r.id DESC
                 LIMIT 1""", Map.of("id", quoteRequestId),
                (rs, n) -> new PricingHead(rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, UUID.class),
                        rs.getString(4), instant(rs, 5), instant(rs, 6), instant(rs, 7), instant(rs, 8),
                        instant(rs, 9), instant(rs, 10)))
                .stream().findFirst();
    }

    /**
     * The quote drawn from any revision of the pricing request {@code rootId} - one rebased onto a newer revision
     * follows it (D12): the live one, else the newest; empty when none was drawn.
     */
    public Optional<QuoteHead> quoteOfPricingRoot(UUID rootId) {
        return jdbc.query(QUOTE + """
                WHERE pricing_request_id IN (SELECT r.id FROM ordering.pricing_request r WHERE r.root_id = :root)
                ORDER BY (status = 'CANCELLED' AND sent_at IS NULL), created_at DESC, id DESC LIMIT 1""",
                Map.of("root", rootId), (rs, n) -> head(rs)).stream().findFirst();
    }

    private static QuoteHead head(ResultSet rs) throws SQLException {
        return new QuoteHead(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getInt(4),
                instant(rs, 5), instant(rs, 6), rs.getObject(7, UUID.class), instant(rs, 8), rs.getString(9));
    }

    private static Instant instant(ResultSet rs, int column) throws SQLException {
        Timestamp at = rs.getTimestamp(column);
        return at == null ? null : at.toInstant();
    }
}
