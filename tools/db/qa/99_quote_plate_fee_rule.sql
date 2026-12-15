-- =============================================================================
-- Adversarial checks + happy paths: the plate fee charged once per making (B2.5, V20270420002100; KE-HOACH 3.11.5,
-- 3.11.6, THIET-KE-DU-LIEU c.13, BR-Q24):
--   - the charge on a fee line is all five columns or none, only on a priced PLATE_FEE, its floor its cost, its zone
--     the one its amount falls in (ck_quote_fee_line_plate);
--   - a quote becomes SENT only with a charge on every plate fee of its own SKUs, for a set printing the SKU whose
--     making no other order carries, and below the floor only with an approved review (tg_quote_send_ready,
--     tg_quote_plate_fee_once);
--   - once not a draft, the charge and a charged fee's amount are kept as sent (tg_quote_fee_line_plate_frozen);
--   - the order a quote becomes carries the making it charges (tg_quote_plate_fee_recorded, deferred).
-- Uses the demo customer's SKUs DO and XANH. Each refusal names the rule. Rolled back at the end.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;
ALTER TABLE ordering.quote ALTER COLUMN legacy_no_project SET DEFAULT true;

CREATE FUNCTION pg_temp.expect_fail_by(label TEXT, rule TEXT, stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
DECLARE
    constraint_name TEXT;
BEGIN
    BEGIN
        EXECUTE stmt;
        SET CONSTRAINTS ALL IMMEDIATE;
        SET CONSTRAINTS ALL DEFERRED;
    EXCEPTION WHEN OTHERS THEN
        GET STACKED DIAGNOSTICS constraint_name = CONSTRAINT_NAME;
        IF SQLERRM NOT LIKE '%' || rule || '%' AND coalesce(constraint_name, '') <> rule THEN
            RAISE EXCEPTION 'FAIL  %: refused, but not by %: % [%]', label, rule, SQLERRM, constraint_name;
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
SELECT c.sku, c.customer_id, u.id AS uom_id, u.factor, c.design_snapshot_id AS snap,
       (SELECT id FROM identity.app_user ORDER BY created_at, id LIMIT 1) AS user_id,
       md5('qa-pf:order')::uuid AS order_id
  FROM product.customer_skus c
  JOIN LATERAL (SELECT u.id, u.factor FROM inventory.uom_conversions u
                 WHERE u.variant_id = c.variant_id AND u.active ORDER BY u.factor DESC, u.id LIMIT 1) u ON true
 WHERE c.sku = 'LY-GIAY-DEMO-12OZ-DO';

SELECT pg_temp.expect_true('PF0 the demo SKU DO with a unit and a user',
    (SELECT count(*) = 1 AND bool_and(user_id IS NOT NULL) FROM qa_ref));

-- The order the quote becomes: an order of DO's customer no quote became yet.
INSERT INTO ordering.customer_order (id, order_number, customer_id, request_id, status, total_amount, currency, placed_at,
                                     created_at, shipping_recipient_name, shipping_phone, shipping_line1,
                                     shipping_ward_code, shipping_province_code, shipping_country_code)
SELECT order_id, 'SO-QA-PF', customer_id, gen_random_uuid(), 'DRAFT', 1, 'VND', NOW(), NOW(), 'Ms Lan', '0900000001',
       '1 Le Loi', 'W1', 'P1', 'VN'
  FROM qa_ref;

-- A kept set of DO not made yet, of 1,500,000 (a second set of DO alive beside the one it has: one NOT_MADE per SKU).
INSERT INTO ordering.plate_set (id, method_code, plate_reuse, plate_count, cost, cause, company_borne,
                                origin_snapshot_id, status, entered_by, entered_at)
SELECT md5('qa-pf:set')::uuid, 'FLEXO', 'REUSABLE', 2, 1500000, 'NEW_DESIGN', FALSE, snap, 'NOT_MADE', user_id, NOW()
  FROM qa_ref;
INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku)
SELECT md5('qa-pf:set')::uuid, c.id, c.sku FROM product.customer_skus c WHERE c.sku = 'LY-GIAY-DEMO-12OZ-DO';
INSERT INTO ordering.plate_set_change (id, plate_set_id, action, cost_after, changed_by, changed_at)
SELECT gen_random_uuid(), md5('qa-pf:set')::uuid, 'CREATED', 1500000, user_id, NOW() FROM qa_ref;

-- A draft quote of DO, sendable in every other respect, with a plate fee of DO.
CREATE FUNCTION pg_temp.quote(label TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$
        INSERT INTO ordering.quote (id, quote_number, request_id, customer_id, status, valid_until,
                                    planned_delivery_batches, delivery_province_code, delivery_province_name,
                                    delivery_line1, delivery_recipient_name, delivery_phone, delivery_ward_code,
                                    delivery_ward_name, delivery_country_code, origin_warehouse_id)
        VALUES (md5(%1$L)::uuid, 'QT-QA-' || left(md5(%1$L), 8), gen_random_uuid(), %2$L, 'DRAFT',
                NOW() + INTERVAL '7 days', 1, '79', 'TP. Ho Chi Minh', '1 QA', 'Nguyen Van QA', '0900000099', '26734',
                'Phuong Ben Nghe', 'VN', md5('demo:wh:HCM')::uuid);
        INSERT INTO ordering.quote_line (id, quote_id, line_no, sku, uom_conversion_id, cartons, units_per_carton,
                                         tax_class, tax_rate, batch_cartons, shipping_surcharge_per_carton)
        VALUES (md5(%1$L || ':line')::uuid, md5(%1$L)::uuid, 1, %3$L, %4$L, 20, %5$s, 'STANDARD', 10, ARRAY[20], 0);
        INSERT INTO ordering.quote_fee_line (id, quote_id, kind, sku, amount, tax_class, tax_rate)
        VALUES (md5(%1$L || ':fee')::uuid, md5(%1$L)::uuid, 'PLATE_FEE', %3$L, 1500000, 'STANDARD', 10) $f$,
        label, customer_id, sku, uom_id, factor)
      FROM qa_ref
$$;

CREATE FUNCTION pg_temp.charge(label TEXT, set_label TEXT, cost BIGINT, zone TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$
        UPDATE ordering.quote_fee_line SET plate_set_id = md5(%2$L)::uuid, plate_cause = 'NEW_DESIGN',
               plate_cost = %3$s, plate_floor = %3$s, price_zone = %4$L
         WHERE id = md5(%1$L || ':fee')::uuid $f$, label, set_label, cost, zone)
$$;

CREATE FUNCTION pg_temp.send(label TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$
        UPDATE ordering.quote SET status = 'SENT', sent_at = NOW(), sent_by = %2$L WHERE id = md5(%1$L)::uuid $f$,
        label, user_id)
      FROM qa_ref
$$;

SELECT pg_temp.expect_ok('PF1 a draft with a plate fee of DO', pg_temp.quote('qa-pf:q'));

\echo '--- the charge (ck_quote_fee_line_plate)'
SELECT pg_temp.expect_fail_by('C1 a charge half written', 'ck_quote_fee_line_plate', $q$
    UPDATE ordering.quote_fee_line SET plate_set_id = md5('qa-pf:set')::uuid WHERE id = md5('qa-pf:q:fee')::uuid $q$);
SELECT pg_temp.expect_fail_by('C2 a floor that is not the cost', 'ck_quote_fee_line_plate',
    replace(pg_temp.charge('qa-pf:q', 'qa-pf:set', 1500000, 'AT_OR_ABOVE_SUGGESTED'), 'plate_floor = 1500000',
            'plate_floor = 1400000'));
SELECT pg_temp.expect_fail_by('C3 a zone the amount does not fall in', 'ck_quote_fee_line_plate',
    pg_temp.charge('qa-pf:q', 'qa-pf:set', 1500000, 'BELOW_FLOOR'));
SELECT pg_temp.expect_fail_by('C4 a cause plates are never made for', 'ck_quote_fee_line_plate',
    replace(pg_temp.charge('qa-pf:q', 'qa-pf:set', 1500000, 'AT_OR_ABOVE_SUGGESTED'), '''NEW_DESIGN''', '''GIFT'''));
SELECT pg_temp.expect_fail_by('C5 a charge on an unpriced fee', 'ck_quote_fee_line_plate',
    pg_temp.charge('qa-pf:q', 'qa-pf:set', 1500000, 'AT_OR_ABOVE_SUGGESTED')
        || $q$; UPDATE ordering.quote_fee_line SET amount = NULL WHERE id = md5('qa-pf:q:fee')::uuid $q$);
SELECT pg_temp.expect_fail_by('C6 a charge for a set that does not exist', 'fk_quote_fee_line_plate_set',
    pg_temp.charge('qa-pf:q', 'qa-pf:nothing', 1500000, 'AT_OR_ABOVE_SUGGESTED'));

\echo '--- sent only with its charge, for a making nobody else carries (tg_quote_send_ready)'
SELECT pg_temp.expect_fail_by('S1 sent with a plate fee charged for no set', 'names no plate set',
    pg_temp.send('qa-pf:q'));
SELECT pg_temp.expect_fail_by('S2 charged for a set that does not print the SKU', 'tg_quote_plate_fee_once',
    format($q$
        INSERT INTO ordering.plate_set (id, method_code, plate_reuse, plate_count, cost, cause, company_borne,
                                        origin_snapshot_id, status, entered_by, entered_at)
        SELECT md5('qa-pf:xanh')::uuid, 'FLEXO', 'REUSABLE', 2, 1500000, 'NEW_DESIGN', FALSE, c.design_snapshot_id,
               'NOT_MADE', %1$L, NOW() FROM product.customer_skus c WHERE c.sku = 'LY-GIAY-DEMO-12OZ-XANH';
        INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku)
        SELECT md5('qa-pf:xanh')::uuid, c.id, c.sku FROM product.customer_skus c WHERE c.sku = 'LY-GIAY-DEMO-12OZ-XANH';
        INSERT INTO ordering.plate_set_change (id, plate_set_id, action, cost_after, changed_by, changed_at)
        VALUES (gen_random_uuid(), md5('qa-pf:xanh')::uuid, 'CREATED', 1500000, %1$L, NOW());
        %2$s; %3$s $q$, (SELECT user_id FROM qa_ref),
        pg_temp.charge('qa-pf:q', 'qa-pf:xanh', 1500000, 'AT_OR_ABOVE_SUGGESTED'), pg_temp.send('qa-pf:q')));
SELECT pg_temp.expect_fail_by('S3 waived below the floor with no approved review', 'no approved price review',
    replace(pg_temp.charge('qa-pf:q', 'qa-pf:set', 1500000, 'BELOW_FLOOR'), 'SET plate_set_id', 'SET amount = 0, plate_set_id')
        || '; ' || pg_temp.send('qa-pf:q'));
SELECT pg_temp.expect_ok('S4 charged at its floor for a making nobody carries: sent',
    replace(pg_temp.charge('qa-pf:q', 'qa-pf:set', 1500000, 'AT_OR_ABOVE_SUGGESTED'), 'SET plate_set_id',
            'SET amount = 1500000, plate_set_id') || '; ' || pg_temp.send('qa-pf:q'));

\echo '--- kept as sent (tg_quote_fee_line_plate_frozen)'
SELECT pg_temp.expect_fail_by('F1 a charged fee repriced once sent', 'tg_quote_fee_line_plate_frozen', $q$
    UPDATE ordering.quote_fee_line SET amount = 2000000 WHERE id = md5('qa-pf:q:fee')::uuid $q$);
SELECT pg_temp.expect_fail_by('F2 a charge cleared once sent', 'tg_quote_fee_line_plate_frozen', $q$
    UPDATE ordering.quote_fee_line SET plate_set_id = NULL, plate_cause = NULL, plate_cost = NULL, plate_floor = NULL,
           price_zone = NULL WHERE id = md5('qa-pf:q:fee')::uuid $q$);
SELECT pg_temp.expect_fail_by('F3 a charged fee deleted once sent', 'tg_quote_fee_line_plate_frozen', $q$
    DELETE FROM ordering.quote_fee_line WHERE id = md5('qa-pf:q:fee')::uuid $q$);

\echo '--- the order carries the making (tg_quote_plate_fee_recorded)'
CREATE FUNCTION pg_temp.convert(label TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$
        UPDATE ordering.quote SET status = 'CONVERTED', converted_order_id = %2$L, converted_at = NOW(),
               responded_at = NOW(), responded_by = %3$L WHERE id = md5(%1$L)::uuid $f$, label, order_id, user_id)
      FROM qa_ref
$$;
SELECT pg_temp.expect_fail_by('R1 converted, its order carrying no plate fee', 'tg_quote_plate_fee_recorded',
    pg_temp.convert('qa-pf:q'));
SELECT pg_temp.expect_ok('R2 converted, its order carrying the making', format($q$
    UPDATE ordering.plate_set SET fee_order_id = %1$L WHERE id = md5('qa-pf:set')::uuid;
    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, note, changed_by, changed_at)
    VALUES (gen_random_uuid(), md5('qa-pf:set')::uuid, 'FEE_RECORDED', 'QA', %2$L, NOW());
    %3$s $q$, (SELECT order_id FROM qa_ref), (SELECT user_id FROM qa_ref), pg_temp.convert('qa-pf:q')));
SELECT pg_temp.expect_true('R3 the set names the order', (SELECT fee_order_id = (SELECT order_id FROM qa_ref)
    FROM ordering.plate_set WHERE id = md5('qa-pf:set')::uuid));

\echo '--- the making carried: another quote may not charge it again'
SELECT pg_temp.expect_fail_by('O1 another quote charging a making an order carries', 'tg_quote_plate_fee_once',
    pg_temp.quote('qa-pf:q2') || '; ' || pg_temp.charge('qa-pf:q2', 'qa-pf:set', 1500000, 'AT_OR_ABOVE_SUGGESTED')
        || '; ' || pg_temp.send('qa-pf:q2'));

ROLLBACK;
\echo 'PASS 99_quote_plate_fee_rule'
