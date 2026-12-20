-- =============================================================================
-- Adversarial checks of the pricing requests (quote rework 2026-12-18, owner 20/12; V20270421000100 - 000300):
--   - a request is born AWAITING_ROUTE (the coordinator's step) with its lines, its number and its parameters frozen,
--     and moves only by the edges of pricing_request_status_transition;
--   - a line is the customer's ACTIVE SKU, on its snapshot and carton, split over the batches without an empty one;
--   - the coordinator's confirmation (feasibility_confirmed_*, fingerprint, an optional note) is written once, with the
--     costing deadline, and only while every line's print method is printed by an ACTIVE producer; no producer and no
--     warehouse is stored;
--   - a request's cost sheet has one break at 1 carton, one in force per SKU and request, beside the SKU's own.
-- Rolled back at the end.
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

-- A statement two rules refuse, of which the database may report either (deferred checks fire in an order nobody
-- promises, and a row CHECK may come before a trigger).
CREATE FUNCTION pg_temp.expect_fail_any(label TEXT, rules TEXT[], stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
DECLARE
    refused_by TEXT;
    rule TEXT;
BEGIN
    BEGIN
        EXECUTE stmt;
        SET CONSTRAINTS ALL IMMEDIATE;
        SET CONSTRAINTS ALL DEFERRED;
    EXCEPTION WHEN OTHERS THEN
        GET STACKED DIAGNOSTICS refused_by = CONSTRAINT_NAME;
        FOREACH rule IN ARRAY rules LOOP
            IF position(rule IN SQLERRM) > 0 OR refused_by = rule THEN
                RAISE NOTICE 'ok    %  [%]', label, rule;
                RETURN;
            END IF;
        END LOOP;
        RAISE EXCEPTION 'FAIL  %: refused, but not by %: % [%]', label, rules, SQLERRM, refused_by;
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

-- Three users, the demo SKU DO with its carton, an ACTIVE warehouse, and producers of our own that print every method
-- (declaring none): one with an address, one without.
CREATE TEMP TABLE qa_ref ON COMMIT DROP AS
SELECT (SELECT id FROM identity.app_user ORDER BY id LIMIT 1) AS user_a,
       (SELECT id FROM identity.app_user ORDER BY id OFFSET 1 LIMIT 1) AS user_b,
       (SELECT id FROM identity.app_user ORDER BY id OFFSET 2 LIMIT 1) AS user_c,
       s.id AS sku_id, s.sku, s.customer_id, s.design_snapshot_id AS snapshot_id,
       (SELECT u.id FROM inventory.uom_conversions u
         WHERE u.variant_id = s.variant_id AND u.active ORDER BY u.factor DESC LIMIT 1) AS unit_id,
       (SELECT u.factor FROM inventory.uom_conversions u
         WHERE u.variant_id = s.variant_id AND u.active ORDER BY u.factor DESC LIMIT 1) AS factor,
       (SELECT id FROM warehouse.warehouse WHERE status = 'ACTIVE' ORDER BY id LIMIT 1) AS warehouse_id,
       md5('qa-pr:producer')::uuid AS producer_id,
       md5('qa-pr:producer-2')::uuid AS producer_2,
       md5('qa-pr:producer-nowhere')::uuid AS producer_nowhere,
       (now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date AS today
  FROM product.customer_skus s WHERE s.sku = 'LY-GIAY-DEMO-12OZ-DO';

SELECT pg_temp.expect_true('R0 three users, the demo SKU DO with an active carton and an active warehouse exist',
    (SELECT user_c IS NOT NULL AND sku_id IS NOT NULL AND unit_id IS NOT NULL AND warehouse_id IS NOT NULL
       AND snapshot_id IS NOT NULL FROM qa_ref));

INSERT INTO ordering.producer (id, code, name, channel, status, address)
SELECT producer_id, 'QA-PR-1', 'QA xuong in 1', 'PDF', 'ACTIVE', 'KCN Tan Binh' FROM qa_ref
UNION ALL SELECT producer_2, 'QA-PR-2', 'QA xuong in 2', 'PDF', 'ACTIVE', 'KCN Song Than' FROM qa_ref
UNION ALL SELECT producer_nowhere, 'QA-PR-3', 'QA xuong khong dia chi', 'PDF', 'ACTIVE', NULL FROM qa_ref;

-- A request of DO in one batch, as the application writes it at confirmation.
CREATE FUNCTION pg_temp.request(id UUID, number TEXT, status TEXT, batches INT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$
        INSERT INTO ordering.pricing_request (id, request_number, revision_no, root_id, customer_id, source, status,
            batch_count, delivery_recipient_name, delivery_phone, delivery_line1, delivery_ward_code, delivery_ward_name,
            delivery_province_code, delivery_province_name, delivery_country_code, confirmed_by, confirmed_at,
            route_due_at)
        VALUES (%1$L, %2$L, 1, %1$L, %3$L, 'REORDER', %4$L, %5$s, 'Nguyen Van Nhan', '0901234567', '12 Nguyen Hue',
            '26734', 'Phuong Ben Nghe', '79', 'Thanh pho Ho Chi Minh', 'VN', %6$L, NOW(), NOW() + interval '8 hours')
        $f$, id, number, r.customer_id, status, batches, r.user_a) FROM qa_ref r
$$;

CREATE FUNCTION pg_temp.line(request UUID, line_id UUID, cartons INT, split TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$
        INSERT INTO ordering.pricing_request_line (id, pricing_request_id, line_no, customer_sku_id, sku,
            design_snapshot_id, uom_conversion_id, units_per_carton, cartons, batch_cartons)
        VALUES (%L, %L, 1, %L, %L, %L, %L, %s, %s, %L::integer[])
        $f$, line_id, request, r.sku_id, r.sku, r.snapshot_id, r.unit_id, r.factor, cartons, split) FROM qa_ref r
$$;

-- ---- the request and its lines -----------------------------------------------------------------------------------

SELECT pg_temp.expect_ok('P1 a request of DO, 10 cartons in one batch',
    pg_temp.request(md5('qa-pr:r1')::uuid, 'YCG-20261221-9001', 'AWAITING_ROUTE', 1) || ';'
    || pg_temp.line(md5('qa-pr:r1')::uuid, md5('qa-pr:r1-l1')::uuid, 10, '{10}'));
SELECT pg_temp.expect_fail_any('P2 a request born costed', ARRAY['tg_pricing_request_transition', 'ck_pricing_request_'],
    pg_temp.request(md5('qa-pr:born-costed')::uuid, 'YCG-20261221-9002', 'COSTED', 1));
SELECT pg_temp.expect_fail('P3 a number not of the YCG pattern', 'ck_pricing_request_number',
    pg_temp.request(md5('qa-pr:bad-number')::uuid, 'BG-20261221-9003', 'AWAITING_ROUTE', 1));
SELECT pg_temp.expect_fail('P4 a request with no line', 'tg_pricing_request_lines_shape',
    pg_temp.request(md5('qa-pr:no-line')::uuid, 'YCG-20261221-9004', 'AWAITING_ROUTE', 1));
SELECT pg_temp.expect_fail('P5 a line whose batches do not add up to its cartons', 'ck_pricing_request_line_batches',
    pg_temp.request(md5('qa-pr:r5')::uuid, 'YCG-20261221-9005', 'AWAITING_ROUTE', 2) || ';'
    || pg_temp.line(md5('qa-pr:r5')::uuid, md5('qa-pr:r5-l1')::uuid, 10, '{6,3}'));
SELECT pg_temp.expect_fail('P6 a batch left empty by every line', 'tg_pricing_request_lines_shape',
    pg_temp.request(md5('qa-pr:r6')::uuid, 'YCG-20261221-9006', 'AWAITING_ROUTE', 2) || ';'
    || pg_temp.line(md5('qa-pr:r6')::uuid, md5('qa-pr:r6-l1')::uuid, 10, '{10,0}'));
SELECT pg_temp.expect_fail('P7 a line on another snapshot than its SKU''s', 'tg_pricing_request_line_sku_matches',
    pg_temp.request(md5('qa-pr:r7')::uuid, 'YCG-20261221-9007', 'AWAITING_ROUTE', 1) || ';'
    || replace(pg_temp.line(md5('qa-pr:r7')::uuid, md5('qa-pr:r7-l1')::uuid, 10, '{10}'),
               (SELECT snapshot_id::text FROM qa_ref),
               (SELECT id::text FROM design.design_snapshot WHERE id <> (SELECT snapshot_id FROM qa_ref) LIMIT 1)));
SELECT pg_temp.expect_fail('P8 a line counting another number of pieces per carton than its carton''s',
    'tg_pricing_request_line_sku_matches',
    pg_temp.request(md5('qa-pr:r8')::uuid, 'YCG-20261221-9008', 'AWAITING_ROUTE', 1) || ';'
    || format($f$
        INSERT INTO ordering.pricing_request_line (id, pricing_request_id, line_no, customer_sku_id, sku,
            design_snapshot_id, uom_conversion_id, units_per_carton, cartons, batch_cartons)
        SELECT md5('qa-pr:r8-l1')::uuid, md5('qa-pr:r8')::uuid, 1, sku_id, sku, snapshot_id, unit_id, factor + 1, 10,
               '{10}' FROM qa_ref $f$));
SELECT pg_temp.expect_fail('P9 a request''s batch count changed', 'tg_pricing_request_frozen', $q$
    UPDATE ordering.pricing_request SET batch_count = 2 WHERE id = md5('qa-pr:r1')::uuid $q$);
SELECT pg_temp.expect_fail('P10 a request''s delivery address changed', 'tg_pricing_request_frozen', $q$
    UPDATE ordering.pricing_request SET delivery_line1 = '1 Le Loi' WHERE id = md5('qa-pr:r1')::uuid $q$);
SELECT pg_temp.expect_fail('P11 a line changed', 'append-only', $q$
    UPDATE ordering.pricing_request_line SET cartons = 11, batch_cartons = '{11}'
     WHERE id = md5('qa-pr:r1-l1')::uuid $q$);
SELECT pg_temp.expect_fail_any('P12 costed without the coordinator''s confirmation',
    ARRAY['tg_pricing_request_transition', 'ck_pricing_request_feasibility'], $q$
    UPDATE ordering.pricing_request SET status = 'COSTED', costed_at = NOW(),
           costed_by = (SELECT user_b FROM qa_ref) WHERE id = md5('qa-pr:r1')::uuid $q$);

-- ---- the coordinator's confirmation (owner 20/12) -------------------------------------------------------------------

-- The confirmation as PricingFeasibilityService writes it; each column's value is an SQL expression, so a scenario
-- may leave one out ('NULL').
CREATE FUNCTION pg_temp.feasible(request TEXT, note TEXT, confirmed_at TEXT DEFAULT 'NOW()',
                                 confirmed_by TEXT DEFAULT NULL, fingerprint TEXT DEFAULT 'repeat(''a'', 64)',
                                 cost_due TEXT DEFAULT 'NOW() + interval ''8 hours''') RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$
        UPDATE ordering.pricing_request SET status = 'AWAITING_COST', feasibility_confirmed_at = %s,
               feasibility_confirmed_by = %s, feasibility_note = %L, fingerprint = %s, cost_due_at = %s
         WHERE id = md5(%L)::uuid $f$, confirmed_at, coalesce(confirmed_by, quote_literal(r.user_b)), note,
        fingerprint, cost_due, request) FROM qa_ref r
$$;

SELECT pg_temp.expect_fail('P13 waiting for costs with no confirmation', 'ck_pricing_request_feasibility',
    pg_temp.feasible('qa-pr:r1', NULL, 'NULL', 'NULL', 'NULL'));
SELECT pg_temp.expect_fail('P14 confirmed by nobody', 'ck_pricing_request_feasibility',
    pg_temp.feasible('qa-pr:r1', NULL, confirmed_by => 'NULL'));
SELECT pg_temp.expect_fail('P15 confirmed with a blank note', 'ck_pricing_request_feasibility',
    pg_temp.feasible('qa-pr:r1', '   '));
SELECT pg_temp.expect_fail('P16 confirmed with no costing deadline', 'ck_pricing_request_feasibility',
    pg_temp.feasible('qa-pr:r1', NULL, cost_due => 'NULL'));
SELECT pg_temp.expect_fail('P17 confirmed while no active producer prints DO''s method', 'tg_pricing_request_producible',
    $q$ UPDATE ordering.producer SET status = 'INACTIVE' WHERE status = 'ACTIVE'; $q$
    || pg_temp.feasible('qa-pr:r1', NULL));
SELECT pg_temp.expect_ok('P18 confirmed feasible: AWAITING_COST, a note, no producer, no warehouse',
    pg_temp.feasible('qa-pr:r1', 'Kip ca hai dot'));
SELECT pg_temp.expect_fail('P18b the fingerprint rewritten', 'immutable once set', $q$
    UPDATE ordering.pricing_request SET fingerprint = repeat('b', 64) WHERE id = md5('qa-pr:r1')::uuid $q$);
SELECT pg_temp.expect_fail_any('P18c the note rewritten after the confirmation',
    ARRAY['tg_pricing_request_feasibility_note', 'immutable once set'], $q$
    UPDATE ordering.pricing_request SET feasibility_note = 'khac' WHERE id = md5('qa-pr:r1')::uuid $q$);
SELECT pg_temp.expect_fail_any('P18d the note cleared after the confirmation',
    ARRAY['tg_pricing_request_feasibility_note', 'immutable once set'], $q$
    UPDATE ordering.pricing_request SET feasibility_note = NULL WHERE id = md5('qa-pr:r1')::uuid $q$);
SELECT pg_temp.expect_true('P18e nothing of a route is left in the schema',
    NOT EXISTS (SELECT 1 FROM information_schema.tables WHERE table_schema = 'ordering'
                 AND table_name IN ('pricing_request_route', 'pricing_request_route_line', 'route_change_request',
                                    'route_change_request_line'))
    AND NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema = 'ordering'
                 AND column_name IN ('current_route_id', 'pricing_request_route_id')));

-- ---- the request's costs ------------------------------------------------------------------------------------------

-- A typed sheet of DO in the request; breaks as a VALUES list of (min_cartons, unit_cost).
CREATE FUNCTION pg_temp.sheet(request TEXT, sheet TEXT, breaks TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$
        INSERT INTO ordering.sku_cost_sheet (id, customer_sku_id, sku, customer_id, status, valid_from, valid_until,
            origin, entered_by, entered_at, version, created_at, pricing_request_id)
        SELECT md5(%1$L)::uuid, r.sku_id, r.sku, r.customer_id, 'ACTIVE', r.today, r.today + 90, 'ENTERED', r.user_c,
               NOW(), 0, NOW(), p.id
          FROM qa_ref r, ordering.pricing_request p WHERE p.id = md5(%2$L)::uuid;
        INSERT INTO ordering.sku_cost_break (cost_sheet_id, min_cartons, unit_cost)
        SELECT md5(%1$L)::uuid, v.m, v.c FROM (VALUES %3$s) AS v(m, c)
        $f$, sheet, request, breaks)
$$;

SELECT pg_temp.expect_fail('P19 a cost while the request still waits for it', 'tg_sku_cost_sheet_request_line',
    pg_temp.sheet('qa-pr:r1', 'qa-pr:sheet-early', '(1, 1200)'));
SELECT pg_temp.expect_fail('P20 a request''s sheet with two breaks', 'tg_sku_cost_break_request_single',
    $q$ UPDATE ordering.pricing_request SET status = 'COSTED', costed_at = NOW(), costed_by = (SELECT user_c FROM qa_ref)
         WHERE id = md5('qa-pr:r1')::uuid; $q$ || pg_temp.sheet('qa-pr:r1', 'qa-pr:sheet-breaks', '(1, 1200), (10, 1100)'));
SELECT pg_temp.expect_ok('P21 the request costed with one sheet, one break at 1 carton',
    $q$ UPDATE ordering.pricing_request SET status = 'COSTED', costed_at = NOW(), costed_by = (SELECT user_c FROM qa_ref)
         WHERE id = md5('qa-pr:r1')::uuid; $q$ || pg_temp.sheet('qa-pr:r1', 'qa-pr:sheet-1', '(1, 1200)'));
SELECT pg_temp.expect_fail_any('P22 a second typed cost of DO in the request',
    ARRAY['uk_sku_cost_sheet_active_per_request', 'tg_sku_cost_sheet_request_line'],
    pg_temp.sheet('qa-pr:r1', 'qa-pr:sheet-2', '(1, 1300)'));
-- Since V20270421002000 (ADR-0022, D4) DO's SKU-level sheet of before is CLOSED: the request's sheet is DO's only one
-- in force, and no sheet in force names no request.
SELECT pg_temp.expect_true('P23 the request''s sheet is DO''s only sheet in force',
    (SELECT count(*) = 1 FROM ordering.sku_cost_sheet s, qa_ref r WHERE s.sku = r.sku AND s.status = 'ACTIVE')
    AND NOT EXISTS (SELECT 1 FROM ordering.sku_cost_sheet s WHERE s.status = 'ACTIVE' AND s.pricing_request_id IS NULL));
SELECT pg_temp.expect_fail('P24 a request''s sheet moved to another request', 'immutable once set', $q$
    UPDATE ordering.sku_cost_sheet SET pricing_request_id = md5('qa-pr:moq')::uuid
     WHERE id = md5('qa-pr:sheet-1')::uuid $q$);
SELECT pg_temp.expect_fail_any('P25 a sheet of origin ROUTE_CHANGE, gone with the route change',
    ARRAY['ck_sku_cost_sheet_origin', 'ck_sku_cost_sheet_'], $q$
    INSERT INTO ordering.sku_cost_sheet (id, customer_sku_id, sku, customer_id, status, valid_from, valid_until,
        origin, source_sheet_id, entered_by, entered_at, version, created_at, pricing_request_id)
    SELECT md5('qa-pr:sheet-rc')::uuid, r.sku_id, r.sku, r.customer_id, 'ACTIVE', r.today, r.today + 60,
           'ROUTE_CHANGE', md5('qa-pr:sheet-1')::uuid, r.user_c, NOW(), 0, NOW(), md5('qa-pr:r1')::uuid FROM qa_ref r $q$);
-- ---- the producer's address ---------------------------------------------------------------------------------------

SELECT pg_temp.expect_fail('P37 a blank producer address', 'ck_producer_address', $q$
    UPDATE ordering.producer SET address = '  ' WHERE id = md5('qa-pr:producer')::uuid $q$);

-- ---- the client's key (V20270421001000) ----------------------------------------------------------------------------

SELECT pg_temp.expect_ok('P38 a key names a request', $q$
    INSERT INTO ordering.pricing_request_key (request_key, pricing_request_id)
    VALUES (md5('qa-pr:key-1')::uuid, md5('qa-pr:r1')::uuid) $q$);
SELECT pg_temp.expect_fail('P39 a second key for the same request', 'uk_pricing_request_key_request', $q$
    INSERT INTO ordering.pricing_request_key (request_key, pricing_request_id)
    VALUES (md5('qa-pr:key-2')::uuid, md5('qa-pr:r1')::uuid) $q$);
SELECT pg_temp.expect_fail('P40 a key moved to another request', 'append-only', $q$
    UPDATE ordering.pricing_request_key SET pricing_request_id = md5('qa-pr:r2')::uuid
     WHERE request_key = md5('qa-pr:key-1')::uuid $q$);

SELECT pg_temp.expect_fail_any('P41 a revision reason written afterwards',
    ARRAY['tg_pricing_request_revision_reason_frozen', 'ck_pricing_request_revision_reason'], $q$
    UPDATE ordering.pricing_request SET revision_reason = 'khach doi so thung' WHERE id = md5('qa-pr:r1')::uuid $q$);


-- ---- the note below the MOQ (V20270421006300, owner 18/12/2026) -------------------------------------------------

CREATE FUNCTION pg_temp.noted(id UUID, number TEXT, note TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$
        INSERT INTO ordering.pricing_request (id, request_number, revision_no, root_id, customer_id, source, status,
            batch_count, delivery_recipient_name, delivery_phone, delivery_line1, delivery_ward_code, delivery_ward_name,
            delivery_province_code, delivery_province_name, delivery_country_code, confirmed_by, confirmed_at,
            route_due_at, below_moq_note)
        VALUES (%1$L, %2$L, 1, %1$L, %3$L, 'REORDER', 'AWAITING_ROUTE', 1, 'Nguyen Van Nhan', '0901234567',
            '12 Nguyen Hue', '26734', 'Phuong Ben Nghe', '79', 'Thanh pho Ho Chi Minh', 'VN', %4$L, NOW(),
            NOW() + interval '8 hours', %5$L)
        $f$, id, number, r.customer_id, r.user_a, note) FROM qa_ref r
$$;

SELECT pg_temp.expect_fail('P42 a blank note below the MOQ', 'ck_pricing_request_below_moq_note',
    pg_temp.noted(md5('qa-pr:moq-blank')::uuid, 'YCG-20261221-9042', '   '));
SELECT pg_temp.expect_ok('P43 a request with a note below the MOQ',
    pg_temp.noted(md5('qa-pr:moq')::uuid, 'YCG-20261221-9043', 'khach chot gia don nho') || ';'
    || pg_temp.line(md5('qa-pr:moq')::uuid, md5('qa-pr:moq-l1')::uuid, 10, '{10}'));
SELECT pg_temp.expect_fail('P44 the note rewritten', 'tg_pricing_request_below_moq_note_frozen', $q$
    UPDATE ordering.pricing_request SET below_moq_note = 'khac' WHERE id = md5('qa-pr:moq')::uuid $q$);
SELECT pg_temp.expect_fail('P45 the note written afterwards', 'tg_pricing_request_below_moq_note_frozen', $q$
    UPDATE ordering.pricing_request SET below_moq_note = 'muon' WHERE id = md5('qa-pr:r1')::uuid $q$);

ROLLBACK;
