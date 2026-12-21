package com.stockflow.order.internal.repository;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * The price tiers a change of the margin policy could move (ADR-0021; THIET-KE k.1b, impact preview): the tiers of the
 * DRAFT quotes not waiting for a price review - a review waiting has its prices and bands captured already - on the
 * lines that are priced (a SKU and cartons; a KEEP line of an amendment repeats the signed price and is not priced
 * again). One statement.
 */
@Repository
public class DraftQuoteTiers {

    /** One tier: from {@code cartons} cartons, {@code unitPrice} per piece. */
    public record DraftTier(UUID quoteId, String quoteNumber, UUID customerId, UUID salesOwnerId, String sku,
                            int cartons, BigDecimal unitPrice) {
    }

    @PersistenceContext
    private EntityManager entityManager;

    public List<DraftTier> all() {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                SELECT q.id, q.quote_number, q.customer_id, q.sales_owner_id, l.sku, t.min_quantity, t.unit_price
                  FROM ordering.quote q
                  JOIN ordering.quote_line l ON l.quote_id = q.id
                  JOIN ordering.quote_price_tier t ON t.quote_line_id = l.id
                 WHERE q.status = 'DRAFT' AND q.price_review = 'NONE'
                   AND l.sku IS NOT NULL AND l.cartons IS NOT NULL
                   AND l.line_role IS DISTINCT FROM 'KEEP'
                 ORDER BY q.quote_number, l.line_no, t.min_quantity
                """).getResultList();
        return rows.stream().map(r -> new DraftTier((UUID) r[0], (String) r[1], (UUID) r[2], (UUID) r[3],
                (String) r[4], ((Number) r[5]).intValue(), (BigDecimal) r[6])).toList();
    }

    /**
     * The DRAFT quotes not waiting for a price review with a line of {@code sku} not priced yet (B2.3: what a cost newly
     * published can price), oldest number first. A KEEP line is never priced again.
     */
    public List<UUID> unpricedDraftsOf(String sku) {
        @SuppressWarnings("unchecked")
        List<Object> rows = entityManager.createNativeQuery("""
                SELECT DISTINCT q.id, q.quote_number
                  FROM ordering.quote q
                  JOIN ordering.quote_line l ON l.quote_id = q.id
                 WHERE q.status = 'DRAFT' AND q.price_review = 'NONE'
                   AND l.sku = :sku AND l.cartons IS NOT NULL
                   AND l.line_role IS DISTINCT FROM 'KEEP'
                   AND NOT EXISTS (SELECT 1 FROM ordering.quote_price_tier t WHERE t.quote_line_id = l.id)
                 ORDER BY q.quote_number
                """).setParameter("sku", sku).getResultList();
        return rows.stream().map(r -> (UUID) ((Object[]) r)[0]).toList();
    }
}
