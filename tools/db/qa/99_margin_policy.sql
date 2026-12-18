-- =============================================================================
-- Adversarial checks of the margin policy (quote rework 2026-12-15, ADR-0021; V20270420000100__ordering_pricing_policy,
-- V20270420000200__ordering_sku_cost_sheet):
--   - layer (a) is one row, seeded 10 % / 30 %, step 1 VND, 30 days, notice 7 days, digest 08:00, due 8 working hours;
--     0 <= min <= target <= 1000, the step one of the offered ones, the days and hours in range;
--   - layer (b) is one pair per print product type, in the same range;
--   - layer (c) is one band per cost sheet, with a reason that is not blank, pairs per break only for the sheet's own
--     breaks, set, changed or removed only while the sheet is in force; nothing ties it to a price review any more
--     (owner decision D2, 16/12: no "approve and keep as the SKU's band");
--   - the history names what its layer names, moves a pair as a pair, carries a note on a SKU band, and is append-only.
-- Rolled back at the end.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;

-- The demo seed gives every demo SKU a sheet in force (V20270420000500); the cases below draw their own, so the demo's
-- are taken away first, inside this transaction, which rolls back.
DELETE FROM ordering.sku_cost_sheet WHERE id = md5('cost-sheet:' || sku)::uuid;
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
       (SELECT id FROM identity.app_user ORDER BY username = 'demo.truongkd' DESC, id LIMIT 1) AS manager_id,
       (SELECT id FROM product.print_product_types ORDER BY code LIMIT 1) AS type_id,
       (SELECT id FROM product.customer_skus WHERE sku = 'LY-GIAY-DEMO-12OZ-DO') AS do_id,
       (SELECT id FROM product.customer_skus WHERE sku = 'LY-GIAY-DEMO-12OZ-XANH') AS xanh_id,
       (SELECT id FROM ordering.quote ORDER BY id LIMIT 1) AS quote_id,
       (now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date AS today;

SELECT pg_temp.expect_true('M0 two users, a print product type, two demo SKUs and a quote exist',
    (SELECT user_id IS NOT NULL AND manager_id IS NOT NULL AND user_id <> manager_id AND type_id IS NOT NULL
        AND do_id IS NOT NULL AND xanh_id IS NOT NULL AND quote_id IS NOT NULL FROM qa_ref));

-- ---- layer (a) -------------------------------------------------------------------------------------------------------

SELECT pg_temp.expect_true('M1 one policy row, id 1, seeded 10 / 30 %, step 1, 30 days, notice 7, 08:00, 8 h / 8 h',
    (SELECT count(*) = 1 AND bool_and(id = 1 AND min_markup_percent = 10 AND target_markup_percent = 30
            AND suggested_price_step = 1 AND cost_validity_days = 30 AND cost_expiry_notice_days = 7
            AND cost_digest_time = TIME '08:00' AND cost_request_due_hours = 8 AND price_review_due_hours = 8)
       FROM ordering.pricing_policy));
SELECT pg_temp.expect_fail('M2 a second policy row', 'ck_pricing_policy_single', $q$
    INSERT INTO ordering.pricing_policy (id, min_markup_percent, target_markup_percent, suggested_price_step,
        cost_validity_days, cost_expiry_notice_days, cost_digest_time, cost_request_due_hours, price_review_due_hours)
    VALUES (2, 10, 30, 1, 30, 7, '08:00', 8, 8) $q$);
SELECT pg_temp.expect_fail('M3 a minimum above the target', 'ck_pricing_policy_markup', $q$
    UPDATE ordering.pricing_policy SET min_markup_percent = 31 WHERE id = 1 $q$);
SELECT pg_temp.expect_fail('M4 a target above 1000 %', 'ck_pricing_policy_markup', $q$
    UPDATE ordering.pricing_policy SET target_markup_percent = 1000.01 WHERE id = 1 $q$);
SELECT pg_temp.expect_fail('M5 a negative minimum', 'ck_pricing_policy_markup', $q$
    UPDATE ordering.pricing_policy SET min_markup_percent = -0.01 WHERE id = 1 $q$);
SELECT pg_temp.expect_fail('M6 a price step of 7 VND', 'ck_pricing_policy_price_step', $q$
    UPDATE ordering.pricing_policy SET suggested_price_step = 7 WHERE id = 1 $q$);
SELECT pg_temp.expect_fail('M7 a validity of 0 days', 'ck_pricing_policy_validity', $q$
    UPDATE ordering.pricing_policy SET cost_validity_days = 0 WHERE id = 1 $q$);
SELECT pg_temp.expect_fail('M8 a notice of 61 days', 'ck_pricing_policy_notice', $q$
    UPDATE ordering.pricing_policy SET cost_expiry_notice_days = 61 WHERE id = 1 $q$);
SELECT pg_temp.expect_fail('M9 a review due after 241 working hours', 'ck_pricing_policy_due_hours', $q$
    UPDATE ordering.pricing_policy SET price_review_due_hours = 241 WHERE id = 1 $q$);
SELECT pg_temp.expect_ok('M10 minimum equal to target, 0 and 1000, a step of 1000', $q$
    UPDATE ordering.pricing_policy SET min_markup_percent = 0, target_markup_percent = 0 WHERE id = 1;
    UPDATE ordering.pricing_policy SET min_markup_percent = 1000, target_markup_percent = 1000,
                                       suggested_price_step = 1000 WHERE id = 1 $q$);

-- ---- layer (b) -------------------------------------------------------------------------------------------------------

SELECT pg_temp.expect_ok('M11 a pair for a print product type', $q$
    INSERT INTO ordering.margin_policy_product_type (id, print_product_type_id, min_markup_percent,
                                                    target_markup_percent)
    SELECT md5('qa-mp:type')::uuid, type_id, 15, 40 FROM qa_ref $q$);
SELECT pg_temp.expect_fail('M12 a second pair for the same type', 'uk_margin_policy_product_type', $q$
    INSERT INTO ordering.margin_policy_product_type (id, print_product_type_id, min_markup_percent,
                                                    target_markup_percent)
    SELECT gen_random_uuid(), type_id, 8, 20 FROM qa_ref $q$);
SELECT pg_temp.expect_fail('M13 a type''s minimum above its target', 'ck_margin_policy_product_type_markup', $q$
    UPDATE ordering.margin_policy_product_type SET min_markup_percent = 41 WHERE id = md5('qa-mp:type')::uuid $q$);
SELECT pg_temp.expect_fail('M14 a pair for a type that does not exist', 'fk_margin_policy_product_type_type', $q$
    INSERT INTO ordering.margin_policy_product_type (id, print_product_type_id, min_markup_percent,
                                                    target_markup_percent)
    VALUES (gen_random_uuid(), gen_random_uuid(), 8, 20) $q$);

-- ---- layer (c) -------------------------------------------------------------------------------------------------------
-- Two sheets in force, each of a COSTED pricing request (a sheet in force names one since the quote rework of 18/12,
-- ADR-0022 D4) and so with one break, at 1 carton (D3): DO's and XANH's. A request sheet has no break of 5 or 10
-- cartons any more, so the pairs per break below are at 1 carton.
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

SELECT pg_temp.expect_ok('M15 a sheet of DO and one of XANH', $q$
    SELECT pg_temp.costed_request('qa-mp:sheet-LY-GIAY-DEMO-12OZ-DO', 'LY-GIAY-DEMO-12OZ-DO', 20, ARRAY[20], 1000);
    SELECT pg_temp.costed_request('qa-mp:sheet-LY-GIAY-DEMO-12OZ-XANH', 'LY-GIAY-DEMO-12OZ-XANH', 20, ARRAY[20], 1000) $q$);

CREATE FUNCTION pg_temp.band(band_id TEXT, sheet_sku TEXT, reason TEXT, extra TEXT DEFAULT '') RETURNS TEXT
    LANGUAGE sql AS $$
    SELECT format($f$ INSERT INTO ordering.sku_margin_override (id, cost_sheet_id, min_markup_percent,
                         target_markup_percent, reason, set_by, set_at)
                      VALUES (md5(%L)::uuid, md5('qa-mp:sheet-' || %L || ':sheet')::uuid, 20, 50, %s, %L, NOW()) $f$,
                  band_id, sheet_sku, coalesce(quote_literal(reason), 'NULL'), (SELECT manager_id FROM qa_ref))
        || extra
$$;

SELECT pg_temp.expect_fail('M16 a SKU band with no reason', 'reason',
    pg_temp.band('qa-mp:no-reason', 'LY-GIAY-DEMO-12OZ-DO', NULL));
SELECT pg_temp.expect_fail('M17 a SKU band with a blank reason', 'ck_sku_margin_override_reason',
    pg_temp.band('qa-mp:blank', 'LY-GIAY-DEMO-12OZ-DO', '   '));
SELECT pg_temp.expect_fail('M18 a SKU band with its minimum above its target', 'ck_sku_margin_override_markup',
    pg_temp.band('qa-mp:pair', 'LY-GIAY-DEMO-12OZ-DO', 'big customer')
    || $q$; UPDATE ordering.sku_margin_override SET min_markup_percent = 60 WHERE id = md5('qa-mp:pair')::uuid $q$);
SELECT pg_temp.expect_ok('M19 a band of DO''s sheet, with a pair of its own for its break',
    pg_temp.band('qa-mp:do', 'LY-GIAY-DEMO-12OZ-DO', 'big customer', $q$;
    INSERT INTO ordering.sku_margin_override_break (override_id, cost_sheet_id, min_cartons, min_markup_percent,
                                                   target_markup_percent)
    VALUES (md5('qa-mp:do')::uuid, md5('qa-mp:sheet-LY-GIAY-DEMO-12OZ-DO:sheet')::uuid, 1, 5, 15) $q$));
SELECT pg_temp.expect_fail('M20 a second band of the same sheet', 'uk_sku_margin_override_sheet',
    pg_temp.band('qa-mp:do-2', 'LY-GIAY-DEMO-12OZ-DO', 'again'));
SELECT pg_temp.expect_fail('M21 a pair for a break the sheet does not have', 'fk_sku_margin_override_break_break', $q$
    INSERT INTO ordering.sku_margin_override_break (override_id, cost_sheet_id, min_cartons, min_markup_percent,
                                                   target_markup_percent)
    VALUES (md5('qa-mp:do')::uuid, md5('qa-mp:sheet-LY-GIAY-DEMO-12OZ-DO:sheet')::uuid, 5, 5, 15) $q$);
SELECT pg_temp.expect_fail('M22 a pair naming a break of another sheet', 'tg_sku_margin_override_break_sheet', $q$
    INSERT INTO ordering.sku_margin_override_break (override_id, cost_sheet_id, min_cartons, min_markup_percent,
                                                   target_markup_percent)
    VALUES (md5('qa-mp:do')::uuid, md5('qa-mp:sheet-LY-GIAY-DEMO-12OZ-XANH:sheet')::uuid, 1, 5, 15) $q$);
SELECT pg_temp.expect_fail('M23 a pair per break out of range', 'ck_sku_margin_override_break_markup', $q$
    UPDATE ordering.sku_margin_override_break SET target_markup_percent = 4 WHERE override_id = md5('qa-mp:do')::uuid $q$);
SELECT pg_temp.expect_fail('M24 a band moved to another sheet', 'tg_sku_margin_override_sheet_active', $q$
    UPDATE ordering.sku_margin_override SET cost_sheet_id = md5('qa-mp:sheet-LY-GIAY-DEMO-12OZ-XANH:sheet')::uuid
     WHERE id = md5('qa-mp:do')::uuid $q$);

-- XANH's sheet is superseded by its extension (within a request a sheet is replaced by its extension or a route change,
-- tg_sku_cost_sheet_request_line); its band (set first) stays as it was.
SELECT pg_temp.expect_ok('M25 a band of XANH''s sheet, then the sheet superseded by a new one',
    pg_temp.band('qa-mp:xanh', 'LY-GIAY-DEMO-12OZ-XANH', 'trial run') || format($q$;
    UPDATE ordering.sku_cost_sheet SET status = 'SUPERSEDED', superseded_at = NOW(),
           superseded_by_id = md5('qa-mp:sheet-xanh-2')::uuid WHERE id = md5('qa-mp:sheet-LY-GIAY-DEMO-12OZ-XANH:sheet')::uuid;
    INSERT INTO ordering.sku_cost_sheet (id, customer_sku_id, sku, customer_id, status, valid_from, valid_until,
                                        origin, source_sheet_id, entered_by, entered_at, pricing_request_id,
                                        pricing_request_route_id)
    SELECT md5('qa-mp:sheet-xanh-2')::uuid, s.id, s.sku, s.customer_id, 'ACTIVE', %L::date, %L::date + 120,
           'EXTENDED', md5('qa-mp:sheet-LY-GIAY-DEMO-12OZ-XANH:sheet')::uuid, %L::uuid, NOW(),
           md5('qa-mp:sheet-LY-GIAY-DEMO-12OZ-XANH')::uuid, md5('qa-mp:sheet-LY-GIAY-DEMO-12OZ-XANH:route')::uuid
      FROM product.customer_skus s WHERE s.sku = 'LY-GIAY-DEMO-12OZ-XANH';
    INSERT INTO ordering.sku_cost_break (cost_sheet_id, min_cartons, unit_cost)
    VALUES (md5('qa-mp:sheet-xanh-2')::uuid, 1, 1000) $q$, today, today, user_id)) FROM qa_ref;
SELECT pg_temp.expect_fail('M26 the band of a superseded sheet changed', 'tg_sku_margin_override_sheet_active', $q$
    UPDATE ordering.sku_margin_override SET target_markup_percent = 60 WHERE id = md5('qa-mp:xanh')::uuid $q$);
SELECT pg_temp.expect_fail('M27 the band of a superseded sheet removed', 'tg_sku_margin_override_sheet_active', $q$
    DELETE FROM ordering.sku_margin_override WHERE id = md5('qa-mp:xanh')::uuid $q$);
SELECT pg_temp.expect_fail('M28 a pair per break added to the band of a superseded sheet',
    'tg_sku_margin_override_break_sheet', $q$
    INSERT INTO ordering.sku_margin_override_break (override_id, cost_sheet_id, min_cartons, min_markup_percent,
                                                   target_markup_percent)
    VALUES (md5('qa-mp:xanh')::uuid, md5('qa-mp:sheet-LY-GIAY-DEMO-12OZ-XANH:sheet')::uuid, 1, 5, 15) $q$);
SELECT pg_temp.expect_ok('M29 "keep as the previous sheet": the new sheet''s band copies the old one', $q$
    INSERT INTO ordering.sku_margin_override (id, cost_sheet_id, min_markup_percent, target_markup_percent, reason,
                                             set_by, set_at, kept_from_override_id)
    SELECT md5('qa-mp:xanh-kept')::uuid, md5('qa-mp:sheet-xanh-2')::uuid, 20, 50, 'keep the previous band',
           manager_id, NOW(), md5('qa-mp:xanh')::uuid FROM qa_ref $q$);

SELECT pg_temp.expect_true('M30 a SKU band names no price review (D2): the column and its rule are gone',
    NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema = 'ordering'
                   AND table_name = 'sku_margin_override' AND column_name = 'from_price_review_id')
    AND NOT EXISTS (SELECT 1 FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
                     WHERE n.nspname = 'ordering' AND p.proname = 'check_sku_margin_override_from_review')
    AND NOT EXISTS (SELECT 1 FROM pg_trigger WHERE tgname = 'tg_sku_margin_override_from_review'));

-- ---- the history -----------------------------------------------------------------------------------------------------

CREATE FUNCTION pg_temp.change(layer TEXT, type_id TEXT, sheet_id TEXT, field TEXT, pair TEXT, vals TEXT,
                               note TEXT) RETURNS TEXT
    LANGUAGE sql AS $$
    SELECT format($f$ INSERT INTO ordering.margin_policy_change (id, layer, print_product_type_id, cost_sheet_id,
                         field, min_before, target_before, min_after, target_after, value_before, value_after, note,
                         changed_by, changed_at)
                      VALUES (gen_random_uuid(), %L, %s, %s, %L, %s, %s, %s, (SELECT manager_id FROM qa_ref),
                              NOW()) $f$,
                  layer, type_id, sheet_id, field, pair, vals, note)
$$;

SELECT pg_temp.expect_ok('M35 history: the default pair, the digest hour, a type pair set, a SKU band with a note',
    pg_temp.change('DEFAULT', 'NULL', 'NULL', 'MARKUP', '10, 30, 12, 35', 'NULL, NULL', 'NULL') || ';'
    || pg_temp.change('DEFAULT', 'NULL', 'NULL', 'COST_DIGEST_TIME', 'NULL, NULL, NULL, NULL', '480, 540', 'NULL')
    || ';' || pg_temp.change('PRODUCT_TYPE', quote_literal(type_id), 'NULL', 'MARKUP', 'NULL, NULL, 15, 40',
                             'NULL, NULL', 'NULL')
    || ';' || pg_temp.change('SKU', 'NULL', quote_literal(md5('qa-mp:sheet-LY-GIAY-DEMO-12OZ-DO:sheet')), 'MARKUP',
                             'NULL, NULL, 20, 50', 'NULL, NULL', quote_literal('big customer'))) FROM qa_ref;
SELECT pg_temp.expect_fail('M36 a SKU band change with no note', 'ck_margin_policy_change_note',
    pg_temp.change('SKU', 'NULL', quote_literal(md5('qa-mp:sheet-LY-GIAY-DEMO-12OZ-DO:sheet')), 'MARKUP',
                   '20, 50, 25, 50', 'NULL, NULL', 'NULL'));
SELECT pg_temp.expect_fail('M37 a type change naming no type', 'ck_margin_policy_change_target',
    pg_temp.change('PRODUCT_TYPE', 'NULL', 'NULL', 'MARKUP', '15, 40, 16, 40', 'NULL, NULL', 'NULL'));
SELECT pg_temp.expect_fail('M38 a type layer changing a setting', 'ck_margin_policy_change_target',
    pg_temp.change('PRODUCT_TYPE', quote_literal(type_id), 'NULL', 'SUGGESTED_PRICE_STEP', 'NULL, NULL, NULL, NULL',
                   '1, 50', 'NULL')) FROM qa_ref;
SELECT pg_temp.expect_fail('M39 an unknown field', 'ck_margin_policy_change_field',
    pg_temp.change('DEFAULT', 'NULL', 'NULL', 'PRICE_REVIEW_DUE_HOURS''', 'NULL, NULL, NULL, NULL', '8, 16', 'NULL'));
SELECT pg_temp.expect_fail('M40 a pair change carrying a setting value', 'ck_margin_policy_change_values',
    pg_temp.change('DEFAULT', 'NULL', 'NULL', 'MARKUP', '10, 30, 12, 35', '1, 2', 'NULL'));
SELECT pg_temp.expect_fail('M41 half a pair', 'ck_margin_policy_change_values',
    pg_temp.change('DEFAULT', 'NULL', 'NULL', 'MARKUP', '10, 30, 12, NULL', 'NULL, NULL', 'NULL'));
SELECT pg_temp.expect_fail('M42 the default removed', 'ck_margin_policy_change_values',
    pg_temp.change('DEFAULT', 'NULL', 'NULL', 'MARKUP', '10, 30, NULL, NULL', 'NULL, NULL', 'NULL'));
SELECT pg_temp.expect_fail('M43 a setting change with no value after', 'ck_margin_policy_change_values',
    pg_temp.change('DEFAULT', 'NULL', 'NULL', 'COST_VALIDITY_DAYS', 'NULL, NULL, NULL, NULL', '30, NULL', 'NULL'));
SELECT pg_temp.expect_true('M44 the history names no price review (D2): the column is gone',
    NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema = 'ordering'
                   AND table_name = 'margin_policy_change' AND column_name = 'quote_price_review_id'));
SELECT pg_temp.expect_fail('M45 a history row edited', 'append-only', $q$
    UPDATE ordering.margin_policy_change SET note = 'x' $q$);
SELECT pg_temp.expect_fail('M46 a history row deleted', 'append-only', $q$
    DELETE FROM ordering.margin_policy_change $q$);

ROLLBACK;
