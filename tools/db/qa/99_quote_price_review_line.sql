-- =============================================================================
-- Adversarial checks + happy paths: what the Sales Manager saw when a quote was sent for review (B2.3,
-- V20270420001100; THIET-KE c.10, KE-HOACH 3.8, BR-Q15):
--   - quote_price_review_line: a goods break has its cartons, cost sheet, pair, layer and suggested price, a plate fee
--     none of them and its cost as its floor; figures consistent and its zone the one its price falls in; one row per
--     review, kind, line and break; append-only;
--   - quote_price_review.below_cost says whether a line is BELOW_COST (deferred trigger), and an approval of a review
--     below cost needs its reason; note_to_sales needs a note;
--   - a SKU band set from a review needs the review approved, its reason and nothing below cost.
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

CREATE TEMP TABLE qa_ref ON COMMIT DROP AS
SELECT c.sku, u.id AS uom_id, u.factor, s.id AS sheet_id, b.unit_cost::bigint AS cost,
       (SELECT id FROM identity.app_user ORDER BY id LIMIT 1) AS sales_id,
       (SELECT id FROM identity.app_user ORDER BY id DESC LIMIT 1) AS manager_id
  FROM product.customer_skus c
  JOIN inventory.uom_conversions u ON u.variant_id = c.variant_id AND u.active AND u.factor > 1
  JOIN ordering.sku_cost_sheet s ON s.sku = c.sku AND s.status = 'ACTIVE'
  JOIN ordering.sku_cost_break b ON b.cost_sheet_id = s.id AND b.min_cartons = 1
 WHERE c.customer_id = 'c0000000-0000-4000-8000-000000000001'
 ORDER BY c.sku, u.id LIMIT 1;

SELECT pg_temp.expect_true('Q0 the demo seed has a SKU of the WF-02 customer with a carton and a cost from 1 carton',
    (SELECT count(*) = 1 FROM qa_ref));

-- A draft quote, sendable in every other respect: address, warehouse, batches, one carton line of 20 cartons.
INSERT INTO ordering.quote (id, quote_number, request_id, customer_id, status, valid_until, planned_delivery_batches,
                            delivery_province_code, delivery_province_name, delivery_line1, delivery_recipient_name,
                            delivery_phone, delivery_ward_code, delivery_ward_name, delivery_country_code,
                            origin_warehouse_id)
VALUES (md5('qa:qbs:quote')::uuid, 'QT-QA-QBS', gen_random_uuid(), 'c0000000-0000-4000-8000-000000000001', 'DRAFT',
        NOW() + INTERVAL '7 days', 1, '79', 'TP. Ho Chi Minh', '1 QA', 'Nguyen Van QA', '0900000099', '26734',
        'Phuong Ben Nghe', 'VN', md5('demo:wh:HCM')::uuid);
INSERT INTO ordering.quote_line (id, quote_id, line_no, sku, uom_conversion_id, cartons, units_per_carton, tax_class,
                                 tax_rate, batch_cartons, shipping_surcharge_per_carton)
SELECT md5('qa:qbs:line')::uuid, md5('qa:qbs:quote')::uuid, 1, sku, uom_id, 20, factor, 'STANDARD', 10, ARRAY[20], 0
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

-- A goods line of the review: price, its zone.
CREATE FUNCTION pg_temp.goods(price BIGINT, zone TEXT, extra TEXT DEFAULT '') RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$
        INSERT INTO ordering.quote_price_review_line (id, review_id, kind, line_no, sku, min_cartons, price, unit_cost,
            floor_price, suggested_price, min_markup_percent, target_markup_percent, band_layer, cost_sheet_id,
            price_zone)
        VALUES (gen_random_uuid(), %L, 'GOODS', 1, %L, 20, %s, %s, %s, %s, 10, 30, 'DEFAULT', %L, %L)%s$f$,
        md5('qa:qprl:review')::uuid, sku, price, cost, ceil(cost * 1.10)::bigint, ceil(cost * 1.30)::bigint,
        sheet_id, zone, extra)
      FROM qa_ref
$$;

\echo '--- the lines (ck_quote_price_review_line_*)'
SELECT pg_temp.expect_fail_by('L1 a zone the price does not fall in', 'ck_quote_price_review_line_zone',
    pg_temp.goods((SELECT ceil(cost * 1.10)::bigint - 1 FROM qa_ref), 'DISCRETION'));
SELECT pg_temp.expect_fail_by('L2 a goods line without its cost sheet', 'ck_quote_price_review_line_shape',
    replace(pg_temp.goods((SELECT ceil(cost * 1.10)::bigint - 1 FROM qa_ref), 'BELOW_FLOOR'),
            (SELECT quote_literal(sheet_id) FROM qa_ref), 'NULL'));
SELECT pg_temp.expect_fail_by('L3 a floor under the cost', 'ck_quote_price_review_line_figures', format($q$
    INSERT INTO ordering.quote_price_review_line (id, review_id, kind, line_no, sku, price, unit_cost, floor_price,
        price_zone)
    VALUES (gen_random_uuid(), %L, 'PLATE_FEE', 1, 'PLATE', 100, 200, 150, 'BELOW_FLOOR') $q$,
    md5('qa:qprl:review')::uuid));
SELECT pg_temp.expect_fail_by('L4 a plate fee with a pair', 'ck_quote_price_review_line_shape', format($q$
    INSERT INTO ordering.quote_price_review_line (id, review_id, kind, line_no, sku, price, unit_cost, floor_price,
        min_markup_percent, target_markup_percent, price_zone)
    VALUES (gen_random_uuid(), %L, 'PLATE_FEE', 1, 'PLATE', 100, 200, 200, 10, 30, 'BELOW_FLOOR') $q$,
    md5('qa:qprl:review')::uuid));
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
SELECT pg_temp.expect_ok('L9 a plate fee whose cost is its floor', format($q$
    INSERT INTO ordering.quote_price_review_line (id, review_id, kind, line_no, sku, price, unit_cost, floor_price,
        price_zone)
    VALUES (gen_random_uuid(), %L, 'PLATE_FEE', 1, 'PLATE', 100, 200, 200, 'BELOW_FLOOR') $q$,
    md5('qa:qprl:review')::uuid));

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
SELECT pg_temp.expect_ok('C6 approved below cost with its reason, shown to Sales',
    format($q$ UPDATE ordering.quote_price_review SET outcome = 'APPROVED', decided_at = NOW(), decided_by = %L,
                      reason = 'Thanh ly hang ton', note_to_sales = TRUE WHERE id = %L $q$,
           (SELECT manager_id FROM qa_ref), md5('qa:qprl:review')::uuid));

\echo '--- a SKU band from a review below cost (tg_sku_margin_override_from_review)'
DELETE FROM ordering.sku_margin_override WHERE cost_sheet_id = (SELECT sheet_id FROM qa_ref);
SELECT pg_temp.expect_fail_by('O1 a band from a review that was below cost', 'none of it below cost',
    format($q$
    INSERT INTO ordering.sku_margin_override (id, cost_sheet_id, min_markup_percent, target_markup_percent, reason,
        set_by, set_at, from_price_review_id, version, created_at)
    VALUES (gen_random_uuid(), %L, 5, 30, 'Thanh ly hang ton', %L, NOW(), %L, 0, NOW()) $q$,
    (SELECT sheet_id FROM qa_ref), (SELECT manager_id FROM qa_ref), md5('qa:qprl:review')::uuid));

ROLLBACK;
\echo 'PASS 99_quote_price_review_line'
