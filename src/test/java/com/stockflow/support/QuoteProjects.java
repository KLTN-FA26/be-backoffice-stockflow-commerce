package com.stockflow.support;

import com.stockflow.order.internal.service.Quotes;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * A quote is drawn up for one design project (flow audit 2026-12-03 §2): the project a test's quote is drawn up for is
 * the one its SKUs' designs are in now, read the way {@code tg_quote_line_in_project} reads it. A draft with no line
 * (a refusal under test) takes the customer's test project ({@link ReferenceRows#designProject}).
 */
public final class QuoteProjects {

    private QuoteProjects() {
    }

    /** {@code new Quotes.Create(requestId, customerId, draft)} as it was, with the project of the draft's SKUs. */
    public static Quotes.Create create(JdbcTemplate jdbc, UUID requestId, UUID customerId, Quotes.Draft draft) {
        return new Quotes.Create(requestId, customerId, projectOf(jdbc, customerId, draft), draft);
    }

    /** The project of the draft's first SKU; the customer's test project when it has none. */
    public static UUID projectOf(JdbcTemplate jdbc, UUID customerId, Quotes.Draft draft) {
        List<Quotes.Line> lines = draft == null || draft.lines() == null ? List.of() : draft.lines();
        return lines.isEmpty() ? ReferenceRows.designProject(jdbc, customerId) : ofSku(jdbc, customerId,
                lines.getFirst().sku());
    }

    /**
     * The project a SKU's design is in now, when it is a project of {@code customerId}; else the customer's test project,
     * so a refusal under test (another customer's SKU, a stock variant) is still the refusal of the SKU.
     */
    public static UUID ofSku(JdbcTemplate jdbc, UUID customerId, String sku) {
        List<UUID> found = jdbc.queryForList("""
                SELECT d.project_id FROM product.customer_skus cs
                  JOIN design.design_snapshot s ON s.id = cs.design_snapshot_id
                  JOIN design.design_draft d ON d.id = s.draft_id
                  JOIN design.design_project p ON p.id = d.project_id AND p.customer_id = ?
                 WHERE upper(cs.sku) = upper(?)""", UUID.class, customerId, sku == null ? "" : sku.strip());
        return found.isEmpty() ? ReferenceRows.designProject(jdbc, customerId) : found.getFirst();
    }
}
