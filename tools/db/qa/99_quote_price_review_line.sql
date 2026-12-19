-- =============================================================================
-- Adversarial checks + happy paths: what the Sales Manager saw when a quote was sent for review (B2.3,
-- V20270420001100; THIET-KE c.10, KE-HOACH 3.8, BR-Q15):
--   - quote_price_review_line: a goods break has its cartons, cost sheet, pair, layer and suggested price, a plate fee
--     none of them and its cost as its floor; its cost sheet the sheet of its SKU; figures consistent and its zone the one its price falls in; one row per
--     review, kind, line and break; append-only;
--   - quote_price_review.below_cost says whether a line of the deciding figures is BELOW_COST - the approval's once
--     approved, the submission's before (deferred trigger) - and an approval below cost needs its reason;
--     note_to_sales needs a note;
--   - D1 (V20270420002120): a line joins only a waiting review; APPROVED-stage lines only on an approved review, naming
--     exactly the breaks submitted.
-- Each refusal names the rule. Needs the demo seed. Rolled back at the end.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;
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

-- A SKU of the WF-02 customer with a carton, costed at 1,000 a piece in a request of 20 cartons in one batch (quote
-- rework 18/12, ADR-0022: a quote prices from its request's sheet).
CREATE TEMP TABLE qa_ref ON COMMIT DROP AS
SELECT c.sku, u.id AS uom_id, u.factor, md5('qa:qprl:req:sheet')::uuid AS sheet_id, 1000::bigint AS cost,
       (SELECT id FROM identity.app_user ORDER BY id LIMIT 1) AS sales_id,
       (SELECT id FROM identity.app_user ORDER BY id DESC LIMIT 1) AS manager_id
  FROM product.customer_skus c
  JOIN inventory.uom_conversions u ON u.variant_id = c.variant_id AND u.active AND u.factor > 1
 WHERE c.customer_id = 'c0000000-0000-4000-8000-000000000001' AND c.design_snapshot_id IS NOT NULL
 ORDER BY c.sku, u.factor DESC LIMIT 1;

SELECT pg_temp.expect_true('Q0 the demo seed has a SKU of the WF-02 customer with a carton',
    (SELECT count(*) = 1 FROM qa_ref));
SELECT pg_temp.costed_request('qa:qprl:req', sku, 20, ARRAY[20], cost) FROM qa_ref;

-- A draft quote drawn from that request: address, batches, one carton line of 20 cartons, no freight of its own.
INSERT INTO ordering.quote (id, quote_number, request_id, customer_id, status, valid_until, planned_delivery_batches,
                            delivery_province_code, delivery_province_name, delivery_line1, delivery_recipient_name,
                            delivery_phone, delivery_ward_code, delivery_ward_name, delivery_country_code,
                            pricing_request_id)
VALUES (md5('qa:qbs:quote')::uuid, 'QT-QA-QBS', gen_random_uuid(), 'c0000000-0000-4000-8000-000000000001', 'DRAFT',
        NOW() + INTERVAL '7 days', 1, '79', 'TP. Ho Chi Minh', '1 QA', 'Nguyen Van QA', '0900000099', '26734',
        'Phuong Ben Nghe', 'VN', md5('qa:qprl:req')::uuid);
INSERT INTO ordering.quote_line (id, quote_id, line_no, sku, uom_conversion_id, cartons, units_per_carton, tax_class,
                                 tax_rate, batch_cartons, pricing_request_line_id)
SELECT md5('qa:qbs:line')::uuid, md5('qa:qbs:quote')::uuid, 1, sku, uom_id, 20, factor, 'STANDARD', 10, ARRAY[20],
       md5('qa:qprl:req:line')::uuid
  FROM qa_ref;

-- The band of a cost of `cost` under 10 % / 30 %, step 1, priced at `price`, on the line's break from 20 cartons.
CREATE FUNCTION pg_temp.banded(price BIGINT, zone TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$
        INSERT INTO ordering.quote_price_tier (quote_line_id, min_quantity, unit_price, cost_sheet_id,
            cost_break_cartons, unit_cost, min_markup_percent, target_markup_percent, floor_unit_price,
            suggested_unit_price, suggested_price_step, band_layer, price_zone, band_snapshot_at)
        VALUES (%L, 20, %s, %L, 1, %s, 10, 30, %s, %s, 1, 'DEFAULT', %L, NOW())$f$,
        md5('qa:qbs:line')::uuid, price, sheet_id, cost, ceil(cost * 1.10)::bigint, ceil(cost * 1.30)::bigint, zone)
      FROM qa_ref
$$;

UPDATE ordering.quote SET price_review = 'PENDING' WHERE id = md5('qa:qbs:quote')::uuid;
INSERT INTO ordering.quote_price_review (id, quote_id, revision, outcome, submitted_at, submitted_by, due_at,
                                         below_cost, created_at)
SELECT md5('qa:qprl:review')::uuid, md5('qa:qbs:quote')::uuid, 1, 'PENDING', NOW(), sales_id,
       NOW() + interval '8 hours', FALSE, NOW()
  FROM qa_ref;

-- A goods line of the review: price, its zone, the figures it holds (stage).
CREATE FUNCTION pg_temp.goods(price BIGINT, zone TEXT, extra TEXT DEFAULT '', stage TEXT DEFAULT 'SUBMITTED')
    RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$
        INSERT INTO ordering.quote_price_review_line (id, review_id, stage, kind, line_no, sku, min_cartons, price,
            unit_cost, floor_price, suggested_price, min_markup_percent, target_markup_percent, band_layer,
            cost_sheet_id, price_zone)
        VALUES (gen_random_uuid(), %L, %L, 'GOODS', 1, %L, 20, %s, %s, %s, %s, 10, 30, 'DEFAULT', %L, %L)%s$f$,
        md5('qa:qprl:review')::uuid, stage, sku, price, cost, ceil(cost * 1.10)::bigint, ceil(cost * 1.30)::bigint,
        sheet_id, zone, extra)
      FROM qa_ref
$$;

-- A plate fee line of the review against a cost of 200: at its cost by default; below it - below cost, SOAT-CODE-13 Q5,
-- V20270420002840 - when price is under 200.
CREATE FUNCTION pg_temp.plate(stage TEXT DEFAULT 'SUBMITTED', price BIGINT DEFAULT 200) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$
        INSERT INTO ordering.quote_price_review_line (id, review_id, stage, kind, line_no, sku, price, unit_cost,
            floor_price, price_zone)
        VALUES (gen_random_uuid(), %L, %L, 'PLATE_FEE', 1, 'PLATE', %s, 200, 200, %L)$f$,
        md5('qa:qprl:review')::uuid, stage, price,
        CASE WHEN price < 200 THEN 'BELOW_FLOOR' ELSE 'AT_OR_ABOVE_SUGGESTED' END)
$$;

\echo '--- the lines (ck_quote_price_review_line_*)'
SELECT pg_temp.expect_fail_by('L1 a zone the price does not fall in', 'ck_quote_price_review_line_zone',
    pg_temp.goods((SELECT ceil(cost * 1.10)::bigint - 1 FROM qa_ref), 'DISCRETION'));
SELECT pg_temp.expect_fail_by('L2 a goods line without its cost sheet', 'ck_quote_price_review_line_shape',
    replace(pg_temp.goods((SELECT ceil(cost * 1.10)::bigint - 1 FROM qa_ref), 'BELOW_FLOOR'),
            (SELECT quote_literal(sheet_id) FROM qa_ref), 'NULL'));
SELECT pg_temp.expect_fail_by('L2b a goods line measured against another SKU''s cost sheet (SOAT-CODE-6 #4)',
    'is the sheet of',
    replace(pg_temp.goods((SELECT ceil(cost * 1.10)::bigint - 1 FROM qa_ref), 'BELOW_FLOOR'),
            (SELECT quote_literal(sheet_id) FROM qa_ref), (SELECT quote_literal(s.id) FROM ordering.sku_cost_sheet s, qa_ref WHERE s.sku <> qa_ref.sku ORDER BY s.id LIMIT 1)));
SELECT pg_temp.expect_fail_by('L3 a floor under the cost', 'ck_quote_price_review_line_figures',
    replace(pg_temp.plate(), '200, 200, 200,', '200, 200, 150,'));
SELECT pg_temp.expect_fail_by('L4 a plate fee with a pair', 'ck_quote_price_review_line_shape', format($q$
    INSERT INTO ordering.quote_price_review_line (id, review_id, stage, kind, line_no, sku, price, unit_cost,
        floor_price, min_markup_percent, target_markup_percent, price_zone)
    VALUES (gen_random_uuid(), %L, 'SUBMITTED', 'PLATE_FEE', 1, 'PLATE', 100, 200, 200, 10, 30, 'BELOW_FLOOR') $q$,
    md5('qa:qprl:review')::uuid));
SELECT pg_temp.expect_fail_by('L4b figures of a stage that does not exist', 'ck_quote_price_review_line_stage',
    pg_temp.goods((SELECT ceil(cost * 1.10)::bigint - 1 FROM qa_ref), 'BELOW_FLOOR', '', 'DRAFTED'));
SELECT pg_temp.expect_fail_by('L5 a kind that does not exist', 'ck_quote_price_review_line_kind',
    replace(pg_temp.goods((SELECT ceil(cost * 1.10)::bigint - 1 FROM qa_ref), 'BELOW_FLOOR'), '''GOODS''',
            '''FREIGHT'''));
SELECT pg_temp.expect_ok('L6 a break below the floor',
    pg_temp.goods((SELECT ceil(cost * 1.10)::bigint - 1 FROM qa_ref), 'BELOW_FLOOR'));
SELECT pg_temp.expect_fail_by('L7 the same break twice', 'uk_quote_price_review_line',
    pg_temp.goods((SELECT ceil(cost * 1.10)::bigint - 1 FROM qa_ref), 'BELOW_FLOOR'));
SELECT pg_temp.expect_fail_by('L8 a line rewritten', 'append-only', format($q$
    UPDATE ordering.quote_price_review_line SET price = price - 1 WHERE review_id = %L $q$,
    md5('qa:qprl:review')::uuid));
SELECT pg_temp.expect_ok('L9 a plate fee whose cost is its floor', pg_temp.plate());
SELECT pg_temp.expect_fail_by('L9a Q5: a plate fee below the plates'' cost on a review not flagged',
    'below_cost must say', replace(pg_temp.plate('SUBMITTED', 0), '''PLATE_FEE'', 1,', '''PLATE_FEE'', 2,'));
-- Whether stmt passes every check up to commit; undone either way.
CREATE FUNCTION pg_temp.passes(stmt TEXT) RETURNS BOOLEAN LANGUAGE plpgsql AS $$
BEGIN
    BEGIN
        EXECUTE stmt;
        SET CONSTRAINTS ALL IMMEDIATE;
        RAISE EXCEPTION 'qa-sentinel';
    EXCEPTION WHEN OTHERS THEN
        SET CONSTRAINTS ALL DEFERRED;
        RETURN SQLERRM = 'qa-sentinel';
    END;
END $$;
SELECT pg_temp.expect_true('L9b Q5: the same with the review flagged below cost',
    pg_temp.passes(replace(pg_temp.plate('SUBMITTED', 0), '''PLATE_FEE'', 1,', '''PLATE_FEE'', 2,')
        || format('; UPDATE ordering.quote_price_review SET below_cost = TRUE WHERE id = %L',
                  md5('qa:qprl:review')::uuid)));

\echo '--- below_cost (tg_quote_price_review_below_cost)'
SELECT pg_temp.expect_fail_by('C1 a line below cost on a review not flagged', 'below_cost must say',
    replace(pg_temp.goods((SELECT cost - 1 FROM qa_ref), 'BELOW_COST'), ', 20, ', ', 40, '));
SELECT pg_temp.expect_fail_by('C2 flagged below cost with no line below cost', 'below_cost must say',
    format($q$ UPDATE ordering.quote_price_review SET below_cost = TRUE WHERE id = %L $q$, md5('qa:qprl:review')::uuid));
SELECT pg_temp.expect_ok('C3 a line below cost with the review flagged',
    replace(pg_temp.goods((SELECT cost - 1 FROM qa_ref), 'BELOW_COST',
        format('; UPDATE ordering.quote_price_review SET below_cost = TRUE WHERE id = %L', md5('qa:qprl:review')::uuid)),
        ', 20, ', ', 40, '));
SELECT pg_temp.expect_fail_by('C4 approved below cost without a reason', 'ck_quote_price_review_below_cost_reason',
    format($q$ UPDATE ordering.quote_price_review SET outcome = 'APPROVED', decided_at = NOW(), decided_by = %L
                WHERE id = %L $q$, (SELECT manager_id FROM qa_ref), md5('qa:qprl:review')::uuid));
SELECT pg_temp.expect_fail_by('C5 a note for Sales with no note', 'ck_quote_price_review_note_to_sales',
    format($q$ UPDATE ordering.quote_price_review SET note_to_sales = TRUE WHERE id = %L $q$,
           md5('qa:qprl:review')::uuid));
SELECT pg_temp.expect_fail_by('C6 approval figures on a review still waiting',
    'only an approval keeps the figures it measured',
    pg_temp.goods((SELECT ceil(cost * 1.10)::bigint - 1 FROM qa_ref), 'BELOW_FLOOR', '', 'APPROVED'));

\echo '--- the figures of the approval day (D1, V20270420002120)'
-- The submission: break 20 below its floor (L6), break 40 below its cost (C3), the plate fee (L9). The approval measures
-- the same three again.
CREATE FUNCTION pg_temp.approve(below_cost BOOLEAN, reason TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$ UPDATE ordering.quote_price_review SET outcome = 'APPROVED', decided_at = NOW(), decided_by = %L,
                             below_cost = %L, reason = %L, note_to_sales = %L WHERE id = %L $f$,
                  manager_id, below_cost, reason, reason IS NOT NULL, md5('qa:qprl:review')::uuid)
      FROM qa_ref
$$;
SELECT pg_temp.expect_fail_by('D1 an approval measuring a break fewer than submitted',
    'the approval measures exactly the breaks submitted',
    pg_temp.goods((SELECT ceil(cost * 1.10)::bigint - 1 FROM qa_ref), 'BELOW_FLOOR', '', 'APPROVED') || '; '
    || pg_temp.plate('APPROVED') || '; ' || pg_temp.approve(FALSE, NULL));
SELECT pg_temp.expect_fail_by('D2 an approval measuring a break never submitted',
    'the approval measures exactly the breaks submitted',
    pg_temp.goods((SELECT ceil(cost * 1.10)::bigint - 1 FROM qa_ref), 'BELOW_FLOOR', '', 'APPROVED') || '; '
    || replace(pg_temp.goods((SELECT cost FROM qa_ref), 'BELOW_FLOOR', '', 'APPROVED'), ', 20, ', ', 40, ') || '; '
    || replace(pg_temp.goods((SELECT cost FROM qa_ref), 'BELOW_FLOOR', '', 'APPROVED'), ', 20, ', ', 60, ') || '; '
    || pg_temp.plate('APPROVED') || '; ' || pg_temp.approve(FALSE, NULL));
SELECT pg_temp.expect_fail_by('D3 the cost rose: a break below cost on the approval day, not flagged',
    'below_cost must say',
    pg_temp.goods((SELECT ceil(cost * 1.10)::bigint - 1 FROM qa_ref), 'BELOW_FLOOR', '', 'APPROVED') || '; '
    || replace(pg_temp.goods((SELECT cost - 1 FROM qa_ref), 'BELOW_COST', '', 'APPROVED'), ', 20, ', ', 40, ') || '; '
    || pg_temp.plate('APPROVED') || '; ' || pg_temp.approve(FALSE, 'Khach lon'));
SELECT pg_temp.expect_fail_by('D4 a break below cost on the approval day, approved without a reason',
    'ck_quote_price_review_below_cost_reason',
    pg_temp.goods((SELECT ceil(cost * 1.10)::bigint - 1 FROM qa_ref), 'BELOW_FLOOR', '', 'APPROVED') || '; '
    || replace(pg_temp.goods((SELECT cost - 1 FROM qa_ref), 'BELOW_COST', '', 'APPROVED'), ', 20, ', ', 40, ') || '; '
    || pg_temp.plate('APPROVED') || '; ' || pg_temp.approve(TRUE, NULL));
SELECT pg_temp.expect_fail_by('D5 the cost fell: nothing below cost on the approval day, still flagged',
    'below_cost must say',
    pg_temp.goods((SELECT ceil(cost * 1.10)::bigint - 1 FROM qa_ref), 'BELOW_FLOOR', '', 'APPROVED') || '; '
    || replace(pg_temp.goods((SELECT ceil(cost * 1.30)::bigint FROM qa_ref), 'AT_OR_ABOVE_SUGGESTED', '', 'APPROVED'),
               ', 20, ', ', 40, ') || '; '
    || pg_temp.plate('APPROVED') || '; ' || pg_temp.approve(TRUE, 'Khach lon'));
SELECT pg_temp.expect_ok('D6 the cost fell: approved on the figures of the day, below cost no more, no reason needed',
    pg_temp.goods((SELECT ceil(cost * 1.10)::bigint - 1 FROM qa_ref), 'BELOW_FLOOR', '', 'APPROVED') || '; '
    || replace(pg_temp.goods((SELECT ceil(cost * 1.30)::bigint FROM qa_ref), 'AT_OR_ABOVE_SUGGESTED', '', 'APPROVED'),
               ', 20, ', ', 40, ') || '; '
    || pg_temp.plate('APPROVED') || '; ' || pg_temp.approve(FALSE, NULL));
SELECT pg_temp.expect_true('D7 the submission is kept beside it: still below cost as submitted',
    (SELECT count(*) = 1 FROM ordering.quote_price_review_line
      WHERE review_id = md5('qa:qprl:review')::uuid AND stage = 'SUBMITTED' AND price_zone = 'BELOW_COST'));
SELECT pg_temp.expect_fail_by('D8 a line added to the approved review', 'its figures are kept as decided',
    replace(pg_temp.goods((SELECT ceil(cost * 1.30)::bigint FROM qa_ref), 'AT_OR_ABOVE_SUGGESTED', '', 'APPROVED'),
            ', 20, ', ', 80, '));
SELECT pg_temp.expect_fail_by('D9 a submitted line added to the approved review', 'its figures are kept as decided',
    replace(pg_temp.goods((SELECT ceil(cost * 1.30)::bigint FROM qa_ref), 'AT_OR_ABOVE_SUGGESTED'), ', 20, ',
            ', 80, '));
SELECT pg_temp.expect_fail_by('D10 the approved review flagged below cost afterwards', 'below_cost must say',
    format($q$ UPDATE ordering.quote_price_review SET below_cost = TRUE, reason = 'Khach lon' WHERE id = %L $q$,
           md5('qa:qprl:review')::uuid));

ROLLBACK;
\echo 'PASS 99_quote_price_review_line'
