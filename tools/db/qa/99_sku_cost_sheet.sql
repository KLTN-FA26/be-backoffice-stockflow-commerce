-- =============================================================================
-- Adversarial checks of the cost sheets (quote rework 2026-12-15, ADR-0021; V20270420000200__ordering_sku_cost_sheet):
--   - one sheet in force per SKU (deferred: superseding the old one may come before or after the new insert);
--   - a sheet and its breaks never change, its breaks are written with it, 1 to 10 of them, each whole and above 0;
--   - a sheet names its SKU, its code and its owner consistently;
--   - an extension carries the breaks and costs of the same SKU's sheet; a copy those of the sheet in force of the SKU
--     its design revises, its last day, no entry by anyone and no band of its own;
--   - a sheet is superseded once, by a sheet of the same SKU; the history is append-only.
-- Each rule is attacked by the statement that breaks only it (expect_fail names the constraint or trigger, matched in
-- the message or the error's constraint name). Uses two demo SKUs of one customer and one of another. Rolled back.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;

-- The demo seed gives every demo SKU a sheet in force (V20270420000500); the cases below draw their own, so the demo's
-- are taken away first, inside this transaction, which rolls back.
DELETE FROM ordering.sku_cost_sheet WHERE id = md5('cost-sheet:' || sku)::uuid;
-- Since V20270421002000 (ADR-0022, D4) a sheet in force names its pricing request, and the SKU-level sheets of before
-- are CLOSED. The rules below are the table's own - immutability, breaks, whose sheet, extension, copy, supersession -
-- and still guard every row; they are attacked here on SKU-level sheets, as written, with the one rule that keeps such
-- a sheet out of force lifted inside this rolled-back transaction. That rule is attacked by
-- 99_cost_sheet_closed_legacy.sql; a request's sheet by 99_pricing_request.sql.
ALTER TABLE ordering.sku_cost_sheet DROP CONSTRAINT ck_sku_cost_sheet_in_force_of_request;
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

-- Two SKUs of the demo customer c0000000-...-0001 (DO, XANH) and one of another customer.
CREATE TEMP TABLE qa_ref ON COMMIT DROP AS
SELECT (SELECT id FROM identity.app_user ORDER BY username = 'demo.ketoan' DESC, id LIMIT 1) AS user_id,
       (now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date AS today,
       (SELECT id FROM product.customer_skus WHERE sku = 'LY-GIAY-DEMO-12OZ-DO') AS do_id,
       (SELECT id FROM product.customer_skus WHERE sku = 'LY-GIAY-DEMO-12OZ-XANH') AS xanh_id,
       (SELECT id FROM product.customer_skus WHERE customer_id <> 'c0000000-0000-4000-8000-000000000001'
         ORDER BY sku LIMIT 1) AS other_id;

SELECT pg_temp.expect_true('S0 a user and the three demo SKUs exist',
    (SELECT user_id IS NOT NULL AND do_id IS NOT NULL AND xanh_id IS NOT NULL AND other_id IS NOT NULL FROM qa_ref));

-- A sheet of SKU `sku_id` with the given id, origin, source, entry, dates and breaks [(min_cartons, unit_cost)],
-- entered now unless `at` says when (a sheet ends on or after its entry day, V20270420000900).
-- A copy names the plate set the two SKUs share (V20270420000800): qa-cs:plates, written with S24; plates names
-- another set, or none.
CREATE FUNCTION pg_temp.sheet(sheet_id UUID, sku_id UUID, origin TEXT, source UUID, entered BOOLEAN,
                              valid_from DATE, valid_until DATE, breaks INTEGER[][],
                              plates UUID DEFAULT md5('qa-cs:plates')::uuid, at TIMESTAMPTZ DEFAULT NULL) RETURNS TEXT
    LANGUAGE sql AS $$
    SELECT format($f$
        INSERT INTO ordering.sku_cost_sheet (id, customer_sku_id, sku, customer_id, status, valid_from, valid_until,
                                            origin, source_sheet_id, entered_by, entered_at, copied_for_plate_set_id)
        SELECT %L, s.id, s.sku, s.customer_id, 'ACTIVE', %L, %L, %L, %L, %s, %s, %s
          FROM product.customer_skus s WHERE s.id = %L;
        INSERT INTO ordering.sku_cost_break (cost_sheet_id, min_cartons, unit_cost)
        SELECT %L, b[1], b[2] FROM (SELECT %L::integer[][] AS a) x,
               LATERAL (SELECT ARRAY[x.a[i][1], x.a[i][2]] AS b FROM generate_subscripts(x.a, 1) AS i) y $f$,
        sheet_id, valid_from, valid_until, origin, source,
        CASE WHEN entered THEN quote_literal((SELECT user_id FROM qa_ref)) ELSE 'NULL' END,
        CASE WHEN at IS NULL THEN 'NOW()' ELSE quote_literal(at) END,
        CASE WHEN origin = 'COPIED_FROM_PARENT' AND plates IS NOT NULL THEN quote_literal(plates) ELSE 'NULL' END,
        sku_id, sheet_id, breaks)
$$;

-- ---- one in force, never changed ------------------------------------------------------------------------------------

-- a1 ends a day before its extension a2 (S18): an extension ends after the sheet it extends (V20270420001900).
SELECT pg_temp.expect_ok('S1 a typed sheet of DO with two breaks',
    pg_temp.sheet(md5('qa-cs:a1')::uuid, do_id, 'ENTERED', NULL, TRUE, today, today + 29,
                  ARRAY[[1, 1000], [10, 900]])) FROM qa_ref;
SELECT pg_temp.expect_fail('S2 a second sheet in force of DO', 'uk_sku_cost_sheet_active',
    pg_temp.sheet(md5('qa-cs:dup')::uuid, do_id, 'ENTERED', NULL, TRUE, today, today + 30, ARRAY[[1, 1000]]))
  FROM qa_ref;
SELECT pg_temp.expect_fail('S3 a sheet''s last day moved', 'immutable once set', $q$
    UPDATE ordering.sku_cost_sheet SET valid_until = valid_until + 1 WHERE id = md5('qa-cs:a1')::uuid $q$);
SELECT pg_temp.expect_fail('S4 a sheet''s origin changed', 'immutable once set', $q$
    UPDATE ordering.sku_cost_sheet SET entered_at = entered_at, origin = 'EXTENDED' WHERE id = md5('qa-cs:a1')::uuid $q$);
SELECT pg_temp.expect_fail('S5 a break''s unit cost changed', 'append-only', $q$
    UPDATE ordering.sku_cost_break SET unit_cost = 1 WHERE cost_sheet_id = md5('qa-cs:a1')::uuid $q$);
SELECT pg_temp.expect_fail('S6 a break deleted', 'append-only', $q$
    DELETE FROM ordering.sku_cost_break WHERE cost_sheet_id = md5('qa-cs:a1')::uuid AND min_cartons = 10 $q$);
SELECT pg_temp.expect_fail('S7 a break added once the sheet exists', 'tg_sku_cost_break_born_with_sheet', $q$
    SELECT set_config('stockflow.cost_sheets_born', '', true);
    INSERT INTO ordering.sku_cost_break (cost_sheet_id, min_cartons, unit_cost)
    VALUES (md5('qa-cs:a1')::uuid, 50, 800) $q$);

-- ---- breaks ----------------------------------------------------------------------------------------------------------

SELECT pg_temp.expect_fail('S8 a sheet with no break', 'tg_sku_cost_sheet_has_breaks', $q$
    INSERT INTO ordering.sku_cost_sheet (id, customer_sku_id, sku, customer_id, status, valid_from, valid_until,
                                        origin, entered_by, entered_at)
    SELECT md5('qa-cs:none')::uuid, s.id, s.sku, s.customer_id, 'ACTIVE', r.today, r.today + 30, 'ENTERED',
           r.user_id, NOW()
      FROM product.customer_skus s, qa_ref r WHERE s.id = r.xanh_id $q$);
SELECT pg_temp.expect_fail('S9 a sheet with 11 breaks', 'tg_sku_cost_sheet_has_breaks',
    pg_temp.sheet(md5('qa-cs:eleven')::uuid, xanh_id, 'ENTERED', NULL, TRUE, today, today + 30,
                  ARRAY[[1, 11], [2, 10], [3, 9], [4, 8], [5, 7], [6, 6], [7, 5], [8, 4], [9, 3], [10, 2], [11, 1]]))
  FROM qa_ref;
SELECT pg_temp.expect_fail('S10 a unit cost of 0', 'ck_sku_cost_break_unit_cost',
    pg_temp.sheet(md5('qa-cs:zero')::uuid, xanh_id, 'ENTERED', NULL, TRUE, today, today + 30, ARRAY[[1, 0]]))
  FROM qa_ref;
SELECT pg_temp.expect_fail('S11 a break from 0 cartons', 'ck_sku_cost_break_min_cartons',
    pg_temp.sheet(md5('qa-cs:zero-cartons')::uuid, xanh_id, 'ENTERED', NULL, TRUE, today, today + 30,
                  ARRAY[[0, 100]])) FROM qa_ref;
SELECT pg_temp.expect_fail('S12 a sheet that ends before it starts', 'ck_sku_cost_sheet_validity',
    pg_temp.sheet(md5('qa-cs:backwards')::uuid, xanh_id, 'ENTERED', NULL, TRUE, today, today - 1, ARRAY[[1, 100]]))
  FROM qa_ref;

-- ---- who the sheet is of -------------------------------------------------------------------------------------------

SELECT pg_temp.expect_fail('S13 a sheet naming another customer''s SKU', 'tg_sku_cost_sheet_sku_matches', $q$
    INSERT INTO ordering.sku_cost_sheet (id, customer_sku_id, sku, customer_id, status, valid_from, valid_until,
                                        origin, entered_by, entered_at)
    SELECT md5('qa-cs:foreign')::uuid, r.other_id, s.sku, 'c0000000-0000-4000-8000-000000000001', 'ACTIVE',
           r.today, r.today + 30, 'ENTERED', r.user_id, NOW()
      FROM product.customer_skus s, qa_ref r WHERE s.id = r.other_id $q$);
SELECT pg_temp.expect_fail('S14 a typed sheet with nobody who typed it', 'ck_sku_cost_sheet_origin',
    pg_temp.sheet(md5('qa-cs:nobody')::uuid, xanh_id, 'ENTERED', NULL, FALSE, today, today + 30, ARRAY[[1, 100]]))
  FROM qa_ref;

-- ---- extension (T1b) -------------------------------------------------------------------------------------------------

SELECT pg_temp.expect_fail('S15 an extension with no source', 'ck_sku_cost_sheet_origin',
    pg_temp.sheet(md5('qa-cs:ext-none')::uuid, xanh_id, 'EXTENDED', NULL, TRUE, today, today + 30, ARRAY[[1, 100]]))
  FROM qa_ref;
SELECT pg_temp.expect_fail('S16 an extension with another cost', 'tg_sku_cost_sheet_origin',
    pg_temp.sheet(md5('qa-cs:ext-cost')::uuid, do_id, 'EXTENDED', md5('qa-cs:a1')::uuid, TRUE, today, today + 30,
                  ARRAY[[1, 1000], [10, 899]])
    || $q$; UPDATE ordering.sku_cost_sheet SET status = 'SUPERSEDED', superseded_at = NOW(),
                superseded_by_id = md5('qa-cs:ext-cost')::uuid WHERE id = md5('qa-cs:a1')::uuid $q$) FROM qa_ref;
SELECT pg_temp.expect_fail('S17 an extension of another SKU''s sheet', 'tg_sku_cost_sheet_origin',
    pg_temp.sheet(md5('qa-cs:ext-sku')::uuid, xanh_id, 'EXTENDED', md5('qa-cs:a1')::uuid, TRUE, today, today + 30,
                  ARRAY[[1, 1000], [10, 900]])) FROM qa_ref;
SELECT pg_temp.expect_ok('S18 DO extended: the old sheet superseded first, then the new one inserted',
    $q$ UPDATE ordering.sku_cost_sheet SET status = 'SUPERSEDED', superseded_at = NOW(),
               superseded_by_id = md5('qa-cs:a2')::uuid WHERE id = md5('qa-cs:a1')::uuid; $q$
    || pg_temp.sheet(md5('qa-cs:a2')::uuid, do_id, 'EXTENDED', md5('qa-cs:a1')::uuid, TRUE, today, today + 30,
                     ARRAY[[10, 900], [1, 1000]])) FROM qa_ref;
SELECT pg_temp.expect_fail('S19 a superseded sheet back in force', 'immutable once set', $q$
    UPDATE ordering.sku_cost_sheet SET status = 'ACTIVE', superseded_at = NULL, superseded_by_id = NULL
     WHERE id = md5('qa-cs:a1')::uuid $q$);
SELECT pg_temp.expect_ok('S20 a typed sheet of XANH',
    pg_temp.sheet(md5('qa-cs:x1')::uuid, xanh_id, 'ENTERED', NULL, TRUE, today, today + 30, ARRAY[[1, 500]]))
  FROM qa_ref;
SELECT pg_temp.expect_fail('S21 XANH''s sheet superseded by a sheet of DO', 'tg_sku_cost_sheet_superseded', $q$
    UPDATE ordering.sku_cost_sheet SET status = 'SUPERSEDED', superseded_at = NOW(),
           superseded_by_id = md5('qa-cs:a2')::uuid WHERE id = md5('qa-cs:x1')::uuid $q$);
SELECT pg_temp.expect_fail('S22 the source of a sheet changed', 'immutable once set', $q$
    UPDATE ordering.sku_cost_sheet SET source_sheet_id = md5('qa-cs:x1')::uuid WHERE id = md5('qa-cs:a2')::uuid $q$);

-- ---- copy for a revision that reuses the plates (T2) ---------------------------------------------------------------
-- XANH has a typed sheet; a copy needs it gone, so the copies below supersede x1 in the same statement.

CREATE FUNCTION pg_temp.copy(copy_id TEXT, source UUID, entered BOOLEAN, valid_until DATE, extra TEXT DEFAULT '',
                             plates UUID DEFAULT md5('qa-cs:plates')::uuid, at TIMESTAMPTZ DEFAULT NULL)
    RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$ UPDATE ordering.sku_cost_sheet SET status = 'SUPERSEDED', superseded_at = NOW(),
                         superseded_by_id = md5(%L)::uuid WHERE id = md5('qa-cs:x1')::uuid; $f$, copy_id)
        || pg_temp.sheet(md5(copy_id)::uuid, (SELECT xanh_id FROM qa_ref), 'COPIED_FROM_PARENT', source, entered,
                         LEAST(coalesce((at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date, (SELECT today FROM qa_ref)),
                               valid_until), valid_until, ARRAY[[10, 900], [1, 1000]], plates, at)
        || extra
$$;

-- The set XANH would reuse from DO: kept plates, not made yet (a SKU may have one besides its set made for every run).
SELECT pg_temp.expect_ok('S22b DO and XANH share a set of kept plates', $q$
    INSERT INTO ordering.plate_set (id, method_code, plate_reuse, plate_count, cost, cause, company_borne,
                                    origin_snapshot_id, status, entered_by, entered_at)
    SELECT md5('qa-cs:plates')::uuid, 'FLEXO', 'REUSABLE', 2, 1500000, 'NEW_DESIGN', FALSE, c.design_snapshot_id,
           'NOT_MADE', (SELECT user_id FROM qa_ref), NOW()
      FROM product.customer_skus c WHERE c.sku = 'LY-GIAY-DEMO-12OZ-DO';
    INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku)
    SELECT md5('qa-cs:plates')::uuid, c.id, c.sku FROM product.customer_skus c
     WHERE c.sku IN ('LY-GIAY-DEMO-12OZ-DO', 'LY-GIAY-DEMO-12OZ-XANH') $q$);

SELECT pg_temp.expect_fail('S23 a copy of DO''s sheet while XANH revises nothing', 'tg_sku_cost_sheet_origin',
    pg_temp.copy('qa-cs:c-noparent', md5('qa-cs:a2')::uuid, FALSE, today + 30)) FROM qa_ref;
SELECT pg_temp.expect_ok('S24 XANH''s design now revises DO''s (rolled back at the end)', $q$
    UPDATE design.design_draft d SET parent_snapshot_id = (SELECT design_snapshot_id FROM product.customer_skus
                                                            WHERE sku = 'LY-GIAY-DEMO-12OZ-DO')
     WHERE d.id = (SELECT s.draft_id FROM design.design_snapshot s JOIN product.customer_skus c
                     ON c.design_snapshot_id = s.id WHERE c.sku = 'LY-GIAY-DEMO-12OZ-XANH') $q$);
SELECT pg_temp.expect_fail('S25 a copy someone typed', 'ck_sku_cost_sheet_origin',
    pg_temp.copy('qa-cs:c-typed', md5('qa-cs:a2')::uuid, TRUE, today + 30)) FROM qa_ref;
SELECT pg_temp.expect_fail('S26 a copy ending another day', 'tg_sku_cost_sheet_origin',
    pg_temp.copy('qa-cs:c-day', md5('qa-cs:a2')::uuid, FALSE, today + 29)) FROM qa_ref;
SELECT pg_temp.expect_fail('S27 a copy of the parent''s superseded sheet', 'tg_sku_cost_sheet_origin',
    pg_temp.copy('qa-cs:c-old', md5('qa-cs:a1')::uuid, FALSE, today + 30)) FROM qa_ref;
-- The parent's sheet below was made 40 days ago and has expired since (V20270420000900: a sheet ends on or after
-- the day it is entered). A copy made today ends when it does, so the window refuses it first (S28a); one dated back
-- to when the parent's sheet was in force passes the window and the origin trigger refuses it (S28). In S28 the
-- parent's sheet is a typed one: an extension of a2 ending before a2 would be refused by its own rule first
-- (tg_sku_cost_sheet_extension_later, V20270420001900).
SELECT pg_temp.expect_fail('S28a a copy of the parent''s expired sheet, made today', 'ck_sku_cost_sheet_window',
    $q$ UPDATE ordering.sku_cost_sheet SET status = 'SUPERSEDED', superseded_at = NOW(),
               superseded_by_id = md5('qa-cs:a3')::uuid WHERE id = md5('qa-cs:a2')::uuid; $q$
    || pg_temp.sheet(md5('qa-cs:a3')::uuid, do_id, 'EXTENDED', md5('qa-cs:a2')::uuid, TRUE, today - 40, today - 1,
                     ARRAY[[1, 1000], [10, 900]], NULL, NOW() - INTERVAL '40 days') || '; '
    || pg_temp.copy('qa-cs:c-expired', md5('qa-cs:a3')::uuid, FALSE, today - 1)) FROM qa_ref;
SELECT pg_temp.expect_fail('S28 a copy of the parent''s expired sheet, dated back', 'tg_sku_cost_sheet_origin',
    $q$ UPDATE ordering.sku_cost_sheet SET status = 'SUPERSEDED', superseded_at = NOW(),
               superseded_by_id = md5('qa-cs:a3')::uuid WHERE id = md5('qa-cs:a2')::uuid; $q$
    || pg_temp.sheet(md5('qa-cs:a3')::uuid, do_id, 'ENTERED', NULL, TRUE, today - 40, today - 1,
                     ARRAY[[1, 1000], [10, 900]], NULL, NOW() - INTERVAL '40 days') || '; '
    || pg_temp.copy('qa-cs:c-expired', md5('qa-cs:a3')::uuid, FALSE, today - 1, '', md5('qa-cs:plates')::uuid,
                    NOW() - INTERVAL '20 days')) FROM qa_ref;
SELECT pg_temp.expect_fail('S28b an extension entered today that ended yesterday', 'ck_sku_cost_sheet_window',
    $q$ UPDATE ordering.sku_cost_sheet SET status = 'SUPERSEDED', superseded_at = NOW(),
               superseded_by_id = md5('qa-cs:a3')::uuid WHERE id = md5('qa-cs:a2')::uuid; $q$
    || pg_temp.sheet(md5('qa-cs:a3')::uuid, do_id, 'EXTENDED', md5('qa-cs:a2')::uuid, TRUE, today - 40, today - 1,
                     ARRAY[[1, 1000], [10, 900]])) FROM qa_ref;
SELECT pg_temp.expect_fail('S29 a copy that comes with a band of its own', 'tg_sku_cost_sheet_origin',
    pg_temp.copy('qa-cs:c-band', md5('qa-cs:a2')::uuid, FALSE, today + 30, format($f$;
        INSERT INTO ordering.sku_margin_override (id, cost_sheet_id, min_markup_percent, target_markup_percent,
                                                 reason, set_by, set_at)
        VALUES (gen_random_uuid(), md5('qa-cs:c-band')::uuid, 5, 15, 'copied band', %L, NOW()) $f$, user_id)))
  FROM qa_ref;
SELECT pg_temp.expect_fail('S29b a copy that names no plate set', 'ck_sku_cost_sheet_copied_for_plate_set',
    pg_temp.copy('qa-cs:c-noset', md5('qa-cs:a2')::uuid, FALSE, today + 30, '', NULL)) FROM qa_ref;
SELECT pg_temp.expect_fail('S29c a copy for a set XANH does not print with (DO''s own)', 'tg_sku_cost_sheet_origin',
    pg_temp.copy('qa-cs:c-dosset', md5('qa-cs:a2')::uuid, FALSE, today + 30, '',
                 (SELECT p.plate_set_id FROM ordering.plate_set_sku p
                   WHERE p.sku = 'LY-GIAY-DEMO-12OZ-DO' AND p.plate_set_id <> md5('qa-cs:plates')::uuid LIMIT 1)))
  FROM qa_ref;
SELECT pg_temp.expect_fail('S29d a typed sheet that names a plate set', 'ck_sku_cost_sheet_copied_for_plate_set', $q$
    INSERT INTO ordering.sku_cost_sheet (id, customer_sku_id, sku, customer_id, status, valid_from, valid_until,
                                        origin, entered_by, entered_at, copied_for_plate_set_id)
    SELECT gen_random_uuid(), s.id, s.sku, s.customer_id, 'ACTIVE', r.today, r.today + 30, 'ENTERED', r.user_id, NOW(),
           md5('qa-cs:plates')::uuid
      FROM product.customer_skus s, qa_ref r WHERE s.id = r.xanh_id $q$);
SELECT pg_temp.expect_ok('S30 XANH''s copy of DO''s sheet in force: same breaks and last day, nobody''s entry',
    pg_temp.copy('qa-cs:c-ok', md5('qa-cs:a2')::uuid, FALSE, today + 30)) FROM qa_ref;

-- ---- in force, history -----------------------------------------------------------------------------------------------

SELECT pg_temp.expect_true('S31 in force: DO''s extension today, not its superseded sheet, not after its last day',
    ordering.cost_sheet_valid(md5('qa-cs:a2')::uuid, today)
    AND NOT ordering.cost_sheet_valid(md5('qa-cs:a1')::uuid, today)
    AND NOT ordering.cost_sheet_valid(md5('qa-cs:a2')::uuid, today + 31)) FROM qa_ref;
SELECT pg_temp.expect_fail('S32 a typed history row with nobody', 'ck_sku_cost_sheet_change_by', $q$
    INSERT INTO ordering.sku_cost_sheet_change (id, cost_sheet_id, sku, action, changed_at)
    VALUES (gen_random_uuid(), md5('qa-cs:a2')::uuid, 'LY-GIAY-DEMO-12OZ-DO', 'ENTERED', NOW()) $q$);
SELECT pg_temp.expect_fail('S33 a history row of an unknown action', 'ck_sku_cost_sheet_change_action', $q$
    INSERT INTO ordering.sku_cost_sheet_change (id, cost_sheet_id, sku, action, changed_by, changed_at)
    SELECT gen_random_uuid(), md5('qa-cs:a2')::uuid, 'LY-GIAY-DEMO-12OZ-DO', 'EDITED', user_id, NOW() FROM qa_ref $q$);
SELECT pg_temp.expect_ok('S34 a history row of the copy, by nobody', $q$
    INSERT INTO ordering.sku_cost_sheet_change (id, cost_sheet_id, sku, action, changed_at)
    VALUES (md5('qa-cs:h1')::uuid, md5('qa-cs:c-ok')::uuid, 'LY-GIAY-DEMO-12OZ-XANH', 'COPIED_FROM_PARENT', NOW()) $q$);
SELECT pg_temp.expect_fail('S35 a history row edited', 'append-only', $q$
    UPDATE ordering.sku_cost_sheet_change SET note = 'x' WHERE id = md5('qa-cs:h1')::uuid $q$);
SELECT pg_temp.expect_fail('S36 a history row deleted', 'append-only', $q$
    DELETE FROM ordering.sku_cost_sheet_change WHERE id = md5('qa-cs:h1')::uuid $q$);

ROLLBACK;
