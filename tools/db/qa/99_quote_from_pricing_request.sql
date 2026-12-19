-- =============================================================================
-- Adversarial checks + happy path: a quote is sent only from its pricing request (quote rework 18/12, ADR-0022;
-- V20270421002000, quote_send_ready() and tg_quote_no_freight; QUYET-DINH D4, D8, D9, D12):
--   - sent only drawn from a pricing request, and only while that request is QUOTED - not COSTED (the quote was
--     cancelled or not yet drawn) nor SUPERSEDED (a revision replaced it: rebase first);
--   - every line is a line of that request as the request has it (SKU, cartons, batches), and every request line is
--     on the quote;
--   - a standard quote has one price per line, at its cartons, and no shipping surcharge;
--   - every band is read off a sheet of that request (D4);
--   - a standard quote drawn from a request carries no freight of its own: no origin warehouse, no surcharge, no
--     SHIPPING_FEE line (tg_quote_no_freight, deferred);
--   - then it is sent.
-- Each refusal names the rule; every case runs in its own subtransaction, undone. Needs the demo seed. Rolled back.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;
-- The quote below names no project (the project rules are 99_quote_project's): a legacy quote, as the column's default
-- says inside this rolled-back transaction.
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

-- A COSTED pricing request of `sku_code` (quote rework 18/12, ADR-0022: a quote is sent only from one), as the
-- application writes it: confirmed, routed from the demo HCM warehouse to a producer of our own, costed at
-- `unit_cost` a piece on one sheet with one break at 1 carton (no sheet when `unit_cost` is null). Ids: md5(k) the request, md5(k || ':line') its line,
-- md5(k || ':sheet') its sheet. pg_temp.quoted(k) marks it QUOTED, as drawing a quote does.
CREATE FUNCTION pg_temp.costed_request(k TEXT, sku_code TEXT, cartons INT, split INT[], unit_cost NUMERIC)
    RETURNS UUID LANGUAGE plpgsql AS $$
DECLARE
    req UUID := md5(k)::uuid;
    req_line UUID := md5(k || ':line')::uuid;
    route UUID := md5(k || ':route')::uuid;
    maker UUID := md5('qa:costed-request:producer')::uuid;
    staff UUID := (SELECT id FROM identity.app_user ORDER BY id LIMIT 1);
    own product.customer_skus%ROWTYPE;
    unit_id UUID;
    unit_factor INT;
    today DATE := (now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date;
BEGIN
    SELECT * INTO own FROM product.customer_skus WHERE sku = sku_code;
    SELECT u.id, u.factor INTO unit_id, unit_factor FROM inventory.uom_conversions u
     WHERE u.variant_id = own.variant_id AND u.active ORDER BY u.factor DESC LIMIT 1;
    INSERT INTO ordering.producer (id, code, name, channel, status, address)
    VALUES (maker, 'QA-COSTED', 'QA xuong in', 'PDF', 'ACTIVE', 'KCN Tan Binh') ON CONFLICT DO NOTHING;
    INSERT INTO ordering.pricing_request (id, request_number, revision_no, root_id, customer_id, source, status,
        batch_count, delivery_recipient_name, delivery_phone, delivery_line1, delivery_ward_code, delivery_ward_name,
        delivery_province_code, delivery_province_name, delivery_country_code, confirmed_by, confirmed_at, route_due_at)
    VALUES (req, 'YCG-20261221-' || lpad((abs(hashtext(k)) % 9000 + 1000)::text, 4, '0'), 1, req, own.customer_id,
        'REORDER', 'AWAITING_ROUTE', cardinality(split), 'Nguyen Van QA', '0900000099', '1 QA', '26734',
        'Phuong Ben Nghe', '79', 'TP. Ho Chi Minh', 'VN', staff, NOW(), NOW() + interval '8 hours');
    INSERT INTO ordering.pricing_request_line (id, pricing_request_id, line_no, customer_sku_id, sku,
        design_snapshot_id, uom_conversion_id, units_per_carton, cartons, batch_cartons)
    VALUES (req_line, req, 1, own.id, own.sku, own.design_snapshot_id, unit_id, unit_factor, cartons, split);
    INSERT INTO ordering.pricing_request_route (id, pricing_request_id, route_no, warehouse_id, cause, locked_by,
        locked_at)
    VALUES (route, req, 1, md5('demo:wh:HCM')::uuid, 'INITIAL', staff, NOW());
    INSERT INTO ordering.pricing_request_route_line (route_id, pricing_request_line_id, producer_id)
    VALUES (route, req_line, maker);
    UPDATE ordering.pricing_request SET status = 'AWAITING_COST', current_route_id = route,
           fingerprint = md5(k) || md5(k), cost_due_at = NOW() + interval '8 hours' WHERE id = req;
    UPDATE ordering.pricing_request SET status = 'COSTED', costed_at = NOW(), costed_by = staff WHERE id = req;
    IF unit_cost IS NOT NULL THEN
        INSERT INTO ordering.sku_cost_sheet (id, customer_sku_id, sku, customer_id, status, valid_from, valid_until,
            origin, entered_by, entered_at, version, created_at, pricing_request_id, pricing_request_route_id)
        VALUES (md5(k || ':sheet')::uuid, own.id, own.sku, own.customer_id, 'ACTIVE', today, today + 90, 'ENTERED',
            staff, NOW(), 0, NOW(), req, route);
        INSERT INTO ordering.sku_cost_break (cost_sheet_id, min_cartons, unit_cost)
        VALUES (md5(k || ':sheet')::uuid, 1, unit_cost);
    END IF;
    RETURN req;
END $$;

CREATE FUNCTION pg_temp.quoted(k TEXT) RETURNS void LANGUAGE sql AS $$
    UPDATE ordering.pricing_request SET status = 'QUOTED', quoted_at = NOW() WHERE id = md5(k)::uuid;
$$;


-- A SKU of the WF-02 customer with a carton, costed at 1,000 a piece in a request of 20 cartons in one batch.
CREATE TEMP TABLE qa_ref ON COMMIT DROP AS
SELECT c.sku, u.id AS uom_id, u.factor, md5('qa:qfr:req:sheet')::uuid AS sheet_id, 1000::bigint AS cost,
       (SELECT id FROM identity.app_user ORDER BY id LIMIT 1) AS sales_id
  FROM product.customer_skus c
  JOIN inventory.uom_conversions u ON u.variant_id = c.variant_id AND u.active AND u.factor > 1
 WHERE c.customer_id = 'c0000000-0000-4000-8000-000000000001' AND c.design_snapshot_id IS NOT NULL
 ORDER BY c.sku, u.factor DESC LIMIT 1;

SELECT pg_temp.expect_true('R0 the demo seed has a SKU of the WF-02 customer with a carton',
    (SELECT count(*) = 1 FROM qa_ref));
SELECT pg_temp.costed_request('qa:qfr:req', sku, 20, ARRAY[20], cost) FROM qa_ref;
SELECT pg_temp.quoted('qa:qfr:req');
-- Another COSTED request of the same SKU: its sheet is in force too, of another request.
SELECT pg_temp.costed_request('qa:qfr:other', sku, 20, ARRAY[20], cost) FROM qa_ref;

-- The quote drawn from the first: its address, one batch, one line of the request's 20 cartons, one price at those
-- cartons banded off the request's sheet (at the suggested price), no freight.
INSERT INTO ordering.quote (id, quote_number, request_id, customer_id, status, valid_until, planned_delivery_batches,
                            delivery_province_code, delivery_province_name, delivery_line1, delivery_recipient_name,
                            delivery_phone, delivery_ward_code, delivery_ward_name, delivery_country_code,
                            pricing_request_id)
VALUES (md5('qa:qfr:quote')::uuid, 'QT-QA-QFR', gen_random_uuid(), 'c0000000-0000-4000-8000-000000000001', 'DRAFT',
        NOW() + INTERVAL '7 days', 1, '79', 'TP. Ho Chi Minh', '1 QA', 'Nguyen Van QA', '0900000099', '26734',
        'Phuong Ben Nghe', 'VN', md5('qa:qfr:req')::uuid);
INSERT INTO ordering.quote_line (id, quote_id, line_no, sku, uom_conversion_id, cartons, units_per_carton, tax_class,
                                 tax_rate, batch_cartons, pricing_request_line_id)
SELECT md5('qa:qfr:line')::uuid, md5('qa:qfr:quote')::uuid, 1, sku, uom_id, 20, factor, 'STANDARD', 10, ARRAY[20],
       md5('qa:qfr:req:line')::uuid
  FROM qa_ref;
INSERT INTO ordering.quote_price_tier (quote_line_id, min_quantity, unit_price, cost_sheet_id, cost_break_cartons,
                                       unit_cost, min_markup_percent, target_markup_percent, floor_unit_price,
                                       suggested_unit_price, suggested_price_step, band_layer, price_zone,
                                       band_snapshot_at)
SELECT md5('qa:qfr:line')::uuid, 20, ceil(cost * 1.30)::bigint, sheet_id, 1, cost, 10, 30, ceil(cost * 1.10)::bigint,
       ceil(cost * 1.30)::bigint, 1, 'DEFAULT', 'AT_OR_ABOVE_SUGGESTED', NOW()
  FROM qa_ref;
SET CONSTRAINTS ALL IMMEDIATE;
SET CONSTRAINTS ALL DEFERRED;

CREATE FUNCTION pg_temp.send() RETURNS TEXT LANGUAGE sql AS $$
    SELECT format('UPDATE ordering.quote SET status = ''SENT'', sent_at = NOW(), sent_by = %L WHERE id = %L',
                  sales_id, md5('qa:qfr:quote')::uuid)
      FROM qa_ref
$$;

\echo '--- from its request, while it is QUOTED (D9, D12)'
-- A request is never taken off a quote (Q1b); a quote drawn up with none - one of before - is not sent.
SELECT pg_temp.expect_fail_by('Q1 a quote drawn from no pricing request sent', 'no pricing request', format($q$
    INSERT INTO ordering.quote (id, quote_number, request_id, customer_id, status, valid_until,
                                planned_delivery_batches, delivery_province_code, delivery_province_name,
                                delivery_line1, delivery_recipient_name, delivery_phone, delivery_ward_code,
                                delivery_ward_name, delivery_country_code)
    VALUES (%1$L, 'QT-QA-QFR0', gen_random_uuid(), 'c0000000-0000-4000-8000-000000000001', 'DRAFT',
            NOW() + INTERVAL '7 days', 1, '79', 'TP. Ho Chi Minh', '1 QA', 'Nguyen Van QA', '0900000099', '26734',
            'Phuong Ben Nghe', 'VN');
    INSERT INTO ordering.quote_line (id, quote_id, line_no, sku, uom_conversion_id, cartons, units_per_carton,
                                     tax_class, tax_rate, batch_cartons)
    SELECT gen_random_uuid(), %1$L, 1, sku, uom_id, 20, factor, 'STANDARD', 10, ARRAY[20] FROM qa_ref;
    UPDATE ordering.quote SET status = 'SENT', sent_at = NOW(), sent_by = (SELECT sales_id FROM qa_ref)
     WHERE id = %1$L $q$, md5('qa:qfr:quote0')::uuid));
SELECT pg_temp.expect_fail_by('Q1b the request taken off a quote', 'never taken away', format($q$
    UPDATE ordering.quote_line SET pricing_request_line_id = NULL WHERE quote_id = %1$L;
    UPDATE ordering.quote SET pricing_request_id = NULL WHERE id = %1$L $q$, md5('qa:qfr:quote')::uuid));
SELECT pg_temp.expect_fail_by('Q2 sent while its request is COSTED (its quote not drawn from it any more)',
    'not QUOTED', format($q$
    UPDATE ordering.pricing_request SET status = 'COSTED' WHERE id = %L; %s $q$,
    md5('qa:qfr:req')::uuid, pg_temp.send()));
SELECT pg_temp.expect_fail_by('Q3 sent while its request is CANCELLED', 'not QUOTED', format($q$
    UPDATE ordering.pricing_request SET status = 'COSTED' WHERE id = %1$L;
    UPDATE ordering.pricing_request SET status = 'CANCELLED', cancelled_at = NOW(),
           cancelled_by = (SELECT sales_id FROM qa_ref), cancel_reason = 'QA' WHERE id = %1$L; %2$s $q$,
    md5('qa:qfr:req')::uuid, pg_temp.send()));

\echo '--- its lines are the request''s (D9)'
SELECT pg_temp.expect_fail_by('L1 a line of other cartons than the request''s', 'not a line of its pricing request',
    format($q$
    UPDATE ordering.quote_price_tier SET min_quantity = 19 WHERE quote_line_id = %1$L;
    UPDATE ordering.quote_line SET cartons = 19, batch_cartons = ARRAY[19] WHERE id = %1$L; %2$s $q$,
    md5('qa:qfr:line')::uuid, pg_temp.send()));
SELECT pg_temp.expect_fail_by('L2 a line naming another request''s line', 'not a line of its pricing request',
    format($q$ UPDATE ordering.quote_line SET pricing_request_line_id = %L WHERE id = %L; %s $q$,
    md5('qa:qfr:other:line')::uuid, md5('qa:qfr:line')::uuid, pg_temp.send()));

\echo '--- one price at its cartons, no surcharge (D8)'
SELECT pg_temp.expect_fail_by('P1 a second price break', 'one price at its cartons', format($q$
    INSERT INTO ordering.quote_price_tier (quote_line_id, min_quantity, unit_price) VALUES (%L, 30, 1200); %s $q$,
    md5('qa:qfr:line')::uuid, pg_temp.send()));
SELECT pg_temp.expect_fail_by('P2 a shipping surcharge on the line', 'no shipping surcharge', format($q$
    UPDATE ordering.quote_line SET shipping_surcharge_per_carton = 0 WHERE id = %L; %s $q$,
    md5('qa:qfr:line')::uuid, pg_temp.send()));

\echo '--- banded off its request''s sheets (D4)'
SELECT pg_temp.expect_fail_by('B1 a band read off another request''s sheet', 'not of its pricing request', format($q$
    UPDATE ordering.quote_price_tier SET cost_sheet_id = %L WHERE quote_line_id = %L; %s $q$,
    md5('qa:qfr:other:sheet')::uuid, md5('qa:qfr:line')::uuid, pg_temp.send()));

\echo '--- no freight of its own (tg_quote_no_freight)'
SELECT pg_temp.expect_fail_by('F1 an origin warehouse on a draft', 'carries no freight of its own', format($q$
    UPDATE ordering.quote SET origin_warehouse_id = %L WHERE id = %L $q$,
    md5('demo:wh:HCM')::uuid, md5('qa:qfr:quote')::uuid));
SELECT pg_temp.expect_fail_by('F2 a shipping surcharge on a draft''s line', 'carries no freight of its own', format($q$
    UPDATE ordering.quote_line SET shipping_surcharge_per_carton = 0 WHERE id = %L $q$, md5('qa:qfr:line')::uuid));
SELECT pg_temp.expect_fail_by('F3 a SHIPPING_FEE line on a draft', 'carries no freight of its own', format($q$
    INSERT INTO ordering.quote_fee_line (id, quote_id, kind, amount, tax_class, tax_rate)
    VALUES (gen_random_uuid(), %L, 'SHIPPING_FEE', 100000, 'STANDARD', 10) $q$, md5('qa:qfr:quote')::uuid));

\echo '--- sent'
SELECT pg_temp.expect_ok('S1 sent from its QUOTED request, its line as the request has it, one banded price',
    pg_temp.send());
SELECT pg_temp.expect_true('S2 it is SENT', (SELECT status = 'SENT' FROM ordering.quote
                                              WHERE id = md5('qa:qfr:quote')::uuid));

ROLLBACK;
\echo 'PASS 99_quote_from_pricing_request'
