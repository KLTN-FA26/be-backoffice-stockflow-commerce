package com.stockflow.order.internal.repository;

import com.stockflow.order.internal.domain.PlateLimits;
import com.stockflow.order.internal.domain.PlateSet;
import com.stockflow.order.internal.domain.PlateUsage;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.UUID;

/**
 * What the plate sets read in SQL, inside {@code ordering} (KE-HOACH 3.11.3; THIET-KE c.12): their SKUs, what each
 * printed (the production orders not cancelled that went into production with a line of the set, or of a set built
 * on it ({@code base_set_id}) - that run printed with this set's other plates too), and the page of a filtered list, where EXPIRED is
 * worked out in the same statement from the methods' limits the caller passes (read from {@code product :: api}: no
 * cross-schema join). One statement per kind of fact, whatever the number of sets.
 *
 * <p>Plain JDBC: a caller that changed entities flushes first.</p>
 */
@Repository
public class PlateUsageQuery {

    /** A SKU printing with a set. */
    public record SkuRef(UUID customerSkuId, String sku) {
    }

    /** A production order that printed (or is to print) with a set. */
    public record UseRow(UUID productionOrderId, String code, String status, Instant productionStartedAt, String sku,
                         UUID plateSetId, long unitsPrinted) {
    }

    /**
     * The list's filters; null: none. {@code status}: NOT_MADE, IN_USE (in use and not expired), EXPIRED or RETIRED.
     * {@code customerSkus}: the SKUs of the customer asked for, read by the caller from {@code product :: api} (an
     * empty list matches nothing).
     */
    public record Filter(UUID holderWorkshopId, String status, Integer expiringWithinDays, String sku,
                         Collection<String> customerSkus) {
    }

    /** A production order line and the set it prints with, as stored. */
    public record LineRef(UUID lineId, String sku, UUID plateSetId) {
    }

    /** A line of a production order not yet in production (nor cancelled or closed), and that order's workshop. */
    public record OpenLine(UUID lineId, String sku, UUID workshopId) {
    }

    /** A page of set ids, in the list's order, and how many match. */
    public record Page(List<UUID> ids, long total) {
    }

    /**
     * The usage of every set: a set nothing printed with reads {@link PlateUsage#NONE}. A PARTIAL set's run counts for
     * its base only from the day the base was made: a PARTIAL set that adopted a remade base (owner decision D3) printed
     * its earlier runs with the plates retired, not with the remake.
     */
    private static final String USAGE = """
            SELECT s.id,
                   max((o.production_started_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date) AS last_used,
                   coalesce(sum(l.received_cartons::bigint * l.units_per_carton), 0) AS units
              FROM ordering.plate_set s
              JOIN ordering.plate_set t ON t.id = s.id OR t.base_set_id = s.id
              JOIN ordering.production_order_line l ON l.plate_set_id = t.id
              JOIN ordering.production_order o ON o.id = l.production_order_id
             WHERE o.production_started_at IS NOT NULL AND o.status <> 'CANCELLED'
               AND (t.id = s.id OR (o.production_started_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date >= s.made_on)
            """;

    private final JdbcTemplate jdbc;

    public PlateUsageQuery(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * The sets of {@code methodCode} a saved price may concern: live, and either with no cost and plates to pay for, or
     * priced from the list and paid by nobody yet. The SQL twin of {@code PlateSet.waitsForPrice} and
     * {@code PlateSet.followsPriceList}, which judge each set again once it is locked.
     */
    public List<UUID> takingListPrice(String methodCode) {
        return jdbc.queryForList("""
                SELECT s.id FROM ordering.plate_set s
                 WHERE s.method_code = ? AND s.status <> 'RETIRED'
                   AND ((s.cost IS NULL AND s.plate_count > 0)
                        OR (s.unit_price IS NOT NULL
                            AND ((s.status = 'NOT_MADE' AND s.fee_state = 'OWED')
                                 OR (s.plate_reuse = 'PER_RUN' AND s.status = 'IN_USE' AND s.fee_state = 'NONE'))))
                 ORDER BY s.id""", UUID.class, methodCode);
    }

    /** How many plates each of {@code setIds} makes; an unknown id is absent. */
    public Map<UUID, Integer> plateCounts(Collection<UUID> setIds) {
        Map<UUID, Integer> counts = new HashMap<>();
        if (!setIds.isEmpty()) {
            jdbc.query("SELECT id, plate_count FROM ordering.plate_set WHERE id = ANY (?)", rs -> {
                counts.put(rs.getObject(1, UUID.class), rs.getInt(2));
            }, (Object) setIds.toArray(UUID[]::new));
        }
        return counts;
    }

    /** How many live sets of each method wait for a price ({@code PlateSet.waitsForPrice}); a method with none is absent. */
    public Map<String, Integer> waitingForPrice() {
        Map<String, Integer> waiting = new HashMap<>();
        jdbc.query("""
                SELECT s.method_code, count(*) FROM ordering.plate_set s
                 WHERE s.status <> 'RETIRED' AND s.cost IS NULL AND s.plate_count > 0
                 GROUP BY s.method_code""", rs -> {
            waiting.put(rs.getString(1), rs.getInt(2));
        });
        return waiting;
    }

    /** Writes that SKU {@code customerSkuId} prints with set {@code setId}; the set's row must be flushed first. */
    public void addSku(UUID setId, UUID customerSkuId, String sku) {
        jdbc.update("INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku) VALUES (?, ?, ?)",
                setId, customerSkuId, sku);
    }

    /**
     * The lines of production orders not yet in production (nor cancelled or closed) that print {@code skus} with set
     * {@code from} print with set {@code to} from now on: a remake takes the old set's place (KE-HOACH 3.11.6).
     */
    public int repoint(UUID from, UUID to, Collection<String> skus) {
        return jdbc.update("""
                UPDATE ordering.production_order_line l SET plate_set_id = ?
                  FROM ordering.production_order o
                 WHERE o.id = l.production_order_id AND l.plate_set_id = ? AND l.sku = ANY (?)
                   AND o.production_started_at IS NULL AND o.status NOT IN ('CANCELLED', 'CLOSED')
                """, to, from, skus.toArray(String[]::new));
    }

    /** The lines of production order {@code productionOrderId}, in id order, with the sets they print with now. */
    public List<LineRef> linesOf(UUID productionOrderId) {
        return jdbc.query("SELECT id, sku, plate_set_id FROM ordering.production_order_line WHERE production_order_id = ? "
                        + "ORDER BY id", (rs, i) -> new LineRef(rs.getObject(1, UUID.class), rs.getString(2),
                rs.getObject(3, UUID.class)), productionOrderId);
    }

    /** Line {@code lineId} prints with set {@code setId} from now on (only before its order goes into production). */
    public void pointLine(UUID lineId, UUID setId) {
        jdbc.update("UPDATE ordering.production_order_line SET plate_set_id = ? WHERE id = ? AND plate_set_id <> ?",
                setId, lineId, setId);
    }

    /** The lines printing with set {@code setId} whose production order has not gone into production, in id order. */
    public List<OpenLine> openLinesOf(UUID setId) {
        return jdbc.query("""
                SELECT l.id, l.sku, o.workshop_id
                  FROM ordering.production_order_line l
                  JOIN ordering.production_order o ON o.id = l.production_order_id
                 WHERE l.plate_set_id = ? AND o.production_started_at IS NULL
                   AND o.status NOT IN ('CANCELLED', 'CLOSED')
                 ORDER BY l.id""", (rs, i) -> new OpenLine(rs.getObject(1, UUID.class), rs.getString(2),
                rs.getObject(3, UUID.class)), setId);
    }

    /**
     * The base of each set built on one among {@code setIds}, and of each base down the chain
     * ({@code ordering.plate_set_printing}; SOAT-CODE-9 #2: a set made from a PARTIAL set prints on the same base), by
     * the id of the set built on it.
     */
    public Map<UUID, UUID> basesOf(Collection<UUID> setIds) {
        Map<UUID, UUID> found = new HashMap<>();
        if (setIds.isEmpty()) {
            return found;
        }
        jdbc.query("""
                WITH RECURSIVE chain AS (
                    SELECT s.id, s.base_set_id, 0 AS depth FROM ordering.plate_set s WHERE s.id = ANY (?)
                    UNION
                    SELECT b.id, b.base_set_id, c.depth + 1 FROM chain c JOIN ordering.plate_set b ON b.id = c.base_set_id
                     WHERE c.depth < 20)
                SELECT DISTINCT id, base_set_id FROM chain WHERE base_set_id IS NOT NULL""",
                rs -> {
                    found.put(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class));
                }, (Object) setIds.toArray(UUID[]::new));
        return found;
    }

    /**
     * Every live set built on one of {@code setIds}, directly or through another (a revision of a revision), with each
     * of {@code setIds} itself: what a set is still needed for and what its SKU's retirement locks (SOAT-CODE-9 #4).
     */
    public Set<UUID> builtOn(Collection<UUID> setIds) {
        Set<UUID> found = new HashSet<>(setIds);
        if (setIds.isEmpty()) {
            return found;
        }
        jdbc.query("""
                WITH RECURSIVE built AS (
                    SELECT s.id, 0 AS depth FROM ordering.plate_set s WHERE s.id = ANY (?)
                    UNION
                    SELECT p.id, b.depth + 1 FROM built b
                      JOIN ordering.plate_set p ON p.base_set_id = b.id AND p.status <> 'RETIRED'
                     WHERE b.depth < 20)
                SELECT DISTINCT id FROM built""",
                rs -> {
                    found.add(rs.getObject(1, UUID.class));
                }, (Object) setIds.toArray(UUID[]::new));
        return found;
    }

    /**
     * The workshops with a production order in production, its goods not all received, that prints with plates of each of
     * {@code setIds} - the set's own or its bases' ({@code ordering.plate_set_printing}). A set made for every run is
     * nobody else's; a set printed nowhere now is absent.
     */
    public Map<UUID, Set<UUID>> printingAt(Collection<UUID> setIds) {
        Map<UUID, Set<UUID>> found = new HashMap<>();
        if (setIds.isEmpty()) {
            return found;
        }
        jdbc.query("""
                WITH asked AS (
                    SELECT s.id, p.id AS plates FROM ordering.plate_set s
                     CROSS JOIN LATERAL ordering.plate_set_printing(s.id) p
                     WHERE s.id = ANY (?) AND s.plate_reuse <> 'PER_RUN'),
                running AS (
                    SELECT DISTINCT o.workshop_id, p.id AS plates
                      FROM ordering.production_order o
                      JOIN ordering.production_order_line l ON l.production_order_id = o.id
                     CROSS JOIN LATERAL ordering.plate_set_printing(l.plate_set_id) p
                     WHERE o.status IN ('IN_PRODUCTION', 'PARTIALLY_RECEIVED'))
                SELECT DISTINCT a.id, r.workshop_id FROM asked a JOIN running r ON r.plates = a.plates""",
                rs -> {
                    found.computeIfAbsent(rs.getObject(1, UUID.class), id -> new HashSet<>())
                            .add(rs.getObject(2, UUID.class));
                }, (Object) setIds.toArray(UUID[]::new));
        return found;
    }

    /** The quote or order a company-borne remake of expired plates is borne for (SOAT-CODE-12 F3). */
    public record BorneFor(UUID quoteId, UUID orderId) {
        public static final BorneFor NONE = new BorneFor(null, null);
    }

    /** What each of {@code setIds} is borne for, when it names a quote or an order. */
    public Map<UUID, BorneFor> borneFor(Collection<UUID> setIds) {
        Map<UUID, BorneFor> found = new HashMap<>();
        if (setIds.isEmpty()) {
            return found;
        }
        jdbc.query("""
                SELECT id, borne_for_quote_id, borne_for_order_id FROM ordering.plate_set
                 WHERE id = ANY (?) AND (borne_for_quote_id IS NOT NULL OR borne_for_order_id IS NOT NULL)""",
                rs -> {
                    found.put(rs.getObject(1, UUID.class), new BorneFor(rs.getObject(2, UUID.class),
                            rs.getObject(3, UUID.class)));
                }, (Object) setIds.toArray(UUID[]::new));
        return found;
    }

    /**
     * SOAT-LUONG-A A2, SOAT-CODE-12 F3, SOAT-CODE-14 U3 (LUONG-NGHIEP-VU 4.3, row "Khuôn hết hạn sau khi báo giá đã
     * gửi, hoặc sau khi khách chấp nhận"): the facts {@link PlateSet.ExpiryClaim} judges, for quote {@code quoteId} or
     * order {@code orderId} (exactly one non-null) standing on expired set {@code setId}. The SQL twin of the judgment is
     * {@code ordering.plate_set_expiry_standing}, read by {@code tg_plate_set_expired_borne}; "a batch to produce" is
     * {@code ordering.order_has_batch_printing} for both: a batch left to produce that prints with the set (SOAT-CODE-15
     * P4).
     */
    public PlateSet.ExpiryClaim expiryClaim(UUID setId, UUID quoteId, UUID orderId) {
        String printing = """
                WITH printing AS (
                    SELECT p.sku FROM ordering.plate_set_sku p WHERE p.plate_set_id = ?
                    UNION
                    SELECT p.sku FROM ordering.plate_set b JOIN ordering.plate_set_sku p ON p.plate_set_id = b.id
                     WHERE b.base_set_id = ? AND b.status <> 'RETIRED')
                """;
        LocalDate keepUntil = jdbc.queryForObject("SELECT ordering.plate_set_keep_until(?)", LocalDate.class, setId);
        List<PlateSet.ExpiryClaim> found = quoteId != null
                ? jdbc.query(printing + """
                SELECT (q.sent_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date, q.status IN ('SENT', 'ACCEPTED'),
                       EXISTS (SELECT 1 FROM ordering.quote_line l JOIN printing p ON p.sku = l.sku
                                WHERE l.quote_id = q.id), TRUE
                  FROM ordering.quote q WHERE q.id = ?""", (rs, i) -> claim(keepUntil, rs), setId, setId, quoteId)
                : jdbc.query(printing + """
                SELECT coalesce((SELECT min((q.sent_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date) FROM ordering.quote q
                                  WHERE q.converted_order_id = o.id AND q.sent_at IS NOT NULL),
                                (o.created_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date),
                       o.status NOT IN ('DELIVERED', 'RETURNED', 'REFUNDED', 'PARTIALLY_REFUNDED', 'COMPLETED',
                                        'CANCELLED', 'CLOSED'),
                       EXISTS (SELECT 1 FROM ordering.order_line l JOIN printing p ON p.sku = l.sku
                                WHERE l.order_id = o.id),
                       ordering.order_has_batch_printing(o.id, ?)
                  FROM ordering.customer_order o WHERE o.id = ?""", (rs, i) -> claim(keepUntil, rs), setId, setId,
                        setId, orderId);
        return found.isEmpty() ? new PlateSet.ExpiryClaim(keepUntil, null, false, false, false) : found.getFirst();
    }

    private static PlateSet.ExpiryClaim claim(LocalDate keepUntil, java.sql.ResultSet rs) throws java.sql.SQLException {
        return new PlateSet.ExpiryClaim(keepUntil, rs.getObject(1, LocalDate.class), rs.getBoolean(2),
                rs.getBoolean(3), rs.getBoolean(4));
    }

    /** The customer order production order {@code productionOrderId} produces for, with its number; empty if none. */
    public java.util.Optional<OrderNeedingSet> orderOfProductionOrder(UUID productionOrderId) {
        return jdbc.query("""
                SELECT o.id, o.order_number FROM ordering.production_order p
                  JOIN ordering.customer_order o ON o.id = p.sales_order_id
                 WHERE p.id = ?""", (rs, i) -> new OrderNeedingSet(rs.getObject(1, UUID.class), rs.getString(2)),
                productionOrderId).stream().findFirst();
    }

    /**
     * The live orders other than {@code orderId} that print with set {@code setId} - an order line of one of its SKUs,
     * or of a live set built on it - and do not carry its fee: whom the release of an order's plate fee concerns
     * (SOAT-CODE-8 #1), with their numbers.
     */
    public List<OrderNeedingSet> ordersNeeding(UUID setId, UUID orderId) {
        return jdbc.query("""
                WITH RECURSIVE built AS (
                    SELECT ?::uuid AS id, 0 AS depth
                    UNION
                    SELECT p.id, b.depth + 1 FROM built b
                      JOIN ordering.plate_set p ON p.base_set_id = b.id AND p.status <> 'RETIRED'
                     WHERE b.depth < 20)
                SELECT DISTINCT o.id, o.order_number
                  FROM built b JOIN ordering.plate_set_sku p ON p.plate_set_id = b.id
                  JOIN ordering.order_line l ON l.sku = p.sku
                  JOIN ordering.customer_order o ON o.id = l.order_id
                 WHERE o.id IS DISTINCT FROM ?::uuid AND o.status NOT IN ('DELIVERED', 'RETURNED', 'REFUNDED', 'PARTIALLY_REFUNDED',
                                                      'COMPLETED', 'CANCELLED', 'CLOSED')
                 ORDER BY o.order_number""",
                (rs, i) -> new OrderNeedingSet(rs.getObject(1, UUID.class), rs.getString(2)), setId, orderId);
    }

    /**
     * The SKUs order {@code orderId} prints: those of its lines and of its plate fee lines - the SKUs of
     * {@code ordering.plate_set_printed_by_order}.
     */
    public Set<String> skusOfOrder(UUID orderId) {
        return new HashSet<>(jdbc.queryForList("""
                SELECT l.sku FROM ordering.order_line l WHERE l.order_id = ?
                UNION
                SELECT f.sku FROM ordering.order_fee_line f WHERE f.order_id = ? AND f.kind = 'PLATE_FEE'""",
                String.class, orderId, orderId));
    }

    /** A plate set made whose making the company bears, whole or in part ({@code order :: api PlateCostsBorne}). */
    public record BorneRow(UUID plateSetId, LocalDate datedOn, String kind, java.math.BigDecimal amount, UUID orderId) {
    }

    /**
     * The kept sets made from {@code from} to {@code to} whose making the company bears, read from the set's stored fee
     * state (QUYET-DINH-16-12 C5; SOAT-CODE-12 F9): the company's own (BORNE: COMPANY_BORNE); the customer's that no
     * order carries (OWED: NO_ORDER_CARRIES - counted until an order carries it, and gone from the report then); a full
     * set replacing a PARTIAL set whose fee an order carries (FULL_SET_EXCESS): that order paid what the PARTIAL set
     * cost, the company bears the rest - whether the full set took the order over (the customer's cause, CARRIED by the
     * same order) or is the company's own (REMAKE_WORKSHOP: the fee stays on the replaced set, ck_plate_set_fee_order) -
     * and nothing when the full set cost no more; a set whose carrier was cancelled after it was made with nothing kept
     * of its money (BORNE with {@code borne_reason}: CARRIER_CANCELLED_AFTER_MADE, that order named; SOAT-CODE-14 M3) -
     * for what its cancellation fee did not cover ({@code borne_amount}), dated by the cancellation ({@code borne_at},
     * SOAT-CODE-15 P1/P3); every other kind is dated by the making. A carried making (CARRIED) or one owing nothing (NONE: made for every
     * run, or before the rule) is never counted. A set with no cost entered bears nothing yet (C3, MAJOR #4).
     */
    public List<BorneRow> borne(LocalDate from, LocalDate to) {
        return jdbc.query("""
                WITH dated AS (
                    SELECT s.id, CASE WHEN s.borne_reason IS NOT NULL
                                      THEN (s.borne_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date ELSE s.made_on END AS on_day,
                           CASE WHEN s.borne_reason IS NOT NULL THEN s.borne_reason
                                WHEN p.id IS NOT NULL THEN 'FULL_SET_EXCESS'
                                WHEN s.fee_state = 'BORNE' THEN 'COMPANY_BORNE'
                                ELSE 'NO_ORDER_CARRIES' END AS kind,
                           CASE WHEN s.borne_reason IS NOT NULL THEN s.borne_amount
                                WHEN p.id IS NOT NULL THEN s.cost - p.cost ELSE s.cost END AS amount,
                           CASE WHEN s.borne_reason IS NOT NULL THEN s.borne_after_order_id ELSE p.fee_order_id END
                               AS order_id
                      FROM ordering.plate_set s
                      LEFT JOIN ordering.plate_set p ON p.id = s.based_on_set_id AND p.base_set_id IS NOT NULL
                           AND p.retired_kind = 'REPLACED' AND s.base_set_id IS NULL AND p.fee_state = 'CARRIED'
                           AND p.cost IS NOT NULL
                           AND (s.fee_state = 'BORNE' OR s.fee_order_id = p.fee_order_id)
                     WHERE s.plate_reuse = 'REUSABLE' AND s.status <> 'NOT_MADE' AND s.cost IS NOT NULL
                       AND CASE WHEN s.borne_reason IS NOT NULL THEN TRUE
                                WHEN p.id IS NOT NULL THEN s.cost > p.cost
                                ELSE s.fee_state IN ('BORNE', 'OWED') END)
                SELECT id, on_day, kind, amount, order_id FROM dated
                 WHERE on_day BETWEEN ? AND ?
                 ORDER BY on_day, id""",
                (rs, i) -> new BorneRow(rs.getObject(1, UUID.class), rs.getObject(2, LocalDate.class),
                        rs.getString(3), rs.getBigDecimal(4), rs.getObject(5, UUID.class)),
                Date.valueOf(from), Date.valueOf(to));
    }

    /**
     * Those of {@code skus} an open order still prints: a customer order not finished, or a production order not yet
     * in production (the orders of {@code ordering.plate_set_still_needed}).
     */
    public Set<String> skusStillOrdered(Collection<String> skus) {
        Set<String> found = new HashSet<>();
        if (skus.isEmpty()) {
            return found;
        }
        jdbc.query("""
                SELECT l.sku FROM ordering.order_line l JOIN ordering.customer_order o ON o.id = l.order_id
                 WHERE l.sku = ANY (?) AND o.status NOT IN ('DELIVERED', 'RETURNED', 'REFUNDED', 'PARTIALLY_REFUNDED',
                                                            'COMPLETED', 'CANCELLED', 'CLOSED')
                UNION
                SELECT l.sku FROM ordering.production_order_line l
                  JOIN ordering.production_order o ON o.id = l.production_order_id
                 WHERE l.sku = ANY (?) AND o.production_started_at IS NULL AND o.status NOT IN ('CANCELLED', 'CLOSED')""",
                rs -> {
                    found.add(rs.getString(1));
                }, (Object) skus.toArray(String[]::new), (Object) skus.toArray(String[]::new));
        return found;
    }

    /** An order printing with a set whose fee was given back. */
    public record OrderNeedingSet(UUID orderId, String orderNumber) {
    }

    /**
     * The live (not RETIRED) sets built on each of {@code baseIds} ({@code base_set_id}), by base, in id order: what adopts a base
     * made again, or a full set (owner decision D3), and what the screen shows waiting on a retired set.
     */
    public Map<UUID, List<UUID>> livePartialsOn(Collection<UUID> baseIds) {
        Map<UUID, List<UUID>> found = new HashMap<>();
        if (baseIds.isEmpty()) {
            return found;
        }
        jdbc.query("""
                SELECT base_set_id, id FROM ordering.plate_set
                 WHERE base_set_id = ANY (?) AND status <> 'RETIRED' ORDER BY id""",
                rs -> {
                    found.computeIfAbsent(rs.getObject(1, UUID.class), k -> new ArrayList<>())
                            .add(rs.getObject(2, UUID.class));
                }, (Object) baseIds.toArray(UUID[]::new));
        return found;
    }

    /** The remake of each of {@code setIds} that was made again ({@link #remade}), by the set it makes again. */
    public Map<UUID, UUID> remakesOf(Collection<UUID> setIds) {
        Map<UUID, UUID> found = new HashMap<>();
        if (setIds.isEmpty()) {
            return found;
        }
        jdbc.query("""
                SELECT based_on_set_id, id FROM ordering.plate_set
                 WHERE based_on_set_id = ANY (?) AND cause IN ('REMAKE_EXPIRED', 'REMAKE_WORN', 'REMAKE_WORKSHOP')""",
                rs -> {
                    found.put(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class));
                }, (Object) setIds.toArray(UUID[]::new));
        return found;
    }

    /**
     * Set {@code setId} is still needed by an order (V20270420001500, {@code ordering.plate_set_still_needed}): one of
     * its SKUs is on a customer order not finished, or a production order not yet in production prints with it. The
     * one statement of the rule, read by the service and by {@code tg_plate_set_sku_retired}.
     */
    public boolean stillNeeded(UUID setId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT ordering.plate_set_still_needed(?)", Boolean.class,
                setId));
    }

    /** Some set already makes set {@code setId} again (a remake names it as its base; {@code uk_plate_set_one_remake}). */
    public boolean remade(UUID setId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM ordering.plate_set WHERE based_on_set_id = ?
                                  AND cause IN ('REMAKE_EXPIRED', 'REMAKE_WORN', 'REMAKE_WORKSHOP'))""",
                Boolean.class, setId));
    }

    /** Those of {@code setIds} some remake makes again (B2.5: a retired set already made again needs no cost). */
    public Set<UUID> remadeOf(Collection<UUID> setIds) {
        Set<UUID> found = new HashSet<>();
        if (setIds.isEmpty()) {
            return found;
        }
        jdbc.query("""
                SELECT DISTINCT based_on_set_id FROM ordering.plate_set
                 WHERE based_on_set_id = ANY (?) AND cause IN ('REMAKE_EXPIRED', 'REMAKE_WORN', 'REMAKE_WORKSHOP',
                                                                'REMAKE_PRODUCER')""",
                rs -> {
                    found.add(rs.getObject(1, UUID.class));
                }, (Object) setIds.toArray(UUID[]::new));
        return found;
    }

    /** Those of {@code orderIds} that are CANCELLED (B2.5: a fee order cancelled before the making carries nothing). */
    public Set<UUID> cancelledOrders(Collection<UUID> orderIds) {
        Set<UUID> found = new HashSet<>();
        if (orderIds.isEmpty()) {
            return found;
        }
        jdbc.query("SELECT id FROM ordering.customer_order WHERE id = ANY (?) AND status = 'CANCELLED'", rs -> {
            found.add(rs.getObject(1, UUID.class));
        }, (Object) orderIds.toArray(UUID[]::new));
        return found;
    }

    /** The sets whose making order {@code orderId} carries the fee of (B2.5), in id order. */
    public List<UUID> setsCarryingFeeOf(UUID orderId) {
        return jdbc.queryForList("SELECT id FROM ordering.plate_set WHERE fee_order_id = ? ORDER BY id", UUID.class,
                orderId);
    }

    /**
     * The sets {@code skus} print with: the sets of each SKU and, down the chain of bases, the plates they print with
     * ({@code ordering.plate_set_printing}) - the join of {@code ordering.plate_set_printed_by_order}, for a list of
     * SKUs instead of an order's rows (SOAT-CODE-13 N1: a supplement asks it of the order it is about to write).
     */
    public Set<UUID> printedBy(Collection<String> skus) {
        Set<UUID> found = new HashSet<>();
        if (skus.isEmpty()) {
            return found;
        }
        jdbc.query("""
                SELECT DISTINCT c.id FROM ordering.plate_set_sku p
                 CROSS JOIN LATERAL ordering.plate_set_printing(p.plate_set_id) c
                 WHERE p.sku = ANY (?)""", rs -> {
            found.add(rs.getObject(1, UUID.class));
        }, (Object) skus.toArray(String[]::new));
        return found;
    }

    /** SOAT-CODE-15 P5: order {@code orderId} has a plate fee line. */
    public boolean hasPlateFeeLine(UUID orderId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM ordering.order_fee_line f WHERE f.order_id = ? AND f.kind = 'PLATE_FEE')""",
                Boolean.class, orderId));
    }

    /**
     * SOAT-CODE-15 P5: some of {@code skus} prints with a set (down the chain of bases) whose making someone pays for -
     * fee state not NONE: owed, carried or borne.
     */
    public boolean printsWithMaking(Collection<String> skus) {
        if (skus.isEmpty()) {
            return false;
        }
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM ordering.plate_set_sku p
                                CROSS JOIN LATERAL ordering.plate_set_printing(p.plate_set_id) c
                                JOIN ordering.plate_set s ON s.id = c.id
                               WHERE p.sku = ANY (?) AND s.fee_state <> 'NONE')""",
                Boolean.class, (Object) skus.toArray(String[]::new)));
    }

    /** The DRAFT quotes with a line of a SKU one of {@code setIds} prints, in id order. */
    public List<UUID> draftQuotesPrinting(Collection<UUID> setIds) {
        if (setIds.isEmpty()) {
            return List.of();
        }
        return jdbc.queryForList("""
                SELECT q.id FROM ordering.quote q
                 WHERE q.status = 'DRAFT'
                   AND EXISTS (SELECT 1 FROM ordering.quote_line l JOIN ordering.plate_set_sku p ON p.sku = l.sku
                                WHERE l.quote_id = q.id AND p.plate_set_id = ANY (?))
                 ORDER BY q.id""", UUID.class, (Object) setIds.toArray(UUID[]::new));
    }

    /** Every SKU some live (not RETIRED) set prints, in order: what the nightly retirement looks at. */
    public List<String> skusOfLiveSets() {
        return jdbc.queryForList("""
                SELECT DISTINCT p.sku FROM ordering.plate_set_sku p JOIN ordering.plate_set s ON s.id = p.plate_set_id
                 WHERE s.status <> 'RETIRED' ORDER BY p.sku""", String.class);
    }

    /** The SKUs of each set, in SKU order. */
    public Map<UUID, List<SkuRef>> skusOf(Collection<UUID> setIds) {
        Map<UUID, List<SkuRef>> found = new HashMap<>();
        if (setIds.isEmpty()) {
            return found;
        }
        jdbc.query("SELECT plate_set_id, customer_sku_id, sku FROM ordering.plate_set_sku WHERE plate_set_id = ANY (?) "
                        + "ORDER BY sku", rs -> {
                    found.computeIfAbsent(rs.getObject(1, UUID.class), k -> new ArrayList<>())
                            .add(new SkuRef(rs.getObject(2, UUID.class), rs.getString(3)));
                }, (Object) setIds.toArray(UUID[]::new));
        return found;
    }

    /** The sets of each SKU, retired ones included, oldest first. */
    public Map<String, List<UUID>> setsOfSkus(Collection<String> skus) {
        Map<String, List<UUID>> found = new LinkedHashMap<>();
        if (skus.isEmpty()) {
            return found;
        }
        jdbc.query("SELECT p.sku, s.id FROM ordering.plate_set_sku p JOIN ordering.plate_set s ON s.id = p.plate_set_id "
                        + "WHERE p.sku = ANY (?) ORDER BY s.entered_at, s.id", rs -> {
                    found.computeIfAbsent(rs.getString(1), k -> new ArrayList<>()).add(rs.getObject(2, UUID.class));
                }, (Object) skus.toArray(String[]::new));
        return found;
    }

    /** What each set printed; every id asked is in the answer. */
    public Map<UUID, PlateUsage> usage(Collection<UUID> setIds) {
        Map<UUID, PlateUsage> found = new HashMap<>();
        setIds.forEach(id -> found.put(id, PlateUsage.NONE));
        if (setIds.isEmpty()) {
            return found;
        }
        jdbc.query(USAGE + " AND s.id = ANY (?) GROUP BY s.id", rs -> {
            Date last = rs.getDate(2);
            found.put(rs.getObject(1, UUID.class), new PlateUsage(last == null ? null : last.toLocalDate(),
                    rs.getLong(3)));
        }, (Object) setIds.toArray(UUID[]::new));
        return found;
    }

    /**
     * The production orders with a line of the set or of a PARTIAL set built on it, newest first - for a PARTIAL set's
     * line, one not yet in production or started from the day the set was made ({@link #USAGE}).
     */
    public List<UseRow> usesOf(UUID setId) {
        return jdbc.query("""
                SELECT o.id, o.code, o.status, o.production_started_at, l.sku, l.plate_set_id,
                       l.received_cartons::bigint * l.units_per_carton
                  FROM ordering.production_order_line l
                  JOIN ordering.production_order o ON o.id = l.production_order_id
                  JOIN ordering.plate_set t ON t.id = l.plate_set_id
                  JOIN ordering.plate_set s ON s.id = ?
                 WHERE t.id = s.id OR (t.base_set_id = s.id
                       AND (o.production_started_at IS NULL
                            OR (o.production_started_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date >= s.made_on))
                 ORDER BY coalesce(o.production_started_at, o.created_at) DESC, o.id DESC
                """, (rs, i) -> {
            Timestamp started = rs.getTimestamp(4);
            return new UseRow(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                    started == null ? null : started.toInstant(), rs.getString(5), rs.getObject(6, UUID.class),
                    rs.getLong(7));
        }, setId);
    }

    /**
     * The page of sets matching {@code filter}, the row changed last first ({@code SortWhitelist.updatedFirst()}'s
     * order), with EXPIRED and the keep-until day worked out from {@code limits} (by method code; a method not named
     * has no limit) as {@code PlateSet.expired} works them out.
     */
    public Page page(Filter filter, Map<String, PlateLimits> limits, LocalDate today, int page, int size) {
        StringJoiner json = new StringJoiner(",", "[", "]");
        limits.forEach((code, l) -> json.add("{\"code\":\"" + code.replace("\\", "\\\\").replace("\"", "\\\"")
                + "\",\"idle\":" + l.idleMonths() + ",\"life\":" + l.lifeUnits() + "}"));
        StringBuilder where = new StringBuilder(" WHERE TRUE");
        List<Object> args = new ArrayList<>();
        args.add(json.toString());
        args.add(Date.valueOf(today));
        if (filter.holderWorkshopId() != null) {
            where.append(" AND x.holder_workshop_id = ?");
            args.add(filter.holderWorkshopId());
        }
        if (filter.status() != null) {
            switch (filter.status()) {
                case "EXPIRED" -> where.append(" AND x.expired");
                case "IN_USE" -> where.append(" AND x.status = 'IN_USE' AND NOT x.expired");
                default -> {
                    where.append(" AND x.status = ?");
                    args.add(filter.status());
                }
            }
        }
        if (filter.expiringWithinDays() != null) {
            where.append(" AND x.status = 'IN_USE' AND NOT x.expired AND x.keep_until <= ?");
            args.add(Date.valueOf(today.plusDays(filter.expiringWithinDays())));
        }
        if (filter.sku() != null) {
            where.append(" AND EXISTS (SELECT 1 FROM ordering.plate_set_sku p WHERE p.plate_set_id = x.id"
                    + " AND p.sku ILIKE ?)");
            args.add("%" + filter.sku().strip().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%");
        }
        if (filter.customerSkus() != null) {
            where.append(" AND EXISTS (SELECT 1 FROM ordering.plate_set_sku p WHERE p.plate_set_id = x.id"
                    + " AND p.sku = ANY (?))");
            args.add(filter.customerSkus().toArray(String[]::new));
        }
        String sql = """
                WITH lim AS (SELECT * FROM jsonb_to_recordset(?::jsonb) AS l(code text, idle int, life bigint)),
                     use AS (""" + USAGE + """
                 GROUP BY s.id),
                     x AS (
                SELECT s.id, s.status, s.holder_workshop_id, s.last_modified_at, s.created_at,
                       CASE WHEN s.plate_reuse = 'REUSABLE' AND s.status <> 'NOT_MADE' AND lim.idle IS NOT NULL
                            THEN greatest((coalesce(u.last_used, s.made_on) + make_interval(months => lim.idle))::date,
                                          s.extended_until) END AS keep_until,
                       lim.life, coalesce(u.units, 0) AS units, s.extended_units, s.plate_reuse
                  FROM ordering.plate_set s
                  LEFT JOIN lim ON lim.code = s.method_code
                  LEFT JOIN use u ON u.id = s.id),
                     y AS (SELECT x.*, (x.plate_reuse = 'REUSABLE' AND x.status = 'IN_USE'
                                        AND ((x.keep_until IS NOT NULL AND x.keep_until < ?)
                                             OR (x.life IS NOT NULL
                                                 AND x.units >= x.life + coalesce(x.extended_units, 0)))) AS expired
                             FROM x)
                SELECT x.id, count(*) OVER () FROM y x""" + where + """
                 ORDER BY coalesce(x.last_modified_at, x.created_at) DESC, x.id DESC
                 LIMIT ? OFFSET ?
                """;
        List<UUID> ids = new ArrayList<>();
        long[] total = {0};
        List<Object> paged = new ArrayList<>(args);
        paged.add(size);
        paged.add((long) page * size);
        jdbc.query(sql, rs -> {
            ids.add(rs.getObject(1, UUID.class));
            total[0] = rs.getLong(2);
        }, paged.toArray());
        if (ids.isEmpty() && page > 0) {
            // Past the end no row carries the window count (SOAT-CODE-2 #11): the first row of the same match says it.
            List<Object> first = new ArrayList<>(args);
            first.add(1);
            first.add(0L);
            jdbc.query(sql, rs -> {
                total[0] = rs.getLong(2);
            }, first.toArray());
        }
        return new Page(ids, total[0]);
    }
}
