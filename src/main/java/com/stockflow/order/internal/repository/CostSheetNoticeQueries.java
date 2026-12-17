package com.stockflow.order.internal.repository;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * What the cost sheet notices read and write (ADR-0021; KE-HOACH 3.2c T1, T4; B2.8), one statement per kind of fact
 * whatever the number of sheets: the sheets in force ending soon, which SKUs are in use, the sheets no digest listed
 * yet, the day each notice ran ({@code ordering.cost_sheet_notice_run}, V20270420001600) and the sheets each digest
 * listed ({@code ordering.cost_sheet_digest_item}, V20270420001910).
 */
@Repository
public class CostSheetNoticeQueries {

    /** The notices that run once a working day. */
    public enum Kind { EXPIRY_REMINDER, DIGEST }

    /** A sheet in force ending soon. */
    public record Ending(UUID sheetId, String sku, UUID customerSkuId, UUID customerId, LocalDate validUntil,
                         boolean ownBand, long version) {
    }

    /**
     * A sheet a digest is to list.
     *
     * @param previousOverride the sheet it replaced carried a SKU band of its own and this one is not an extension
     *                         (an extension carries the band with it, KE-HOACH T1b)
     */
    public record Saved(UUID sheetId, String sku, UUID customerId, String origin, Instant enteredAt,
                        boolean previousOverride) {
    }

    private final NamedParameterJdbcTemplate jdbc;

    public CostSheetNoticeQueries(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The sheets in force whose last day is from {@code from} to {@code to}, both included; by last day, then SKU. */
    public List<Ending> endingBetween(LocalDate from, LocalDate to) {
        return jdbc.query("""
                SELECT s.id, s.sku, s.customer_sku_id, s.customer_id, s.valid_until, s.version,
                       EXISTS (SELECT 1 FROM ordering.sku_margin_override o WHERE o.cost_sheet_id = s.id) AS own_band
                  FROM ordering.sku_cost_sheet s
                 WHERE s.status = 'ACTIVE' AND s.valid_until BETWEEN :from AND :to
                 ORDER BY s.valid_until, s.sku""", new MapSqlParameterSource("from", from).addValue("to", to),
                (rs, n) -> new Ending(rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, UUID.class),
                        rs.getObject(4, UUID.class), rs.getObject(5, LocalDate.class), rs.getBoolean(7),
                        rs.getLong(6)));
    }

    /**
     * Of {@code skus}, those in use (KE-HOACH 3.2c T1): an open pricing request (a quote request or Sales waiting for
     * its cost), a line of a quote still alive (DRAFT, SENT, CHANGES_REQUESTED, ACCEPTED), or a line of an order placed
     * since {@code ordersSince} and not cancelled.
     */
    public Set<String> inUse(Collection<String> skus, Instant ordersSince) {
        if (skus.isEmpty()) {
            return Set.of();
        }
        return new HashSet<>(jdbc.queryForList("""
                SELECT r.sku FROM ordering.cost_request r WHERE r.status = 'OPEN' AND r.sku IN (:skus)
                UNION
                SELECT l.sku FROM ordering.quote_line l JOIN ordering.quote q ON q.id = l.quote_id
                 WHERE l.sku IN (:skus) AND q.status::text IN ('DRAFT', 'SENT', 'CHANGES_REQUESTED', 'ACCEPTED')
                UNION
                SELECT l.sku FROM ordering.order_line l JOIN ordering.customer_order o ON o.id = l.order_id
                 WHERE l.sku IN (:skus) AND o.status::text <> 'CANCELLED' AND o.placed_at >= :since""",
                new MapSqlParameterSource("skus", List.copyOf(skus)).addValue("since", Timestamp.from(ordersSince)),
                String.class));
    }

    /**
     * The sheets entered after {@code floor} and up to {@code until} that no digest listed yet, in the order they were
     * saved (SOAT-CODE-5 F2): what a digest reads is what was committed, so a sheet entered before one digest and
     * committed after it has no row and is read by the next.
     */
    public List<Saved> notDigested(Instant floor, Instant until) {
        return jdbc.query("""
                SELECT s.id, s.sku, s.customer_id, s.origin, s.entered_at,
                       s.origin <> 'EXTENDED' AND EXISTS (
                           SELECT 1 FROM ordering.sku_cost_sheet p
                             JOIN ordering.sku_margin_override o ON o.cost_sheet_id = p.id
                            WHERE p.superseded_by_id = s.id) AS previous_override
                  FROM ordering.sku_cost_sheet s
                 WHERE s.entered_at > :from AND s.entered_at <= :until
                   AND NOT EXISTS (SELECT 1 FROM ordering.cost_sheet_digest_item i WHERE i.cost_sheet_id = s.id)
                 ORDER BY s.entered_at, s.id""",
                new MapSqlParameterSource("from", Timestamp.from(floor)).addValue("until", Timestamp.from(until)),
                (rs, n) -> new Saved(rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, UUID.class),
                        rs.getString(4), rs.getTimestamp(5).toInstant(), rs.getBoolean(6)));
    }

    /**
     * The start of the first digest's window: the oldest a digest looks, so the sheets saved before there was a digest
     * are never sent as news; empty before the first digest.
     */
    public Optional<Instant> firstDigestFrom() {
        return jdbc.query("SELECT min(covered_from) FROM ordering.cost_sheet_notice_run WHERE kind = 'DIGEST'",
                (rs, n) -> rs.getTimestamp(1)).stream().filter(java.util.Objects::nonNull).map(Timestamp::toInstant)
                .findFirst();
    }

    /** Records that the digest of {@code day} listed {@code sheetIds}: in the transaction that wrote its run row. */
    public void listed(LocalDate day, List<UUID> sheetIds) {
        if (sheetIds.isEmpty()) {
            return;
        }
        jdbc.batchUpdate("INSERT INTO ordering.cost_sheet_digest_item (cost_sheet_id, kind, day) "
                + "VALUES (:sheet, 'DIGEST', :day)", sheetIds.stream()
                .map(id -> new MapSqlParameterSource("sheet", id).addValue("day", day))
                .toArray(MapSqlParameterSource[]::new));
    }

    /** The end of the window of the latest run of {@code kind} before {@code day}; empty when it never ran. */
    public Optional<Instant> lastCoveredBefore(Kind kind, LocalDate day) {
        return jdbc.query("""
                SELECT covered_until FROM ordering.cost_sheet_notice_run
                 WHERE kind = :kind AND day < :day ORDER BY covered_until DESC LIMIT 1""",
                new MapSqlParameterSource("kind", kind.name()).addValue("day", day),
                (rs, n) -> rs.getTimestamp(1).toInstant()).stream().findFirst();
    }

    /**
     * Claims {@code kind}'s run of {@code day}: true when this call wrote the row, false when it ran already that day
     * (the row exists, or another transaction holding it commits first - the key waits for it).
     */
    public boolean claim(Kind kind, LocalDate day, Instant coveredFrom, Instant coveredUntil, int sheetCount,
                         Instant ranAt) {
        int written = jdbc.update("""
                INSERT INTO ordering.cost_sheet_notice_run (kind, day, covered_from, covered_until, sheet_count, ran_at)
                VALUES (:kind, :day, :from, :until, :count, :ranAt)
                ON CONFLICT (kind, day) DO NOTHING""", new MapSqlParameterSource(Map.of(
                "kind", kind.name(), "day", day, "until", Timestamp.from(coveredUntil), "count", sheetCount,
                "ranAt", Timestamp.from(ranAt)))
                .addValue("from", coveredFrom == null ? null : Timestamp.from(coveredFrom)));
        return written == 1;
    }

    /** Whether {@code kind} ran on {@code day}. */
    public boolean ran(Kind kind, LocalDate day) {
        Boolean found = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM ordering.cost_sheet_notice_run "
                + "WHERE kind = :kind AND day = :day)", new MapSqlParameterSource("kind", kind.name())
                .addValue("day", day), Boolean.class);
        return Boolean.TRUE.equals(found);
    }
}
