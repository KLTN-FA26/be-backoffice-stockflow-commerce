-- =============================================================================
-- Adversarial checks: the carton check by printing (V20270222000100; XUAT3-KT, kltn-docs 08 §4 as changed on 04/12/2026).
-- A carton records which version of its label was printed, when and by whom, all or none, never beyond the label's own
-- version (ck_package_label_printed); a check session's set of labels is printed as one set whose prints are history
-- (fulfillment.pack_print_set: a count above zero, a printer who exists, never changed, never deleted); a carton may go
-- straight from TO_CHECK to LABELED, which is how "Da kiem thung" checks it now. Needs the demo seed, whose blue cups are
-- whole cartons of 1,000 on HCM-A01-2-B (V20261206000100). Rolled back at the end.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;
CREATE FUNCTION pg_temp.expect_fail(label TEXT, stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    BEGIN
        EXECUTE stmt;
        -- Deferred constraints and constraint triggers fire here, still inside the sub-transaction.
        SET CONSTRAINTS ALL IMMEDIATE;
        SET CONSTRAINTS ALL DEFERRED;
    EXCEPTION WHEN OTHERS THEN
        RAISE NOTICE 'ok    %  [%]', label, left(SQLERRM, 110);
        RETURN;
    END;
    RAISE EXCEPTION 'FAIL  %: the database accepted it', label;
END $$;

-- The same, and it is the named rule that refuses it: a statement that breaks something else proves nothing.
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

-- ---------------------------------------------------------------------------------------------
-- Fixtures: one order, its task and check session, and one picked carton named by its LPN, held whole for the order.
-- ---------------------------------------------------------------------------------------------
INSERT INTO ordering.customer_order (id, order_number, customer_id, request_id, status, total_amount, currency, placed_at, created_at,
                                     shipping_recipient_name, shipping_phone, shipping_line1, shipping_ward_code,
                                     shipping_province_code, shipping_country_code)
VALUES (md5('qa99ps:order')::uuid, 'SO-QA-99PS', 'c0000000-0000-4000-8000-000000000001', gen_random_uuid(),
        'PENDING_PAYMENT', 1, 'VND', NOW(), NOW(), 'Ms Lan', '0900000001', '1 Le Loi', 'W1', 'P1', 'VN');
INSERT INTO ordering.order_line (id, order_id, sku, quantity, unit_price, currency)
VALUES (md5('qa99ps:ol')::uuid, md5('qa99ps:order')::uuid, 'LY-GIAY-DEMO-12OZ-XANH', 2000, 1, 'VND');
INSERT INTO fulfillment.pick (id, order_id, order_number, warehouse_id, status, picked_at, created_at)
VALUES (md5('qa99ps:pick')::uuid, md5('qa99ps:order')::uuid, 'SO-QA-99PS', md5('demo:wh:HCM')::uuid, 'PICKED', NOW(), NOW());
INSERT INTO fulfillment.pack (id, pick_id, status, started_at, started_by, created_at)
VALUES (md5('qa99ps:pack')::uuid, md5('qa99ps:pick')::uuid, 'IN_PROGRESS', NOW(), md5('demo:user:editor')::uuid, NOW());

CREATE TEMP TABLE qa99ps_carton AS
SELECT row_number() OVER (ORDER BY p.lpn) AS n, p.id AS package_id, p.lpn, p.nominal_qty AS units
  FROM inventory.stock_package p JOIN inventory.inventory_items i ON i.id = p.inventory_item_id
 WHERE i.sku = 'LY-GIAY-DEMO-12OZ-XANH' AND p.location_code = 'HCM-A01-2-B' AND p.stock_status = 'AVAILABLE'
   AND NOT EXISTS (SELECT 1 FROM inventory.stock_reservation a WHERE a.stock_package_id = p.id AND a.status = 'HELD')
 ORDER BY p.lpn LIMIT 2;
INSERT INTO inventory.stock_reservation (id, stock_package_id, order_id, root_request_id, request_id, cartons, units_per_carton, reserved_at, status)
SELECT md5('qa99ps:res:' || n)::uuid, package_id, md5('qa99ps:order')::uuid, gen_random_uuid(), gen_random_uuid(), 1, units, NOW(), 'HELD'
  FROM qa99ps_carton;
INSERT INTO fulfillment.pick_line (id, pick_id, order_line_id, reservation_id, sku, location_code, sequence_no, allocated_qty,
                                   picked_qty, status, lpn, whole_carton, picked_by, picked_at, consumed_at)
SELECT md5('qa99ps:pl:' || n)::uuid, md5('qa99ps:pick')::uuid, md5('qa99ps:ol')::uuid, md5('qa99ps:res:' || n)::uuid,
       'LY-GIAY-DEMO-12OZ-XANH', 'HCM-A01-2-B', n, units, units, 'PICKED', lpn, TRUE, md5('demo:user:editor')::uuid, NOW(), NOW()
  FROM qa99ps_carton;
INSERT INTO fulfillment.package (id, pack_id, package_no, label_code, status, pick_line_id, lpn)
SELECT md5('qa99ps:pkg:' || c.n)::uuid, md5('qa99ps:pack')::uuid, c.n, 'SO-QA-99PS-C' || c.n, 'TO_CHECK',
       md5('qa99ps:pl:' || c.n)::uuid, c.lpn
  FROM qa99ps_carton c;

-- A label issued when the session started: version 1 with the carton spec's measures, status unchanged.
UPDATE fulfillment.package SET label_version = 1, labeled_at = NOW(), labeled_by = md5('demo:user:editor')::uuid,
       weight_kg = 8.6, length_cm = 60, width_cm = 40, height_cm = 50, dim_weight_kg = 24
 WHERE id = md5('qa99ps:pkg:1')::uuid;

\echo '--- what the carton records of its printed label (ck_package_label_printed)'
SELECT pg_temp.expect_true('P0 a label issued and never printed has no print mark', EXISTS (SELECT 1 FROM fulfillment.package
    WHERE id = md5('qa99ps:pkg:1')::uuid AND label_printed_version IS NULL AND label_printed_at IS NULL AND label_printed_by IS NULL));
SELECT pg_temp.expect_fail_by('P1 a printed version without when and who', 'ck_package_label_printed', $q$
    UPDATE fulfillment.package SET label_printed_version = 1 WHERE id = md5('qa99ps:pkg:1')::uuid $q$);
SELECT pg_temp.expect_fail_by('P2 a print time without a version', 'ck_package_label_printed', $q$
    UPDATE fulfillment.package SET label_printed_at = NOW(), label_printed_by = md5('demo:user:editor')::uuid
     WHERE id = md5('qa99ps:pkg:1')::uuid $q$);
SELECT pg_temp.expect_fail_by('P3 a printer without a version', 'ck_package_label_printed', $q$
    UPDATE fulfillment.package SET label_printed_by = md5('demo:user:editor')::uuid WHERE id = md5('qa99ps:pkg:1')::uuid $q$);
SELECT pg_temp.expect_fail_by('P4 a version beyond the label''s own (never issued, so never printed)', 'ck_package_label_printed', $q$
    UPDATE fulfillment.package SET label_printed_version = 2, label_printed_at = NOW(),
           label_printed_by = md5('demo:user:editor')::uuid WHERE id = md5('qa99ps:pkg:1')::uuid $q$);
SELECT pg_temp.expect_fail_by('P5 version 0 is no version', 'ck_package_label_printed', $q$
    UPDATE fulfillment.package SET label_printed_version = 0, label_printed_at = NOW(),
           label_printed_by = md5('demo:user:editor')::uuid WHERE id = md5('qa99ps:pkg:1')::uuid $q$);
SELECT pg_temp.expect_fail_by('P6 a printed label of a carton that has none', 'ck_package_label_printed', $q$
    UPDATE fulfillment.package SET label_printed_version = 1, label_printed_at = NOW(),
           label_printed_by = md5('demo:user:editor')::uuid WHERE id = md5('qa99ps:pkg:2')::uuid $q$);
SELECT pg_temp.expect_fail('P7 a printer who is nobody', $q$
    UPDATE fulfillment.package SET label_printed_version = 1, label_printed_at = NOW(), label_printed_by = gen_random_uuid()
     WHERE id = md5('qa99ps:pkg:1')::uuid $q$);
SELECT pg_temp.expect_ok('P8 the version issued, printed, by someone and when', $q$
    UPDATE fulfillment.package SET label_printed_version = 1, label_printed_at = NOW(),
           label_printed_by = md5('demo:user:editor')::uuid WHERE id = md5('qa99ps:pkg:1')::uuid $q$);
SELECT pg_temp.expect_ok('P9 printed again: the same version, a later time', $q$
    UPDATE fulfillment.package SET label_printed_at = NOW() + interval '1 minute' WHERE id = md5('qa99ps:pkg:1')::uuid $q$);
SELECT pg_temp.expect_ok('P10 a reprint raises the label past what was printed: the carton needs its label printed again', $q$
    UPDATE fulfillment.package SET label_version = 2 WHERE id = md5('qa99ps:pkg:1')::uuid $q$);
SELECT pg_temp.expect_true('P11 ... and the print mark still says version 1', EXISTS (SELECT 1 FROM fulfillment.package
    WHERE id = md5('qa99ps:pkg:1')::uuid AND label_printed_version = 1 AND label_version = 2));

\echo '--- a carton is checked by completing, with no scan: TO_CHECK goes straight to LABELED (V20270207000100)'
SELECT pg_temp.expect_ok('C1 TO_CHECK -> LABELED, checked_at / checked_by set by the completion', $q$
    UPDATE fulfillment.package SET status = 'LABELED', checked_at = NOW(), checked_by = md5('demo:user:editor')::uuid,
           label_printed_version = 2, label_printed_at = NOW(), label_printed_by = md5('demo:user:editor')::uuid
     WHERE id = md5('qa99ps:pkg:1')::uuid $q$);
SELECT pg_temp.expect_fail_by('C2 ... but never LABELED without checked_at (ck_package_checked)', 'ck_package_checked', $q$
    UPDATE fulfillment.package SET status = 'LABELED', label_version = 1, labeled_at = NOW(),
           labeled_by = md5('demo:user:editor')::uuid, weight_kg = 8.6, length_cm = 60, width_cm = 40, height_cm = 50,
           dim_weight_kg = 24 WHERE id = md5('qa99ps:pkg:2')::uuid $q$);

\echo '--- the prints of a session''s set are history (fulfillment.pack_print_set)'
SELECT pg_temp.expect_ok('S1 the set printed: who, when, how many labels', $q$
    INSERT INTO fulfillment.pack_print_set (id, pack_id, printed_at, printed_by, carton_count)
    VALUES (md5('qa99ps:set:1')::uuid, md5('qa99ps:pack')::uuid, NOW(), md5('demo:user:editor')::uuid, 2) $q$);
SELECT pg_temp.expect_ok('S2 printed again is another row, not a change of the first', $q$
    INSERT INTO fulfillment.pack_print_set (id, pack_id, printed_at, printed_by, carton_count)
    VALUES (md5('qa99ps:set:2')::uuid, md5('qa99ps:pack')::uuid, NOW() + interval '1 minute', md5('demo:user:editor')::uuid, 3) $q$);
SELECT pg_temp.expect_fail_by('S3 a set of no label', 'ck_pack_print_set_count', $q$
    INSERT INTO fulfillment.pack_print_set (id, pack_id, printed_at, printed_by, carton_count)
    VALUES (gen_random_uuid(), md5('qa99ps:pack')::uuid, NOW(), md5('demo:user:editor')::uuid, 0) $q$);
SELECT pg_temp.expect_fail_by('S4 a set of a session that is not there', 'fk_pack_print_set_pack', $q$
    INSERT INTO fulfillment.pack_print_set (id, pack_id, printed_at, printed_by, carton_count)
    VALUES (gen_random_uuid(), gen_random_uuid(), NOW(), md5('demo:user:editor')::uuid, 1) $q$);
SELECT pg_temp.expect_fail_by('S5 printed by nobody', 'fk_pack_print_set_printed_by', $q$
    INSERT INTO fulfillment.pack_print_set (id, pack_id, printed_at, printed_by, carton_count)
    VALUES (gen_random_uuid(), md5('qa99ps:pack')::uuid, NOW(), gen_random_uuid(), 1) $q$);
SELECT pg_temp.expect_fail_by('S6 printed by no one at all', 'printed_by', $q$
    INSERT INTO fulfillment.pack_print_set (id, pack_id, printed_at, printed_by, carton_count)
    VALUES (gen_random_uuid(), md5('qa99ps:pack')::uuid, NOW(), NULL, 1) $q$);
SELECT pg_temp.expect_fail_by('S7 a print is never changed', 'append-only', $q$
    UPDATE fulfillment.pack_print_set SET carton_count = 9 WHERE id = md5('qa99ps:set:1')::uuid $q$);
SELECT pg_temp.expect_fail_by('S8 ... nor deleted', 'append-only', $q$
    DELETE FROM fulfillment.pack_print_set WHERE id = md5('qa99ps:set:1')::uuid $q$);
SELECT pg_temp.expect_fail_by('S9 ... nor is its session deleted from under it', 'violates foreign key constraint', $q$
    DELETE FROM fulfillment.pack WHERE id = md5('qa99ps:pack')::uuid $q$);
SELECT pg_temp.expect_true('S10 the latest print of the session is the second', (SELECT carton_count FROM fulfillment.pack_print_set
    WHERE pack_id = md5('qa99ps:pack')::uuid ORDER BY printed_at DESC, id DESC LIMIT 1) = 3);

\echo '--- the shape the migration leaves'
SELECT pg_temp.expect_true('X1 the three print columns exist on package', (SELECT count(*) FROM information_schema.columns
    WHERE table_schema = 'fulfillment' AND table_name = 'package'
      AND column_name IN ('label_printed_version', 'label_printed_at', 'label_printed_by')) = 3);
SELECT pg_temp.expect_true('X2 every carton whose label was printed has a version within its label''s own', NOT EXISTS (
    SELECT 1 FROM fulfillment.package WHERE label_printed_version IS NOT NULL AND label_printed_version > label_version));

ROLLBACK;
