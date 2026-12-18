-- =============================================================================
-- Adversarial checks of the cost sheet rules B2.1 / B2.1b added (ADR-0021; V20270420000600__ordering_cost_sheet_rules)
-- and SOAT-CODE-1 F2 (V20270420000900__ordering_cost_sheet_ends_after_entry), and of the demo seed's cost sheets
-- (V20270420000500__demo_cost_sheets_base):
--   - a sheet starts on or before the Vietnam day it is entered and ends on or after it (it may have expired since);
--   - only an ACTIVE customer SKU gets a sheet;
--   - "keep as the previous sheet" names the band of the sheet the band's own sheet replaced, nothing else;
--   - every ACTIVE demo SKU has exactly one sheet in force today, with a break from 1 carton.
-- Rolled back.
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

-- ---- the demo seed ---------------------------------------------------------------------------------------------------

SELECT pg_temp.expect_true('C0 the demo seed has customer SKUs', (SELECT count(*) > 0 FROM product.customer_skus));
-- The per-SKU cost requests are gone (V20270421002100): a SKU's cost is now a pricing request line's, so a SKU has at
-- most one sheet in force per request (or, for the SKU-level sheets of before, none of them), never two.
SELECT pg_temp.expect_true('C1 no customer SKU has two sheets in force of the same pricing request', NOT EXISTS (
    SELECT 1 FROM ordering.sku_cost_sheet s
     WHERE s.status = 'ACTIVE'
     GROUP BY s.customer_sku_id, s.pricing_request_id
    HAVING count(*) > 1));
SELECT pg_temp.expect_true('C2 a demo sheet''s history says who entered it', NOT EXISTS (
    SELECT 1 FROM ordering.sku_cost_sheet s
     WHERE s.id = md5('cost-sheet:' || s.sku)::uuid
       AND NOT EXISTS (SELECT 1 FROM ordering.sku_cost_sheet_change h
                        WHERE h.cost_sheet_id = s.id AND h.action = 'ENTERED' AND h.changed_by = s.entered_by)));

-- The cases below draw their own sheets of DO; the demo's goes first, inside this transaction, which rolls back.
DELETE FROM ordering.sku_cost_sheet WHERE id = md5('cost-sheet:' || sku)::uuid;

CREATE TEMP TABLE qa_ref ON COMMIT DROP AS
SELECT (SELECT id FROM identity.app_user ORDER BY username = 'demo.ketoan' DESC, id LIMIT 1) AS user_id,
       (now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date AS today,
       (SELECT id FROM product.customer_skus WHERE sku = 'LY-GIAY-DEMO-12OZ-DO') AS do_id,
       (SELECT id FROM product.customer_skus WHERE sku = 'LY-GIAY-DEMO-12OZ-XANH') AS xanh_id;

SELECT pg_temp.expect_true('C3 a user and two demo SKUs exist',
    (SELECT user_id IS NOT NULL AND do_id IS NOT NULL AND xanh_id IS NOT NULL FROM qa_ref));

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
-- (ck_sku_cost_sheet_in_force_of_request): each SKU's sheets below are those of a COSTED request of it, made with no
-- sheet (`qa-csr:<sku id>`); the window and band rules attacked are the same for every sheet.
SELECT pg_temp.costed_request('qa-csr:' || do_id, 'LY-GIAY-DEMO-12OZ-DO', 20, ARRAY[20], NULL) FROM qa_ref;
SELECT pg_temp.costed_request('qa-csr:' || xanh_id, 'LY-GIAY-DEMO-12OZ-XANH', 20, ARRAY[20], NULL) FROM qa_ref;

-- A sheet of SKU `sku_id`, of its request above, with one break of 1,000 from 1 carton, entered at `entered_at`.
CREATE FUNCTION pg_temp.sheet(sheet_id UUID, sku_id UUID, valid_from DATE, valid_until DATE,
                              entered_at TIMESTAMPTZ) RETURNS TEXT
    LANGUAGE sql AS $$
    SELECT format($f$
        INSERT INTO ordering.sku_cost_sheet (id, customer_sku_id, sku, customer_id, status, valid_from, valid_until,
                                            origin, entered_by, entered_at, pricing_request_id,
                                            pricing_request_route_id)
        SELECT %L, s.id, s.sku, s.customer_id, 'ACTIVE', %L, %L, 'ENTERED', %L, %L, md5('qa-csr:' || s.id)::uuid,
               md5('qa-csr:' || s.id || ':route')::uuid
          FROM product.customer_skus s WHERE s.id = %L;
        INSERT INTO ordering.sku_cost_break (cost_sheet_id, min_cartons, unit_cost) VALUES (%L, 1, 1000) $f$,
        sheet_id, valid_from, valid_until, (SELECT user_id FROM qa_ref), entered_at, sku_id, sheet_id)
$$;

-- ---- the window ------------------------------------------------------------------------------------------------------

SELECT pg_temp.expect_fail('C4 a sheet starting the day after it is entered', 'ck_sku_cost_sheet_window',
    pg_temp.sheet(md5('qa-csr:late')::uuid, do_id, today + 1, today + 30, NOW())) FROM qa_ref;
-- 00:30 in Vietnam on 2 December is 17:30 UTC on 1 December: the sheet may start on the 2nd, not on the 3rd.
SELECT pg_temp.expect_fail('C5 a sheet starting the Vietnam day after its entry', 'ck_sku_cost_sheet_window',
    pg_temp.sheet(md5('qa-csr:late-utc')::uuid, do_id, DATE '2026-12-03', DATE '2026-12-31',
                  TIMESTAMPTZ '2026-12-02 00:30+07')) FROM qa_ref;
SELECT pg_temp.expect_ok('C5b a sheet starting on its Vietnam entry day, the UTC day before',
    pg_temp.sheet(md5('qa-csr:utc')::uuid, do_id, DATE '2026-12-02', DATE '2026-12-31',
                  TIMESTAMPTZ '2026-12-02 00:30+07')) FROM qa_ref;
DELETE FROM ordering.sku_cost_sheet WHERE id = md5('qa-csr:utc')::uuid;
SELECT pg_temp.expect_fail('C6a a sheet entered today that ended yesterday', 'ck_sku_cost_sheet_window',
    pg_temp.sheet(md5('qa-csr:ended')::uuid, do_id, today - 30, today - 1, NOW())) FROM qa_ref;
SELECT pg_temp.expect_fail('C6b a sheet ending the Vietnam day before its entry, the UTC day of it',
    'ck_sku_cost_sheet_window',
    pg_temp.sheet(md5('qa-csr:ended-utc')::uuid, do_id, DATE '2026-11-20', DATE '2026-12-01',
                  TIMESTAMPTZ '2026-12-02 00:30+07')) FROM qa_ref;
SELECT pg_temp.expect_ok('C6c a sheet ending on its entry day',
    pg_temp.sheet(md5('qa-csr:one-day')::uuid, do_id, today, today, NOW())) FROM qa_ref;
DELETE FROM ordering.sku_cost_sheet WHERE id = md5('qa-csr:one-day')::uuid;
SELECT pg_temp.expect_ok('C6 a sheet entered 40 days ago that has expired since',
    pg_temp.sheet(md5('qa-csr:a')::uuid, do_id, today - 40, today - 1, NOW() - INTERVAL '40 days')) FROM qa_ref;

-- ---- an ACTIVE SKU only ----------------------------------------------------------------------------------------------

SELECT pg_temp.expect_ok('C7 XANH blocked', $q$
    UPDATE product.customer_skus SET status = 'BLOCKED' WHERE sku = 'LY-GIAY-DEMO-12OZ-XANH' $q$);
SELECT pg_temp.expect_fail('C8 a sheet of a BLOCKED SKU', 'tg_sku_cost_sheet_sku_active',
    pg_temp.sheet(md5('qa-csr:blocked')::uuid, xanh_id, today, today + 30, NOW())) FROM qa_ref;
SELECT pg_temp.expect_ok('C9 XANH active again', $q$
    UPDATE product.customer_skus SET status = 'ACTIVE' WHERE sku = 'LY-GIAY-DEMO-12OZ-XANH' $q$);
SELECT pg_temp.expect_ok('C10 a sheet of XANH once it is ACTIVE',
    pg_temp.sheet(md5('qa-csr:x')::uuid, xanh_id, today, today + 30, NOW())) FROM qa_ref;

-- ---- "keep as the previous sheet" ------------------------------------------------------------------------------------

SELECT pg_temp.expect_ok('C11 a band on DO''s sheet a', $q$
    INSERT INTO ordering.sku_margin_override (id, cost_sheet_id, min_markup_percent, target_markup_percent, reason,
                                             set_by, set_at)
    SELECT md5('qa-csr:band-a')::uuid, md5('qa-csr:a')::uuid, 20, 50, 'own band', user_id, NOW() FROM qa_ref $q$);
SELECT pg_temp.expect_ok('C12 a band on XANH''s sheet', $q$
    INSERT INTO ordering.sku_margin_override (id, cost_sheet_id, min_markup_percent, target_markup_percent, reason,
                                             set_by, set_at)
    SELECT md5('qa-csr:band-x')::uuid, md5('qa-csr:x')::uuid, 20, 50, 'own band', user_id, NOW() FROM qa_ref $q$);
-- Within a request a sheet is replaced by its extension or a route change, never by another typed one
-- (tg_sku_cost_sheet_request_line): b is a's extension.
SELECT pg_temp.expect_ok('C13 DO''s sheet b, a''s extension, supersedes sheet a', $q$
    UPDATE ordering.sku_cost_sheet SET status = 'SUPERSEDED', superseded_at = NOW(),
           superseded_by_id = md5('qa-csr:b')::uuid WHERE id = md5('qa-csr:a')::uuid;
    $q$ || replace(replace(pg_temp.sheet(md5('qa-csr:b')::uuid, (SELECT do_id FROM qa_ref), (SELECT today FROM qa_ref),
                                         (SELECT today FROM qa_ref) + 30, NOW()),
                           '''ENTERED''', format('''EXTENDED'', %L', md5('qa-csr:a')::uuid)),
                   'origin, entered_by', 'origin, source_sheet_id, entered_by'));
SELECT pg_temp.expect_fail('C14 sheet b keeps the band of another SKU''s sheet in force',
    'tg_sku_margin_override_kept_from', $q$
    INSERT INTO ordering.sku_margin_override (id, cost_sheet_id, min_markup_percent, target_markup_percent, reason,
                                             set_by, set_at, kept_from_override_id)
    SELECT md5('qa-csr:band-b')::uuid, md5('qa-csr:b')::uuid, 20, 50, 'keep', user_id, NOW(),
           md5('qa-csr:band-x')::uuid FROM qa_ref $q$);
SELECT pg_temp.expect_ok('C15 sheet b keeps the band of sheet a, which it replaced', $q$
    INSERT INTO ordering.sku_margin_override (id, cost_sheet_id, min_markup_percent, target_markup_percent, reason,
                                             set_by, set_at, kept_from_override_id)
    SELECT md5('qa-csr:band-b')::uuid, md5('qa-csr:b')::uuid, 20, 50, 'keep', user_id, NOW(),
           md5('qa-csr:band-a')::uuid FROM qa_ref $q$);
SELECT pg_temp.expect_fail('C16 the kept band swapped for another afterwards', 'tg_sku_margin_override_kept_from', $q$
    UPDATE ordering.sku_margin_override SET kept_from_override_id = md5('qa-csr:band-x')::uuid
     WHERE id = md5('qa-csr:band-b')::uuid $q$);

ROLLBACK;
