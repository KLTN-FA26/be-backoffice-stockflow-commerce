-- =============================================================================
-- Adversarial checks of the quote side of the shipping fee from the vehicle budget (migrations
-- ordering_quote_delivery_address_and_origin, ordering_quote_line_batches_and_surcharge and
-- ordering_quote_shipping_budget_estimate; HOP-DONG-API §2.2):
--   - the delivery address snapshot of a quote is all or nothing, with a recipient, a phone and a ward, and a point
--     inside Vietnam from Goong (VC-7, O-22); the book entry may be deleted, the snapshot stays (ON DELETE SET NULL);
--   - a carton line's cartons per batch add up to its cartons, none negative, 1 to 20 of them, one-dimensional, and
--     a legacy line has none; its surcharge is whole VND 0..10 000 000 (VC-2, VC-10);
--   - a quote moves to SENT only with its address, its origin warehouse and every carton line's batches and surcharge
--     (tg_quote_send_ready), and then does;
--   - review fix 2026-12-01 (ordering_quote_budget_unknown_route_and_compositions): route kind UNKNOWN and the reason
--     TOO_MANY_COMPOSITIONS are allowed, nothing else new;
--   - a BUDGET estimate row has its warehouse and figures, PRICED has a budget and NOT_PRICED none, only a SENT budget
--     row carries the fee and surcharges, a VEHICLES row none of it, and rows are append-only (VC-4, VC-14).
-- Each rule is attacked by the statement that breaks only it (expect_fail_by names the rule). Needs the demo seed's
-- WF-02 customer, one of its SKUs with an active carton unit, the HCM warehouse and a user. Rolled back at the end.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;
-- These fixtures draw quotes up with no project and lines of any SKU: they stand for legacy quotes (V20270301000100),
-- which is what the new column's default says inside this rolled-back transaction.
ALTER TABLE ordering.quote ALTER COLUMN legacy_no_project SET DEFAULT true;
CREATE FUNCTION pg_temp.expect_fail_by(label TEXT, rule TEXT, stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    BEGIN
        EXECUTE stmt;
        SET CONSTRAINTS ALL IMMEDIATE;
        SET CONSTRAINTS ALL DEFERRED;
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM NOT LIKE '%' || rule || '%' THEN
            RAISE EXCEPTION 'FAIL  %: refused, but not by %: %', label, rule, SQLERRM;
        END IF;
        RAISE NOTICE 'ok    %  [%]', label, rule;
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

SELECT pg_temp.expect_true('Q0 the demo seed has the WF-02 customer, an active carton of one of its SKUs, the HCM warehouse and a user',
    EXISTS (SELECT 1 FROM customer.customer WHERE id = 'c0000000-0000-4000-8000-000000000001')
    AND EXISTS (SELECT 1 FROM product.customer_skus c JOIN inventory.uom_conversions u ON u.variant_id = c.variant_id
                 WHERE c.customer_id = 'c0000000-0000-4000-8000-000000000001' AND u.active AND u.factor > 1)
    AND EXISTS (SELECT 1 FROM warehouse.warehouse WHERE id = md5('demo:wh:HCM')::uuid)
    AND EXISTS (SELECT 1 FROM identity.app_user));

-- A book entry of the customer, a draft quote in Ho Chi Minh City with one carton line of 20 cartons.
INSERT INTO customer.address (id, customer_id, type, recipient_name, phone, line1, ward, province, country, is_default,
                              ward_code, province_code, version, created_at, created_by)
VALUES (md5('qa:qfb:address')::uuid, 'c0000000-0000-4000-8000-000000000001', 'SHIPPING', 'Nguyen Van QA',
        '0900000099', '1 QA', 'Phuong Ben Nghe', 'TP. Ho Chi Minh', 'VN', FALSE, '26734', '79', 0, NOW(), 'qa');
INSERT INTO ordering.quote (id, quote_number, request_id, customer_id, status, valid_until, planned_delivery_batches,
                            delivery_province_code, delivery_province_name)
VALUES (md5('qa:qfb:quote')::uuid, 'QT-QA-QFB', gen_random_uuid(), 'c0000000-0000-4000-8000-000000000001', 'DRAFT',
        NOW() + INTERVAL '7 days', 2, '79', 'TP. Ho Chi Minh');
INSERT INTO ordering.quote_line (id, quote_id, line_no, sku, uom_conversion_id, cartons, units_per_carton, tax_class,
                                 tax_rate)
SELECT md5('qa:qfb:line')::uuid, md5('qa:qfb:quote')::uuid, 1, c.sku, u.id, 20, u.factor, 'STANDARD', 10
  FROM product.customer_skus c JOIN inventory.uom_conversions u ON u.variant_id = c.variant_id
 WHERE c.customer_id = 'c0000000-0000-4000-8000-000000000001' AND u.active AND u.factor > 1
 ORDER BY c.sku, u.id LIMIT 1;

CREATE FUNCTION pg_temp.address(cols TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format('UPDATE ordering.quote SET %s WHERE id = %L', cols, md5('qa:qfb:quote')::uuid)
$$;
CREATE FUNCTION pg_temp.line(cols TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format('UPDATE ordering.quote_line SET %s WHERE id = %L', cols, md5('qa:qfb:line')::uuid)
$$;

\echo '--- the delivery address snapshot (VC-7, O-22)'
SELECT pg_temp.expect_fail_by('A1 a partial snapshot: a street without a recipient', 'ck_quote_delivery_address',
    pg_temp.address($c$delivery_line1 = '1 QA', delivery_phone = '0900', delivery_ward_code = '26734',
        delivery_ward_name = 'Ben Nghe', delivery_country_code = 'VN'$c$));
SELECT pg_temp.expect_fail_by('A2 a book entry named without its snapshot', 'ck_quote_delivery_address',
    pg_temp.address(format('delivery_address_id = %L', md5('qa:qfb:address')::uuid)));
SELECT pg_temp.expect_fail_by('A3 a blank phone', 'ck_quote_delivery_address',
    pg_temp.address($c$delivery_line1 = '1 QA', delivery_recipient_name = 'A', delivery_phone = '  ',
        delivery_ward_code = '26734', delivery_ward_name = 'Ben Nghe', delivery_country_code = 'VN'$c$));
SELECT pg_temp.expect_fail_by('A4 a point outside Vietnam', 'ck_quote_delivery_geo',
    pg_temp.address($c$delivery_line1 = '1 QA', delivery_recipient_name = 'A', delivery_phone = '0900',
        delivery_ward_code = '26734', delivery_ward_name = 'Ben Nghe', delivery_country_code = 'VN',
        delivery_latitude = 48.85, delivery_longitude = 2.35, delivery_geo_source = 'GOONG'$c$));
SELECT pg_temp.expect_fail_by('A5 a point not from Goong', 'ck_quote_delivery_geo',
    pg_temp.address($c$delivery_line1 = '1 QA', delivery_recipient_name = 'A', delivery_phone = '0900',
        delivery_ward_code = '26734', delivery_ward_name = 'Ben Nghe', delivery_country_code = 'VN',
        delivery_latitude = 10.77, delivery_longitude = 106.70, delivery_geo_source = 'GUESS'$c$));

\echo '--- the cartons per batch and the surcharge of a line (VC-2, VC-10)'
SELECT pg_temp.expect_fail_by('L1 batches adding up to another number', 'ck_quote_line_batch_cartons',
    pg_temp.line($c$batch_cartons = ARRAY[10, 9]$c$));
SELECT pg_temp.expect_fail_by('L2 a negative batch', 'ck_quote_line_batch_cartons',
    pg_temp.line($c$batch_cartons = ARRAY[21, -1]$c$));
SELECT pg_temp.expect_fail_by('L3 21 batches', 'ck_quote_line_batch_cartons',
    pg_temp.line($c$batch_cartons = ARRAY[20,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0]$c$));
SELECT pg_temp.expect_fail_by('L4 a two-dimensional array', 'ck_quote_line_batch_cartons',
    pg_temp.line($c$batch_cartons = ARRAY[[10, 10], [0, 0]]$c$));
SELECT pg_temp.expect_fail_by('L5 a null batch', 'ck_quote_line_batch_cartons',
    pg_temp.line($c$batch_cartons = ARRAY[20, NULL]$c$));
SELECT pg_temp.expect_fail_by('L6 a surcharge of half a dong', 'ck_quote_line_shipping_surcharge',
    pg_temp.line($c$shipping_surcharge_per_carton = 0.5$c$));
SELECT pg_temp.expect_fail_by('L7 a negative surcharge', 'ck_quote_line_shipping_surcharge',
    pg_temp.line($c$shipping_surcharge_per_carton = -1$c$));
SELECT pg_temp.expect_fail_by('L8 a surcharge above 10 000 000', 'ck_quote_line_shipping_surcharge',
    pg_temp.line($c$shipping_surcharge_per_carton = 10000001$c$));
SELECT pg_temp.expect_fail_by('L9 a negative budget per carton', 'ck_quote_line_freight_budget',
    pg_temp.line($c$freight_budget_per_carton = -0.0001$c$));
SELECT pg_temp.expect_ok('L10 batches adding up, a surcharge of 10 000 000',
    pg_temp.line($c$batch_cartons = ARRAY[12, 8], shipping_surcharge_per_carton = 10000000$c$));
SELECT pg_temp.expect_fail_by('L11 batches on a legacy line', 'ck_quote_line_batch_cartons', $q$
    INSERT INTO ordering.quote_line (id, quote_id, line_no, blank_sku, design_snapshot_id, quantity, batch_cartons)
    VALUES (gen_random_uuid(), md5('qa:qfb:quote')::uuid, 9, 'CUP-PP-500', gen_random_uuid(), 100, ARRAY[100]) $q$);

\echo '--- the send needs the address, the warehouse, the batches and the surcharges (tg_quote_send_ready)'
UPDATE ordering.quote_line SET shipping_surcharge_per_carton = NULL WHERE id = md5('qa:qfb:line')::uuid;
SELECT pg_temp.expect_fail_by('T1 sent without an address', 'no delivery address',
    pg_temp.address($c$status = 'SENT', sent_at = NOW(), sent_by = (SELECT id FROM identity.app_user LIMIT 1)$c$));
SELECT pg_temp.expect_ok('T2 the address chosen (snapshot of the book entry)',
    pg_temp.address(format($c$delivery_address_id = %L, delivery_line1 = '1 QA', delivery_recipient_name = 'A',
        delivery_phone = '0900', delivery_ward_code = '26734', delivery_ward_name = 'Ben Nghe',
        delivery_country_code = 'VN'$c$, md5('qa:qfb:address')::uuid)));
SELECT pg_temp.expect_fail_by('T3 sent without an origin warehouse', 'no origin warehouse',
    pg_temp.address($c$status = 'SENT', sent_at = NOW(), sent_by = (SELECT id FROM identity.app_user LIMIT 1)$c$));
SELECT pg_temp.expect_ok('T4 the origin warehouse chosen',
    pg_temp.address(format('origin_warehouse_id = %L', md5('demo:wh:HCM')::uuid)));
SELECT pg_temp.expect_fail_by('T5 sent with a line without its surcharge', 'no cartons per batch or no shipping',
    pg_temp.address($c$status = 'SENT', sent_at = NOW(), sent_by = (SELECT id FROM identity.app_user LIMIT 1)$c$));
UPDATE ordering.quote_line SET shipping_surcharge_per_carton = 0 WHERE id = md5('qa:qfb:line')::uuid;
SELECT pg_temp.expect_ok('T6 sent with all of it',
    pg_temp.address($c$status = 'SENT', sent_at = NOW(), sent_by = (SELECT id FROM identity.app_user LIMIT 1)$c$));

\echo '--- the book entry may go, the snapshot stays'
DELETE FROM customer.address WHERE id = md5('qa:qfb:address')::uuid;
SELECT pg_temp.expect_true('D1 deleting the book entry clears the id and keeps the snapshot',
    (SELECT delivery_address_id IS NULL AND delivery_line1 = '1 QA' FROM ordering.quote
      WHERE id = md5('qa:qfb:quote')::uuid));

\echo '--- the budget estimate rows (VC-4, VC-14)'
CREATE FUNCTION pg_temp.estimate(kind TEXT DEFAULT 'ON_DEMAND', method TEXT DEFAULT 'BUDGET',
                                 warehouse TEXT DEFAULT md5('demo:wh:HCM'), status TEXT DEFAULT 'PRICED',
                                 reason TEXT DEFAULT NULL, cost TEXT DEFAULT '1000000', budget TEXT DEFAULT '1100000',
                                 fee TEXT DEFAULT NULL, surcharges TEXT DEFAULT NULL, whole TEXT DEFAULT NULL,
                                 id UUID DEFAULT gen_random_uuid(), route TEXT DEFAULT 'INTRA_PROVINCE')
    RETURNS TEXT LANGUAGE sql AS $$
    SELECT format('INSERT INTO ordering.quote_shipping_estimate (id, quote_id, revision, kind, lines_fingerprint, '
        || 'planned_delivery_batches, cartons, volume_m3, weight_kg, whole_vehicles, computed_by, computed_at, method, '
        || 'origin_warehouse_id, delivery_province_code, route_kind, contingency_percent, status, not_priced_reason, '
        || 'estimated_cost, budget, batches, line_budgets, shipping_fee, surcharges) VALUES (%L, %L, 1, %L, %L, 2, '
        || '20, 1.2, 130, %s, (SELECT id FROM identity.app_user LIMIT 1), NOW(), %L, %s, ''79'', '
        || CASE WHEN method = 'BUDGET' THEN quote_literal(route) || ', 10, ' ELSE 'NULL, NULL, ' END
        || '%s, %L, %s, %s, %s, %s, %s, %s)',
        id, md5('qa:qfb:quote')::uuid, kind, repeat('a', 64), coalesce(quote_literal(whole) || '::jsonb', 'NULL'),
        method, coalesce(quote_literal(warehouse) || '::uuid', 'NULL'),
        CASE WHEN method = 'BUDGET' THEN quote_literal(status) ELSE 'NULL' END, reason,
        coalesce(cost, 'NULL'), coalesce(budget, 'NULL'),
        CASE WHEN method = 'BUDGET' THEN '''[]''::jsonb' ELSE 'NULL' END,
        CASE WHEN method = 'BUDGET' THEN '''[]''::jsonb' ELSE 'NULL' END,
        coalesce(fee, 'NULL'), coalesce(quote_literal(surcharges) || '::jsonb', 'NULL'))
$$;
SELECT pg_temp.expect_ok('E1 a priced budget estimate', pg_temp.estimate(id => md5('qa:qfb:est')::uuid));
SELECT pg_temp.expect_ok('E2 a budget not priced, with its reason',
    pg_temp.estimate(status => 'NOT_PRICED', reason => 'TOO_MANY_CARTONS', cost => NULL, budget => NULL));
SELECT pg_temp.expect_fail_by('E3 a budget row without its warehouse', 'ck_quote_shipping_estimate_budget_shape',
    pg_temp.estimate(warehouse => NULL));
SELECT pg_temp.expect_fail_by('E4 PRICED without a budget', 'ck_quote_shipping_estimate_priced',
    pg_temp.estimate(budget => NULL));
SELECT pg_temp.expect_fail_by('E5 PRICED with a budget of part of a dong', 'ck_quote_shipping_estimate_priced',
    pg_temp.estimate(budget => '1100000.5'));
SELECT pg_temp.expect_fail_by('E6 NOT_PRICED with a budget', 'ck_quote_shipping_estimate_priced',
    pg_temp.estimate(status => 'NOT_PRICED', reason => 'TIMED_OUT'));
SELECT pg_temp.expect_fail_by('E7 a reason that does not exist', 'ck_quote_shipping_estimate_priced',
    pg_temp.estimate(status => 'NOT_PRICED', reason => 'BAD_LUCK', cost => NULL, budget => NULL));
SELECT pg_temp.expect_fail_by('E8 a SENT budget row without its fee', 'ck_quote_shipping_estimate_sent_fee',
    pg_temp.estimate(kind => 'SENT'));
SELECT pg_temp.expect_ok('E9 a SENT budget row with its fee and surcharges',
    pg_temp.estimate(kind => 'SENT', fee => '200000', surcharges => '[]'));
SELECT pg_temp.expect_fail_by('E10 an on-demand budget row with a fee', 'ck_quote_shipping_estimate_sent_fee',
    pg_temp.estimate(fee => '200000', surcharges => '[]'));
SELECT pg_temp.expect_fail_by('E11 a VEHICLES row with a budget', 'ck_quote_shipping_estimate_budget_shape',
    pg_temp.estimate(method => 'VEHICLES', warehouse => NULL, cost => NULL, whole => '[]'));
SELECT pg_temp.expect_fail_by('E12 an on-demand VEHICLES row without vehicles', 'ck_quote_shipping_estimate_on_demand',
    pg_temp.estimate(method => 'VEHICLES', warehouse => NULL, cost => NULL, budget => NULL));
SELECT pg_temp.expect_ok('E13 an on-demand VEHICLES row as before',
    pg_temp.estimate(method => 'VEHICLES', warehouse => NULL, cost => NULL, budget => NULL, whole => '[]'));
SELECT pg_temp.expect_ok('E15 an address with no API pickup point: the route is UNKNOWN (review fix 2026-12-01)',
    pg_temp.estimate(route => 'UNKNOWN'));
SELECT pg_temp.expect_fail_by('E16 a route kind that does not exist', 'ck_quote_shipping_estimate_budget_shape',
    pg_temp.estimate(route => 'OVERSEAS'));
SELECT pg_temp.expect_ok('E17 too many distinct batch compositions for one call (review fix 2026-12-01)',
    pg_temp.estimate(status => 'NOT_PRICED', reason => 'TOO_MANY_COMPOSITIONS', cost => NULL, budget => NULL));
SELECT pg_temp.expect_fail_by('E14 a budget row updated (append-only)', 'append-only', $q$
    UPDATE ordering.quote_shipping_estimate SET budget = 1 WHERE id = md5('qa:qfb:est')::uuid $q$);

ROLLBACK;
