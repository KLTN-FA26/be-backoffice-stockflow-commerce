package com.stockflow.inventory.internal.repository;

import com.stockflow.common.domain.Sku;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.inventory.internal.domain.AdjustmentDirection;
import com.stockflow.inventory.internal.domain.CountSlot;
import com.stockflow.inventory.internal.domain.CycleCount;
import com.stockflow.inventory.internal.domain.CycleCount.CountLineDraft;
import com.stockflow.inventory.internal.domain.CycleCountRepository;
import com.stockflow.inventory.internal.domain.CycleCountStatus;
import com.stockflow.inventory.internal.domain.CycleCountTrigger;
import com.stockflow.inventory.internal.domain.LocationId;
import com.stockflow.inventory.internal.domain.StockPackageId;
import com.stockflow.inventory.internal.entity.CycleCountJpaEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * {@link CycleCountRepository}: the aggregate through JPA, the queries that are not about one aggregate in SQL.
 *
 * <p>The count number comes from {@code platform.document_sequence} (type {@code CC}), as an adjustment's does: the
 * upsert's row lock serialises two requests on one day.</p>
 */
@Repository
class CycleCountRepositoryAdapter implements CycleCountRepository {

    private static final DateTimeFormatter DAY = DateTimeFormatter.BASIC_ISO_DATE;

    /** Seed of the slot lock (701 is the SKU's, 702 the alerts'). */
    private static final int SLOT_LOCK_SEED = 703;

    private static final Map<String, Object> LOCK_TIMEOUT =
            Map.of("jakarta.persistence.lock.timeout", 3000);

    private final CycleCountJpaRepository jpa;
    private final EntityManager entityManager;
    private final NamedParameterJdbcTemplate jdbc;

    CycleCountRepositoryAdapter(CycleCountJpaRepository jpa, EntityManager entityManager, JdbcTemplate jdbc) {
        this.jpa = jpa;
        this.entityManager = entityManager;
        this.jdbc = new NamedParameterJdbcTemplate(jdbc);
    }

    @Override
    public Optional<CycleCount> findById(UUID id) {
        return jpa.findByIdWithLines(id).map(CycleCountPersistenceMapper::toDomain);
    }

    /**
     * The row is locked in SQL first and the entity then refreshed under the lock: returning the persistence-context
     * copy would make the lock decorative (see {@code StockPackageRepositoryAdapter.findAllByIdForUpdate}).
     */
    @Override
    public Optional<CycleCount> findByIdForUpdate(UUID id) {
        if (jdbc.queryForList("SELECT id FROM inventory.cycle_count WHERE id = :id FOR UPDATE",
                new MapSqlParameterSource("id", id), UUID.class).isEmpty()) {
            return Optional.empty();
        }
        return jpa.findByIdWithLines(id).map(entity -> {
            // Header only: lines do not cascade REFRESH, they were read by the join fetch just above, after the lock.
            entityManager.refresh(entity, LockModeType.PESSIMISTIC_WRITE, LOCK_TIMEOUT);
            return CycleCountPersistenceMapper.toDomain(entity);
        });
    }

    /**
     * Insert, or copy what the aggregate moved onto the stored rows. The domain never removes a line, so nothing is
     * deleted here.
     *
     * <p>{@code findById}, not the join fetch: a count being saved was loaded in this transaction, so the entity and
     * its lines are already in the persistence context and come back without a query. A second join fetch would
     * read every line again on each single-line count.</p>
     */
    @Override
    public CycleCount save(CycleCount count) {
        Optional<CycleCountJpaEntity> stored = jpa.findById(count.id());
        CycleCountJpaEntity entity;
        if (stored.isPresent()) {
            entity = stored.get();
            CycleCountPersistenceMapper.apply(count, entity);
        } else {
            entity = CycleCountPersistenceMapper.toNewEntity(count);
        }
        return CycleCountPersistenceMapper.toDomain(jpa.saveAndFlush(entity));
    }

    @Override
    public String nextNumber(LocalDate day) {
        Number sequence = jdbc.queryForObject("""
                INSERT INTO platform.document_sequence (document_type, sequence_date, last_value)
                VALUES ('CC', :day, 1)
                ON CONFLICT (document_type, sequence_date)
                DO UPDATE SET last_value = platform.document_sequence.last_value + 1
                RETURNING last_value""", new MapSqlParameterSource("day", day), Number.class);
        return "CC-%s-%04d".formatted(day.format(DAY), sequence.longValue());
    }

    /**
     * {@inheritDoc}
     *
     * <p>Takes a transaction-scoped advisory lock on the carton first (seed 703; 701 is the SKU's, 702 the alerts').
     * No constraint says one count per carton, so without it two short reports on one carton in different picks would
     * both find none and both open one.</p>
     *
     * <p>Held means what {@link #claim} means ({@link CountBusy#BUSY}): a short pick on a slot whose count still waits for its
     * variance to be decided must not open a second count of the same stock, or approving both would correct it
     * twice.</p>
     */
    @Override
    public Optional<CycleCount> findHolding(CountSlot slot) {
        requireCarton(slot);
        lock(List.of(slot.lockKey()));
        List<UUID> ids = jdbc.queryForList("""
                SELECT c.id FROM inventory.cycle_count c JOIN inventory.cycle_count_line l ON l.cycle_count_id = c.id
                 WHERE %s AND l.stock_package_id = :package
                 ORDER BY c.created_at, c.id LIMIT 1""".formatted(CountBusy.BUSY),
                new MapSqlParameterSource("package", slot.stockPackageId().value()), UUID.class);
        return ids.stream().findFirst().flatMap(this::findById);
    }

    /**
     * {@inheritDoc}
     *
     * <p>The locks are taken in sorted key order, so two claims over overlapping cartons cannot deadlock. A count is
     * by carton (team plan 4C-3), so a slot is claimed by its carton alone, wherever the carton stands.</p>
     *
     * <p>A slot stays busy after its count is submitted while a {@code COUNT_VARIANCE} adjustment of its line is
     * still {@code PENDING_APPROVAL}: a second count would raise a second correction of the same stock against the
     * same books, and approving both would post the difference twice. Once the adjustment is decided the slot is
     * free again, which is what lets a rejected variance be recounted.</p>
     *
     * <p>A carton with an adjustment asked by hand and still pending is busy too ({@link CountBusy#PENDING_ADJUSTMENT}),
     * held by that adjustment's number: counted, its variance would be a second pending adjustment of the carton,
     * which {@code uk_stock_adjustment_pending_package} refuses. The older holder wins when there are two.</p>
     */
    @Override
    public Map<CountSlot, String> claim(Collection<CountSlot> slots) {
        if (slots.isEmpty()) {
            return Map.of();
        }
        Map<UUID, CountSlot> byCarton = new LinkedHashMap<>();
        slots.forEach(slot -> byCarton.putIfAbsent(requireCarton(slot).stockPackageId().value(), slot));
        lock(new TreeSet<>(byCarton.values().stream().map(CountSlot::lockKey).toList()));

        Map<CountSlot, String> busy = new HashMap<>();
        jdbc.query("""
                SELECT h.holder, h.stock_package_id
                  FROM (SELECT c.count_number AS holder, l.stock_package_id, c.created_at AS since, c.id AS tie
                          FROM inventory.cycle_count c JOIN inventory.cycle_count_line l ON l.cycle_count_id = c.id
                         WHERE %s AND l.stock_package_id IN (:packages)
                        UNION ALL
                        SELECT a.adjustment_number, a.stock_package_id, a.created_at, a.id
                          FROM inventory.stock_adjustment a
                         WHERE %s AND a.stock_package_id IN (:packages)) h
                 ORDER BY h.since, h.tie""".formatted(CountBusy.BUSY, CountBusy.PENDING_ADJUSTMENT),
                new MapSqlParameterSource("packages", byCarton.keySet()), (RowCallbackHandler) rs ->
                        busy.putIfAbsent(byCarton.get(rs.getObject("stock_package_id", UUID.class)),
                                rs.getString("holder")));
        return busy;
    }

    @Override
    public List<CountLineDraft> stockIn(String warehousePrefix, Collection<String> locationCodes,
                                        Collection<String> locationPrefixes, Collection<String> skus) {
        List<CountLineDraft> drafts = new ArrayList<>();
        // One line per carton in stock (kltn-docs 20 §4.2 a2): a count states cartons present or not found (BR-14),
        // and a carton in stock is booked by being in stock.
        String cartons = """
                SELECT b.stock_package_id, b.location_code, b.sku, b.lot_number
                  FROM (SELECT p.id AS stock_package_id, p.location_code, i.sku, l.lot_number
                          FROM inventory.stock_package p
                          JOIN inventory.inventory_items i ON i.id = p.inventory_item_id
                          LEFT JOIN inventory.stock_lot l ON l.id = p.lot_id
                         WHERE p.status = 'IN_STOCK') b
                 WHERE %s
                 ORDER BY b.location_code, b.sku, b.stock_package_id""";
        MapSqlParameterSource cartonParams = new MapSqlParameterSource();
        jdbc.query(cartons.formatted(scope("b", warehousePrefix, locationCodes, locationPrefixes, skus, cartonParams)),
                cartonParams, (RowCallbackHandler) rs -> drafts.add(new CountLineDraft(
                        CountSlot.carton(new LocationId(rs.getString("location_code")), new Sku(rs.getString("sku")),
                                rs.getString("lot_number"),
                                new StockPackageId(rs.getObject("stock_package_id", UUID.class))),
                        true)));
        return drafts;
    }

    /** Location and SKU criteria on {@code alias}; with no location criterion, the whole warehouse by its prefix. */
    private static String scope(String alias, String warehousePrefix, Collection<String> locationCodes,
                                Collection<String> locationPrefixes, Collection<String> skus,
                                MapSqlParameterSource params) {
        List<String> conditions = new ArrayList<>();
        List<String> locations = new ArrayList<>();
        if (!locationCodes.isEmpty()) {
            locations.add(alias + ".location_code IN (:codes)");
            params.addValue("codes", locationCodes);
        }
        int index = 0;
        for (String prefix : locationPrefixes) {
            String name = "prefix" + index++;
            locations.add(alias + ".location_code LIKE :" + name + " ESCAPE '\\'");
            params.addValue(name, escapeLike(prefix) + "%");
        }
        if (locations.isEmpty()) {
            conditions.add(WarehouseScope.locationsInSql(alias + ".location_code", List.of(warehousePrefix),
                    "warehousePrefix", params));
        } else {
            conditions.add("(" + String.join(" OR ", locations) + ")");
        }
        if (!skus.isEmpty()) {
            conditions.add(alias + ".sku IN (:skus)");
            params.addValue("skus", skus);
        }
        return String.join(" AND ", conditions);
    }

    private static String escapeLike(String literal) {
        return literal.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    /**
     * {@inheritDoc}
     *
     * <p>The carton's row is locked {@code FOR SHARE} and then read: booked is "in stock" (ADR-0011: a carton in
     * stock stands for its count, any other for nothing), as it stands once whoever is changing the carton has
     * committed.</p>
     */
    @Override
    public boolean booked(CountSlot slot) {
        requireCarton(slot);
        List<String> status = jdbc.queryForList(
                "SELECT p.status FROM inventory.stock_package p WHERE p.id = :package FOR SHARE",
                new MapSqlParameterSource("package", slot.stockPackageId().value()), String.class);
        return status.contains("IN_STOCK");
    }

    /**
     * {@inheritDoc}
     *
     * <p>One query: the tallies are correlated subqueries over {@code cycle_count_line} by its count, so the page's
     * size, not the number of its lines, bounds the work. A variance is a counted line whose count differs from the
     * book quantity it was judged against (re-read at counting).</p>
     */
    @Override
    public List<Header> findHeaders(CycleCountStatus status, Set<UUID> warehouses, UUID assignee, long offset,
                                    int limit) {
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("offset", offset).addValue("limit", limit);
        String where = where(status, warehouses, assignee, params);
        if (where == null) {
            return List.of();
        }
        return jdbc.query("""
                SELECT c.id, c.count_number, c.warehouse_id, c.trigger_type, c.status, c.is_blind, c.assigned_user_id,
                       c.planned_date, c.started_at, c.completed_at, c.note, c.created_at,
                       (SELECT count(*) FROM inventory.cycle_count_line l WHERE l.cycle_count_id = c.id) AS line_count,
                       (SELECT count(*) FROM inventory.cycle_count_line l
                         WHERE l.cycle_count_id = c.id AND l.found IS NOT NULL) AS counted_count,
                       (SELECT count(*) FROM inventory.cycle_count_line l
                         WHERE l.cycle_count_id = c.id AND l.found <> l.booked) AS variance_count
                  FROM inventory.cycle_count c
                 WHERE %s
                 ORDER BY coalesce(c.last_modified_at, c.created_at) DESC, c.id DESC LIMIT :limit OFFSET :offset""".formatted(where), params,
                (rs, row) -> new Header(rs.getObject("id", UUID.class), rs.getString("count_number"),
                        rs.getObject("warehouse_id", UUID.class),
                        CycleCountTrigger.valueOf(rs.getString("trigger_type")),
                        CycleCountStatus.valueOf(rs.getString("status")), rs.getBoolean("is_blind"),
                        rs.getObject("assigned_user_id", UUID.class), rs.getObject("planned_date", LocalDate.class),
                        instant(rs, "started_at"), instant(rs, "completed_at"), rs.getString("note"),
                        instant(rs, "created_at"), rs.getInt("line_count"), rs.getInt("counted_count"),
                        rs.getInt("variance_count")));
    }

    private static Instant instant(ResultSet rs, String column) throws java.sql.SQLException {
        Timestamp at = rs.getTimestamp(column);
        return at == null ? null : at.toInstant();
    }

    @Override
    public long count(CycleCountStatus status, Set<UUID> warehouses, UUID assignee) {
        MapSqlParameterSource params = new MapSqlParameterSource();
        String where = where(status, warehouses, assignee, params);
        if (where == null) {
            return 0;
        }
        Long count = jdbc.queryForObject("SELECT count(*) FROM inventory.cycle_count c WHERE " + where, params,
                Long.class);
        return count == null ? 0 : count;
    }

    @Override
    public Map<UUID, List<LineAdjustment>> adjustmentsOf(Collection<UUID> lineIds) {
        if (lineIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, List<LineAdjustment>> byLine = new HashMap<>();
        jdbc.query("""
                SELECT a.cycle_count_line_id, a.id, a.adjustment_number, a.direction, a.status
                  FROM inventory.stock_adjustment a WHERE a.cycle_count_line_id IN (:ids)
                 ORDER BY a.created_at, a.id""", new MapSqlParameterSource("ids", lineIds), (RowCallbackHandler) rs ->
                byLine.computeIfAbsent(rs.getObject("cycle_count_line_id", UUID.class), id -> new ArrayList<>())
                        .add(new LineAdjustment(rs.getObject("id", UUID.class), rs.getString("adjustment_number"),
                                AdjustmentDirection.valueOf(rs.getString("direction")), rs.getString("status"))));
        return byLine;
    }

    @Override
    public Optional<UUID> countedByOf(UUID lineId) {
        return jdbc.query("SELECT counted_by FROM inventory.cycle_count_line WHERE id = :id",
                new MapSqlParameterSource("id", lineId), rs -> rs.next()
                        ? Optional.ofNullable(rs.getObject("counted_by", UUID.class)) : Optional.<UUID>empty());
    }

    @Override
    public Map<UUID, String> lpnsOf(Collection<StockPackageId> ids) {
        if (ids.isEmpty()) {
            return Map.of();
        }
        Map<UUID, String> lpns = new HashMap<>();
        jdbc.query("SELECT id, lpn FROM inventory.stock_package WHERE id IN (:ids)",
                new MapSqlParameterSource("ids", ids.stream().map(StockPackageId::value).toList()),
                (RowCallbackHandler) rs -> lpns.put(rs.getObject("id", UUID.class), rs.getString("lpn")));
        return lpns;
    }

    /**
     * {@inheritDoc}
     *
     * <p>A line freezes its carton ({@code stock_package_id} equal). Only a free carton is listed - AVAILABLE, with no
     * live allocation: a held one is not promised or planned anyway - and {@code free} is its count.</p>
     *
     * <p>The freeze lasts while the SHORT_PICK count is open, and (SCRUM-146 D7) after it completes until every
     * {@code COUNT_VARIANCE} adjustment of the line is decided: between submission and approval the books still hold
     * the units a picker could not find, and promising them again would repeat the short pick.</p>
     *
     * <p>A slot with a pending <em>shortage</em> ({@code COUNT_VARIANCE} below zero) is frozen whatever its count's
     * trigger: a MANUAL count that found fewer units than the books is the same doubt a short pick is, and a short
     * pick on that slot reuses the count rather than opening a SHORT_PICK one ({@link #findHolding}), so without this
     * branch nothing would hold the doubted units back. A pending surplus freezes nothing: the books hold fewer units
     * than the shelf, none of which can be over-promised.</p>
     *
     * <p>Kltn-docs 20 BR-11: a write-off of a carton asked by hand and still waiting for approval freezes it too,
     * whatever its reason - the carton is in doubt (damaged, lost) until a manager decides.</p>
     *
     * <p>Accepted gap (final review C1): a short pick on a slot an <em>open</em> MANUAL count holds reuses that count,
     * and the slot stays unfrozen until the count is submitted with a shortage. For that window the allocator may
     * promise the doubted free units again; the count is already on its way to settle them.</p>
     */
    @Override
    public List<Frozen> frozen(Collection<String> skus) {
        if (skus.isEmpty()) {
            return List.of();
        }
        return jdbc.query("""
                SELECT s.id, i.sku, s.location_code, s.nominal_qty AS free
                  FROM inventory.stock_package s
                  JOIN inventory.inventory_items i ON i.id = s.inventory_item_id
                 WHERE i.sku IN (:skus) AND s.stock_status = 'AVAILABLE'
                   AND NOT EXISTS (SELECT 1 FROM inventory.stock_reservation r
                                    WHERE r.stock_package_id = s.id AND r.status = 'HELD')
                   AND (EXISTS (SELECT 1 FROM inventory.cycle_count c
                                  JOIN inventory.cycle_count_line l ON l.cycle_count_id = c.id
                                 WHERE ((c.trigger_type = 'SHORT_PICK' AND %s)
                                        OR (c.status = 'COMPLETED'
                                            AND EXISTS (SELECT 1 FROM inventory.stock_adjustment a
                                                         WHERE a.cycle_count_line_id = l.id
                                                           AND a.reason_code = 'COUNT_VARIANCE'
                                                           AND a.status = 'PENDING_APPROVAL'
                                                           AND a.direction = 'WRITE_OFF')))
                                   AND l.stock_package_id = s.id)
                        OR EXISTS (SELECT 1 FROM inventory.stock_adjustment w
                                    WHERE w.stock_package_id = s.id
                                      AND w.status = 'PENDING_APPROVAL' AND w.direction = 'WRITE_OFF'))"""
                        .formatted(CountBusy.BUSY),
                new MapSqlParameterSource().addValue("skus", skus),
                (rs, row) -> new Frozen(rs.getObject("id", UUID.class), rs.getString("sku"),
                        rs.getString("location_code"), rs.getLong("free")));
    }

    /**
     * The slot locks of {@code keys}, in their iteration order, in one round trip rather than one per slot. A function
     * scan of {@code unnest} returns the array's elements in order and the lock is evaluated row by row as they come,
     * so the locks are still taken in the order given - with no ORDER BY, which could let the planner evaluate the
     * call before sorting.
     */
    private void lock(Collection<String> keys) {
        String[] array = keys.toArray(String[]::new);
        jdbc.getJdbcOperations().query(connection -> {
            var statement = connection.prepareStatement(
                    "select pg_advisory_xact_lock(hashtextextended(k, " + SLOT_LOCK_SEED + ")) from unnest(?) as k");
            statement.setArray(1, connection.createArrayOf("text", array));
            return statement;
        }, (RowCallbackHandler) rs -> { });
    }

    /** Counts are by carton (team plan 4C-3): a slot to claim, hold or read the books of names one. */
    private static CountSlot requireCarton(CountSlot slot) {
        if (!slot.isCarton()) {
            throw new IllegalArgumentException("A count slot names a carton: " + slot.lockKey());
        }
        return slot;
    }

    /** {@code warehouses} null for every warehouse; empty for none, answered without a query (null). */
    private static String where(CycleCountStatus status, Set<UUID> warehouses, UUID assignee,
                                MapSqlParameterSource params) {
        if (warehouses != null && warehouses.isEmpty()) {
            return null;
        }
        List<String> conditions = new ArrayList<>(List.of("TRUE"));
        if (status != null) {
            conditions.add("c.status = :status");
            params.addValue("status", status.name());
        }
        if (warehouses != null) {
            conditions.add("c.warehouse_id IN (:warehouses)");
            params.addValue("warehouses", warehouses);
        }
        if (assignee != null) {
            conditions.add("c.assigned_user_id = :assignee");
            params.addValue("assignee", assignee);
        }
        return String.join(" AND ", conditions);
    }
}
