-- =============================================================================
-- Adversarial checks: WF-05 redelivery, team decisions 2026-12-02 and 2026-12-03 (V20270211000100-500,
-- V20270221000100-200). A carrier's return for a reason Sales decide goes back, AVAILABLE, to the dispatch area each
-- carton left from - recorded once on its pick task - and waits there to be delivered again; a carton the warehouse
-- finds damaged goes into quarantine instead, and nothing of such a return is put away. Quarantine stays for every
-- other return. Needs the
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

CREATE FUNCTION pg_temp.expect_ok(label TEXT, stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    EXECUTE stmt;
    SET CONSTRAINTS ALL IMMEDIATE;
    SET CONSTRAINTS ALL DEFERRED;
    RAISE NOTICE 'ok    %', label;
EXCEPTION WHEN OTHERS THEN
    RAISE EXCEPTION 'FAIL  %: %', label, SQLERRM;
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
-- A task that has not taken cartons yet has no dispatch area: one is made so here, with the triggers off for that one
-- statement inside this rolled-back transaction, so the check does not depend on the seed's mix of tasks.
SELECT pg_temp.expect_true('the demo has a pick in a warehouse with a QUARANTINE area',
    EXISTS (SELECT 1 FROM fulfillment.pick k
             WHERE EXISTS (SELECT 1 FROM warehouse.storage_location s JOIN warehouse.area a ON a.location_id = s.id
                            WHERE s.warehouse_id = k.warehouse_id AND a.type = 'QUARANTINE')));
CREATE TEMP TABLE qa99_pick ON COMMIT DROP AS
    SELECT k.id, k.warehouse_id FROM fulfillment.pick k
     WHERE EXISTS (SELECT 1 FROM warehouse.storage_location s JOIN warehouse.area a ON a.location_id = s.id
                    WHERE s.warehouse_id = k.warehouse_id AND a.type = 'QUARANTINE')
       -- not the task of a returned shipment, which section 4 below reads
       AND NOT EXISTS (SELECT 1 FROM fulfillment.shipment sh WHERE sh.order_id = k.order_id AND sh.status = 'RETURNED')
     ORDER BY k.id LIMIT 1;
SELECT pg_temp.expect_true('a pick to test on', EXISTS (SELECT 1 FROM qa99_pick));
SET LOCAL session_replication_role = replica;
UPDATE fulfillment.pick SET dispatch_location_code = NULL WHERE id = (SELECT id FROM qa99_pick);
SET LOCAL session_replication_role = origin;
SELECT pg_temp.expect_fail('a pick names no QUARANTINE area as its dispatch area',
    $$UPDATE fulfillment.pick k SET dispatch_location_code = (
             SELECT s.location_code FROM warehouse.storage_location s JOIN warehouse.area a ON a.location_id = s.id
              WHERE s.warehouse_id = k.warehouse_id AND a.type = 'QUARANTINE' ORDER BY s.location_code LIMIT 1)
       WHERE k.id = (SELECT id FROM qa99_pick)$$);

-- 3. ck_goods_receipts_return_source: only a shipment's receipt may name no quarantine area.
SELECT pg_temp.expect_true('the demo has a return request', EXISTS (SELECT 1 FROM ordering.return_request));
SELECT pg_temp.expect_fail('a return request''s receipt names a quarantine area',
    $$INSERT INTO procurement.goods_receipts (id, receipt_number, warehouse_id, status, received_at, received_by,
                                              receipt_type, customer_order_id, return_shipment_id, return_request_id,
                                              quarantine_location_id)
      SELECT gen_random_uuid(), 'QA-RD-1', o.warehouse_id, 'DRAFT', NOW(), md5('demo:user:editor')::uuid, 'RETURN',
             r.order_id, NULL, r.id, NULL
        FROM ordering.return_request r JOIN ordering.customer_order o ON o.id = r.order_id LIMIT 1$$);

-- 4. check_return_receipt: no quarantine area only for a carrier's return Sales decide - never LOST / DAMAGED. The
--    demo seed has no shipment brought back, so a DELIVERED one is made RETURNED here, triggers off for those two
--    statements inside this rolled-back transaction: the check does not depend on the seed's mix.
SELECT pg_temp.expect_true('the demo has a DELIVERED shipment',
    EXISTS (SELECT 1 FROM fulfillment.shipment WHERE status = 'DELIVERED'));
CREATE TEMP TABLE qa99_shipment ON COMMIT DROP AS
    SELECT id, order_id, warehouse_id FROM fulfillment.shipment WHERE status = 'DELIVERED' ORDER BY id LIMIT 1;
SET LOCAL session_replication_role = replica;
UPDATE fulfillment.shipment SET status = 'RETURNED', failure_reason = 'LOST', delivered_on = NULL
 WHERE id = (SELECT id FROM qa99_shipment);
SET LOCAL session_replication_role = origin;
SELECT pg_temp.expect_fail('a LOST return comes back into quarantine, never to the dispatch area',
    $$INSERT INTO procurement.goods_receipts (id, receipt_number, warehouse_id, status, received_at, received_by,
                                              receipt_type, customer_order_id, return_shipment_id, return_request_id,
                                              quarantine_location_id)
      SELECT gen_random_uuid(), 'QA-RD-2', s.warehouse_id, 'DRAFT', NOW(), md5('demo:user:editor')::uuid, 'RETURN',
             s.order_id, s.id, NULL, NULL FROM qa99_shipment s$$);
SET LOCAL session_replication_role = replica;
UPDATE fulfillment.shipment SET failure_reason = NULL WHERE id = (SELECT id FROM qa99_shipment);
SET LOCAL session_replication_role = origin;
-- P7a (V20270401000200, owner): every receipt opened from now on comes back into quarantine - the way back to the
-- dispatch areas is only for the receipts opened before.
SELECT pg_temp.expect_fail('a new return for a reason Sales decide names a quarantine area too (P7a)',
    $$INSERT INTO procurement.goods_receipts (id, receipt_number, warehouse_id, status, received_at, received_by,
                                              receipt_type, customer_order_id, return_shipment_id, return_request_id,
                                              quarantine_location_id)
      SELECT gen_random_uuid(), 'QA-RD-3', s.warehouse_id, 'DRAFT', NOW(), md5('demo:user:editor')::uuid, 'RETURN',
             s.order_id, s.id, NULL, NULL FROM qa99_shipment s$$);

-- 5. ck_stock_movement_return_receipt: a return receipt's line is RECEIPT into QUARANTINE or AVAILABLE only.
SELECT pg_temp.expect_fail('a return receipt does not bring a carton back INBOUND',
    $$INSERT INTO inventory.stock_movement (id, movement_type, sku, from_location_code, to_location_code, from_status,
                                            to_status, reference_type, reference_id, occurred_at, stock_package_id)
      SELECT gen_random_uuid(), 'RECEIPT', i.sku, NULL, p.location_code, 'INBOUND', 'INBOUND', 'GOODS_RECEIPT',
             gen_random_uuid(), NOW(), p.id
        FROM inventory.stock_package p JOIN inventory.inventory_items i ON i.id = p.inventory_item_id LIMIT 1$$);

-- 6. tg_putaway_task_no_carrier_return (V20270221000200): a carrier's return is never put away - no CARRIER_RETURN
--    task is opened, whatever it names (ck_putaway_task_source still says what such a row would carry).
SELECT pg_temp.expect_true('the demo has a goods receipt line', EXISTS (SELECT 1 FROM procurement.goods_receipt_lines));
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

-- 7. ck_delivery_failure_case_straight_to_check (V20270221020000): only a released trip of its own skips picking.
SELECT pg_temp.expect_true('ck_delivery_failure_case_straight_to_check is in force',
    EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'ck_delivery_failure_case_straight_to_check'
             AND contype = 'c' AND convalidated));
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM ordering.delivery_failure_case WHERE released_at IS NULL) THEN
        PERFORM pg_temp.expect_fail('a case not released is not straight at the carton check',
            $q$UPDATE ordering.delivery_failure_case SET straight_to_check = TRUE
                WHERE id = (SELECT id FROM ordering.delivery_failure_case WHERE released_at IS NULL
                             ORDER BY id LIMIT 1)$q$);
    ELSE
        RAISE NOTICE 'skip  no unreleased delivery failure case in the seed to test the straight-to-check rule on';
    END IF;
END $$;

-- 8. tg_goods_receipt_return_carton_quarantine (V20270221000100): a carton is sent into quarantine on its own only on a
--    carrier's return that goes back to the dispatch areas, into an active QUARANTINE area of the receipt's warehouse.
SELECT pg_temp.expect_true('tg_goods_receipt_return_carton_quarantine is in force',
    EXISTS (SELECT 1 FROM pg_trigger WHERE tgname = 'tg_goods_receipt_return_carton_quarantine' AND NOT tgisinternal));
SELECT pg_temp.expect_true('tg_putaway_task_no_carrier_return is in force',
    EXISTS (SELECT 1 FROM pg_trigger WHERE tgname = 'tg_putaway_task_no_carrier_return' AND NOT tgisinternal));
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM procurement.goods_receipt_return_cartons c
                 JOIN procurement.goods_receipts g ON g.id = c.receipt_id
                WHERE g.quarantine_location_id IS NOT NULL) THEN
        PERFORM pg_temp.expect_fail('a carton of a receipt that takes every carton into its quarantine area is not '
                || 'sent into quarantine on its own',
            $q$UPDATE procurement.goods_receipt_return_cartons c SET quarantine_location_id = g.quarantine_location_id
                 FROM procurement.goods_receipts g
                WHERE g.id = c.receipt_id AND g.quarantine_location_id IS NOT NULL
                  AND c.id = (SELECT c2.id FROM procurement.goods_receipt_return_cartons c2
                                JOIN procurement.goods_receipts g2 ON g2.id = c2.receipt_id
                               WHERE g2.quarantine_location_id IS NOT NULL ORDER BY c2.id LIMIT 1)$q$);
    ELSE
        RAISE NOTICE 'skip  no scanned return carton in the seed to test the per-carton quarantine rule on';
    END IF;
END $$;

ROLLBACK;
