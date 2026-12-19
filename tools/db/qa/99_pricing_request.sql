-- =============================================================================
-- Adversarial checks of the pricing requests (quote rework 2026-12-18; V20270421000100 - 000400):
--   - a request is born AWAITING_ROUTE with its lines, its number and its parameters frozen, and moves only by the
--     edges of pricing_request_status_transition;
--   - a line is the customer's ACTIVE SKU, on its snapshot and carton, split over the batches without an empty one;
--   - a route is append-only, from an ACTIVE warehouse, to producers ACTIVE with an address (V20270421000200), and the
--     request names its newest;
--   - a request's cost sheet has one break at 1 carton, one in force per SKU and request, beside the SKU's own;
--   - a route change is born REQUESTED, one open per request, decided by a third person.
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

-- Two users (the Sales Manager decides a change neither of the others asked for nor costed), the demo SKU DO with
-- its carton, an ACTIVE warehouse, and producers of our own: one with an address, one without.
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
SELECT pg_temp.expect_fail_any('P12 costed without a route or a reuse',
    ARRAY['tg_pricing_request_transition', 'ck_pricing_request_route'], $q$
    UPDATE ordering.pricing_request SET status = 'COSTED', costed_at = NOW(),
           costed_by = (SELECT user_b FROM qa_ref) WHERE id = md5('qa-pr:r1')::uuid $q$);
-- ---- the route ----------------------------------------------------------------------------------------------------

CREATE FUNCTION pg_temp.route(request TEXT, route TEXT, route_no INT, cause TEXT, producer UUID, change TEXT)
    RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$
        INSERT INTO ordering.pricing_request_route (id, pricing_request_id, route_no, warehouse_id, cause,
            route_change_request_id, locked_by, locked_at)
        VALUES (md5(%1$L)::uuid, md5(%2$L)::uuid, %3$s, %4$L, %5$L, %6$s, %7$L, NOW());
        INSERT INTO ordering.pricing_request_route_line (route_id, pricing_request_line_id, producer_id)
        SELECT md5(%1$L)::uuid, l.id, %8$L FROM ordering.pricing_request_line l
         WHERE l.pricing_request_id = md5(%2$L)::uuid
        $f$, route, request, route_no, r.warehouse_id, cause,
        CASE WHEN change IS NULL THEN 'NULL' ELSE format('md5(%L)::uuid', change) END, r.user_b, producer)
      FROM qa_ref r
$$;

SELECT pg_temp.expect_fail('P14 a route to a producer without an address', 'tg_pricing_request_route_line_producer',
    (SELECT pg_temp.route('qa-pr:r1', 'qa-pr:r1-nowhere', 1, 'INITIAL', producer_nowhere, NULL) FROM qa_ref)
    || $q$; UPDATE ordering.pricing_request SET status = 'AWAITING_COST', current_route_id = md5('qa-pr:r1-nowhere')::uuid,
           fingerprint = repeat('a', 64), cost_due_at = NOW() + interval '8 hours'
     WHERE id = md5('qa-pr:r1')::uuid $q$);
SELECT pg_temp.expect_fail('P15 a request routed with a route that does not cover every line',
    'tg_pricing_request_route_complete', format($f$
        INSERT INTO ordering.pricing_request_route (id, pricing_request_id, route_no, warehouse_id, cause, locked_by,
            locked_at)
        SELECT md5('qa-pr:r1-empty')::uuid, md5('qa-pr:r1')::uuid, 1, warehouse_id, 'INITIAL', user_b, NOW() FROM qa_ref;
        UPDATE ordering.pricing_request SET status = 'AWAITING_COST', current_route_id = md5('qa-pr:r1-empty')::uuid,
               fingerprint = repeat('a', 64), cost_due_at = NOW() + interval '8 hours'
         WHERE id = md5('qa-pr:r1')::uuid $f$));
SELECT pg_temp.expect_ok('P16 the route locked: AWAITING_COST on route 1',
    (SELECT pg_temp.route('qa-pr:r1', 'qa-pr:r1-route1', 1, 'INITIAL', producer_id, NULL) FROM qa_ref)
    || $q$; UPDATE ordering.pricing_request SET status = 'AWAITING_COST', current_route_id = md5('qa-pr:r1-route1')::uuid,
           fingerprint = repeat('a', 64), cost_due_at = NOW() + interval '8 hours'
     WHERE id = md5('qa-pr:r1')::uuid $q$);
SELECT pg_temp.expect_fail('P17 a route version changed', 'append-only', $q$
    UPDATE ordering.pricing_request_route SET production_note = 'x' WHERE id = md5('qa-pr:r1-route1')::uuid $q$);
SELECT pg_temp.expect_fail('P18 a correction the request does not point at', 'tg_pricing_request_route_current',
    (SELECT pg_temp.route('qa-pr:r1', 'qa-pr:r1-route2', 2, 'CORRECTION', producer_2, NULL) FROM qa_ref));

-- ---- the request's costs ------------------------------------------------------------------------------------------

-- A typed sheet of DO in the request, on its current route; breaks as a VALUES list of (min_cartons, unit_cost).
CREATE FUNCTION pg_temp.sheet(request TEXT, sheet TEXT, breaks TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$
        INSERT INTO ordering.sku_cost_sheet (id, customer_sku_id, sku, customer_id, status, valid_from, valid_until,
            origin, entered_by, entered_at, version, created_at, pricing_request_id, pricing_request_route_id)
        SELECT md5(%1$L)::uuid, r.sku_id, r.sku, r.customer_id, 'ACTIVE', r.today, r.today + 90, 'ENTERED', r.user_c,
               NOW(), 0, NOW(), p.id, p.current_route_id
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
SELECT pg_temp.expect_fail('P24 a request''s sheet loses its route', 'immutable once set', $q$
    UPDATE ordering.sku_cost_sheet SET pricing_request_route_id = NULL WHERE id = md5('qa-pr:sheet-1')::uuid $q$);

SELECT pg_temp.expect_fail('P24b a sheet of a request naming no route', 'ck_sku_cost_sheet_request',
    replace(pg_temp.sheet('qa-pr:r1', 'qa-pr:sheet-no-route', '(1, 1400)'), 'p.id, p.current_route_id', 'p.id, NULL'));

-- ---- a route change -----------------------------------------------------------------------------------------------

CREATE FUNCTION pg_temp.change(change TEXT, status TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$
        INSERT INTO ordering.route_change_request (id, pricing_request_id, status, from_route_id, reason,
            requested_by, requested_at)
        VALUES (md5(%1$L)::uuid, md5('qa-pr:r1')::uuid, %2$L, md5('qa-pr:r1-route1')::uuid, 'Xuong gan hon', %3$L,
            NOW());
        INSERT INTO ordering.route_change_request_line (route_change_request_id, pricing_request_line_id, producer_id)
        VALUES (md5(%1$L)::uuid, md5('qa-pr:r1-l1')::uuid, %4$L)
        $f$, change, status, r.user_b, r.producer_2) FROM qa_ref r
$$;

SELECT pg_temp.expect_fail_any('P25 a change born applied',
    ARRAY['tg_route_change_request_transition', 'ck_route_change_request_'],
    pg_temp.change('qa-pr:c-applied', 'APPLIED'));
SELECT pg_temp.expect_fail('P26 a change that changes nothing', 'tg_route_change_request_something_changes',
    replace(pg_temp.change('qa-pr:c-same', 'REQUESTED'), (SELECT producer_2::text FROM qa_ref),
            (SELECT producer_id::text FROM qa_ref)));
SELECT pg_temp.expect_ok('P27 a change of DO''s producer asked', pg_temp.change('qa-pr:c1', 'REQUESTED'));
SELECT pg_temp.expect_fail('P28 a second open change of the request', 'uk_route_change_request_open',
    pg_temp.change('qa-pr:c2', 'REQUESTED'));
SELECT pg_temp.expect_fail('P29 a change''s reason rewritten', 'immutable once set', $q$
    UPDATE ordering.route_change_request SET reason = 'khac' WHERE id = md5('qa-pr:c1')::uuid $q$);
SELECT pg_temp.expect_ok('P30 the change costed dearer: it waits for approval', $q$
    UPDATE ordering.route_change_request_line SET current_unit_cost = 1200, proposed_unit_cost = 1500
     WHERE route_change_request_id = md5('qa-pr:c1')::uuid;
    UPDATE ordering.route_change_request SET status = 'AWAITING_APPROVAL', costed_by = (SELECT user_c FROM qa_ref),
           costed_at = NOW(), cost_valid_until = (SELECT today + 60 FROM qa_ref), cost_rose = TRUE
     WHERE id = md5('qa-pr:c1')::uuid $q$);
SELECT pg_temp.expect_fail('P31 a cost of a change line rewritten', 'tg_route_change_request_line_append', $q$
    UPDATE ordering.route_change_request_line SET proposed_unit_cost = 1400
     WHERE route_change_request_id = md5('qa-pr:c1')::uuid $q$);
SELECT pg_temp.expect_fail('P32 rejected by whoever costed it', 'ck_route_change_request_four_eyes', $q$
    UPDATE ordering.route_change_request SET status = 'REJECTED', decided_by = (SELECT user_c FROM qa_ref),
           decided_at = NOW(), decision_note = 'Dat qua' WHERE id = md5('qa-pr:c1')::uuid $q$);
SELECT pg_temp.expect_fail('P33 applied with no approval though its cost rose', 'ck_route_change_request',
    (SELECT pg_temp.route('qa-pr:r1', 'qa-pr:r1-route2', 2, 'CHANGE', producer_2, 'qa-pr:c1') FROM qa_ref)
    || $q$; UPDATE ordering.pricing_request SET current_route_id = md5('qa-pr:r1-route2')::uuid,
              fingerprint = repeat('b', 64) WHERE id = md5('qa-pr:r1')::uuid;
       UPDATE ordering.route_change_request SET status = 'APPLIED', applied_route_id = md5('qa-pr:r1-route2')::uuid
        WHERE id = md5('qa-pr:c1')::uuid $q$);
SELECT pg_temp.expect_ok('P34 approved by a third person: the change version is the request''s route',
    (SELECT pg_temp.route('qa-pr:r1', 'qa-pr:r1-route2', 2, 'CHANGE', producer_2, 'qa-pr:c1') FROM qa_ref)
    || $q$; UPDATE ordering.pricing_request SET current_route_id = md5('qa-pr:r1-route2')::uuid,
              fingerprint = repeat('b', 64) WHERE id = md5('qa-pr:r1')::uuid;
       UPDATE ordering.route_change_request SET status = 'APPLIED', applied_route_id = md5('qa-pr:r1-route2')::uuid,
              decided_by = (SELECT user_a FROM qa_ref), decided_at = NOW()
        WHERE id = md5('qa-pr:c1')::uuid $q$);
SELECT pg_temp.expect_ok('P35 the change''s cost: a ROUTE_CHANGE sheet on the new route superseding the old one', $q$
    INSERT INTO ordering.sku_cost_sheet (id, customer_sku_id, sku, customer_id, status, valid_from, valid_until,
        origin, source_sheet_id, entered_by, entered_at, version, created_at, pricing_request_id,
        pricing_request_route_id)
    SELECT md5('qa-pr:sheet-rc')::uuid, r.sku_id, r.sku, r.customer_id, 'ACTIVE', r.today, r.today + 60,
           'ROUTE_CHANGE', md5('qa-pr:sheet-1')::uuid, r.user_c, NOW(), 0, NOW(), md5('qa-pr:r1')::uuid,
           md5('qa-pr:r1-route2')::uuid FROM qa_ref r;
    INSERT INTO ordering.sku_cost_break (cost_sheet_id, min_cartons, unit_cost)
    VALUES (md5('qa-pr:sheet-rc')::uuid, 1, 1500);
    UPDATE ordering.sku_cost_sheet SET status = 'SUPERSEDED', superseded_at = NOW(),
           superseded_by_id = md5('qa-pr:sheet-rc')::uuid, version = version + 1
     WHERE id = md5('qa-pr:sheet-1')::uuid $q$);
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
