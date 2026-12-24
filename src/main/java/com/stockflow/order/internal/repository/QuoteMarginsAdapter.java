package com.stockflow.order.internal.repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.persistence.Pages;
import com.stockflow.order.api.QuoteMargins;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * {@link QuoteMargins} over the module's own schema: the quotes, their lines and price breaks with the band each was
 * sent with, the price reviews, the orders, and - for the plates the company bears - the plate sets, their MADE history
 * rows and the production orders named there. Each call is ONE statement, whatever the page holds: the rows of a page,
 * their lines, breaks, reviews and approvals come back flat and are folded here; the total comes with them, so a page
 * past the end still knows it.
 *
 * <p>Every statement starts from one text for "what the filter keeps" ({@link #kept}): the page, the export, the size
 * and the summary read the same rows and lines, so the summary is the sum of the rows a page lists.</p>
 */
@Component
class QuoteMarginsAdapter implements QuoteMargins {

    private static final TypeReference<List<Map<String, Object>>> REVIEWS = new TypeReference<>() {
    };

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper json;

    QuoteMarginsAdapter(NamedParameterJdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<Row> page(Filter filter, int page, int size) {
        Pages.of(page, size);
        MapSqlParameterSource params = new MapSqlParameterSource();
        String sql = rowsStatement(filter, params, "LIMIT :limit OFFSET :offset");
        params.addValue("limit", size).addValue("offset", (long) page * size);
        long[] total = {0};
        List<Row> rows = read(sql, params, total);
        return PageResponse.of(rows, page, size, total[0]);
    }

    @Override
    @Transactional(readOnly = true)
    public List<Row> all(Filter filter, int limit) {
        MapSqlParameterSource params = new MapSqlParameterSource();
        String sql = rowsStatement(filter, params, "LIMIT :limit");
        params.addValue("limit", Math.max(0, limit));
        return read(sql, params, new long[1]);
    }

    @Override
    @Transactional(readOnly = true)
    public Size size(Filter filter) {
        MapSqlParameterSource params = new MapSqlParameterSource();
        boolean orders = filter.basis() == Basis.ORDERS;
        String sql = kept(filter, params) + """
                SELECT (SELECT count(*) FROM row_match) AS row_count,
                       (SELECT count(*) FROM (SELECT DISTINCT s.row_key, s.line_id, s.sign FROM shown s
                                                JOIN row_match r ON r.row_key = s.row_key) x) AS line_count,
                       %s AS plate_count,
                       (SELECT count(*) FROM shown s JOIN row_match r ON r.row_key = s.row_key) AS tier_count
                """.formatted(orders ? "(SELECT count(*) FROM plate_row p JOIN row_match r ON r.row_key = p.row_key)"
                : "0");
        return jdbc.queryForObject(sql, params, (rs, i) -> new Size(rs.getLong("row_count"), rs.getLong("line_count"),
                rs.getLong("plate_count"), rs.getLong("tier_count")));
    }

    /** Revenue and cost of the lines grouped: at the price sold, against the applied break's cost, signed. */
    private static final String SUMS = "coalesce(sum(sign * sold_price * sold_cartons * units_per_carton), 0) AS revenue, "
            + "coalesce(sum(sign * unit_cost * sold_cartons * units_per_carton), 0) AS cost";

    @Override
    @Transactional(readOnly = true)
    public Summary summary(Filter filter) {
        MapSqlParameterSource params = new MapSqlParameterSource();
        boolean orders = filter.basis() == Basis.ORDERS;
        String sql = kept(filter, params) + """
                , sold AS (SELECT t.* FROM tier t JOIN row_match r ON r.row_key = t.row_key WHERE t.applied),
                counted AS (SELECT s.* FROM shown s JOIN row_match r ON r.row_key = s.row_key WHERE s.sign > 0)
                SELECT 'TOTAL' AS grp, CAST(NULL AS text) AS grp_key, count(*) AS lines,
                       count(DISTINCT row_key) AS row_count, %s
                  FROM sold
                UNION ALL
                SELECT 'ZONE', price_zone, count(*), count(DISTINCT row_key), %s FROM sold GROUP BY price_zone
                UNION ALL
                SELECT 'SALES', CAST(sales_owner_id AS text), count(*), count(DISTINCT row_key), %s
                  FROM sold GROUP BY sales_owner_id
                UNION ALL
                SELECT 'TYPE', CAST(print_product_type_id AS text), count(*), count(DISTINCT row_key), %s
                  FROM sold GROUP BY print_product_type_id
                UNION ALL
                SELECT 'TIER_ZONE', price_zone, count(*), count(DISTINCT row_key), 0, 0
                  FROM counted GROUP BY price_zone
                %s""".formatted(SUMS, SUMS, SUMS, SUMS, orders ? """
                UNION ALL
                SELECT 'PLATE', NULL, count(*), count(*), coalesce(sum(p.plate_cost), 0), 0
                  FROM plate_row p JOIN row_match r ON r.row_key = p.row_key""" : "");
        Figures[] total = {Figures.NONE};
        Map<Zone, Figures> byZone = new EnumMap<>(Zone.class);
        Map<Zone, Figures> tiersByZone = new EnumMap<>(Zone.class);
        Map<UUID, Figures> bySales = new LinkedHashMap<>();
        Map<UUID, Figures> byType = new LinkedHashMap<>();
        BigDecimal[] plate = {orders ? BigDecimal.ZERO : null};
        jdbc.query(sql, params, (ResultSet rs) -> {
            String group = rs.getString("grp");
            String key = rs.getString("grp_key");
            Figures figures = new Figures(rs.getLong("row_count"), rs.getLong("lines"), dong(rs, "revenue"),
                    dong(rs, "cost"));
            switch (group) {
                case "TOTAL" -> total[0] = figures;
                case "ZONE" -> byZone.put(Zone.valueOf(key), figures);
                case "TIER_ZONE" -> tiersByZone.put(Zone.valueOf(key), new Figures(figures.rows(), figures.lines(),
                        BigDecimal.ZERO, BigDecimal.ZERO));
                case "SALES" -> bySales.put(key == null ? null : UUID.fromString(key), figures);
                case "TYPE" -> byType.put(key == null ? null : UUID.fromString(key), figures);
                case "PLATE" -> plate[0] = figures.revenue();
                default -> throw new IllegalStateException("Unknown group " + group);
            }
        });
        return new Summary(total[0], byZone, tiersByZone, bySales, byType, plate[0]);
    }

    // ---- the statements ---------------------------------------------------------------------------------------------

    /**
     * The instants a period of Vietnam days runs between: the first day's 00:00 in Asia/Ho_Chi_Minh, inclusive, to the
     * day after the last day's 00:00, exclusive. A quote sent at 00:30 Vietnam time on the 1st is of the 1st.
     */
    static Instant[] bounds(LocalDate from, LocalDate to) {
        return new Instant[] {from.atStartOfDay(BusinessCalendar.ZONE).toInstant(),
                to.plusDays(1).atStartOfDay(BusinessCalendar.ZONE).toInstant()};
    }

    /**
     * The CTEs every statement starts with:
     * <ul>
     *   <li>{@code head} - the quotes whose event (send, or conversion) falls in the period;</li>
     *   <li>{@code own} - every banded break of their priced lines, with whether it is the one sold: the break its
     *   cartons fall in. That is the break charged ({@code Quote.accept} picks it by the SKU's cartons over every line,
     *   {@code V20270420002150}) because a quote holds a SKU on one line only (14 BR-22, {@code Quote},
     *   {@code uk_quote_line_customer_sku}); its band was read at those cartons, so the cost is the one charged against;</li>
     *   <li>{@code reversed} - for a supplement, the applied break of each line in force before it that it changes or
     *   removes ({@code sign} -1);</li>
     *   <li>{@code tier} = both, {@code shown} = the breaks a row shows;</li>
     *   <li>{@code plate_row} (orders basis) - the company-borne plate sets made in the period;</li>
     *   <li>{@code row_match} - the rows kept, with the moment each is dated by.</li>
     * </ul>
     */
    private static String kept(Filter filter, MapSqlParameterSource params) {
        boolean orders = filter.basis() == Basis.ORDERS;
        Instant[] bounds = bounds(filter.from(), filter.to());
        params.addValue("from", OffsetDateTime.ofInstant(bounds[0], ZoneOffset.UTC));
        params.addValue("to", OffsetDateTime.ofInstant(bounds[1], ZoneOffset.UTC));
        StringBuilder quote = new StringBuilder();
        StringBuilder plate = new StringBuilder();
        if (filter.salesUserId() != null) {
            quote.append(" AND q.sales_owner_id = :sales");
            plate.append(" AND sc.sales_owner_id = :sales");
            params.addValue("sales", filter.salesUserId());
        }
        if (filter.customerId() != null) {
            quote.append(" AND q.customer_id = :customer");
            plate.append(" AND o.customer_id = :customer");
            params.addValue("customer", filter.customerId());
        }
        String type = "";
        if (filter.printProductTypeId() != null) {
            type = " AND t.print_product_type_id = :type";
            plate.append(" ").append("""
                     AND EXISTS (SELECT 1 FROM ordering.plate_set_sku k
                                   JOIN ordering.quote tq ON tq.converted_order_id = o.id AND tq.status = 'CONVERTED'
                                   JOIN ordering.quote_line tl ON tl.quote_id = tq.id AND tl.sku = k.sku
                                   JOIN ordering.quote_price_tier tt ON tt.quote_line_id = tl.id
                                  WHERE k.plate_set_id = ps.id AND tt.print_product_type_id = :type)""");
            params.addValue("type", filter.printProductTypeId());
        }
        StringBuilder having = new StringBuilder();
        if (filter.zone() != null) {
            having.append(" AND bool_or(sign > 0 AND price_zone = :zone)");
            params.addValue("zone", filter.zone().name());
        }
        if (filter.belowCostOnly()) {
            // SOAT-CODE-14 M4: or a plate fee approved below the plates' cost - the revision's approved review says so
            // (below_cost, check_quote_price_review_below_cost)
            having.append(" ").append("""
                     AND (bool_or(sign > 0 AND price_zone = 'BELOW_COST')
                          OR EXISTS (SELECT 1 FROM ordering.quote_price_review r
                                      WHERE r.outcome = 'APPROVED' AND r.below_cost
                                        AND (r.quote_id, r.revision) IN (SELECT b.quote_id, b.revision FROM shown b
                                                                          WHERE b.row_key = shown.row_key
                                                                            AND b.sign > 0)))""");
        }
        if (filter.zone() != null || filter.belowCostOnly()) {
            plate.append(" AND FALSE");   // a plate row has no price, so no zone
        }
        String event = orders
                ? """
                  q.status = 'CONVERTED' AND q.converted_at >= :from AND q.converted_at < :to
                         AND EXISTS (SELECT 1 FROM ordering.customer_order o
                                      WHERE o.id = q.converted_order_id AND o.status <> 'CANCELLED')"""
                : "q.status <> 'DRAFT' AND q.sent_at >= :from AND q.sent_at < :to";
        String cartons = orders ? "l.accepted_cartons" : "l.cartons";
        String price = orders ? "l.accepted_unit_price" : "t.unit_price";
        String priced = orders ? " AND l.accepted_unit_price IS NOT NULL" : "";
        String sql = """
                WITH head AS (
                    SELECT q.id AS row_key, %s AS row_at, q.id AS quote_id, q.kind, q.sent_at, q.customer_id,
                           q.sales_owner_id, coalesce(q.converted_order_id, q.amends_order_id) AS order_id
                      FROM ordering.quote q
                     WHERE %s%s
                ),
                own AS (
                    SELECT h.row_key, h.row_at, q.id AS quote_id, q.quote_number, q.revision, h.customer_id,
                           h.sales_owner_id, l.id AS line_id, l.line_no, l.sku, l.line_role, 1 AS sign,
                           %s AS sold_cartons, l.units_per_carton, %s AS sold_price, %s,
                           row_number() OVER (PARTITION BY l.id ORDER BY (t.min_quantity <= %s) DESC,
                               CASE WHEN t.min_quantity <= %s THEN t.min_quantity END DESC NULLS LAST,
                               t.min_quantity) = 1 AS applied
                      FROM head h
                      JOIN ordering.quote q ON q.id = h.quote_id
                      JOIN ordering.quote_line l ON l.quote_id = h.quote_id
                      JOIN ordering.quote_price_tier t ON t.quote_line_id = l.id
                     WHERE l.sku IS NOT NULL AND %s IS NOT NULL%s AND l.line_role IS DISTINCT FROM 'KEEP'
                       -- the band of the send; a draft cancelled while waiting for review keeps bands never sent
                       AND t.band_snapshot_at IS NOT NULL AND t.band_snapshot_at <= h.sent_at%s
                ),
                before AS (
                    SELECT h.row_key, pq.id AS quote_id, pq.quote_number, pq.revision, pq.sent_at, pq.converted_at
                      FROM head h
                      JOIN ordering.quote pq ON pq.converted_order_id = h.order_id AND pq.status = 'CONVERTED'
                                            AND pq.id <> h.quote_id AND pq.converted_at < h.row_at
                     WHERE h.kind = 'SUPPLEMENT'
                ),
                last_before AS (
                    SELECT DISTINCT ON (row_key) row_key, quote_id
                      FROM before ORDER BY row_key, converted_at DESC, quote_id DESC
                ),
                prior AS (
                    SELECT DISTINCT ON (b.row_key, l.sku) b.row_key, b.quote_id, b.quote_number, b.revision, b.sent_at,
                           l.id AS line_id, l.line_no, l.sku, l.line_role, l.accepted_cartons, l.accepted_unit_price,
                           l.units_per_carton
                      FROM before b
                      JOIN ordering.quote_line l ON l.quote_id = b.quote_id
                     WHERE l.sku IS NOT NULL AND l.line_role IS DISTINCT FROM 'KEEP'
                       AND l.accepted_cartons IS NOT NULL AND l.accepted_unit_price IS NOT NULL
                       -- still on the order just before: the latest converted quote then carries the SKU
                       AND EXISTS (SELECT 1 FROM last_before lb
                                     JOIN ordering.quote_line ll ON ll.quote_id = lb.quote_id
                                    WHERE lb.row_key = b.row_key AND ll.sku = l.sku)
                     ORDER BY b.row_key, l.sku, b.converted_at DESC, b.quote_id DESC
                ),
                reversed AS (
                    SELECT p.row_key, h.row_at, p.quote_id, p.quote_number, p.revision, h.customer_id,
                           h.sales_owner_id, p.line_id, p.line_no, p.sku, p.line_role, -1 AS sign,
                           p.accepted_cartons AS sold_cartons, p.units_per_carton, p.accepted_unit_price AS sold_price,
                           %s, TRUE AS applied
                      FROM prior p
                      JOIN head h ON h.row_key = p.row_key
                      JOIN LATERAL (SELECT * FROM ordering.quote_price_tier bt
                                     WHERE bt.quote_line_id = p.line_id AND bt.band_snapshot_at IS NOT NULL
                                       AND bt.band_snapshot_at <= p.sent_at
                                     ORDER BY (bt.min_quantity <= p.accepted_cartons) DESC,
                                         CASE WHEN bt.min_quantity <= p.accepted_cartons THEN bt.min_quantity END
                                             DESC NULLS LAST,
                                         bt.min_quantity
                                     LIMIT 1) t ON TRUE
                     -- taken back when the supplement changes the SKU with a priced line, or no longer carries it;
                     -- a KEEP line keeps it
                     WHERE NOT EXISTS (SELECT 1 FROM ordering.quote_line hl
                                        WHERE hl.quote_id = h.quote_id AND hl.sku = p.sku
                                          AND NOT EXISTS (SELECT 1 FROM own o WHERE o.line_id = hl.id))%s
                ),
                tier AS (SELECT * FROM own UNION ALL SELECT * FROM reversed),
                shown AS (SELECT * FROM tier%s)%s,
                row_match AS (
                    SELECT row_key, max(row_at) AS row_at FROM shown GROUP BY row_key HAVING TRUE%s
                    %s
                )""".formatted(orders ? "q.converted_at" : "q.sent_at", event, quote,
                cartons, price, TIER_COLUMNS, cartons, cartons, cartons, priced, type,
                TIER_COLUMNS, type,
                orders ? " WHERE applied" : "",
                orders ? ",\n" + PLATE_ROW.formatted(plate, plate) : "",
                having,
                orders ? "UNION ALL SELECT row_key, row_at FROM plate_row" : "");
        return sql;
    }

    /** The band columns of a break, from {@code t}, in the order {@code own} and {@code reversed} share. */
    private static final String TIER_COLUMNS = """
            t.min_quantity, t.unit_price, t.unit_cost, t.floor_unit_price, t.suggested_unit_price,
                           t.min_markup_percent, t.target_markup_percent, t.band_layer, t.print_product_type_id,
                           t.price_zone""";

    /**
     * The plates the company bore in the period: each set {@code company_borne} (REMAKE_WORKSHOP, REMAKE_PRODUCER, or a
     * REMAKE_EXPIRED the company took) dated by its MADE history row - a set is made once, by the production order the
     * row names - for an order not cancelled. A set not made yet costs nothing yet (its figure may still be corrected);
     * once made its cost is frozen ({@code tg_plate_set_transition}). And (SOAT-CODE-15 P1/P3) each made set whose
     * carrier was cancelled with a fee short of it: what the fee did not cover ({@code borne_amount}), dated by the
     * cancellation ({@code borne_at}), on the cancelled order - never at its cost on the order that made it.
     *
     * <p>A borne set made while the plate price list had no price for it is left out until it has one, as the borne
     * report leaves it out: no cost is not a cost of 0. Once the price is saved it appears, dated by its making.</p>
     */
    private static final String PLATE_ROW = """
            plate_row AS (
                SELECT c.id AS row_key, c.changed_at AS row_at, ps.id AS plate_set_id, ps.cost AS plate_cost,
                       o.id AS order_id, o.customer_id, sc.sales_owner_id
                  FROM ordering.plate_set_change c
                  JOIN ordering.plate_set ps ON ps.id = c.plate_set_id AND ps.company_borne AND ps.borne_reason IS NULL
                                           AND ps.cost IS NOT NULL
                  JOIN ordering.production_order po ON po.id = c.production_order_id
                  JOIN ordering.customer_order o ON o.id = po.sales_order_id AND o.status <> 'CANCELLED'
                  LEFT JOIN ordering.sales_contract sc ON sc.order_id = o.id AND sc.status <> 'CANCELLED'
                 WHERE c.action = 'MADE' AND c.changed_at >= :from AND c.changed_at < :to%s
                UNION ALL
                SELECT ps.id, ps.borne_at, ps.id, ps.borne_amount, o.id, o.customer_id, sc.sales_owner_id
                  FROM ordering.plate_set ps
                  JOIN ordering.customer_order o ON o.id = ps.borne_after_order_id
                  LEFT JOIN LATERAL (SELECT x.sales_owner_id FROM ordering.sales_contract x WHERE x.order_id = o.id
                                      ORDER BY x.created_at DESC, x.id DESC LIMIT 1) sc ON TRUE
                 WHERE ps.borne_reason = 'CARRIER_CANCELLED_AFTER_MADE'
                   AND ps.borne_at >= :from AND ps.borne_at < :to%s
            )""";

    /** The statement of a page or an export: the rows kept, then {@code limit}, each row's header, breaks and reviews. */
    private static String rowsStatement(Filter filter, MapSqlParameterSource params, String limit) {
        boolean orders = filter.basis() == Basis.ORDERS;
        String plateHead = orders ? """
                UNION ALL
                SELECT p.row_key, 'PLATE', sq.id, sq.quote_number, sq.revision, sq.status, pr.customer_id,
                       pr.sales_owner_id, sq.sent_at, o.id, o.order_number, o.status, sq.converted_at,
                       pr.plate_set_id, pr.plate_cost
                  FROM page_row p
                  JOIN plate_row pr ON pr.row_key = p.row_key
                  JOIN ordering.customer_order o ON o.id = pr.order_id
                  LEFT JOIN ordering.quote sq ON sq.converted_order_id = o.id AND sq.kind = 'STANDARD'
                                             AND sq.status = 'CONVERTED'""" : "";
        return kept(filter, params) + """
                ,
                page_row AS (
                    SELECT row_key, row_at FROM row_match ORDER BY row_at DESC, row_key DESC %s
                ),
                row_head AS (
                    SELECT p.row_key, q.kind AS row_kind, q.id AS head_quote_id, q.quote_number AS head_quote_number,
                           q.revision AS head_revision, q.status AS quote_status, q.customer_id AS head_customer_id,
                           q.sales_owner_id AS head_sales_owner_id, q.sent_at, o.id AS order_id, o.order_number,
                           o.status AS order_status, q.converted_at, CAST(NULL AS uuid) AS plate_set_id,
                           CAST(NULL AS numeric) AS plate_cost
                      FROM page_row p
                      JOIN ordering.quote q ON q.id = p.row_key
                      LEFT JOIN ordering.customer_order o ON o.id = coalesce(q.converted_order_id, q.amends_order_id)
                    %s
                ),
                page_quote AS (
                    SELECT DISTINCT s.row_key, s.quote_id, s.revision
                      FROM shown s JOIN page_row p ON p.row_key = s.row_key
                     WHERE s.sign > 0
                ),
                row_review AS (
                    SELECT x.row_key,
                           jsonb_agg(jsonb_build_object('reviewId', r.id, 'quoteId', r.quote_id, 'outcome', r.outcome,
                                   'submittedBy', r.submitted_by, 'submittedAt', r.submitted_at,
                                   'decidedBy', r.decided_by, 'decidedAt', r.decided_at, 'belowCost', r.below_cost,
                                   'reason', r.reason) ORDER BY r.submitted_at, r.id) AS reviews
                      FROM page_quote x
                      JOIN ordering.quote_price_review r ON r.quote_id = x.quote_id AND r.revision = x.revision
                     GROUP BY x.row_key
                ),
                approval AS (
                    SELECT DISTINCT ON (r.quote_id, r.revision) r.quote_id, r.revision, r.decided_by, r.decided_at,
                           r.reason
                      FROM ordering.quote_price_review r
                      JOIN page_quote x ON x.quote_id = r.quote_id AND x.revision = r.revision
                     WHERE r.outcome = 'APPROVED'
                     ORDER BY r.quote_id, r.revision, r.decided_at DESC, r.id DESC
                )
                SELECT m.total, p.row_key, p.row_at, h.row_kind, h.head_quote_id, h.head_quote_number, h.head_revision,
                       h.quote_status, h.head_customer_id, h.head_sales_owner_id, h.sent_at, h.order_id,
                       h.order_number, h.order_status, h.converted_at, h.plate_set_id, h.plate_cost,
                       s.quote_id, s.quote_number, s.line_id, s.line_no, s.sku, s.line_role, s.sign, s.sold_cartons,
                       s.units_per_carton, s.sold_price, s.min_quantity, s.unit_price, s.unit_cost,
                       s.floor_unit_price, s.suggested_unit_price, s.min_markup_percent, s.target_markup_percent,
                       s.band_layer, s.print_product_type_id, s.price_zone, s.applied,
                       CASE WHEN s.sign > 0 AND s.price_zone IN ('BELOW_FLOOR', 'BELOW_COST') THEN a.decided_by END
                           AS approved_by,
                       CASE WHEN s.sign > 0 AND s.price_zone IN ('BELOW_FLOOR', 'BELOW_COST') THEN a.decided_at END
                           AS approved_at,
                       CASE WHEN s.sign > 0 AND s.price_zone IN ('BELOW_FLOOR', 'BELOW_COST') THEN a.reason END
                           AS approval_reason,
                       rv.reviews
                  FROM (SELECT count(*) AS total FROM row_match) m
                  LEFT JOIN page_row p ON TRUE
                  LEFT JOIN row_head h ON h.row_key = p.row_key
                  LEFT JOIN shown s ON s.row_key = p.row_key
                  LEFT JOIN approval a ON a.quote_id = s.quote_id AND a.revision = s.revision
                  LEFT JOIN row_review rv ON rv.row_key = p.row_key
                 ORDER BY p.row_at DESC, p.row_key DESC, s.sign DESC, s.quote_id, s.line_no, s.min_quantity
                """.formatted(limit, plateHead);
    }

    // ---- folding the flat rows ------------------------------------------------------------------------------------------

    /** A row being folded: its header and its lines, in the statement's order. */
    private static final class RowBuilder {
        Row head;
        final Map<String, LineBuilder> lines = new LinkedHashMap<>();
        List<Review> reviews = List.of();
    }

    private static final class LineBuilder {
        UUID quoteId;
        String quoteNumber;
        int lineNo;
        String sku;
        String role;
        UUID typeId;
        int cartons;
        int unitsPerCarton;
        boolean reversal;
        BigDecimal soldPrice;
        final List<Tier> tiers = new ArrayList<>();
    }

    private List<Row> read(String sql, MapSqlParameterSource params, long[] total) {
        Map<UUID, RowBuilder> rows = new LinkedHashMap<>();
        jdbc.query(sql, params, (ResultSet rs) -> {
            total[0] = rs.getLong("total");
            UUID rowKey = rs.getObject("row_key", UUID.class);
            if (rowKey == null) {
                return;   // the one row of an empty page: the total only
            }
            RowBuilder row = rows.get(rowKey);
            if (row == null) {
                row = new RowBuilder();
                BigDecimal plate = rs.getBigDecimal("plate_cost");
                row.head = new Row(rowKey, RowKind.valueOf(rs.getString("row_kind")), instant(rs, "row_at"),
                        rs.getObject("head_quote_id", UUID.class), rs.getString("head_quote_number"),
                        rs.getObject("head_revision", Integer.class), rs.getString("quote_status"),
                        rs.getObject("head_customer_id", UUID.class), rs.getObject("head_sales_owner_id", UUID.class),
                        instant(rs, "sent_at"), rs.getObject("order_id", UUID.class), rs.getString("order_number"),
                        rs.getString("order_status"), instant(rs, "converted_at"), List.of(), List.of(),
                        rs.getObject("plate_set_id", UUID.class),
                        plate == null ? null : plate.setScale(0, RoundingMode.UNNECESSARY));
                row.reviews = reviews(rs.getString("reviews"));
                rows.put(rowKey, row);
            }
            UUID lineId = rs.getObject("line_id", UUID.class);
            if (lineId == null) {
                return;   // a plate row: no goods line
            }
            int sign = rs.getInt("sign");
            LineBuilder line = row.lines.get(lineId + ":" + sign);
            if (line == null) {
                line = new LineBuilder();
                line.quoteId = rs.getObject("quote_id", UUID.class);
                line.quoteNumber = rs.getString("quote_number");
                line.lineNo = rs.getInt("line_no");
                line.sku = rs.getString("sku");
                line.role = rs.getString("line_role");
                line.typeId = rs.getObject("print_product_type_id", UUID.class);
                line.cartons = rs.getInt("sold_cartons");
                line.unitsPerCarton = rs.getInt("units_per_carton");
                line.reversal = sign < 0;
                row.lines.put(lineId + ":" + sign, line);
            }
            boolean applied = rs.getBoolean("applied");
            UUID approvedBy = rs.getObject("approved_by", UUID.class);
            line.tiers.add(new Tier(rs.getInt("min_quantity"), dong(rs, "unit_price"), dong(rs, "unit_cost"),
                    dong(rs, "floor_unit_price"), dong(rs, "suggested_unit_price"),
                    rs.getBigDecimal("min_markup_percent"), rs.getBigDecimal("target_markup_percent"),
                    rs.getString("band_layer"), Zone.valueOf(rs.getString("price_zone")), applied,
                    approvedBy == null ? null : new Approval(approvedBy, instant(rs, "approved_at"),
                            rs.getString("approval_reason"))));
            if (applied) {
                line.soldPrice = dong(rs, "sold_price");
            }
        });
        List<Row> folded = new ArrayList<>(rows.size());
        for (RowBuilder row : rows.values()) {
            List<Line> lines = new ArrayList<>(row.lines.size());
            for (LineBuilder line : row.lines.values()) {
                Tier sold = line.tiers.stream().filter(Tier::applied).findFirst().orElseThrow(() ->
                        new IllegalStateException("Line " + line.lineNo + " of " + line.quoteNumber + " has no break "
                                + "it is sold at"));
                lines.add(new Line(line.quoteId, line.quoteNumber, line.lineNo, line.sku, line.role, line.typeId,
                        line.cartons, line.unitsPerCarton, line.soldPrice, sold.unitCost(), sold.zone(),
                        line.reversal, line.tiers));
            }
            Row h = row.head;
            folded.add(new Row(h.rowId(), h.kind(), h.rowAt(), h.quoteId(), h.quoteNumber(), h.revision(),
                    h.quoteStatus(), h.customerId(), h.salesUserId(), h.sentAt(), h.orderId(), h.orderNumber(),
                    h.orderStatus(), h.convertedAt(), lines, row.reviews, h.plateSetId(),
                    h.plateCostBorneByCompany()));
        }
        return folded;
    }

    private List<Review> reviews(String text) {
        if (text == null) {
            return List.of();
        }
        try {
            List<Map<String, Object>> parsed = json.readValue(text, REVIEWS);
            List<Review> reviews = new ArrayList<>(parsed.size());
            for (Map<String, Object> r : parsed) {
                reviews.add(new Review(uuid(r.get("reviewId")), uuid(r.get("quoteId")), (String) r.get("outcome"),
                        uuid(r.get("submittedBy")), moment(r.get("submittedAt")), uuid(r.get("decidedBy")),
                        moment(r.get("decidedAt")), Boolean.TRUE.equals(r.get("belowCost")),
                        (String) r.get("reason")));
            }
            return reviews;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("The price reviews could not be read", e);
        }
    }

    private static UUID uuid(Object value) {
        return value == null ? null : UUID.fromString(value.toString());
    }

    private static Instant moment(Object value) {
        return value == null ? null : OffsetDateTime.parse(value.toString()).toInstant();
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime at = rs.getObject(column, OffsetDateTime.class);
        return at == null ? null : at.toInstant();
    }

    /** Whole dong: prices and costs are ({@code ck_quote_price_tier_price}, {@code _unit_cost}), and so their sums. */
    private static BigDecimal dong(ResultSet rs, String column) throws SQLException {
        BigDecimal value = rs.getBigDecimal(column);
        return value == null ? null : value.setScale(0, RoundingMode.UNNECESSARY);
    }
}
