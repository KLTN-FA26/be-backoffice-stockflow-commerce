-- =============================================================================
-- ordering: the batch an order stands on expired plates by must print with them (QUYET-DINH-16-12 C8 P4;
-- SOAT-CODE-15). Module: order. Java reads the same function (PlateUsageQuery.expiryClaim -> PlateSet.ExpiryClaim).
--
--   ordering.order_has_batch_printing(order, set) (new; replaces order_has_batch_to_produce(order), dropped)
--       a delivery batch of the order's live contract, not released, not in production, carrying a line whose SKU
--       prints with the set - a SKU of the set, or of a live set built on it (the same SKUs plate_set_expiry_standing
--       reads); an order with no batches yet: nothing of it in production and a line of such a SKU. A batch left with
--       only other SKUs no longer lets the company bear a remake the order will never print with.
--   ordering.plate_set_expiry_standing (V20270420002860's function, reads the new one)
-- No rows change: the functions are read at a remake's birth only.
-- =============================================================================

CREATE FUNCTION ordering.order_has_batch_printing(order_id uuid, set_id uuid) RETURNS boolean
    LANGUAGE sql STABLE
    AS $$
    WITH printing AS (
        SELECT p.sku FROM ordering.plate_set_sku p WHERE p.plate_set_id = $2
        UNION
        SELECT p.sku FROM ordering.plate_set b JOIN ordering.plate_set_sku p ON p.plate_set_id = b.id
         WHERE b.base_set_id = $2 AND b.status <> 'RETIRED')
    SELECT CASE
        WHEN EXISTS (SELECT 1 FROM ordering.sales_contract c JOIN ordering.delivery_batch b ON b.contract_id = c.id
                      WHERE c.order_id = $1 AND c.status <> 'CANCELLED')
        THEN EXISTS (SELECT 1 FROM ordering.sales_contract c JOIN ordering.delivery_batch b ON b.contract_id = c.id
                      WHERE c.order_id = $1 AND c.status <> 'CANCELLED'
                        AND NOT EXISTS (SELECT 1 FROM ordering.delivery_batch_release r
                                         WHERE r.delivery_batch_id = b.id)
                        AND NOT EXISTS (SELECT 1 FROM ordering.production_order po
                                         WHERE po.delivery_batch_id = b.id AND po.production_started_at IS NOT NULL
                                           AND po.status <> 'CANCELLED')
                        AND EXISTS (SELECT 1 FROM ordering.delivery_batch_line bl
                                      JOIN ordering.order_line ol ON ol.id = bl.order_line_id
                                      JOIN printing p ON p.sku = ol.sku
                                     WHERE bl.delivery_batch_id = b.id))
        ELSE NOT EXISTS (SELECT 1 FROM ordering.production_order po
                          WHERE po.sales_order_id = $1 AND po.production_started_at IS NOT NULL
                            AND po.status <> 'CANCELLED')
             AND EXISTS (SELECT 1 FROM ordering.order_line ol JOIN printing p ON p.sku = ol.sku
                          WHERE ol.order_id = $1)
    END
$$;

COMMENT ON FUNCTION ordering.order_has_batch_printing(uuid, uuid) IS 'QUYET-DINH-16-12 C7 U3, C8 P4: the order still has a batch to produce that prints with set set_id - a batch of its live contract not released, not in production, carrying a SKU of the set or of a live set built on it; with no batches yet, nothing of it in production and a line of such a SKU. Read by plate_set_expiry_standing and PlateUsageQuery.expiryClaim.';

CREATE OR REPLACE FUNCTION ordering.plate_set_expiry_standing(set_id uuid, quote_id uuid, order_id uuid) RETURNS boolean
    LANGUAGE sql STABLE
    AS $$
    WITH kept AS (SELECT ordering.plate_set_keep_until(set_id) AS until),
         printing AS (
            SELECT p.sku FROM ordering.plate_set_sku p WHERE p.plate_set_id = set_id
            UNION
            SELECT p.sku FROM ordering.plate_set b JOIN ordering.plate_set_sku p ON p.plate_set_id = b.id
             WHERE b.base_set_id = set_id AND b.status <> 'RETIRED')
    SELECT coalesce((SELECT k.until IS NOT NULL FROM kept k), FALSE)
       AND num_nonnulls(quote_id, order_id) = 1
       AND (quote_id IS NULL OR EXISTS (
            SELECT 1 FROM ordering.quote q, kept k
             WHERE q.id = quote_id AND q.status IN ('SENT', 'ACCEPTED') AND q.sent_at IS NOT NULL
               AND (q.sent_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date <= k.until
               AND EXISTS (SELECT 1 FROM ordering.quote_line l JOIN printing p ON p.sku = l.sku
                            WHERE l.quote_id = q.id)))
       AND (order_id IS NULL OR EXISTS (
            SELECT 1 FROM ordering.customer_order o, kept k
             WHERE o.id = order_id
               AND o.status NOT IN ('DELIVERED', 'RETURNED', 'REFUNDED', 'PARTIALLY_REFUNDED', 'COMPLETED', 'CANCELLED',
                                    'CLOSED')
               AND ordering.order_has_batch_printing(o.id, set_id)
               AND EXISTS (SELECT 1 FROM ordering.order_line l JOIN printing p ON p.sku = l.sku
                            WHERE l.order_id = o.id)
               AND coalesce((SELECT min((q.sent_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date) FROM ordering.quote q
                              WHERE q.converted_order_id = o.id AND q.sent_at IS NOT NULL),
                            (o.created_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date) <= k.until))
$$;

COMMENT ON FUNCTION ordering.plate_set_expiry_standing(uuid, uuid, uuid) IS 'SOAT-LUONG-A A2, SOAT-CODE-12 F3, SOAT-CODE-14 U3, SOAT-CODE-15 P4: the quote (SENT or ACCEPTED, sent by the keep-until day) or the order (live, with a batch still to produce that prints with the set - order_has_batch_printing -, agreed by the keep-until day; the one that carried the making too, only then) named stands on expired set set_id through a SKU printing with it. Java twin: PlateSet.ExpiryClaim. Read by tg_plate_set_expired_borne.';

DROP FUNCTION ordering.order_has_batch_to_produce(uuid);
