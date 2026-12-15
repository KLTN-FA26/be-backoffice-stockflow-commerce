-- =============================================================================
-- Adversarial checks of the margin policy (quote rework 2026-12-15, ADR-0021; V20270420000100__ordering_pricing_policy,
-- V20270420000200__ordering_sku_cost_sheet):
--   - layer (a) is one row, seeded 10 % / 30 %, step 1 VND, 30 days, notice 7 days, digest 08:00, due 8 working hours;
--     0 <= min <= target <= 1000, the step one of the offered ones, the days and hours in range;
--   - layer (b) is one pair per print product type, in the same range;
--   - layer (c) is one band per cost sheet, with a reason that is not blank, pairs per break only for the sheet's own
--     breaks, set, changed or removed only while the sheet is in force; a band from a price review needs the review
--     approved and takes its reason;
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
-- Two sheets in force: DO's (breaks 1 and 10) and XANH's (breaks 1 and 5).

SELECT pg_temp.expect_ok('M15 a sheet of DO and one of XANH', format($q$
    INSERT INTO ordering.sku_cost_sheet (id, customer_sku_id, sku, customer_id, status, valid_from, valid_until,
                                        origin, entered_by, entered_at)
    SELECT md5('qa-mp:sheet-' || s.sku)::uuid, s.id, s.sku, s.customer_id, 'ACTIVE', %L::date, %L::date + 30,
           'ENTERED', %L::uuid, NOW()
      FROM product.customer_skus s WHERE s.sku IN ('LY-GIAY-DEMO-12OZ-DO', 'LY-GIAY-DEMO-12OZ-XANH');
    INSERT INTO ordering.sku_cost_break (cost_sheet_id, min_cartons, unit_cost)
    VALUES (md5('qa-mp:sheet-LY-GIAY-DEMO-12OZ-DO')::uuid, 1, 1000),
           (md5('qa-mp:sheet-LY-GIAY-DEMO-12OZ-DO')::uuid, 10, 900),
           (md5('qa-mp:sheet-LY-GIAY-DEMO-12OZ-XANH')::uuid, 1, 1000),
           (md5('qa-mp:sheet-LY-GIAY-DEMO-12OZ-XANH')::uuid, 5, 950) $q$, today, today, user_id)) FROM qa_ref;

CREATE FUNCTION pg_temp.band(band_id TEXT, sheet_sku TEXT, reason TEXT, extra TEXT DEFAULT '') RETURNS TEXT
    LANGUAGE sql AS $$
    SELECT format($f$ INSERT INTO ordering.sku_margin_override (id, cost_sheet_id, min_markup_percent,
                         target_markup_percent, reason, set_by, set_at)
                      VALUES (md5(%L)::uuid, md5('qa-mp:sheet-' || %L)::uuid, 20, 50, %s, %L, NOW()) $f$,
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
SELECT pg_temp.expect_ok('M19 a band of DO''s sheet, with a pair of its own for 10 cartons',
    pg_temp.band('qa-mp:do', 'LY-GIAY-DEMO-12OZ-DO', 'big customer', $q$;
    INSERT INTO ordering.sku_margin_override_break (override_id, cost_sheet_id, min_cartons, min_markup_percent,
                                                   target_markup_percent)
    VALUES (md5('qa-mp:do')::uuid, md5('qa-mp:sheet-LY-GIAY-DEMO-12OZ-DO')::uuid, 10, 5, 15) $q$));
SELECT pg_temp.expect_fail('M20 a second band of the same sheet', 'uk_sku_margin_override_sheet',
    pg_temp.band('qa-mp:do-2', 'LY-GIAY-DEMO-12OZ-DO', 'again'));
SELECT pg_temp.expect_fail('M21 a pair for a break the sheet does not have', 'fk_sku_margin_override_break_break', $q$
    INSERT INTO ordering.sku_margin_override_break (override_id, cost_sheet_id, min_cartons, min_markup_percent,
                                                   target_markup_percent)
    VALUES (md5('qa-mp:do')::uuid, md5('qa-mp:sheet-LY-GIAY-DEMO-12OZ-DO')::uuid, 5, 5, 15) $q$);
SELECT pg_temp.expect_fail('M22 a pair naming a break of another sheet', 'tg_sku_margin_override_break_sheet', $q$
    INSERT INTO ordering.sku_margin_override_break (override_id, cost_sheet_id, min_cartons, min_markup_percent,
                                                   target_markup_percent)
    VALUES (md5('qa-mp:do')::uuid, md5('qa-mp:sheet-LY-GIAY-DEMO-12OZ-XANH')::uuid, 5, 5, 15) $q$);
SELECT pg_temp.expect_fail('M23 a pair per break out of range', 'ck_sku_margin_override_break_markup', $q$
    UPDATE ordering.sku_margin_override_break SET target_markup_percent = 4 WHERE override_id = md5('qa-mp:do')::uuid $q$);
SELECT pg_temp.expect_fail('M24 a band moved to another sheet', 'tg_sku_margin_override_sheet_active', $q$
    UPDATE ordering.sku_margin_override SET cost_sheet_id = md5('qa-mp:sheet-LY-GIAY-DEMO-12OZ-XANH')::uuid
     WHERE id = md5('qa-mp:do')::uuid $q$);

-- XANH's sheet is superseded by a new one; its band (set first) stays as it was.
SELECT pg_temp.expect_ok('M25 a band of XANH''s sheet, then the sheet superseded by a new one',
    pg_temp.band('qa-mp:xanh', 'LY-GIAY-DEMO-12OZ-XANH', 'trial run') || format($q$;
    UPDATE ordering.sku_cost_sheet SET status = 'SUPERSEDED', superseded_at = NOW(),
           superseded_by_id = md5('qa-mp:sheet-xanh-2')::uuid WHERE id = md5('qa-mp:sheet-LY-GIAY-DEMO-12OZ-XANH')::uuid;
    INSERT INTO ordering.sku_cost_sheet (id, customer_sku_id, sku, customer_id, status, valid_from, valid_until,
                                        origin, entered_by, entered_at)
    SELECT md5('qa-mp:sheet-xanh-2')::uuid, s.id, s.sku, s.customer_id, 'ACTIVE', %L::date, %L::date + 30,
           'ENTERED', %L::uuid, NOW() FROM product.customer_skus s WHERE s.sku = 'LY-GIAY-DEMO-12OZ-XANH';
    INSERT INTO ordering.sku_cost_break (cost_sheet_id, min_cartons, unit_cost)
    VALUES (md5('qa-mp:sheet-xanh-2')::uuid, 1, 1100) $q$, today, today, user_id)) FROM qa_ref;
SELECT pg_temp.expect_fail('M26 the band of a superseded sheet changed', 'tg_sku_margin_override_sheet_active', $q$
    UPDATE ordering.sku_margin_override SET target_markup_percent = 60 WHERE id = md5('qa-mp:xanh')::uuid $q$);
SELECT pg_temp.expect_fail('M27 the band of a superseded sheet removed', 'tg_sku_margin_override_sheet_active', $q$
    DELETE FROM ordering.sku_margin_override WHERE id = md5('qa-mp:xanh')::uuid $q$);
SELECT pg_temp.expect_fail('M28 a pair per break added to the band of a superseded sheet',
    'tg_sku_margin_override_break_sheet', $q$
    INSERT INTO ordering.sku_margin_override_break (override_id, cost_sheet_id, min_cartons, min_markup_percent,
                                                   target_markup_percent)
    VALUES (md5('qa-mp:xanh')::uuid, md5('qa-mp:sheet-LY-GIAY-DEMO-12OZ-XANH')::uuid, 5, 5, 15) $q$);
SELECT pg_temp.expect_ok('M29 "keep as the previous sheet": the new sheet''s band copies the old one', $q$
    INSERT INTO ordering.sku_margin_override (id, cost_sheet_id, min_markup_percent, target_markup_percent, reason,
                                             set_by, set_at, kept_from_override_id)
    SELECT md5('qa-mp:xanh-kept')::uuid, md5('qa-mp:sheet-xanh-2')::uuid, 20, 50, 'keep the previous band',
           manager_id, NOW(), md5('qa-mp:xanh')::uuid FROM qa_ref $q$);

-- A band from a price review (KE-HOACH 3.10 c).
SELECT pg_temp.expect_ok('M30 a price review waiting, submitted by the accountant user', $q$
    INSERT INTO ordering.quote_price_review (id, quote_id, revision, outcome, submitted_at, submitted_by, due_at,
                                            below_cost, created_at)
    SELECT md5('qa-mp:review')::uuid, quote_id, 1, 'PENDING', NOW(), user_id, NOW() + interval '8 hours', FALSE, NOW()
      FROM qa_ref $q$);
SELECT pg_temp.expect_fail('M31 a band from a review not approved', 'tg_sku_margin_override_from_review', $q$
    UPDATE ordering.sku_margin_override SET from_price_review_id = md5('qa-mp:review')::uuid
     WHERE id = md5('qa-mp:do')::uuid $q$);
SELECT pg_temp.expect_fail('M32 a band from an approved review, with another reason',
    'tg_sku_margin_override_from_review', $q$
    UPDATE ordering.quote_price_review SET outcome = 'APPROVED', decided_at = NOW(), reason = 'regular customer',
           decided_by = (SELECT manager_id FROM qa_ref) WHERE id = md5('qa-mp:review')::uuid;
    UPDATE ordering.sku_margin_override SET from_price_review_id = md5('qa-mp:review')::uuid
     WHERE id = md5('qa-mp:do')::uuid $q$);
SELECT pg_temp.expect_ok('M33 a band from the approved review, with its reason, the review closed after it', $q$
    UPDATE ordering.sku_margin_override SET from_price_review_id = md5('qa-mp:review')::uuid,
           reason = 'regular customer' WHERE id = md5('qa-mp:do')::uuid;
    UPDATE ordering.quote_price_review SET outcome = 'APPROVED', decided_at = NOW(), reason = 'regular customer',
           decided_by = (SELECT manager_id FROM qa_ref) WHERE id = md5('qa-mp:review')::uuid $q$);
SELECT pg_temp.expect_fail('M34 a band both kept from a sheet and from a review', 'ck_sku_margin_override_origin', $q$
    UPDATE ordering.sku_margin_override SET kept_from_override_id = md5('qa-mp:xanh')::uuid
     WHERE id = md5('qa-mp:do')::uuid $q$);

-- ---- the history -----------------------------------------------------------------------------------------------------

CREATE FUNCTION pg_temp.change(layer TEXT, type_id TEXT, sheet_id TEXT, field TEXT, pair TEXT, vals TEXT,
                               note TEXT, review TEXT DEFAULT 'NULL') RETURNS TEXT
    LANGUAGE sql AS $$
    SELECT format($f$ INSERT INTO ordering.margin_policy_change (id, layer, print_product_type_id, cost_sheet_id,
                         field, min_before, target_before, min_after, target_after, value_before, value_after, note,
                         quote_price_review_id, changed_by, changed_at)
                      VALUES (gen_random_uuid(), %L, %s, %s, %L, %s, %s, %s, %s, (SELECT manager_id FROM qa_ref),
                              NOW()) $f$,
                  layer, type_id, sheet_id, field, pair, vals, note, review)
$$;

SELECT pg_temp.expect_ok('M35 history: the default pair, the digest hour, a type pair set, a SKU band with a note',
    pg_temp.change('DEFAULT', 'NULL', 'NULL', 'MARKUP', '10, 30, 12, 35', 'NULL, NULL', 'NULL') || ';'
    || pg_temp.change('DEFAULT', 'NULL', 'NULL', 'COST_DIGEST_TIME', 'NULL, NULL, NULL, NULL', '480, 540', 'NULL')
    || ';' || pg_temp.change('PRODUCT_TYPE', quote_literal(type_id), 'NULL', 'MARKUP', 'NULL, NULL, 15, 40',
                             'NULL, NULL', 'NULL')
    || ';' || pg_temp.change('SKU', 'NULL', quote_literal(md5('qa-mp:sheet-LY-GIAY-DEMO-12OZ-DO')), 'MARKUP',
                             'NULL, NULL, 20, 50', 'NULL, NULL', quote_literal('big customer'),
                             quote_literal(md5('qa-mp:review')))) FROM qa_ref;
SELECT pg_temp.expect_fail('M36 a SKU band change with no note', 'ck_margin_policy_change_note',
    pg_temp.change('SKU', 'NULL', quote_literal(md5('qa-mp:sheet-LY-GIAY-DEMO-12OZ-DO')), 'MARKUP',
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
SELECT pg_temp.expect_fail('M44 a default change naming a price review', 'ck_margin_policy_change_review',
    pg_temp.change('DEFAULT', 'NULL', 'NULL', 'MARKUP', '10, 30, 12, 35', 'NULL, NULL', 'NULL',
                   quote_literal(md5('qa-mp:review'))));
SELECT pg_temp.expect_fail('M45 a history row edited', 'append-only', $q$
    UPDATE ordering.margin_policy_change SET note = 'x' $q$);
SELECT pg_temp.expect_fail('M46 a history row deleted', 'append-only', $q$
    DELETE FROM ordering.margin_policy_change $q$);

ROLLBACK;
