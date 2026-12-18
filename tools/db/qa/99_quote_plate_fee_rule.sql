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

-- A draft quote of DO, drawn from a QUOTED pricing request of its own (quote rework 18/12, ADR-0022) and sendable in
-- every other respect, with a plate fee of DO.
CREATE FUNCTION pg_temp.quote(label TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$
        SELECT pg_temp.costed_request(%1$L || ':req', %3$L, 20, ARRAY[20], 1000);
        SELECT pg_temp.quoted(%1$L || ':req');
        INSERT INTO ordering.quote (id, quote_number, request_id, customer_id, status, valid_until,
                                    planned_delivery_batches, delivery_province_code, delivery_province_name,
                                    delivery_line1, delivery_recipient_name, delivery_phone, delivery_ward_code,
                                    delivery_ward_name, delivery_country_code, pricing_request_id)
        VALUES (md5(%1$L)::uuid, 'QT-QA-' || left(md5(%1$L), 8), gen_random_uuid(), %2$L, 'DRAFT',
                NOW() + INTERVAL '7 days', 1, '79', 'TP. Ho Chi Minh', '1 QA', 'Nguyen Van QA', '0900000099', '26734',
                'Phuong Ben Nghe', 'VN', md5(%1$L || ':req')::uuid);
        INSERT INTO ordering.quote_line (id, quote_id, line_no, sku, uom_conversion_id, cartons, units_per_carton,
                                         tax_class, tax_rate, batch_cartons, pricing_request_line_id)
        VALUES (md5(%1$L || ':line')::uuid, md5(%1$L)::uuid, 1, %3$L, %4$L, 20, %5$s, 'STANDARD', 10, ARRAY[20],
                md5(%1$L || ':req:line')::uuid);
        INSERT INTO ordering.quote_fee_line (id, quote_id, kind, sku, amount, tax_class, tax_rate)
        VALUES (md5(%1$L || ':fee')::uuid, md5(%1$L)::uuid, 'PLATE_FEE', %3$L, 1500000, 'STANDARD', 10) $f$,
        label, customer_id, sku, uom_id, factor)
      FROM qa_ref
$$;

-- The charge of label's fee: its five columns and its one making (V20270420002810: quote_fee_line_making).
CREATE FUNCTION pg_temp.charge(label TEXT, set_label TEXT, cost BIGINT, zone TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$
        UPDATE ordering.quote_fee_line SET plate_set_id = md5(%2$L)::uuid, plate_cause = 'NEW_DESIGN',
               plate_cost = %3$s, plate_floor = %3$s, price_zone = %4$L
         WHERE id = md5(%1$L || ':fee')::uuid;
        DELETE FROM ordering.quote_fee_line_making WHERE quote_fee_line_id = md5(%1$L || ':fee')::uuid;
        INSERT INTO ordering.quote_fee_line_making (quote_fee_line_id, seq, plate_set_id, plate_cause, plate_cost)
        VALUES (md5(%1$L || ':fee')::uuid, 0, md5(%2$L)::uuid, 'NEW_DESIGN', %3$s) $f$, label, set_label, cost, zone)
$$;

-- One more making of label's fee, at seq, of set_label's set: the line's floor (and cost) raised by it.
CREATE FUNCTION pg_temp.making(label TEXT, seq INT, set_label TEXT, cost BIGINT, cause TEXT DEFAULT 'REMAKE_WORN')
    RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$
        INSERT INTO ordering.quote_fee_line_making (quote_fee_line_id, seq, plate_set_id, plate_cause, plate_cost)
        VALUES (md5(%1$L || ':fee')::uuid, %2$s, md5(%3$L)::uuid, %5$L, %4$s);
        UPDATE ordering.quote_fee_line SET plate_cost = plate_cost + %4$s, plate_floor = plate_floor + %4$s,
               amount = amount + %4$s WHERE id = md5(%1$L || ':fee')::uuid $f$, label, seq, set_label, cost, cause)
$$;

-- Proves stmt is accepted, then undoes it (a sentinel raised after it): what a refusal case starts from.
CREATE FUNCTION pg_temp.expect_ok_undone(label TEXT, stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    PERFORM pg_temp.expect_fail_by(label, 'qa-sentinel', stmt || $s$;
        SET CONSTRAINTS ALL IMMEDIATE; SET CONSTRAINTS ALL DEFERRED;
        DO $d$ BEGIN RAISE EXCEPTION 'qa-sentinel'; END $d$ $s$);
END $$;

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

\echo '--- every making a plate fee charges (V20270420002810, check_quote_plate_charges; SOAT-LUONG-B B-5)'
CREATE TEMP TABLE qa_other ON COMMIT DROP AS
SELECT s.id FROM ordering.plate_set s
 WHERE s.cost IS NOT NULL
   AND NOT EXISTS (SELECT 1 FROM ordering.plate_set_sku p WHERE p.plate_set_id = s.id AND p.sku = 'LY-GIAY-DEMO-12OZ-DO')
 ORDER BY s.id LIMIT 1;
SELECT pg_temp.expect_ok('K0 a second draft of DO, charged for the set, sendable', pg_temp.quote('qa-pf:k')
    || '; ' || pg_temp.charge('qa-pf:k', 'qa-pf:set', 1500000, 'AT_OR_ABOVE_SUGGESTED'));
SELECT pg_temp.expect_ok_undone('K1 sent as it stands', pg_temp.send('qa-pf:k'));
SELECT pg_temp.expect_fail_by('K2 a charge whose makings do not sum to its floor', 'not the sum of the makings',
    $q$ UPDATE ordering.quote_fee_line_making SET plate_cost = 1000000 WHERE quote_fee_line_id = md5('qa-pf:k:fee')::uuid;
    $q$ || pg_temp.send('qa-pf:k'));
SELECT pg_temp.expect_fail_by('K3 a charge whose first making is not the set it names', 'not the sum of the makings',
    $q$ UPDATE ordering.quote_fee_line SET plate_set_id = (SELECT id FROM qa_other) WHERE id = md5('qa-pf:k:fee')::uuid;
    $q$ || pg_temp.send('qa-pf:k'));
SELECT pg_temp.expect_fail_by('K4 a making at another cost than the set''s', 'charges a making it must not',
    $q$ UPDATE ordering.quote_fee_line SET plate_cost = 1400000, plate_floor = 1400000 WHERE id = md5('qa-pf:k:fee')::uuid;
        UPDATE ordering.quote_fee_line_making SET plate_cost = 1400000 WHERE quote_fee_line_id = md5('qa-pf:k:fee')::uuid;
    $q$ || pg_temp.send('qa-pf:k'));
SELECT pg_temp.expect_fail_by('K5 a making the company bears', 'charges a making it must not',
    $q$ ALTER TABLE ordering.plate_set DISABLE TRIGGER USER;
        ALTER TABLE ordering.plate_set DROP CONSTRAINT ck_plate_set_company_borne;
        UPDATE ordering.plate_set SET company_borne = TRUE, fee_state = 'BORNE' WHERE id = md5('qa-pf:set')::uuid;
    $q$ || pg_temp.send('qa-pf:k'));
SELECT pg_temp.expect_fail_by('K6 a kept set already made and paid for (fee state NONE)', 'charges a making it must not',
    $q$ ALTER TABLE ordering.plate_set DISABLE TRIGGER USER;
        UPDATE ordering.plate_set SET status = 'IN_USE', made_on = CURRENT_DATE, fee_state = 'NONE',
               holder_producer_id = (SELECT id FROM ordering.producer ORDER BY code LIMIT 1)
         WHERE id = md5('qa-pf:set')::uuid;
    $q$ || pg_temp.send('qa-pf:k'));
SELECT pg_temp.expect_fail_by('K6a C5: a making another order carries (fee state CARRIED), whatever that order became',
    'charges a making it must not',
    $q$ ALTER TABLE ordering.plate_set DISABLE TRIGGER USER;
        UPDATE ordering.plate_set SET fee_state = 'CARRIED',
               fee_order_id = (SELECT id FROM ordering.customer_order ORDER BY id LIMIT 1)
         WHERE id = md5('qa-pf:set')::uuid;
    $q$ || pg_temp.send('qa-pf:k'));
SELECT pg_temp.expect_ok_undone('K7 C5, SOAT-CODE-12 F1: a kept set made while its making was owed - charged, no history '
    || 'read', $q$ ALTER TABLE ordering.plate_set DISABLE TRIGGER USER;
        UPDATE ordering.plate_set SET status = 'IN_USE', made_on = CURRENT_DATE,
               holder_producer_id = (SELECT id FROM ordering.producer ORDER BY code LIMIT 1)
         WHERE id = md5('qa-pf:set')::uuid;
    $q$ || pg_temp.send('qa-pf:k'));
SELECT pg_temp.expect_fail_by('K8 a making of a set made for every run, retired', 'charges a making it must not',
    $q$ ALTER TABLE ordering.plate_set DISABLE TRIGGER USER;
        UPDATE ordering.plate_set SET plate_reuse = 'PER_RUN', cause = 'PER_RUN', status = 'RETIRED', fee_state = 'NONE',
               retired_kind = 'REPLACED', retired_at = NOW() WHERE id = md5('qa-pf:set')::uuid;
        UPDATE ordering.quote_fee_line SET plate_cause = 'PER_RUN' WHERE id = md5('qa-pf:k:fee')::uuid;
        UPDATE ordering.quote_fee_line_making SET plate_cause = 'PER_RUN'
         WHERE quote_fee_line_id = md5('qa-pf:k:fee')::uuid;
    $q$ || pg_temp.send('qa-pf:k'));
SELECT pg_temp.expect_fail_by('K9 a making of a set the SKU does not print', 'charges a making it must not',
    $q$ INSERT INTO ordering.quote_fee_line_making (quote_fee_line_id, seq, plate_set_id, plate_cause, plate_cost)
        SELECT md5('qa-pf:k:fee')::uuid, 1, s.id, 'NEW_DESIGN', s.cost FROM ordering.plate_set s
         WHERE s.id = (SELECT id FROM qa_other) AND s.cost IS NOT NULL;
        UPDATE ordering.quote_fee_line f SET plate_cost = f.plate_cost + m.plate_cost,
               plate_floor = f.plate_floor + m.plate_cost, amount = f.amount + m.plate_cost
          FROM ordering.quote_fee_line_making m
         WHERE f.id = md5('qa-pf:k:fee')::uuid AND m.quote_fee_line_id = f.id AND m.seq = 1;
    $q$ || pg_temp.send('qa-pf:k'));
SELECT pg_temp.expect_fail_by('K10 a making charged on a quote no longer a draft', 'tg_quote_fee_line_making_frozen',
    $q$ DELETE FROM ordering.quote_fee_line_making WHERE quote_fee_line_id = md5('qa-pf:q:fee')::uuid $q$);
SELECT pg_temp.expect_fail_by('K11 a making of a fee that is not a plate fee', 'tg_quote_fee_line_making_frozen',
    $q$ UPDATE ordering.quote_fee_line SET kind = 'SHIPPING_FEE', sku = NULL, amount = 100000, plate_set_id = NULL,
               plate_cause = NULL, plate_cost = NULL, plate_floor = NULL, price_zone = NULL
         WHERE id = md5('qa-pf:k:fee')::uuid;
        INSERT INTO ordering.quote_fee_line_making (quote_fee_line_id, seq, plate_set_id, plate_cause, plate_cost)
        VALUES (md5('qa-pf:k:fee')::uuid, 5, md5('qa-pf:set')::uuid, 'NEW_DESIGN', 1) $q$);
SELECT pg_temp.expect_fail_by('K12 a making at no cost', 'ck_quote_fee_line_making',
    $q$ UPDATE ordering.quote_fee_line_making SET plate_cost = 0 WHERE quote_fee_line_id = md5('qa-pf:k:fee')::uuid $q$);
SELECT pg_temp.expect_fail_by('K13 a set charged twice on one line', 'uk_quote_fee_line_making_set',
    pg_temp.making('qa-pf:k', 1, 'qa-pf:set', 1500000));
SELECT pg_temp.expect_fail_by('K14 a fee marked prefilled with no amount', 'ck_quote_fee_line_prefilled',
    $q$ UPDATE ordering.quote_fee_line SET amount = NULL, amount_prefilled = TRUE, plate_set_id = NULL,
               plate_cause = NULL, plate_cost = NULL, plate_floor = NULL, price_zone = NULL
         WHERE id = md5('qa-pf:k:fee')::uuid $q$);

SELECT pg_temp.expect_true('K15 SOAT-CODE-12 F10: no charged plate fee is left unreadable - every charge names its '
    || 'makings, none at 0', NOT EXISTS (SELECT 1 FROM ordering.quote_fee_line f
     WHERE f.plate_set_id IS NOT NULL AND f.quote_id NOT IN (md5('qa-pf:q')::uuid, md5('qa-pf:k')::uuid)
       AND (f.plate_cost = 0
            OR NOT EXISTS (SELECT 1 FROM ordering.quote_fee_line_making m WHERE m.quote_fee_line_id = f.id))));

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
    UPDATE ordering.plate_set SET fee_order_id = %1$L, fee_state = 'CARRIED' WHERE id = md5('qa-pf:set')::uuid;
    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, note, changed_by, changed_at)
    VALUES (gen_random_uuid(), md5('qa-pf:set')::uuid, 'FEE_RECORDED', 'QA', %2$L, NOW());
    %3$s $q$, (SELECT order_id FROM qa_ref), (SELECT user_id FROM qa_ref), pg_temp.convert('qa-pf:q')));
SELECT pg_temp.expect_true('R3 the set names the order, carried', (SELECT fee_order_id = (SELECT order_id FROM qa_ref)
    AND fee_state = 'CARRIED' FROM ordering.plate_set WHERE id = md5('qa-pf:set')::uuid));

\echo '--- the making carried: another quote may not charge it again'
SELECT pg_temp.expect_fail_by('O1 another quote charging a making an order carries', 'tg_quote_plate_fee_once',
    pg_temp.quote('qa-pf:q2') || '; ' || pg_temp.charge('qa-pf:q2', 'qa-pf:set', 1500000, 'AT_OR_ABOVE_SUGGESTED')
        || '; ' || pg_temp.send('qa-pf:q2'));

ROLLBACK;
\echo 'PASS 99_quote_plate_fee_rule'
