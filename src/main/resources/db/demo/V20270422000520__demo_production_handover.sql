-- =============================================================================
-- Demo: one production handover waiting for the warehouse (V20270422000500). The first production order being made, by
-- code, with cartons still to make has half of them, rounded up, handed over by the demo coordinator today; the
-- warehouse counts the draft receipt live. Writes nothing when no production order qualifies.
-- =============================================================================

DO $$
DECLARE
    po         RECORD;
    receipt    UUID := md5('demo:production-handover:receipt')::uuid;
    receipt_no TEXT := 'GR-' || to_char(now() AT TIME ZONE 'Asia/Ho_Chi_Minh', 'YYYYMMDD') || '-9701';
BEGIN
    SELECT p.id, p.receiving_warehouse_id INTO po
      FROM ordering.production_order p
     WHERE p.status IN ('IN_PRODUCTION', 'PARTIALLY_RECEIVED')
       AND EXISTS (SELECT 1 FROM ordering.production_order_line l
                    WHERE l.production_order_id = p.id
                      AND ordering.production_line_committed_cartons(l.id) < l.cartons)
     ORDER BY p.code LIMIT 1;
    IF NOT FOUND THEN
        RETURN;
    END IF;
    INSERT INTO procurement.goods_receipts (id, receipt_number, receipt_type, production_order_id, warehouse_id, status,
                                            note, received_at, received_by, created_at, created_by)
    SELECT receipt, receipt_no, 'PRODUCTION', po.id, po.receiving_warehouse_id, 'DRAFT', 'Bàn giao đợt in đầu ngày',
           now(), u.id, now(), 'flyway'
      FROM identity.app_user u WHERE u.username = 'demo.dieuphoi';
    INSERT INTO ordering.production_order_receipt (production_order_id, goods_receipt_id, receipt_number, status,
                                                   opened_at)
    VALUES (po.id, receipt, receipt_no, 'DRAFT', now());
    INSERT INTO ordering.production_order_receipt_line (goods_receipt_id, production_order_line_id, cartons)
    SELECT receipt, l.id, ceil((l.cartons - ordering.production_line_committed_cartons(l.id)) / 2.0)::int
      FROM ordering.production_order_line l
     WHERE l.production_order_id = po.id AND ordering.production_line_committed_cartons(l.id) < l.cartons;
END
$$;
