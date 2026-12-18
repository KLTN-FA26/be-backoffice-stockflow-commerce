package com.stockflow.order.internal.repository;

import com.stockflow.order.api.ProjectDossiers;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * {@link ProjectDossiers} in three statements - the project's quotes, its orders with their current contract, the
 * amendments of those orders - whatever the number of documents (jpa-orm-review: no read per row).
 *
 * <p>The customer's filters are the portal's own: {@code status <> 'PENDING_APPROVAL'} and a draft only once it was
 * sent (it is then being revised: {@code CHANGES_REQUESTED}, as {@code CustomerDocumentsAdapter} names it); an order not
 * DRAFT; a contract once sent. A quote being revised reads CHANGES_REQUESTED to the customer whoever started the
 * revision, as the portal's quote list says it; {@code revisionCause} tells "you asked for changes" from "Sales took
 * it back" (SALES_WITHDRAWN, with Sales' note), as the quote card does (audit round 2 C10).</p>
 */
@Component
class ProjectDossiersAdapter implements ProjectDossiers {

    private static final String QUOTES = """
            SELECT q.id, q.quote_number, q.kind, b.quote_number AS base_number, q.revision, q.valid_until, q.sent_at,
                   q.status, coalesce(pr.source_quote_request_id, q.request_id) AS request_key, q.revision_cause,
                   q.revision_note,
                   (q.status = 'DRAFT' AND q.sent_at IS NOT NULL) AS revising,
                   nullif(concat_ws(', ', q.delivery_line1, q.delivery_line2, q.delivery_ward_name,
                                    q.delivery_province_name), '') AS address_label
              FROM ordering.quote q
              LEFT JOIN ordering.quote b ON b.id = q.base_quote_id
              LEFT JOIN ordering.pricing_request qr ON qr.id = q.pricing_request_id
              LEFT JOIN ordering.pricing_request pr ON pr.id = qr.root_id   -- a MERGE revision names the ask, the root the request
             WHERE q.project_id = :project
               AND (NOT :forCustomer OR (q.status <> 'PENDING_APPROVAL' AND (q.status <> 'DRAFT' OR q.sent_at IS NOT NULL)))
             ORDER BY q.created_at DESC, q.id DESC""";

    private static final String ORDERS = """
            SELECT o.id, o.order_number, o.status, o.total_amount, o.currency, q.quote_number,
                   k.id AS contract_id, k.contract_number, k.status AS contract_status, k.revision AS contract_revision,
                   k.sign_by, k.sent_at AS contract_sent_at
              FROM ordering.quote q
              JOIN ordering.customer_order o ON o.id = q.converted_order_id
              LEFT JOIN LATERAL (
                    SELECT c.* FROM ordering.sales_contract c
                     WHERE c.order_id = o.id AND (NOT :forCustomer OR c.sent_at IS NOT NULL)
                     ORDER BY (c.status = 'CANCELLED'), c.created_at DESC, c.id DESC
                     LIMIT 1) k ON TRUE
             WHERE q.project_id = :project AND q.kind = 'STANDARD'
               AND (NOT :forCustomer OR o.status <> 'DRAFT')
             ORDER BY o.created_at DESC, o.id DESC""";

    private static final String AMENDMENTS = """
            SELECT a.order_id, s.quote_number, a.applied_at
              FROM ordering.order_amendment a
              JOIN ordering.quote s ON s.id = a.supplement_quote_id
             WHERE a.order_id IN (:orders)
             ORDER BY a.applied_at, a.id""";

    private final NamedParameterJdbcTemplate jdbc;

    ProjectDossiersAdapter(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional(readOnly = true)
    public Dossier ofProject(UUID projectId, boolean forCustomer) {
        if (projectId == null) {
            return new Dossier(List.of(), List.of());
        }
        Map<String, Object> params = Map.of("project", projectId, "forCustomer", forCustomer);
        List<Quote> quotes = jdbc.query(QUOTES, params, (rs, n) -> {
            boolean revising = rs.getBoolean("revising");
            String status = rs.getString("status");
            return new Quote(rs.getObject("id", UUID.class), rs.getString("quote_number"), rs.getString("kind"),
                    rs.getString("base_number"), forCustomer && revising ? "CHANGES_REQUESTED" : status,
                    rs.getInt("revision"), revising, instant(rs, "valid_until"), instant(rs, "sent_at"),
                    rs.getString("address_label"), rs.getObject("request_key", UUID.class),
                    revising ? rs.getString("revision_cause") : null, revising ? rs.getString("revision_note") : null);
        });
        List<OrderRow> rows = new ArrayList<>();
        jdbc.query(ORDERS, params, rs -> {
            UUID contractId = rs.getObject("contract_id", UUID.class);
            Date signBy = rs.getDate("sign_by");
            Contract contract = contractId == null ? null : new Contract(contractId, rs.getString("contract_number"),
                    rs.getString("contract_status"), rs.getInt("contract_revision"),
                    signBy == null ? null : signBy.toLocalDate(), instant(rs, "contract_sent_at"));
            rows.add(new OrderRow(rs.getObject("id", UUID.class), rs.getString("order_number"), rs.getString("status"),
                    rs.getBigDecimal("total_amount"), rs.getString("currency"), rs.getString("quote_number"),
                    contract));
        });
        Map<UUID, List<Amendment>> amendments = new HashMap<>();
        if (!rows.isEmpty()) {
            jdbc.query(AMENDMENTS, Map.of("orders", rows.stream().map(OrderRow::id).toList()), rs -> {
                amendments.computeIfAbsent(rs.getObject("order_id", UUID.class), k -> new ArrayList<>())
                        .add(new Amendment(rs.getString("quote_number"), instant(rs, "applied_at")));
            });
        }
        List<Order> orders = rows.stream().map(r -> new Order(r.id(), r.number(), r.status(), r.total(), r.currency(),
                r.quoteNumber(), r.contract(), amendments.getOrDefault(r.id(), List.of()))).toList();
        return new Dossier(quotes, orders);
    }

    private record OrderRow(UUID id, String number, String status, java.math.BigDecimal total, String currency,
                            String quoteNumber, Contract contract) {
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp at = rs.getTimestamp(column);
        return at == null ? null : at.toInstant();
    }
}
