package com.stockflow.order.internal.repository;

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
 * sent with, the price reviews, the orders, and - for the plates the company bears - the plate sets and the production
 * orders that made them. Each call is ONE statement, whatever the page holds: the rows of a page, their lines, breaks,
 * reviews and approvals come back flat and are folded here; the total comes with them, so a page past the end still
 * knows it.
 *
 * <p>The statements share one text for "what the filter keeps" ({@link #kept}): the page, the export and the summary
 * read the same rows and lines, so the summary is the sum of the rows a page lists.</p>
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
    public Summary summary(Filter filter) {
        MapSqlParameterSource params = new MapSqlParameterSource();
        boolean orders = filter.basis() == Basis.ORDERS;
        String sql = kept(filter, params) + """
                , sold AS (SELECT t.* FROM tier t JOIN row_match r ON r.row_key = t.row_key WHERE t.applied),
                counted AS (SELECT s.* FROM shown s JOIN row_match r ON r.row_key = s.row_key)
                %s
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
                %s""".formatted(orders ? ", " + plate("row_match") : "", SUMS, SUMS, SUMS, SUMS,
                orders ? "UNION ALL SELECT 'PLATE', NULL, count(*), count(*), coalesce(sum(amount), 0), 0 FROM plate"
                        : "");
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

    /** Revenue and cost of the lines grouped: at the price sold, against the applied break's cost. */
    private static final String SUMS = "coalesce(sum(sold_price * sold_cartons * units_per_carton), 0) AS revenue, "
            + "coalesce(sum(unit_cost * sold_cartons * units_per_carton), 0) AS cost";

    // ---- the statements ---------------------------------------------------------------------------------------------

    /**
     * The CTEs every statement starts with: {@code tier} (every banded break of the lines kept, with whether it is the
     * one the line is sold at), {@code shown} (the breaks a row shows) and {@code row_match} (the rows kept, with the
     * moment the period reads).
     */
    private static String kept(Filter filter, MapSqlParameterSource params) {
        params.addValue("from", OffsetDateTime.ofInstant(filter.from().atStartOfDay(BusinessCalendar.ZONE)
                .toInstant(), ZoneOffset.UTC));
        params.addValue("to", OffsetDateTime.ofInstant(filter.to().plusDays(1).atStartOfDay(BusinessCalendar.ZONE)
                .toInstant(), ZoneOffset.UTC));
        StringBuilder quote = new StringBuilder();
        if (filter.salesUserId() != null) {
            quote.append(" AND q.sales_owner_id = :sales");
            params.addValue("sales", filter.salesUserId());
        }
        if (filter.customerId() != null) {
            quote.append(" AND q.customer_id = :customer");
            params.addValue("customer", filter.customerId());
        }
        String type = "";
        if (filter.printProductTypeId() != null) {
            type = " AND t.print_product_type_id = :type";
            params.addValue("type", filter.printProductTypeId());
        }
        StringBuilder having = new StringBuilder();
        if (filter.zone() != null) {
            having.append(" AND bool_or(price_zone = :zone)");
            params.addValue("zone", filter.zone().name());
        }
        if (filter.belowCostOnly()) {
            having.append(" AND bool_or(price_zone = 'BELOW_COST')");
        }
        String tiers = filter.basis() == Basis.QUOTES ? """
                WITH tier AS (
                    SELECT q.id AS row_key, q.sent_at AS row_at, q.id AS quote_id, q.quote_number, q.revision,
                           CAST(NULL AS timestamptz) AS source_at, q.customer_id, q.sales_owner_id,
                           l.id AS line_id, l.line_no, l.sku, l.line_role, l.cartons AS sold_cartons,
                           l.units_per_carton, t.unit_price AS sold_price,
                           %s,
                           row_number() OVER (PARTITION BY l.id ORDER BY (t.min_quantity <= l.cartons) DESC,
                               CASE WHEN t.min_quantity <= l.cartons THEN t.min_quantity END DESC NULLS LAST,
                               t.min_quantity) = 1 AS applied
                      FROM ordering.quote q
                      JOIN ordering.quote_line l ON l.quote_id = q.id
                      JOIN ordering.quote_price_tier t ON t.quote_line_id = l.id
                     WHERE q.status <> 'DRAFT' AND q.sent_at >= :from AND q.sent_at < :to
                       AND l.sku IS NOT NULL AND l.cartons IS NOT NULL AND t.band_snapshot_at IS NOT NULL
                       -- the band of the send; a draft cancelled while waiting for review keeps bands never sent
                       AND t.band_snapshot_at <= q.sent_at%s%s
                ),
                shown AS (SELECT * FROM tier)""".formatted(TIER_COLUMNS, quote, type) : """
                WITH deal_order AS (
                    SELECT q.converted_order_id AS order_id, q.converted_at AS row_at, q.customer_id, q.sales_owner_id
                      FROM ordering.quote q
                      JOIN ordering.customer_order o ON o.id = q.converted_order_id
                     WHERE q.kind = 'STANDARD' AND q.status = 'CONVERTED' AND o.status <> 'CANCELLED'
                       AND q.converted_at >= :from AND q.converted_at < :to%s
                ),
                deal_quote AS (
                    SELECT d.order_id, q.id AS quote_id, q.quote_number, q.revision, q.converted_at
                      FROM deal_order d
                      JOIN ordering.quote q ON q.converted_order_id = d.order_id AND q.status = 'CONVERTED'
                ),
                latest_quote AS (
                    SELECT DISTINCT ON (order_id) order_id, quote_id
                      FROM deal_quote ORDER BY order_id, converted_at DESC, quote_id DESC
                ),
                tier AS (
                    SELECT d.order_id AS row_key, d.row_at, dq.quote_id, dq.quote_number, dq.revision,
                           dq.converted_at AS source_at, d.customer_id, d.sales_owner_id,
                           l.id AS line_id, l.line_no, l.sku, l.line_role, l.accepted_cartons AS sold_cartons,
                           l.units_per_carton, l.accepted_unit_price AS sold_price,
                           %s,
                           row_number() OVER (PARTITION BY l.id ORDER BY (t.min_quantity <= l.accepted_cartons) DESC,
                               CASE WHEN t.min_quantity <= l.accepted_cartons THEN t.min_quantity END DESC NULLS LAST,
                               t.min_quantity) = 1 AS applied
                      FROM deal_order d
                      JOIN deal_quote dq ON dq.order_id = d.order_id
                      JOIN ordering.quote_line l ON l.quote_id = dq.quote_id
                      JOIN ordering.quote_price_tier t ON t.quote_line_id = l.id
                     WHERE l.sku IS NOT NULL AND l.accepted_cartons IS NOT NULL AND l.accepted_unit_price IS NOT NULL
                       AND l.line_role IS DISTINCT FROM 'KEEP' AND t.band_snapshot_at IS NOT NULL%s
                       -- still on the order: its latest converted quote carries the SKU (a removed one does not)
                       AND EXISTS (SELECT 1 FROM latest_quote lq
                                     JOIN ordering.quote_line ll ON ll.quote_id = lq.quote_id
                                    WHERE lq.order_id = d.order_id AND ll.sku = l.sku)
                       -- not priced again by a quote of the order converted later
                       AND NOT EXISTS (SELECT 1 FROM deal_quote later
                                         JOIN ordering.quote_line ll ON ll.quote_id = later.quote_id
                                        WHERE later.order_id = d.order_id AND ll.sku = l.sku
                                          AND ll.line_role IS DISTINCT FROM 'KEEP'
                                          AND (later.converted_at, later.quote_id) > (dq.converted_at, dq.quote_id))
                ),
                shown AS (SELECT * FROM tier WHERE applied)""".formatted(quote, TIER_COLUMNS, type);
        return tiers + """
                ,
                row_match AS (
                    SELECT row_key, max(row_at) AS row_at FROM shown GROUP BY row_key HAVING TRUE%s
                )""".formatted(having);
    }

    /** The band columns of a break. */
    private static final String TIER_COLUMNS = """
            t.min_quantity, t.unit_price, t.unit_cost, t.floor_unit_price, t.suggested_unit_price,
                           t.min_markup_percent, t.target_markup_percent, t.band_layer, t.print_product_type_id,
                           t.price_zone""";

    /**
     * What the company bore for plates, per order of {@code source} (a CTE of {@code row_key}s): the sets borne by the
     * company ({@code company_borne}: REMAKE_WORKSHOP, REMAKE_PRODUCER, or REMAKE_EXPIRED the company took) made by a
     * production order of that order - the MADE history row names it, and a set is made once - for a SKU of the order's
     * lines shown. A set not made yet cost nothing yet (its figure may still be corrected); once made its cost is frozen
     * ({@code tg_plate_set_transition}).
     */
    private static String plate(String source) {
        return """
                plate AS (
                    SELECT r.row_key, sum(ps.cost) AS amount
                      FROM %s r
                      JOIN ordering.production_order po ON po.sales_order_id = r.row_key
                      JOIN ordering.plate_set_change c ON c.production_order_id = po.id AND c.action = 'MADE'
                      JOIN ordering.plate_set ps ON ps.id = c.plate_set_id AND ps.company_borne
                     WHERE EXISTS (SELECT 1 FROM ordering.plate_set_sku k
                                     JOIN shown s ON s.row_key = r.row_key AND s.sku = k.sku
                                    WHERE k.plate_set_id = ps.id)
                     GROUP BY r.row_key
                )""".formatted(source);
    }

    /** The statement of a page or an export: the rows kept, then {@code limit}, each row's header, breaks and reviews. */
    private static String rowsStatement(Filter filter, MapSqlParameterSource params, String limit) {
        boolean orders = filter.basis() == Basis.ORDERS;
        String head = orders ? """
                head AS (
                    SELECT p.row_key, q.id AS head_quote_id, q.quote_number AS head_quote_number,
                           q.revision AS head_revision, q.status AS quote_status, q.kind AS quote_kind,
                           q.customer_id AS head_customer_id, q.sales_owner_id AS head_sales_owner_id, q.sent_at,
                           o.id AS order_id, o.order_number, o.status AS order_status, q.converted_at
                      FROM page_row p
                      JOIN ordering.customer_order o ON o.id = p.row_key
                      JOIN ordering.quote q ON q.converted_order_id = o.id AND q.kind = 'STANDARD'
                )""" : """
                head AS (
                    SELECT p.row_key, q.id AS head_quote_id, q.quote_number AS head_quote_number,
                           q.revision AS head_revision, q.status AS quote_status, q.kind AS quote_kind,
                           q.customer_id AS head_customer_id, q.sales_owner_id AS head_sales_owner_id, q.sent_at,
                           o.id AS order_id, o.order_number, o.status AS order_status, q.converted_at
                      FROM page_row p
                      JOIN ordering.quote q ON q.id = p.row_key
                      LEFT JOIN ordering.customer_order o ON o.id = q.converted_order_id
                )""";
        return kept(filter, params) + """
                ,
                page_row AS (
                    SELECT row_key, row_at FROM row_match ORDER BY row_at DESC, row_key DESC %s
                ),
                page_quote AS (
                    SELECT DISTINCT s.row_key, s.quote_id, s.revision
                      FROM shown s JOIN page_row p ON p.row_key = s.row_key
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
                ),
                %s%s
                SELECT m.total, p.row_key, p.row_at, h.*, s.quote_id, s.quote_number, s.revision, s.line_id,
                       s.line_no, s.sku, s.line_role, s.sold_cartons, s.units_per_carton, s.sold_price,
                       s.min_quantity, s.unit_price, s.unit_cost, s.floor_unit_price, s.suggested_unit_price,
                       s.min_markup_percent, s.target_markup_percent, s.band_layer, s.print_product_type_id,
                       s.price_zone, s.applied,
                       CASE WHEN s.price_zone IN ('BELOW_FLOOR', 'BELOW_COST') THEN a.decided_by END AS approved_by,
                       CASE WHEN s.price_zone IN ('BELOW_FLOOR', 'BELOW_COST') THEN a.decided_at END AS approved_at,
                       CASE WHEN s.price_zone IN ('BELOW_FLOOR', 'BELOW_COST') THEN a.reason END AS approval_reason,
                       rv.reviews, %s AS plate_cost
                  FROM (SELECT count(*) AS total FROM row_match) m
                  LEFT JOIN page_row p ON TRUE
                  LEFT JOIN head h ON h.row_key = p.row_key
                  LEFT JOIN shown s ON s.row_key = p.row_key
                  LEFT JOIN approval a ON a.quote_id = s.quote_id AND a.revision = s.revision
                  LEFT JOIN row_review rv ON rv.row_key = p.row_key
                  %s
                 ORDER BY p.row_at DESC, p.row_key DESC, s.source_at NULLS FIRST, s.quote_id, s.line_no,
                          s.min_quantity""".formatted(limit, head, orders ? ",\n" + plate("page_row") : "",
                orders ? "coalesce(pl.amount, 0)" : "CAST(NULL AS numeric)",
                orders ? "LEFT JOIN plate pl ON pl.row_key = p.row_key" : "");
    }

    // ---- folding the flat rows ------------------------------------------------------------------------------------------

    /** A row being folded: its header and its lines by id, in the statement's order. */
    private static final class RowBuilder {
        Row head;
        final Map<UUID, LineBuilder> lines = new LinkedHashMap<>();
        List<Review> reviews = List.of();
        BigDecimal plateCost;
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
                row.head = new Row(rowKey, instant(rs, "row_at"), rs.getObject("head_quote_id", UUID.class),
                        rs.getString("head_quote_number"), rs.getInt("head_revision"), rs.getString("quote_status"),
                        rs.getString("quote_kind"), rs.getObject("head_customer_id", UUID.class),
                        rs.getObject("head_sales_owner_id", UUID.class), instant(rs, "sent_at"),
                        rs.getObject("order_id", UUID.class), rs.getString("order_number"),
                        rs.getString("order_status"), instant(rs, "converted_at"), List.of(), List.of(), null);
                row.reviews = reviews(rs.getString("reviews"));
                BigDecimal plate = rs.getBigDecimal("plate_cost");
                row.plateCost = plate == null ? null : plate.setScale(0, RoundingMode.UNNECESSARY);
                rows.put(rowKey, row);
            }
            UUID lineId = rs.getObject("line_id", UUID.class);
            LineBuilder line = row.lines.get(lineId);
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
                row.lines.put(lineId, line);
            }
            boolean applied = rs.getBoolean("applied");
            UUID approvedBy = rs.getObject("approved_by", UUID.class);
            Tier tier = new Tier(rs.getInt("min_quantity"), dong(rs, "unit_price"), dong(rs, "unit_cost"),
                    dong(rs, "floor_unit_price"), dong(rs, "suggested_unit_price"),
                    rs.getBigDecimal("min_markup_percent"), rs.getBigDecimal("target_markup_percent"),
                    rs.getString("band_layer"), Zone.valueOf(rs.getString("price_zone")), applied,
                    approvedBy == null ? null : new Approval(approvedBy, instant(rs, "approved_at"),
                            rs.getString("approval_reason")));
            line.tiers.add(tier);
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
                        line.tiers));
            }
            Row h = row.head;
            folded.add(new Row(h.rowId(), h.rowAt(), h.quoteId(), h.quoteNumber(), h.revision(), h.quoteStatus(),
                    h.quoteKind(), h.customerId(), h.salesUserId(), h.sentAt(), h.orderId(), h.orderNumber(),
                    h.orderStatus(), h.convertedAt(), lines, row.reviews, row.plateCost));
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
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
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
