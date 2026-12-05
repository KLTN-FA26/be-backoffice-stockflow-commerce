package com.stockflow.invoicing.internal.repository;

import com.stockflow.invoicing.api.IssuedEInvoices;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** The invoicing module's answer to {@link IssuedEInvoices}: one statement, issued invoices only. */
@Component
class IssuedEInvoicesAdapter implements IssuedEInvoices {

    private final NamedParameterJdbcTemplate jdbc;

    IssuedEInvoicesAdapter(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional(readOnly = true)
    public java.util.List<IssuedEInvoice> recentEInvoices(UUID customerId, String q, int limit) {
        if (customerId == null) {
            return java.util.List.of();
        }
        String needle = q == null || q.isBlank() ? null : "%" + q.strip().toLowerCase(java.util.Locale.ROOT) + "%";
        Map<String, Object> params = new java.util.HashMap<>();
        params.put("customer", customerId);
        params.put("limit", Math.max(1, Math.min(limit, 50)));
        if (needle != null) {
            params.put("q", needle);
        }
        return jdbc.query("""
                SELECT e.id, e.customer_id, e.code, e.status FROM invoicing.einvoice e
                 WHERE e.customer_id = :customer AND e.status IN ('ISSUED', 'REPLACED') AND """
                + EInvoiceQueriesAdapter.signatureHolds("e") + (needle == null ? "" : " AND lower(e.code) LIKE :q")
                + " ORDER BY e.created_at DESC, e.id DESC LIMIT :limit", params,
                (rs, n) -> new IssuedEInvoice(rs.getObject("id", UUID.class), rs.getObject("customer_id", UUID.class),
                        rs.getString("code"), rs.getString("status")));
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<IssuedEInvoice> find(UUID einvoiceId) {
        if (einvoiceId == null) {
            return Optional.empty();
        }
        return jdbc.query("""
                SELECT e.id, e.customer_id, e.code, e.status FROM invoicing.einvoice e
                 WHERE e.id = :id AND e.status IN ('ISSUED', 'REPLACED') AND """
                + EInvoiceQueriesAdapter.signatureHolds("e"), Map.of("id", einvoiceId),
                (rs, n) -> new IssuedEInvoice(rs.getObject("id", UUID.class), rs.getObject("customer_id", UUID.class),
                        rs.getString("code"), rs.getString("status"))).stream().findFirst();
    }

    private static final String CARD_COLUMNS = """
            SELECT e.id, e.customer_id, e.code, e.status, e.order_id, e.order_number, e.template_code, e.symbol,
                   e.invoice_number, e.issue_date, e.currency, e.subtotal, e.tax_total, e.grand_total,
                   e.xml_file_key IS NOT NULL AS has_xml, e.pdf_file_key IS NOT NULL AS has_pdf
              FROM invoicing.einvoice e
            """;

    @Override
    @Transactional(readOnly = true)
    public Optional<Card> card(UUID einvoiceId) {
        if (einvoiceId == null) {
            return Optional.empty();
        }
        return jdbc.query(CARD_COLUMNS + " WHERE e.id = :id AND e.status IN ('ISSUED', 'REPLACED') AND "
                + EInvoiceQueriesAdapter.signatureHolds("e"), Map.of("id", einvoiceId), IssuedEInvoicesAdapter::card)
                .stream().findFirst();
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, java.util.List<Card>> cardsOfOrders(java.util.Collection<UUID> orderIds) {
        if (orderIds == null || orderIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, java.util.List<Card>> found = new java.util.LinkedHashMap<>();
        jdbc.query(CARD_COLUMNS + " WHERE e.order_id IN (:orders) AND e.status IN ('ISSUED', 'REPLACED') AND "
                        + EInvoiceQueriesAdapter.signatureHolds("e")
                        + " ORDER BY e.issue_date NULLS LAST, e.created_at, e.id", Map.of("orders", orderIds),
                IssuedEInvoicesAdapter::card)
                .forEach(card -> found.computeIfAbsent(card.orderId(), k -> new java.util.ArrayList<>()).add(card));
        return found;
    }

    private static Card card(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new Card(rs.getObject("id", UUID.class), rs.getObject("customer_id", UUID.class),
                rs.getString("code"), rs.getString("status"), rs.getObject("order_id", UUID.class),
                rs.getString("order_number"), rs.getString("template_code"), rs.getString("symbol"),
                (Integer) rs.getObject("invoice_number"), rs.getObject("issue_date", java.time.LocalDate.class),
                rs.getString("currency"), rs.getBigDecimal("subtotal"), rs.getBigDecimal("tax_total"),
                rs.getBigDecimal("grand_total"), rs.getBoolean("has_xml"), rs.getBoolean("has_pdf"));
    }
}
