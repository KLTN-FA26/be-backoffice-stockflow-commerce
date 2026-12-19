-- =============================================================================
-- Adversarial checks: an extension never shortens a cost sheet (quote rework 2026-12-15, ADR-0021; KE-HOACH 3.2c T1b;
-- SOAT-CODE-5 F1; V20270420001900__ordering_cost_sheet_extension_later):
--   - an EXTENDED sheet ending the day its source ends, or earlier, is refused (tg_sku_cost_sheet_extension_later);
--   - one ending later is accepted.
-- Uses the demo SKU LY-GIAY-DEMO-12OZ-DO, whose demo sheet is taken away first, and a COSTED pricing request of it
-- (a sheet in force names one since ADR-0022). Rolled back.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;

CREATE FUNCTION pg_temp.expect_fail(label TEXT, rule TEXT, stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
DECLARE
    refused_by TEXT;
BEGIN
    BEGIN
        EXECUTE stmt;
        SET CONSTRAINTS ALL IMMEDIATE;
        SET CONSTRAINTS ALL DEFERRED;
    EXCEPTION WHEN OTHERS THEN
        GET STACKED DIAGNOSTICS refused_by = CONSTRAINT_NAME;
        IF position(rule IN SQLERRM) = 0 AND refused_by IS DISTINCT FROM rule THEN
            RAISE EXCEPTION 'FAIL  %: refused, but not by %: % [%]', label, rule, SQLERRM, refused_by;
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

CREATE TEMP TABLE qa_ref ON COMMIT DROP AS
SELECT (SELECT id FROM identity.app_user ORDER BY username = 'demo.ketoan' DESC, id LIMIT 1) AS user_id,
       (now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date AS today;

DELETE FROM ordering.sku_cost_sheet WHERE id = md5('cost-sheet:LY-GIAY-DEMO-12OZ-DO')::uuid;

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

-- Since the quote rework of 18/12 (ADR-0022, D4) a sheet in force costs a pricing request's line
-- (ck_sku_cost_sheet_in_force_of_request): the sheets below are those of a COSTED request of DO, made with no sheet so the
-- script types its first one.
SELECT pg_temp.costed_request('qa-ext:req', 'LY-GIAY-DEMO-12OZ-DO', 20, ARRAY[20], NULL);

-- A sheet of DO named `sheet_id`, of `origin` from `source` (null: none), from `valid_from` to `valid_until`, entered
-- now, of the request above, one break 1 @ 1000 (D3); `replaces` (null: none) superseded by it in the same statement.
CREATE FUNCTION pg_temp.sheet(sheet_id TEXT, origin TEXT, source TEXT, valid_from DATE, valid_until DATE,
                              replaces TEXT DEFAULT NULL) RETURNS TEXT LANGUAGE sql AS $$
    SELECT CASE WHEN replaces IS NULL THEN '' ELSE format($f$
        UPDATE ordering.sku_cost_sheet SET status = 'SUPERSEDED', superseded_at = NOW(),
               superseded_by_id = md5(%L)::uuid WHERE id = md5(%L)::uuid; $f$, sheet_id, replaces) END
        || format($f$
        INSERT INTO ordering.sku_cost_sheet (id, customer_sku_id, sku, customer_id, status, valid_from, valid_until,
                                            origin, source_sheet_id, entered_by, entered_at, pricing_request_id,
                                            pricing_request_route_id)
        SELECT md5(%L)::uuid, s.id, s.sku, s.customer_id, 'ACTIVE', %L, %L, %L, %s, (SELECT user_id FROM qa_ref), NOW(),
               md5('qa-ext:req')::uuid, md5('qa-ext:req:route')::uuid
          FROM product.customer_skus s WHERE s.sku = 'LY-GIAY-DEMO-12OZ-DO';
        INSERT INTO ordering.sku_cost_break (cost_sheet_id, min_cartons, unit_cost)
        VALUES (md5(%L)::uuid, 1, 1000) $f$,
        sheet_id, valid_from, valid_until, origin,
        CASE WHEN source IS NULL THEN 'NULL' ELSE format('md5(%L)::uuid', source) END, sheet_id)
$$;

SELECT pg_temp.expect_true('E0 a user and DO exist, DO has no sheet in force',
    (SELECT user_id IS NOT NULL FROM qa_ref)
    AND EXISTS (SELECT 1 FROM product.customer_skus WHERE sku = 'LY-GIAY-DEMO-12OZ-DO')
    AND NOT EXISTS (SELECT 1 FROM ordering.sku_cost_sheet WHERE sku = 'LY-GIAY-DEMO-12OZ-DO' AND status = 'ACTIVE'));
SELECT pg_temp.expect_ok('E1 DO''s typed sheet runs 60 days',
    pg_temp.sheet('qa-ext:a1', 'ENTERED', NULL, today, today + 60)) FROM qa_ref;
SELECT pg_temp.expect_fail('E2 an extension ending the day its source ends', 'tg_sku_cost_sheet_extension_later',
    pg_temp.sheet('qa-ext:same', 'EXTENDED', 'qa-ext:a1', today, today + 60, 'qa-ext:a1')) FROM qa_ref;
SELECT pg_temp.expect_fail('E3 an extension cutting 30 days off its source', 'tg_sku_cost_sheet_extension_later',
    pg_temp.sheet('qa-ext:short', 'EXTENDED', 'qa-ext:a1', today, today + 30, 'qa-ext:a1')) FROM qa_ref;
SELECT pg_temp.expect_ok('E4 an extension a day longer than its source',
    pg_temp.sheet('qa-ext:a2', 'EXTENDED', 'qa-ext:a1', today, today + 61, 'qa-ext:a1')) FROM qa_ref;
-- E5 (a typed sheet may end before the one it replaces) is retired: within a pricing request a new typed cost is a
-- route change (tg_sku_cost_sheet_request_line, 99_pricing_request.sql), not a sheet typed over the old one.
SELECT pg_temp.expect_true('E6 DO''s sheet in force is the extension',
    (SELECT id = md5('qa-ext:a2')::uuid FROM ordering.sku_cost_sheet
      WHERE sku = 'LY-GIAY-DEMO-12OZ-DO' AND status = 'ACTIVE'));

ROLLBACK;
