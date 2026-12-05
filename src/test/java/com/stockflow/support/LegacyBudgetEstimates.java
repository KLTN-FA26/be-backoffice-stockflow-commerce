package com.stockflow.support;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

/**
 * A quote's shipping estimates as the vehicle budget wrote them until 2026-12-05 (V20270204000220 - V20270323000100):
 * every estimate row of the quote rewritten as a BUDGET row of the same offer - the route, the contingency, the budget
 * and each line's budget per carton in its JSON - and no DISTANCE row left. For the tests of a quote estimated, waiting
 * or sent before the vehicle budget went (owner rule: never block the quote flow).
 *
 * <p>The table is append-only, so its trigger is set aside ({@code session_replication_role = replica}) for this one
 * rewrite of a test's own rows; the CHECK constraints still hold the rows written.</p>
 */
public final class LegacyBudgetEstimates {

    private LegacyBudgetEstimates() {
    }

    /**
     * Rewrites the quote's estimates.
     *
     * @param withDistanceFee whether the rows keep the fee by distance they had (a BUDGET row written from 2026-12-03),
     *                        or say nothing of it (one written before the fee by distance existed)
     */
    public static void rewrite(JdbcTemplate jdbc, TransactionTemplate tx, UUID quoteId, boolean withDistanceFee) {
        String freight = withDistanceFee
                ? "freight_policy_id, freight_policy_version, freight_status, freight_km, freight_band_code, "
                        + "freight_batches, freight_fee, freight_origin_key"
                : "NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL";
        tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            jdbc.update("CREATE TEMP TABLE legacy_estimate ON COMMIT DROP AS SELECT * FROM "
                    + "ordering.quote_shipping_estimate WHERE quote_id = ?", quoteId);
            jdbc.update("DELETE FROM ordering.quote_shipping_estimate WHERE quote_id = ?", quoteId);
            jdbc.update("""
                    INSERT INTO ordering.quote_shipping_estimate (id, quote_id, revision, kind, lines_fingerprint,
                        planned_delivery_batches, cartons, volume_m3, weight_kg, missing, whole_vehicles,
                        per_batch_vehicles, method, origin_warehouse_id, delivery_province_code, route_kind,
                        contingency_percent, status, not_priced_reason, estimated_cost, budget, batches, line_budgets,
                        shipping_fee, surcharges, computed_by, computed_at, created_at, freight_policy_id,
                        freight_policy_version, freight_status, freight_km, freight_band_code, freight_batches,
                        freight_fee, freight_origin_key)
                    SELECT gen_random_uuid(), quote_id, revision, kind, lines_fingerprint, planned_delivery_batches,
                        cartons, volume_m3, weight_kg, missing, NULL, NULL, 'BUDGET', origin_warehouse_id,
                        delivery_province_code, 'INTRA_PROVINCE', 10.00, 'PRICED', NULL, 1000000, 1100000, '[]',
                        (SELECT jsonb_agg(x || '{"budgetShare": 550000, "budgetPerCarton": 91666.6667,
                                                  "budgetSurchargePerCarton": 91667}'::jsonb)
                           FROM jsonb_array_elements(e.line_budgets) x),
                        shipping_fee, surcharges, computed_by, computed_at, created_at, %s
                      FROM legacy_estimate e""".formatted(freight));
        });
    }
}
