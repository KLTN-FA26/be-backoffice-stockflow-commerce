-- =============================================================================
-- Adversarial checks: return receipts of a failed shipment and of the cartons refused on a delivery with exceptions,
-- everything into quarantine (V20270401000200; delivery round P7a, data design P1a D5; kltn-docs 03 §4.2, 09 §5).
-- Needs the demo seed: trip H delivered SO-<date>-950003-S1 with exceptions - LPN-<date>-9503104 REFUSED (CRUSHED),
-- 9503101-03 RECEIVED, 9503105 MISSING - from the warehouse whose QUARANTINE area is DNI-QC01. Rolled back at the end.
-- The demo dates its order numbers and LPNs relative to the day it is loaded (V20261222000500, pg_temp.ymd), so the
-- shipment code and the LPN prefix are looked up by their fixed suffixes rather than written out.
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

-- A DRAFT return receipt against shipment code {code}, into area {area} (NULL: none), as a statement.
CREATE FUNCTION pg_temp.receipt(id_key TEXT, code TEXT, area TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$
        INSERT INTO procurement.goods_receipts (id, receipt_number, warehouse_id, status, received_at, received_by,
                                                receipt_type, customer_order_id, return_shipment_id,
                                                quarantine_location_id)
        SELECT md5(%L)::uuid, %L, s.warehouse_id, 'DRAFT', NOW(), md5('demo:user:editor')::uuid, 'RETURN',
               s.order_id, s.id, (SELECT id FROM warehouse.storage_location WHERE location_code = %L)
          FROM fulfillment.shipment s WHERE s.code = %L$f$, id_key, upper(replace(id_key, ':', '-')), area, code)
$$;

-- Carton {lpn} scanned on receipt {receipt_key} as it was shipped, coming back as {source} (NULL: none).
CREATE FUNCTION pg_temp.scan(receipt_key TEXT, lpn TEXT, source TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$
        INSERT INTO procurement.goods_receipt_return_cartons (id, receipt_id, stock_package_id, lpn, sku, lot_number,
                                                              quantity, scanned_by, source)
        SELECT gen_random_uuid(), md5(%L)::uuid, p.id, p.lpn, i.sku, l.lot_number, p.nominal_qty,
               md5('demo:user:editor')::uuid, %L
          FROM inventory.stock_package p
          JOIN inventory.inventory_items i ON i.id = p.inventory_item_id
          LEFT JOIN inventory.stock_lot l ON l.id = p.lot_id
         WHERE p.lpn = %L$f$, receipt_key, source, lpn)
$$;

SELECT code AS dwe FROM fulfillment.shipment WHERE code LIKE 'SO-%-950003-S1' \gset
SELECT left(lpn, length(lpn) - 7) AS lpn FROM inventory.stock_package WHERE lpn LIKE 'LPN-%-9503104' \gset

SELECT pg_temp.expect_true('the demo has SO-<date>-950003-S1 delivered with exceptions, LPN-<date>-9503104 refused',
    EXISTS (SELECT 1 FROM fulfillment.shipment s
              JOIN fulfillment.shipment_carton_outcome o ON o.shipment_id = s.id AND o.superseded_at IS NULL
              JOIN fulfillment.package p ON p.id = o.package_id
              LEFT JOIN fulfillment.pick_line l ON l.id = p.pick_line_id
             WHERE s.code = :'dwe' AND s.status = 'DELIVERED_WITH_EXCEPTIONS'
               AND o.outcome = 'REFUSED' AND coalesce(p.lpn, l.lpn) = :'lpn' || '9503104'));

-- 1. The backfill: every carton of a shipment's receipt says why it came back; a return request's carton does not.
SELECT pg_temp.expect_true('backfill: every carton of a shipment receipt has a source, none of a return request''s',
    NOT EXISTS (SELECT 1 FROM procurement.goods_receipt_return_cartons c
                  JOIN procurement.goods_receipts g ON g.id = c.receipt_id
                 WHERE (g.return_shipment_id IS NOT NULL) <> (c.source IS NOT NULL)));

-- 2. check_return_receipt: what a shipment receipt may be against, and the quarantine area always.
SELECT pg_temp.expect_fail('D1 a receipt of a delivery with exceptions names a quarantine area (P7: no dispatch way back)',
    pg_temp.receipt('qa99r:none', :'dwe', NULL));
SELECT pg_temp.expect_fail('D2 a receipt into an area that is not QUARANTINE',
    pg_temp.receipt('qa99r:rcv', :'dwe',
                    (SELECT s.location_code FROM warehouse.storage_location s JOIN warehouse.area a
                         ON a.location_id = s.id
                      WHERE a.type <> 'QUARANTINE' AND s.warehouse_id = (SELECT warehouse_id FROM fulfillment.shipment
                                                                        WHERE code = :'dwe')
                      ORDER BY s.location_code LIMIT 1)));
SELECT pg_temp.expect_fail('D3 a receipt of a shipment delivered whole: nothing of it comes back on a carrier''s return',
    (SELECT pg_temp.receipt('qa99r:delivered', s.code, 'DNI-QC01') FROM fulfillment.shipment s
      WHERE s.status = 'DELIVERED' AND s.warehouse_id = (SELECT warehouse_id FROM fulfillment.shipment
                                                         WHERE code = :'dwe')
      ORDER BY s.code LIMIT 1));
SELECT pg_temp.expect_ok('D4 a receipt of the refused cartons of a delivery with exceptions, into quarantine',
    pg_temp.receipt('qa99r:dwe', :'dwe', 'DNI-QC01'));

-- 3. check_return_receipt_carton: the source of each carton, against the shipment's current carton outcomes.
SELECT pg_temp.expect_fail('D5 a carton the customer received does not come back as refused',
    pg_temp.scan('qa99r:dwe', :'lpn' || '9503101', 'REFUSED_CARTON'));
SELECT pg_temp.expect_fail('D6 a carton missing on the delivery does not come back as refused',
    pg_temp.scan('qa99r:dwe', :'lpn' || '9503105', 'REFUSED_CARTON'));
SELECT pg_temp.expect_fail('D7 the refused carton does not come back as a failed shipment''s',
    pg_temp.scan('qa99r:dwe', :'lpn' || '9503104', 'FAILED_SHIPMENT'));
SELECT pg_temp.expect_fail('D8 a shipment''s carton says why it comes back',
    pg_temp.scan('qa99r:dwe', :'lpn' || '9503104', NULL));
SELECT pg_temp.expect_fail('D9 a source outside FAILED_SHIPMENT / REFUSED_CARTON',
    pg_temp.scan('qa99r:dwe', :'lpn' || '9503104', 'CUSTOMER_OTHER'));
SELECT pg_temp.expect_ok('D10 the refused carton comes back as refused',
    pg_temp.scan('qa99r:dwe', :'lpn' || '9503104', 'REFUSED_CARTON'));
SELECT pg_temp.expect_fail('D11 the source of a scanned carton does not change',
    $q$UPDATE procurement.goods_receipt_return_cartons SET source = 'FAILED_SHIPMENT'
        WHERE receipt_id = md5('qa99r:dwe')::uuid$q$);
SELECT pg_temp.expect_ok('D12 its condition is still noted on the draft',
    $q$UPDATE procurement.goods_receipt_return_cartons SET condition_note = 'Crushed corner'
        WHERE receipt_id = md5('qa99r:dwe')::uuid$q$);

-- 4. A refusal corrected away (P6: the correction's carton set supersedes the driver's) leaves nothing to come back:
--    the outcome superseded here with the triggers off for that statement, inside this rolled-back transaction.
SET LOCAL session_replication_role = replica;
UPDATE fulfillment.shipment_carton_outcome o SET superseded_at = NOW()
  FROM fulfillment.shipment s
 WHERE s.id = o.shipment_id AND s.code = :'dwe' AND o.superseded_at IS NULL;
SET LOCAL session_replication_role = origin;
SELECT pg_temp.expect_fail('D13 no receipt of a delivery with exceptions whose refusals were corrected away',
    pg_temp.receipt('qa99r:corrected', :'dwe', 'DNI-QC01'));

-- 5. A failed shipment: every carton of it comes back as a failed shipment's. The demo has none, so the shipment of
--    section 1 is made DELIVERY_FAILED here with the triggers off for that statement, inside this transaction.
SET LOCAL session_replication_role = replica;
UPDATE fulfillment.shipment SET status = 'DELIVERY_FAILED', failure_reason = 'CUSTOMER_ABSENT', delivered_on = NULL
 WHERE code = :'dwe';
SET LOCAL session_replication_role = origin;
-- One draft per shipment at a time (uk_goods_receipts_return_shipment_draft): the refused cartons' draft is cancelled.
UPDATE procurement.goods_receipts SET status = 'CANCELLED' WHERE id = md5('qa99r:dwe')::uuid;
SELECT pg_temp.expect_ok('D14 a receipt of a failed shipment, into quarantine',
    pg_temp.receipt('qa99r:failed', :'dwe', 'DNI-QC01'));
SELECT pg_temp.expect_fail('D15 a failed shipment''s carton does not come back as refused',
    pg_temp.scan('qa99r:failed', :'lpn' || '9503101', 'REFUSED_CARTON'));
SELECT pg_temp.expect_ok('D16 a failed shipment''s carton comes back as a failed shipment''s',
    pg_temp.scan('qa99r:failed', :'lpn' || '9503101', 'FAILED_SHIPMENT'));

ROLLBACK;
