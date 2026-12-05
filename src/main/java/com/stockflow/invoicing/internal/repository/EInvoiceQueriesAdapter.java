package com.stockflow.invoicing.internal.repository;

import com.stockflow.invoicing.internal.domain.EInvoiceQueries;
import com.stockflow.invoicing.internal.domain.EInvoiceStatus;
import com.stockflow.invoicing.internal.domain.EInvoiceType;
import com.stockflow.invoicing.internal.domain.TaxRateTotal;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * {@link EInvoiceQueries} over {@code invoicing.einvoice}: the accountant's list in one statement, the period register in
 * two (the invoices, then their amounts by VAT rate for the same period). Every value a caller gives is bound, never concatenated; the only text built here is the fixed column
 * predicates.
 */
@Repository
class EInvoiceQueriesAdapter implements EInvoiceQueries {

    /**
     * What the customer is shown of its invoices (audit r3 EINV-5; decision §3 HĐ-8: "Chữ ký sai thì báo Kế toán ngay,
     * không gửi khách hoá đơn lỗi"): an issued invoice whose seller's signature does not hold is announced to the
     * accountants and replaced, and the buyer is never mailed it ({@code EInvoice.Snapshot#sendableToBuyer}). Listed on
     * the portal and downloadable there, it was sent to the customer all the same, by another road. The one predicate
     * for every customer-facing read - the list, its count, one invoice, its files, the replacement links and the
     * chat's invoice card - over the comma-joined {@code warnings} column, matched as a whole code.
     *
     * @param alias the table's alias in the statement, or empty for none
     */
    static String signatureHolds(String alias) {
        String column = alias.isEmpty() ? "warnings" : alias + ".warnings";
        return "(',' || COALESCE(" + column + ", '') || ',') NOT LIKE '%,SIGNATURE_INVALID,%'";
    }

    private static final String LIST_COLUMNS = """
            id, code, type, status, adjusted, order_id, order_number, shipment_id, shipment_code, customer_id,
            buyer_name, buyer_tax_code, issue_date, issue_due_at, template_code, symbol, invoice_number, subtotal,
            tax_total, grand_total, warnings, rejection_code, issued_at, correction_basis, reversed_at,
            delivered_on""";

    private static final RowMapper<Listing> LISTING = (row, n) -> new Listing(row.getObject("id", UUID.class),
            row.getString("code"), EInvoiceType.valueOf(row.getString("type")),
            EInvoiceStatus.valueOf(row.getString("status")), row.getBoolean("adjusted"),
            row.getObject("order_id", UUID.class), row.getString("order_number"),
            row.getObject("shipment_id", UUID.class), row.getString("shipment_code"),
            row.getObject("customer_id", UUID.class), row.getString("buyer_name"), row.getString("buyer_tax_code"),
            row.getObject("issue_date", LocalDate.class), row.getTimestamp("issue_due_at").toInstant(),
            row.getString("template_code"), row.getString("symbol"), row.getObject("invoice_number", Integer.class),
            row.getBigDecimal("subtotal"), row.getBigDecimal("tax_total"), row.getBigDecimal("grand_total"),
            row.getString("warnings"), row.getString("rejection_code"),
            row.getTimestamp("issued_at") == null ? null : row.getTimestamp("issued_at").toInstant(),
            row.getString("correction_basis"),
            row.getTimestamp("reversed_at") == null ? null : row.getTimestamp("reversed_at").toInstant(),
            row.getObject("delivered_on", LocalDate.class));

    private final JdbcTemplate jdbc;

    EInvoiceQueriesAdapter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<Listing> list(Filter filter, int offset, int limit) {
        List<Object> arguments = new ArrayList<>();
        String where = where(filter, arguments);
        arguments.add(limit);
        arguments.add(offset);
        // The invoice changed last first, under every filter (WF-05, owner decision SORT-COL-0303): it was "what still
        // has to be issued, the nearest deadline first", which buried the invoice just issued or corrected. The deadline
        // is a column of the row and a filter (dueBefore), not the order. The text block's common indentation is
        // stripped, so the space before ORDER BY is spelled out.
        return jdbc.query("SELECT " + LIST_COLUMNS + " FROM invoicing.einvoice" + where + " " + """
                 ORDER BY coalesce(last_modified_at, created_at) DESC, id DESC
                 LIMIT ? OFFSET ?""", LISTING, arguments.toArray());
    }

    @Override
    public long count(Filter filter) {
        List<Object> arguments = new ArrayList<>();
        Long count = jdbc.queryForObject("SELECT count(*) FROM invoicing.einvoice" + where(filter, arguments),
                Long.class, arguments.toArray());
        return count == null ? 0 : count;
    }

    /**
     * A set of ids as one Postgres array literal, bound as a single parameter and cast in the statement: a reach may
     * name every unowned customer, more ids than one placeholder each would allow. Only UUIDs are written into it.
     */
    static String uuidArray(java.util.Collection<UUID> ids) {
        return ids.stream().map(UUID::toString).collect(java.util.stream.Collectors.joining(",", "{", "}"));
    }

    @Override
    public java.util.Optional<UUID> customerOf(UUID invoiceId) {
        return jdbc.queryForList("SELECT customer_id FROM invoicing.einvoice WHERE id = ?", UUID.class, invoiceId)
                .stream().findFirst();
    }

    @Override
    public List<Listing> correctionsOf(UUID invoiceId) {
        return jdbc.query("SELECT " + LIST_COLUMNS + " FROM invoicing.einvoice" + " " + """
                 WHERE original_einvoice_id = ?
                    OR id IN (SELECT einvoice_id FROM invoicing.einvoice_adjustment_listing
                               WHERE listed_einvoice_id = ?)
                 ORDER BY created_at, id""", LISTING, invoiceId, invoiceId);
    }

    private static String where(Filter filter, List<Object> arguments) {
        List<String> predicates = new ArrayList<>();
        if (filter.status() != null) {
            predicates.add("status = ?");
            arguments.add(filter.status().name());
        }
        if (filter.type() != null) {
            predicates.add("type = ?");
            arguments.add(filter.type().name());
        }
        if (filter.orderId() != null) {
            predicates.add("order_id = ?");
            arguments.add(filter.orderId());
        }
        if (filter.customerId() != null) {
            predicates.add("customer_id = ?");
            arguments.add(filter.customerId());
        }
        if (filter.issuedFrom() != null) {
            predicates.add("issue_date >= ?");
            arguments.add(java.sql.Date.valueOf(filter.issuedFrom()));
        }
        if (filter.issuedTo() != null) {
            predicates.add("issue_date <= ?");
            arguments.add(java.sql.Date.valueOf(filter.issuedTo()));
        }
        if (filter.dueBefore() != null) {
            predicates.add("status IN ('DRAFT', 'REJECTED', 'SUBMITTING') AND issue_due_at < ?");
            arguments.add(Timestamp.from(filter.dueBefore()));
        }
        if (filter.submittedBefore() != null) {
            predicates.add("status = 'SUBMITTING' AND submitted_at < ?");
            arguments.add(Timestamp.from(filter.submittedBefore()));
        }
        if (filter.customerIn() != null) {
            // The reader's reach (role screens C-I). An empty one matches nothing - never "no restriction" - though the
            // service answers it with an empty page before asking.
            predicates.add("customer_id = ANY (CAST(? AS uuid[]))");
            arguments.add(uuidArray(filter.customerIn()));
        }
        if (filter.warning() != null) {
            // The column holds the codes comma-joined: matched as a whole code, never as part of another. WF-05 Q-10:
            // "issued late" is ISSUED_LATE, which ck_einvoice_issued_late ties to the dates.
            predicates.add("(',' || warnings || ',') LIKE ?");
            arguments.add("%," + filter.warning().name() + ",%");
        }
        return predicates.isEmpty() ? "" : " WHERE " + String.join(" AND ", predicates);
    }

    @Override
    public List<Listing> issuedTo(UUID customerId, UUID orderId, int offset, int limit) {
        List<Object> arguments = new ArrayList<>(List.of(customerId));
        String byOrder = byOrder(orderId, arguments);
        arguments.add(limit);
        arguments.add(offset);
        return jdbc.query("SELECT " + LIST_COLUMNS + " FROM invoicing.einvoice WHERE customer_id = ?"
                + " AND status IN ('ISSUED', 'REPLACED') AND " + signatureHolds("") + byOrder + " " + """
                ORDER BY issue_date DESC, issued_at DESC, id
                LIMIT ? OFFSET ?""", LISTING, arguments.toArray());
    }

    /**
     * The order as one more predicate under the customer's, never instead of it: another customer's order finds
     * nothing. Added only when asked, so the plan of the unfiltered list is the one it always was
     * ({@code ix_einvoice_order} serves the filtered one).
     */
    private static String byOrder(UUID orderId, List<Object> arguments) {
        if (orderId == null) {
            return "";
        }
        arguments.add(orderId);
        return " AND order_id = ?";
    }

    @Override
    public long countIssuedTo(UUID customerId, UUID orderId) {
        List<Object> arguments = new ArrayList<>(List.of(customerId));
        Long count = jdbc.queryForObject("SELECT count(*) FROM invoicing.einvoice WHERE customer_id = ?"
                + " AND status IN ('ISSUED', 'REPLACED') AND " + signatureHolds("") + byOrder(orderId, arguments),
                Long.class,
                arguments.toArray());
        return count == null ? 0 : count;
    }

    @Override
    public Map<UUID, Replacements> replacementsOf(UUID customerId, java.util.Collection<UUID> invoiceIds) {
        if (invoiceIds.isEmpty()) {
            return Map.of();
        }
        // One statement for the page. Both sides are held to what the portal lists - the customer's own, ISSUED or
        // REPLACED - so a replacement still a draft or at the provider is never named (ix_einvoice_original serves the
        // look-up of the replacement). An original is replaced at most once: a REPLACED invoice is no longer in force
        // and tg_einvoice_original_in_force refuses a second replacement of it; LIMIT 1 only keeps that an assumption
        // the statement does not depend on.
        Map<UUID, Replacements> links = new HashMap<>();
        jdbc.query("""
                SELECT i.id, o.id AS replaces_id, o.code AS replaces_code, r.id AS replaced_by_id,
                       r.code AS replaced_by_code
                  FROM invoicing.einvoice i
                  LEFT JOIN invoicing.einvoice o
                         ON i.type = 'REPLACEMENT' AND o.id = i.original_einvoice_id AND o.customer_id = i.customer_id
                        AND o.status IN ('ISSUED', 'REPLACED') AND """ + signatureHolds("o") + """

                  LEFT JOIN LATERAL (SELECT x.id, x.code FROM invoicing.einvoice x
                                      WHERE x.original_einvoice_id = i.id AND x.type = 'REPLACEMENT'
                                        AND x.customer_id = i.customer_id AND x.status IN ('ISSUED', 'REPLACED')
                                        AND """ + signatureHolds("x") + """

                                      ORDER BY x.issued_at, x.id
                                      LIMIT 1) r ON TRUE
                 WHERE i.id = ANY (?) AND i.customer_id = ?
                   AND (o.id IS NOT NULL OR r.id IS NOT NULL)""",
                ps -> {
                    ps.setArray(1, ps.getConnection().createArrayOf("uuid", invoiceIds.toArray()));
                    ps.setObject(2, customerId);
                },
                row -> {
                    UUID replacesId = row.getObject("replaces_id", UUID.class);
                    UUID replacedById = row.getObject("replaced_by_id", UUID.class);
                    links.put(row.getObject("id", UUID.class), new Replacements(
                            replacesId == null ? null : new Reference(replacesId, row.getString("replaces_code")),
                            replacedById == null ? null
                                    : new Reference(replacedById, row.getString("replaced_by_code"))));
                });
        return links;
    }

    @Override
    public java.util.Optional<Listing> findIssuedTo(UUID customerId, UUID id) {
        return jdbc.query("SELECT " + LIST_COLUMNS + " FROM invoicing.einvoice " + """
                WHERE id = ? AND customer_id = ? AND status IN ('ISSUED', 'REPLACED') AND """ + signatureHolds(""),
                LISTING, id,
                customerId).stream().findFirst();
    }

    @Override
    public java.util.Set<UUID> invoicedAmong(java.util.Collection<UUID> shipmentIds) {
        if (shipmentIds.isEmpty()) {
            return java.util.Set.of();
        }
        java.util.Set<UUID> invoiced = new java.util.HashSet<>();
        jdbc.query("""
                SELECT DISTINCT i.shipment_id FROM invoicing.einvoice i
                 WHERE i.shipment_id = ANY (?) AND i.status = 'ISSUED' AND i.type <> 'ADJUSTMENT'
                   AND i.reversed_at IS NULL
                   AND NOT EXISTS (SELECT 1 FROM invoicing.einvoice r
                                    WHERE r.shipment_id = i.shipment_id AND r.type = 'ADJUSTMENT'
                                      AND r.correction_basis = 'DELIVERY_FAILED'
                                      AND r.status IN ('DRAFT', 'SUBMITTING', 'REJECTED'))""",
                ps -> ps.setArray(1, ps.getConnection().createArrayOf("uuid", shipmentIds.toArray())),
                row -> { invoiced.add(row.getObject(1, UUID.class)); });
        return invoiced;
    }

    @Override
    public boolean shippingFeeInvoiceUnissued(UUID orderId) {
        Boolean unissued = jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM invoicing.einvoice
                                WHERE order_id = ? AND shipment_id IS NULL AND type = 'ORIGINAL'
                                  AND status IN ('DRAFT', 'SUBMITTING', 'REJECTED'))""",
                Boolean.class, orderId);
        return Boolean.TRUE.equals(unissued);
    }

    @Override
    public List<RegisterEntry> register(LocalDate from, LocalDate to) {
        // One statement for every invoice of the period, not one per invoice: a month's register is read in two.
        Map<UUID, List<TaxRateTotal>> byRate = new HashMap<>();
        jdbc.query("""
                SELECT l.einvoice_id, l.tax_rate, sum(l.amount) AS amount, sum(l.tax_amount) AS tax_amount
                  FROM invoicing.einvoice_line l
                  JOIN invoicing.einvoice i ON i.id = l.einvoice_id
                 WHERE i.status IN ('ISSUED', 'REPLACED') AND i.issue_date BETWEEN ? AND ? AND l.kind <> 'NOTE'
                 GROUP BY l.einvoice_id, l.tax_rate
                 ORDER BY l.einvoice_id, l.tax_rate""",
                (java.sql.ResultSet row) -> {
                    byRate.computeIfAbsent(row.getObject("einvoice_id", UUID.class), id -> new ArrayList<>())
                            .add(new TaxRateTotal(row.getBigDecimal("tax_rate"), row.getBigDecimal("amount"),
                                    row.getBigDecimal("tax_amount")));
                },
                java.sql.Date.valueOf(from), java.sql.Date.valueOf(to));
        return jdbc.query("""
                SELECT i.id, i.template_code, i.symbol, i.invoice_number, i.issue_date, i.type, i.status, i.adjusted,
                       i.buyer_name, i.buyer_tax_code, i.buyer_address, i.order_number, i.subtotal, i.tax_total,
                       i.grand_total, i.tax_authority_code, i.lookup_code,
                       o.template_code || o.symbol || ' ' || o.invoice_number AS original_reference
                  FROM invoicing.einvoice i
                  LEFT JOIN invoicing.einvoice o ON o.id = i.original_einvoice_id
                 WHERE i.status IN ('ISSUED', 'REPLACED') AND i.issue_date BETWEEN ? AND ?
                 ORDER BY i.template_code, i.symbol, i.invoice_number""",
                (row, n) -> new RegisterEntry(row.getString("template_code"), row.getString("symbol"),
                        row.getInt("invoice_number"), row.getObject("issue_date", LocalDate.class),
                        EInvoiceType.valueOf(row.getString("type")), EInvoiceStatus.valueOf(row.getString("status")),
                        row.getBoolean("adjusted"), row.getString("buyer_name"), row.getString("buyer_tax_code"),
                        row.getString("buyer_address"), row.getString("order_number"), row.getBigDecimal("subtotal"),
                        row.getBigDecimal("tax_total"), row.getBigDecimal("grand_total"),
                        row.getString("tax_authority_code"), row.getString("lookup_code"),
                        row.getString("original_reference"),
                        byRate.getOrDefault(row.getObject("id", UUID.class), List.of())),
                java.sql.Date.valueOf(from), java.sql.Date.valueOf(to));
    }
}
