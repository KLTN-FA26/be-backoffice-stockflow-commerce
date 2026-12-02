-- =============================================================================
-- Adversarial checks: WF-05 redelivery, team decision 2026-12-02 (V20270207000100-400). A carrier's return for a
-- reason Sales decide goes back, AVAILABLE, to the dispatch area each carton left from - recorded once on its pick
-- task - and waits there for an optional CARRIER_RETURN putaway; quarantine stays for every other return. Needs the
-- demo seed. Rolled back at the end.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;
CREATE FUNCTION pg_temp.expect_fail(label TEXT, stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    BEGIN
        EXECUTE stmt;
        SET CONSTRAINTS ALL IMMEDIATE;
        SET CONSTRAINTS ALL DEFERRED;
    EXCEPTION WHEN OTHERS THEN
        RAISE NOTICE 'ok    %  [%]', label, left(SQLERRM, 110);
        RETURN;
    END;
    RAISE EXCEPTION 'FAIL  %: the database accepted it', label;
END $$;

CREATE FUNCTION pg_temp.expect_true(label TEXT, condition BOOLEAN) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF condition IS NOT TRUE THEN
        RAISE EXCEPTION 'FAIL  %', label;
    END IF;
    RAISE NOTICE 'ok    %', label;
END $$;

-- 1. The backfill gave every task that already took cartons the dispatch area of its warehouse.
SELECT pg_temp.expect_true('backfill: a pick that took cartons names a DISPATCH area of its own warehouse',
    NOT EXISTS (SELECT 1 FROM fulfillment.pick k
                 WHERE EXISTS (SELECT 1 FROM fulfillment.pick_line l WHERE l.pick_id = k.id AND l.consumed_at IS NOT NULL)
                   AND EXISTS (SELECT 1 FROM warehouse.storage_location s JOIN warehouse.area a ON a.location_id = s.id
                                WHERE s.warehouse_id = k.warehouse_id AND a.type = 'DISPATCH')
                   AND k.dispatch_location_code IS NULL));
SELECT pg_temp.expect_true('the demo has a pick with its dispatch area recorded',
    EXISTS (SELECT 1 FROM fulfillment.pick WHERE dispatch_location_code IS NOT NULL));

-- 2. tg_pick_dispatch_area: written once, and only a DISPATCH area of the task's warehouse.
SELECT pg_temp.expect_fail('a pick''s dispatch area is not changed once written',
    $$UPDATE fulfillment.pick SET dispatch_location_code = NULL
       WHERE id = (SELECT id FROM fulfillment.pick WHERE dispatch_location_code IS NOT NULL ORDER BY id LIMIT 1)$$);
SELECT pg_temp.expect_true('the demo has a pick with no dispatch area yet, in a warehouse with a QUARANTINE area',
    EXISTS (SELECT 1 FROM fulfillment.pick k
             WHERE k.dispatch_location_code IS NULL
               AND EXISTS (SELECT 1 FROM warehouse.storage_location s JOIN warehouse.area a ON a.location_id = s.id
                            WHERE s.warehouse_id = k.warehouse_id AND a.type = 'QUARANTINE')));
SELECT pg_temp.expect_fail('a pick names no QUARANTINE area as its dispatch area',
    $$UPDATE fulfillment.pick k SET dispatch_location_code = (
             SELECT s.location_code FROM warehouse.storage_location s JOIN warehouse.area a ON a.location_id = s.id
              WHERE s.warehouse_id = k.warehouse_id AND a.type = 'QUARANTINE' ORDER BY s.location_code LIMIT 1)
       WHERE k.id = (SELECT p.id FROM fulfillment.pick p
                      WHERE p.dispatch_location_code IS NULL
                        AND EXISTS (SELECT 1 FROM warehouse.storage_location s JOIN warehouse.area a
                                      ON a.location_id = s.id
                                     WHERE s.warehouse_id = p.warehouse_id AND a.type = 'QUARANTINE')
                      ORDER BY p.id LIMIT 1)$$);

-- 3. ck_goods_receipts_return_source: only a shipment's receipt may name no quarantine area.
SELECT pg_temp.expect_fail('a return request''s receipt names a quarantine area',
    $$INSERT INTO procurement.goods_receipts (id, receipt_number, warehouse_id, status, received_at, received_by,
                                              receipt_type, customer_order_id, return_shipment_id, return_request_id,
                                              quarantine_location_id)
      SELECT gen_random_uuid(), 'QA-RD-1', o.warehouse_id, 'DRAFT', NOW(), md5('demo:user:editor')::uuid, 'RETURN',
             r.order_id, NULL, r.id, NULL
        FROM ordering.return_request r JOIN ordering.customer_order o ON o.id = r.order_id LIMIT 1$$);

-- 4. check_return_receipt: no quarantine area only for a carrier's return Sales decide - never LOST / DAMAGED. The
--    shipment is made LOST here, inside the rolled-back transaction, so the check does not depend on the seed's mix.
SELECT pg_temp.expect_true('the demo has a RETURNED shipment',
    EXISTS (SELECT 1 FROM fulfillment.shipment WHERE status = 'RETURNED'));
UPDATE fulfillment.shipment SET failure_reason = 'LOST'
 WHERE id = (SELECT id FROM fulfillment.shipment WHERE status = 'RETURNED' ORDER BY id LIMIT 1);
SELECT pg_temp.expect_fail('a LOST return comes back into quarantine, never to the dispatch area',
    $$INSERT INTO procurement.goods_receipts (id, receipt_number, warehouse_id, status, received_at, received_by,
                                              receipt_type, customer_order_id, return_shipment_id, return_request_id,
                                              quarantine_location_id)
      SELECT gen_random_uuid(), 'QA-RD-2', s.warehouse_id, 'DRAFT', NOW(), md5('demo:user:editor')::uuid, 'RETURN',
             s.order_id, s.id, NULL, NULL
        FROM fulfillment.shipment s WHERE s.status = 'RETURNED' AND s.failure_reason = 'LOST' ORDER BY s.id LIMIT 1$$);

-- 5. ck_stock_movement_return_receipt: a return receipt's line is RECEIPT into QUARANTINE or AVAILABLE only.
SELECT pg_temp.expect_fail('a return receipt does not bring a carton back INBOUND',
    $$INSERT INTO inventory.stock_movement (id, movement_type, sku, from_location_code, to_location_code, from_status,
                                            to_status, reference_type, reference_id, occurred_at, stock_package_id)
      SELECT gen_random_uuid(), 'RECEIPT', i.sku, NULL, p.location_code, 'INBOUND', 'INBOUND', 'GOODS_RECEIPT',
             gen_random_uuid(), NOW(), p.id
        FROM inventory.stock_package p JOIN inventory.inventory_items i ON i.id = p.inventory_item_id LIMIT 1$$);

-- 6. ck_putaway_task_source / check_putaway_task_package: a CARRIER_RETURN task names a carton, no receipt line, and
--    the carton stands AVAILABLE in a DISPATCH area.
SELECT pg_temp.expect_fail('a CARRIER_RETURN task names no receipt line',
    $$INSERT INTO warehouse.putaway_task (id, goods_receipt_id, goods_receipt_line_id, sku, quantity, status, created_at,
                                          stock_package_id, source)
      SELECT gen_random_uuid(), l.receipt_id, l.id, i.sku, 1, 'PENDING', NOW(), NULL, 'CARRIER_RETURN'
        FROM procurement.goods_receipt_lines l JOIN inventory.inventory_items i ON i.id = l.inventory_item_id
       LIMIT 1$$);
SELECT pg_temp.expect_true('the demo has an AVAILABLE carton on a bin with no open putaway task',
    EXISTS (SELECT 1 FROM inventory.stock_package p
              JOIN warehouse.storage_location s ON s.location_code = p.location_code
              JOIN warehouse.bin b ON b.location_id = s.id
             WHERE p.status = 'IN_STOCK' AND p.stock_status = 'AVAILABLE'
               AND NOT EXISTS (SELECT 1 FROM warehouse.putaway_task t WHERE t.stock_package_id = p.id
                                AND t.status IN ('PENDING', 'IN_PROGRESS'))));
SELECT pg_temp.expect_fail('a CARRIER_RETURN task is not opened for a carton on a bin',
    $$INSERT INTO warehouse.putaway_task (id, sku, quantity, status, created_at, stock_package_id, source)
      SELECT gen_random_uuid(), i.sku, p.nominal_qty, 'PENDING', NOW(), p.id, 'CARRIER_RETURN'
        FROM inventory.stock_package p JOIN inventory.inventory_items i ON i.id = p.inventory_item_id
        JOIN warehouse.storage_location s ON s.location_code = p.location_code
        JOIN warehouse.bin b ON b.location_id = s.id
       WHERE p.status = 'IN_STOCK' AND p.stock_status = 'AVAILABLE'
         AND NOT EXISTS (SELECT 1 FROM warehouse.putaway_task t WHERE t.stock_package_id = p.id
                          AND t.status IN ('PENDING', 'IN_PROGRESS'))
       LIMIT 1$$);

ROLLBACK;
