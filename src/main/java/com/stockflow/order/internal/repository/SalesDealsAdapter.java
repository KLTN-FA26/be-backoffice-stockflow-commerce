package com.stockflow.order.internal.repository;

import com.stockflow.order.api.SalesDeals;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * {@link SalesDeals} over the order module's tables: a document resolved to its deal's key, the deals by key, and an
 * order's contract, schedule and shipments - each one statement for any number of rows (jpa-orm-review: no read per
 * row).
 *
 * <p>The customer's rules are the portal's ({@code ProjectDossiersAdapter}): a quote is theirs to see once sent and not
 * {@code PENDING_APPROVAL}; a contract once sent.</p>
 */
@Component
class SalesDealsAdapter implements SalesDeals {

    /** A quote's deal is its base quote's when it is a supplement, its own otherwise; an order's, its standard quote's. */
    private static final String KEYS = """
            SELECT q.id AS asked, coalesce(q.base_quote_id, q.id) AS key
              FROM ordering.quote q
             WHERE q.id IN (:ids)
            UNION ALL
            SELECT o.id, coalesce(s.id, o.id)
              FROM ordering.customer_order o
              LEFT JOIN ordering.quote s ON s.converted_order_id = o.id AND s.kind = 'STANDARD'
             WHERE o.id IN (:ids)""";

    private static final String DEALS = """
            SELECT q.id AS key, q.customer_id, q.project_id, q.id AS quote_id, q.quote_number, q.status AS quote_status,
                   (q.status = 'DRAFT' AND q.sent_at IS NOT NULL) AS revising,
                   (q.status <> 'PENDING_APPROVAL' AND (q.status <> 'DRAFT' OR q.sent_at IS NOT NULL)) AS quote_seen,
                   o.id AS order_id, o.order_number, o.status AS order_status, o.total_amount, o.currency,
                   q.created_at
              FROM ordering.quote q
              LEFT JOIN ordering.customer_order o ON o.id = q.converted_order_id
             WHERE q.id IN (:keys) AND q.kind = 'STANDARD'
            UNION ALL
            SELECT o.id, o.customer_id, NULL, NULL, NULL, NULL, FALSE, FALSE,
                   o.id, o.order_number, o.status, o.total_amount, o.currency, o.created_at
              FROM ordering.customer_order o
             WHERE o.id IN (:keys)
               AND NOT EXISTS (SELECT 1 FROM ordering.quote s WHERE s.converted_order_id = o.id AND s.kind = 'STANDARD')""";

    private static final String PROJECT = """
            SELECT q.id FROM ordering.quote q
             WHERE q.customer_id = :customer AND q.project_id = :project AND q.kind = 'STANDARD'
             ORDER BY q.created_at DESC, q.id DESC""";

    private static final String CONTRACTS = """
            SELECT DISTINCT ON (c.order_id) c.order_id, c.id, c.contract_number, c.status, c.sent_at,
                   (SELECT count(*) FROM ordering.delivery_batch b WHERE b.contract_id = c.id) AS batches
              FROM ordering.sales_contract c
             WHERE c.order_id IN (:orders) AND (NOT :forCustomer OR c.sent_at IS NOT NULL)
             ORDER BY c.order_id, (c.status = 'CANCELLED'), c.created_at DESC, c.id DESC""";

    private static final String SHIPMENTS = """
            SELECT s.order_id, s.id, s.shipment_code, s.status, b.seq AS batch_seq, s.handed_over_at, s.outcome_at
              FROM ordering.order_shipment s
              LEFT JOIN ordering.delivery_batch b ON b.id = s.delivery_batch_id
             WHERE s.order_id IN (:orders)
             ORDER BY s.handed_over_at, s.id""";

    private static final String ORDERS = "SELECT o.id FROM ordering.customer_order o WHERE o.id IN (:orders)";

    private final NamedParameterJdbcTemplate jdbc;

    SalesDealsAdapter(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, Deal> ofDocuments(Collection<UUID> documentIds) {
        Set<UUID> ids = ids(documentIds);
        if (ids.isEmpty()) {
            return Map.of();
        }
        Map<UUID, UUID> keys = new HashMap<>();
        jdbc.query(KEYS, Map.of("ids", ids), rs -> {
            keys.put(rs.getObject("asked", UUID.class), rs.getObject("key", UUID.class));
        });
        Map<UUID, Deal> deals = deals(new HashSet<>(keys.values()));
        Map<UUID, Deal> found = new HashMap<>();
        keys.forEach((asked, key) -> {
            Deal deal = deals.get(key);
            if (deal != null) {
                found.put(asked, deal);
            }
        });
        return found;
    }

    @Override
    @Transactional(readOnly = true)
    public List<Deal> ofProject(UUID customerId, UUID projectId) {
        if (customerId == null || projectId == null) {
            return List.of();
        }
        List<UUID> keys = jdbc.queryForList(PROJECT, Map.of("customer", customerId, "project", projectId), UUID.class);
        Map<UUID, Deal> deals = deals(keys);
        return keys.stream().map(deals::get).filter(java.util.Objects::nonNull).toList();
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, Progress> progress(Collection<UUID> orderIds, boolean forCustomer) {
        Set<UUID> orders = ids(orderIds);
        if (orders.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> params = Map.of("orders", orders, "forCustomer", forCustomer);
        Map<UUID, Contract> contracts = new HashMap<>();
        Map<UUID, Integer> batches = new HashMap<>();
        jdbc.query(CONTRACTS, params, rs -> {
            UUID order = rs.getObject("order_id", UUID.class);
            contracts.put(order, new Contract(rs.getObject("id", UUID.class), rs.getString("contract_number"),
                    rs.getString("status"), instant(rs, "sent_at")));
            batches.put(order, rs.getInt("batches"));
        });
        Map<UUID, List<Shipment>> shipments = new HashMap<>();
        jdbc.query(SHIPMENTS, params, rs -> {
            Number seq = (Number) rs.getObject("batch_seq");
            shipments.computeIfAbsent(rs.getObject("order_id", UUID.class), k -> new ArrayList<>())
                    .add(new Shipment(rs.getObject("id", UUID.class), rs.getString("shipment_code"),
                            rs.getString("status"), seq == null ? null : seq.intValue(),
                            instant(rs, "handed_over_at"), instant(rs, "outcome_at")));
        });
        Map<UUID, Progress> found = new LinkedHashMap<>();
        for (UUID order : jdbc.queryForList(ORDERS, params, UUID.class)) {
            found.put(order, new Progress(order, contracts.get(order), batches.getOrDefault(order, 0),
                    shipments.getOrDefault(order, List.of())));
        }
        return found;
    }

    private Map<UUID, Deal> deals(Collection<UUID> keys) {
        if (keys.isEmpty()) {
            return Map.of();
        }
        Map<UUID, Deal> deals = new HashMap<>();
        jdbc.query(DEALS, Map.of("keys", keys), rs -> {
            UUID key = rs.getObject("key", UUID.class);
            deals.put(key, new Deal(key, rs.getObject("customer_id", UUID.class),
                    rs.getObject("project_id", UUID.class), rs.getObject("quote_id", UUID.class),
                    rs.getString("quote_number"), rs.getString("quote_status"), rs.getBoolean("revising"),
                    rs.getBoolean("quote_seen"), rs.getObject("order_id", UUID.class), rs.getString("order_number"),
                    rs.getString("order_status"), rs.getBigDecimal("total_amount"), rs.getString("currency"),
                    instant(rs, "created_at")));
        });
        return deals;
    }

    private static Set<UUID> ids(Collection<UUID> ids) {
        Set<UUID> set = new HashSet<>();
        if (ids != null) {
            ids.stream().filter(java.util.Objects::nonNull).forEach(set::add);
        }
        return set;
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp at = rs.getTimestamp(column);
        return at == null ? null : at.toInstant();
    }
}
