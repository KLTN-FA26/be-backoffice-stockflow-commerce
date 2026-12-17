-- =============================================================================
-- ordering: an order agreed by the plates' keep-until day stands on their expiry while it still has a batch to produce
-- (QUYET-DINH-16-12 C7 U3; LUONG-NGHIEP-VU 4.3, row "Khuôn hết hạn sau khi báo giá đã gửi, hoặc sau khi khách chấp
-- nhận"; SOAT-CODE-14). Module: order. Java says it first (PlateSet.ExpiryClaim, read by PlateSetService.remake from
-- PlateUsageQuery.expiryClaim).
--
--   ordering.order_has_batch_to_produce(order) (new)
--       a delivery batch of the order's live contract that is not released and has no production order in
--       production; an order with no batches yet (no live contract, or none drawn up): no production order of it in
--       production. The one statement of it, read by the function below and by PlateUsageQuery.expiryClaim.
--   ordering.plate_set_expiry_standing (V20270420002820's function, the order branch changed)
--       an order stands while it has a batch to produce - an earlier batch produced before the plates expired no longer
--       keeps it out - and the order that carried the making is no longer refused as such: it stands only in that same
--       case. The quote branch is unchanged. tg_plate_set_expired_borne reads it as before.
-- No rows change: the function is read at a remake's birth only.
-- =============================================================================

CREATE FUNCTION ordering.order_has_batch_to_produce(order_id uuid) RETURNS boolean
    LANGUAGE sql STABLE
    AS $$
    SELECT CASE
        WHEN EXISTS (SELECT 1 FROM ordering.sales_contract c JOIN ordering.delivery_batch b ON b.contract_id = c.id
                      WHERE c.order_id = $1 AND c.status <> 'CANCELLED')
        THEN EXISTS (SELECT 1 FROM ordering.sales_contract c JOIN ordering.delivery_batch b ON b.contract_id = c.id
                      WHERE c.order_id = $1 AND c.status <> 'CANCELLED'
                        AND NOT EXISTS (SELECT 1 FROM ordering.delivery_batch_release r
                                         WHERE r.delivery_batch_id = b.id)
                        AND NOT EXISTS (SELECT 1 FROM ordering.production_order po
                                         WHERE po.delivery_batch_id = b.id AND po.production_started_at IS NOT NULL
                                           AND po.status <> 'CANCELLED'))
        ELSE NOT EXISTS (SELECT 1 FROM ordering.production_order po
                          WHERE po.sales_order_id = $1 AND po.production_started_at IS NOT NULL
                            AND po.status <> 'CANCELLED')
    END
$$;

COMMENT ON FUNCTION ordering.order_has_batch_to_produce(uuid) IS 'QUYET-DINH-16-12 C7 U3: the order still has a batch to produce - a batch of its live contract not released and not in production; with no batches yet, nothing of it in production. Read by plate_set_expiry_standing and PlateUsageQuery.expiryClaim.';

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
               AND ordering.order_has_batch_to_produce(o.id)
               AND EXISTS (SELECT 1 FROM ordering.order_line l JOIN printing p ON p.sku = l.sku
                            WHERE l.order_id = o.id)
               AND coalesce((SELECT min((q.sent_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date) FROM ordering.quote q
                              WHERE q.converted_order_id = o.id AND q.sent_at IS NOT NULL),
                            (o.created_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date) <= k.until))
$$;

COMMENT ON FUNCTION ordering.plate_set_expiry_standing(uuid, uuid, uuid) IS 'SOAT-LUONG-A A2, SOAT-CODE-12 F3, SOAT-CODE-14 U3: the quote (SENT or ACCEPTED, sent by the keep-until day) or the order (live, with a batch still to produce - order_has_batch_to_produce -, agreed by the keep-until day; the one that carried the making too, only then) named stands on expired set set_id through a SKU printing with it. Java twin: PlateSet.ExpiryClaim. Read by tg_plate_set_expired_borne.';
