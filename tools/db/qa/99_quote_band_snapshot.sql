-- =============================================================================
-- Adversarial checks + happy paths: the band each price break of a quote is sent with (B2.3, V20270420001000;
-- ADR-0021, KE-HOACH 3.7, BR-Q11, BR-Q12):
--   - the eleven band columns are all set or none, consistent with each other (floor, suggested price, step, zone),
--     naming a break of the sheet - a sheet of the line's own SKU (SOAT-CODE-6 #4) - a known layer and its type when
--     the layer is PRODUCT_TYPE;
--   - a quote becomes SENT only with a band on every break of a carton line, and with a break below its floor only
--     with an approved price review of that revision (tg_quote_send_ready) - and then with exactly the figures that
--     approval measured (D1, V20270420002120); since the quote rework of 18/12 (ADR-0022) only from its QUOTED
--     pricing request, every band off a sheet of that request, which has one break at 1 carton;
--   - once the quote is not a draft its breaks are frozen: no insert, update or delete (tg_quote_price_tier_band_frozen),
--     a band-less break joining only a line inserted in the same transaction, not one merely rewritten (SOAT-CODE-6 #2);
--   - c.11: where a quote drawn up again came from is one source, not itself, and never changes.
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

-- A SKU of the WF-02 customer with a carton, costed at 1,000 a piece in a request of 20 cartons in one batch.
CREATE TEMP TABLE qa_ref ON COMMIT DROP AS
SELECT c.sku, u.id AS uom_id, u.factor, md5('qa:qbs:req:sheet')::uuid AS sheet_id, 1000::bigint AS cost,
       (SELECT id FROM identity.app_user ORDER BY id LIMIT 1) AS sales_id,
       (SELECT id FROM identity.app_user ORDER BY id DESC LIMIT 1) AS manager_id
  FROM product.customer_skus c
  JOIN inventory.uom_conversions u ON u.variant_id = c.variant_id AND u.active AND u.factor > 1
 WHERE c.customer_id = 'c0000000-0000-4000-8000-000000000001' AND c.design_snapshot_id IS NOT NULL
 ORDER BY c.sku, u.factor DESC LIMIT 1;

SELECT pg_temp.expect_true('Q0 the demo seed has a SKU of the WF-02 customer with a carton',
    (SELECT count(*) = 1 FROM qa_ref));
SELECT pg_temp.costed_request('qa:qbs:req', sku, 20, ARRAY[20], cost) FROM qa_ref;
SELECT pg_temp.quoted('qa:qbs:req');

-- A draft quote drawn from that request, sendable in every other respect: address, batches, one carton line of 20
-- cartons, no freight of its own (D8).
INSERT INTO ordering.quote (id, quote_number, request_id, customer_id, status, valid_until, planned_delivery_batches,
                            delivery_province_code, delivery_province_name, delivery_line1, delivery_recipient_name,
                            delivery_phone, delivery_ward_code, delivery_ward_name, delivery_country_code,
                            pricing_request_id)
VALUES (md5('qa:qbs:quote')::uuid, 'QT-QA-QBS', gen_random_uuid(), 'c0000000-0000-4000-8000-000000000001', 'DRAFT',
        NOW() + INTERVAL '7 days', 1, '79', 'TP. Ho Chi Minh', '1 QA', 'Nguyen Van QA', '0900000099', '26734',
        'Phuong Ben Nghe', 'VN', md5('qa:qbs:req')::uuid);
INSERT INTO ordering.quote_line (id, quote_id, line_no, sku, uom_conversion_id, cartons, units_per_carton, tax_class,
                                 tax_rate, batch_cartons, pricing_request_line_id)
SELECT md5('qa:qbs:line')::uuid, md5('qa:qbs:quote')::uuid, 1, sku, uom_id, 20, factor, 'STANDARD', 10, ARRAY[20],
       md5('qa:qbs:req:line')::uuid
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

\echo '--- the band columns (ck_quote_price_tier_*)'
SELECT pg_temp.expect_fail_by('B1 a band half written', 'ck_quote_price_tier_band_all', format($q$
    INSERT INTO ordering.quote_price_tier (quote_line_id, min_quantity, unit_price, cost_sheet_id, unit_cost)
    VALUES (%L, 20, 5000, %L, 1000) $q$, md5('qa:qbs:line')::uuid, (SELECT sheet_id FROM qa_ref)));
SELECT pg_temp.expect_fail_by('B2 a floor that is not the cost marked up by the min', 'ck_quote_price_tier_floor',
    replace(pg_temp.banded((SELECT ceil(cost * 1.30)::bigint FROM qa_ref), 'AT_OR_ABOVE_SUGGESTED'),
            'NOW())', 'NOW()); UPDATE ordering.quote_price_tier SET floor_unit_price = floor_unit_price + 1 '
            || format('WHERE quote_line_id = %L', md5('qa:qbs:line')::uuid)));
SELECT pg_temp.expect_fail_by('B3 a zone the price does not fall in', 'ck_quote_price_tier_zone',
    pg_temp.banded((SELECT ceil(cost * 1.30)::bigint FROM qa_ref), 'DISCRETION'));
SELECT pg_temp.expect_fail_by('B4 a cost break the sheet does not have', 'fk_quote_price_tier_cost_break', format($q$
    INSERT INTO ordering.quote_price_tier (quote_line_id, min_quantity, unit_price, cost_sheet_id,
        cost_break_cartons, unit_cost, min_markup_percent, target_markup_percent, floor_unit_price,
        suggested_unit_price, suggested_price_step, band_layer, price_zone, band_snapshot_at)
    VALUES (%L, 20, 1300, %L, 7, 1000, 10, 30, 1100, 1300, 1, 'DEFAULT', 'AT_OR_ABOVE_SUGGESTED', NOW()) $q$,
    md5('qa:qbs:line')::uuid, (SELECT sheet_id FROM qa_ref)));
SELECT pg_temp.expect_fail_by('B5 a layer that does not exist', 'ck_quote_price_tier_layer',
    replace(pg_temp.banded((SELECT ceil(cost * 1.30)::bigint FROM qa_ref), 'AT_OR_ABOVE_SUGGESTED'),
            '''DEFAULT''', '''CUSTOMER'''));
SELECT pg_temp.expect_fail_by('B6 a PRODUCT_TYPE layer naming no type', 'ck_quote_price_tier_layer_type',
    replace(pg_temp.banded((SELECT ceil(cost * 1.30)::bigint FROM qa_ref), 'AT_OR_ABOVE_SUGGESTED'),
            '''DEFAULT''', '''PRODUCT_TYPE'''));
SELECT pg_temp.expect_true('B7a the demo seed has a cost sheet of another SKU', (SELECT quote_literal(s.id) FROM ordering.sku_cost_sheet s, qa_ref WHERE s.sku <> qa_ref.sku ORDER BY s.id LIMIT 1) IS NOT NULL);
SELECT pg_temp.expect_fail_by('B7 a band taken from another SKU''s cost sheet (SOAT-CODE-6 #4)', 'is the sheet of',
    replace(pg_temp.banded((SELECT ceil(cost * 1.30)::bigint FROM qa_ref), 'AT_OR_ABOVE_SUGGESTED'),
            (SELECT quote_literal(sheet_id) FROM qa_ref), (SELECT quote_literal(s.id) FROM ordering.sku_cost_sheet s, qa_ref WHERE s.sku <> qa_ref.sku ORDER BY s.id LIMIT 1)));

\echo '--- sent only with its bands (tg_quote_send_ready)'
INSERT INTO ordering.quote_price_tier (quote_line_id, min_quantity, unit_price)
SELECT md5('qa:qbs:line')::uuid, 20, ceil(cost * 1.30)::bigint FROM qa_ref;
SELECT pg_temp.expect_fail_by('S1 sent with a break that has no band', 'no price band taken', format($q$
    UPDATE ordering.quote SET status = 'SENT', sent_at = NOW(), sent_by = %L WHERE id = %L $q$,
    (SELECT sales_id FROM qa_ref), md5('qa:qbs:quote')::uuid));
DELETE FROM ordering.quote_price_tier WHERE quote_line_id = md5('qa:qbs:line')::uuid;
SELECT pg_temp.expect_ok('S2 a draft takes its band below the floor',
    pg_temp.banded((SELECT ceil(cost * 1.10)::bigint - 1 FROM qa_ref), 'BELOW_FLOOR'));
SELECT pg_temp.expect_fail_by('S3 sent below the floor with no approved review', 'no approved price review', format($q$
    UPDATE ordering.quote SET status = 'SENT', sent_at = NOW(), sent_by = %L WHERE id = %L $q$,
    (SELECT sales_id FROM qa_ref), md5('qa:qbs:quote')::uuid));
-- D1: the review waits, submitted with the break as banded; the approval measures it again (`cost` the cost it
-- measures, the tier's own cost when the figures agree).
INSERT INTO ordering.quote_price_review (id, quote_id, revision, outcome, submitted_at, submitted_by, due_at, below_cost,
                                         created_at)
SELECT md5('qa:qbs:review')::uuid, md5('qa:qbs:quote')::uuid, 1, 'PENDING', NOW() - interval '1 hour', sales_id,
       NOW() + interval '7 hours', FALSE, NOW()
  FROM qa_ref;
CREATE FUNCTION pg_temp.reviewed(stage TEXT, line_cost BIGINT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$
        INSERT INTO ordering.quote_price_review_line (id, review_id, stage, kind, line_no, sku, min_cartons, price,
            unit_cost, floor_price, suggested_price, min_markup_percent, target_markup_percent, band_layer,
            cost_sheet_id, price_zone)
        VALUES (gen_random_uuid(), %L, %L, 'GOODS', 1, %L, 20, %s, %s, %s, %s, 10, 30, 'DEFAULT', %L,
                ordering.price_zone_of(%4$s, %5$s, %6$s, %7$s))$f$,
        md5('qa:qbs:review')::uuid, stage, sku, ceil(cost * 1.10)::bigint - 1, line_cost,
        ceil(line_cost * 1.10)::bigint, ceil(line_cost * 1.30)::bigint, sheet_id)
      FROM qa_ref
$$;
SELECT pg_temp.expect_ok('S4a the break as submitted', pg_temp.reviewed('SUBMITTED', (SELECT cost FROM qa_ref)));
CREATE FUNCTION pg_temp.approve() RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$ UPDATE ordering.quote_price_review SET outcome = 'APPROVED', decided_at = NOW(), decided_by = %L,
                             reason = 'Khach lon' WHERE id = %L $f$, manager_id, md5('qa:qbs:review')::uuid)
      FROM qa_ref
$$;
SELECT pg_temp.expect_fail_by('S4b sent with a band other than the one its approval measured (D1)',
    'other than those its price review approved', format($q$ %s; %s;
    UPDATE ordering.quote SET status = 'SENT', sent_at = NOW(), sent_by = %L WHERE id = %L $q$,
    pg_temp.reviewed('APPROVED', (SELECT cost - 1 FROM qa_ref)), pg_temp.approve(), (SELECT sales_id FROM qa_ref),
    md5('qa:qbs:quote')::uuid));
-- SOAT-CODE-6 #3 (a band read at a cost break other than its quantity's) cannot arise on a request's sheet: it has
-- one break, at 1 carton (D3, tg_sku_cost_break_request_single, 99_pricing_request.sql P20).
SELECT pg_temp.expect_ok('S4 sent below the floor once another person approved the revision, on the figures approved',
    format($q$ %s; %s;
    UPDATE ordering.quote SET status = 'SENT', sent_at = NOW(), sent_by = %L WHERE id = %L $q$,
    pg_temp.reviewed('APPROVED', (SELECT cost FROM qa_ref)), pg_temp.approve(), (SELECT sales_id FROM qa_ref),
    md5('qa:qbs:quote')::uuid));

\echo '--- frozen once sent (tg_quote_price_tier_band_frozen)'
SELECT pg_temp.expect_fail_by('F1 a sent break repriced', 'kept as sent', format($q$
    UPDATE ordering.quote_price_tier SET unit_price = unit_price + 1 WHERE quote_line_id = %L $q$,
    md5('qa:qbs:line')::uuid));
SELECT pg_temp.expect_fail_by('F2 a sent break deleted', 'kept as sent', format($q$
    DELETE FROM ordering.quote_price_tier WHERE quote_line_id = %L $q$, md5('qa:qbs:line')::uuid));
-- A break with its band: one without is let in only on a line born in the same transaction (seed data loading a
-- quote's history), which every line of this script is.
SELECT pg_temp.expect_fail_by('F3 a break added to a sent quote', 'kept as sent',
    replace(pg_temp.banded((SELECT ceil(cost * 1.30)::bigint FROM qa_ref), 'AT_OR_ABOVE_SUGGESTED'), ''', 20, ',
            ''', 40, '));
-- SOAT-CODE-6 #2: the line of this script was inserted in this transaction and is noted so. Forgetting that note
-- stands for a line inserted by an earlier transaction: rewriting it now (its xmin the current transaction, which the
-- old check took for "born now") opens nothing.
SELECT pg_temp.expect_true('F3b a line inserted in this transaction is noted as born in it',
    position(',' || md5('qa:qbs:line')::uuid::text || ','
             IN coalesce(current_setting('stockflow.quote_lines_born', true), '') || ',') > 0);
SELECT set_config('stockflow.quote_lines_born', '', true);
SELECT pg_temp.expect_fail_by('F3c a band-less break added after a sent line of before was rewritten', 'kept as sent',
    format($q$ UPDATE ordering.quote_line SET line_no = line_no WHERE id = %1$L;
               INSERT INTO ordering.quote_price_tier (quote_line_id, min_quantity, unit_price) VALUES (%1$L, 40, 5000) $q$,
           md5('qa:qbs:line')::uuid));
SELECT pg_temp.expect_ok('F4 back to a draft, its bands may be cleared', format($q$
    UPDATE ordering.quote SET status = 'DRAFT', revision = revision + 1,
        revision_cause = 'SALES_WITHDRAWN', revision_note = 'QA' WHERE id = %1$L;
    UPDATE ordering.quote_price_tier SET cost_sheet_id = NULL, cost_break_cartons = NULL, unit_cost = NULL,
        min_markup_percent = NULL, target_markup_percent = NULL, floor_unit_price = NULL, suggested_unit_price = NULL,
        suggested_price_step = NULL, band_layer = NULL, price_zone = NULL, band_snapshot_at = NULL
     WHERE quote_line_id = %2$L $q$, md5('qa:qbs:quote')::uuid, md5('qa:qbs:line')::uuid));

\echo '--- c.11: where a quote drawn up again came from'
-- Named when the quote is drawn up (an insert), never afterwards.
CREATE FUNCTION pg_temp.requote(id_seed TEXT, cols TEXT, vals TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format('INSERT INTO ordering.quote (id, quote_number, request_id, customer_id, status, valid_until%s)
                   VALUES (%L, %L, gen_random_uuid(), %L, ''DRAFT'', NOW() + interval ''7 days''%s)',
                  cols, md5(id_seed)::uuid, 'QT-QA-' || left(md5(id_seed), 8),
                  'c0000000-0000-4000-8000-000000000001', vals)
$$;
SELECT pg_temp.expect_fail_by('R1 drawn up again from itself', 'ck_quote_requote_source',
    pg_temp.requote('qa:qbs:r1', ', requoted_from_quote_id', format(', %L', md5('qa:qbs:r1')::uuid)));
SELECT pg_temp.expect_fail_by('R2 from a quote and an order at once', 'ck_quote_requote_source',
    pg_temp.requote('qa:qbs:r2', ', requoted_from_quote_id, requoted_from_order_id',
        format(', %L, %L', md5('qa:qbs:quote')::uuid, (SELECT id FROM ordering.customer_order ORDER BY id LIMIT 1))));
SELECT pg_temp.expect_ok('R3 from another quote',
    pg_temp.requote('qa:qbs:r3', ', requoted_from_quote_id', format(', %L', md5('qa:qbs:quote')::uuid)));
SELECT pg_temp.expect_fail_by('R4 its source changed', 'never changes', format($q$
    UPDATE ordering.quote SET requoted_from_quote_id = NULL WHERE id = %L $q$, md5('qa:qbs:r3')::uuid));
SELECT pg_temp.expect_fail_by('R5 a source named afterwards', 'never changes', format($q$
    UPDATE ordering.quote SET requoted_from_quote_id = %L WHERE id = %L $q$, md5('qa:qbs:r3')::uuid,
    md5('qa:qbs:quote')::uuid));

ROLLBACK;
\echo 'PASS 99_quote_band_snapshot'
