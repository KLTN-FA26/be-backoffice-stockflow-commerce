-- =============================================================================
-- Adversarial checks of the plate sets (quote rework 2026-12-15, B2.0; V20270420000700, V20270420000800):
--   - every demo SKU has a set, and every production order line names a set of its own SKU (SOAT-THIET-KE #3: the
--     rule is Java's, checked here on the demo seed);
--   - a set is born NOT_MADE (IN_USE only made for every run, or backfilled), with a SKU, no fee order, no extension,
--     somebody's entry, a cost above 0, the cause, origin and base its kind asks;
--   - its SKUs are codes of one customer's SKUs; a retired set takes none; the SKUs and the history are append-only;
--   - per SKU one live set per keeper, one NOT_MADE, one live PER_RUN;
--   - the status moves only forward; what a set is never changes; the cost only while NOT_MADE or PER_RUN; the keeper
--     only when made or moved in use; an extension only on a kept set in use; each such change with its history row;
--   - a production order line prints with a live set of its SKU, chosen until the order goes into production, which
--     waits for every set to be made;
--   - the methods' plate reuse and limits; the single setting;
--   - SOAT-CODE-2 (V20270420001500): a remake builds on a set retired for its cause, once; a set is retired with its
--     SKUs only when they all ended and no order needs it; a production order is sent and started only with plates
--     that exist.
-- Each rule is attacked by the statement that breaks only it (expect_fail names the constraint or trigger, matched in
-- the message or the error's constraint name). Uses the demo customer's two SKUs (DO, XANH), another customer's SKU
-- and the two demo warehouses. Rolled back.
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
SELECT (SELECT id FROM identity.app_user ORDER BY created_at, id LIMIT 1) AS user_id,
       (SELECT id FROM product.customer_skus WHERE sku = 'LY-GIAY-DEMO-12OZ-DO') AS do_id,
       (SELECT design_snapshot_id FROM product.customer_skus WHERE sku = 'LY-GIAY-DEMO-12OZ-DO') AS do_snap,
       (SELECT id FROM product.customer_skus WHERE sku = 'LY-GIAY-DEMO-12OZ-XANH') AS xanh_id,
       (SELECT id FROM product.customer_skus
         WHERE customer_id <> (SELECT customer_id FROM product.customer_skus WHERE sku = 'LY-GIAY-DEMO-12OZ-DO')
         ORDER BY sku LIMIT 1) AS other_id,
       (SELECT id FROM warehouse.warehouse ORDER BY prefix LIMIT 1) AS warehouse_a,
       (SELECT id FROM warehouse.warehouse ORDER BY prefix DESC LIMIT 1) AS warehouse_b;

-- A kept set of DO, not made: what each case below starts from (the set ids are md5 of a label).
CREATE FUNCTION pg_temp.kept(label TEXT, sku_label TEXT DEFAULT 'LY-GIAY-DEMO-12OZ-DO', extra_cols TEXT DEFAULT '',
                             extra_values TEXT DEFAULT '') RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$
        INSERT INTO ordering.plate_set (id, method_code, plate_reuse, plate_count, cost, cause, company_borne,
                                        origin_snapshot_id, status, entered_by, entered_at%s)
        SELECT md5(%L)::uuid, 'FLEXO', 'REUSABLE', 2, 1500000, 'NEW_DESIGN', FALSE, c.design_snapshot_id, 'NOT_MADE',
               (SELECT user_id FROM qa_ref), NOW()%s
          FROM product.customer_skus c WHERE c.sku = %L;
        INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku)
        SELECT md5(%L)::uuid, c.id, c.sku FROM product.customer_skus c WHERE c.sku = %L $f$,
        extra_cols, label, extra_values, sku_label, label, sku_label)
$$;

-- ---- the demo seed ----------------------------------------------------------------------------------------------------

SELECT pg_temp.expect_true('P0 every demo SKU has a plate set (an OBSOLETE one a retired set)',
    NOT EXISTS (SELECT 1 FROM product.customer_skus c
                 WHERE NOT EXISTS (SELECT 1 FROM ordering.plate_set_sku p JOIN ordering.plate_set s
                                     ON s.id = p.plate_set_id
                                    WHERE p.customer_sku_id = c.id
                                      AND (s.status <> 'RETIRED' OR c.status = 'OBSOLETE'))));
SELECT pg_temp.expect_true('P0b every production order line names a set of its own SKU',
    NOT EXISTS (SELECT 1 FROM ordering.production_order_line l
                 WHERE NOT EXISTS (SELECT 1 FROM ordering.plate_set_sku p
                                    WHERE p.plate_set_id = l.plate_set_id AND p.sku = l.sku)));
SELECT pg_temp.expect_true('P0c every set has its CREATED history row',
    NOT EXISTS (SELECT 1 FROM ordering.plate_set s
                 WHERE NOT EXISTS (SELECT 1 FROM ordering.plate_set_change c
                                    WHERE c.plate_set_id = s.id AND c.action = 'CREATED')));
SELECT pg_temp.expect_true('P0d the references this script needs', (SELECT do_id IS NOT NULL AND xanh_id IS NOT NULL
    AND other_id IS NOT NULL AND warehouse_a IS NOT NULL AND warehouse_a <> warehouse_b FROM qa_ref));

-- ---- a set is born ----------------------------------------------------------------------------------------------------

SELECT pg_temp.expect_ok('P1 a kept set of DO, not made', pg_temp.kept('qa-ps:a'));
SELECT pg_temp.expect_fail('P2 a kept set born in use', 'tg_plate_set_insert',
    replace(pg_temp.kept('qa-ps:b'), '''NOT_MADE''', '''IN_USE'''));
SELECT pg_temp.expect_fail('P3 a set born with a fee order', 'tg_plate_set_insert',
    pg_temp.kept('qa-ps:c', 'LY-GIAY-DEMO-12OZ-XANH', ', fee_order_id',
                 ', (SELECT id FROM ordering.customer_order ORDER BY id LIMIT 1)'));
SELECT pg_temp.expect_fail('P4 a set born extended', 'tg_plate_set_insert',
    pg_temp.kept('qa-ps:d', 'LY-GIAY-DEMO-12OZ-XANH', ', extended_units', ', 1000'));
SELECT pg_temp.expect_fail('P5 a PER_RUN cause for kept plates', 'ck_plate_set_cause',
    replace(pg_temp.kept('qa-ps:e', 'LY-GIAY-DEMO-12OZ-XANH'), '''NEW_DESIGN''', '''PER_RUN'''));
SELECT pg_temp.expect_fail('P6 a set someone made at no cost', 'ck_plate_set_cost',
    replace(pg_temp.kept('qa-ps:f', 'LY-GIAY-DEMO-12OZ-XANH'), '1500000', '0'));
SELECT pg_temp.expect_fail('P6a a set someone made with no cost entered (SOAT-CODE-8 #3)', 'ck_plate_set_cost',
    replace(pg_temp.kept('qa-ps:f1', 'LY-GIAY-DEMO-12OZ-XANH'), '1500000', 'NULL'));
SELECT pg_temp.expect_true('P6b no backfilled set keeps a placeholder cost: none, or what the coordinator entered',
    NOT EXISTS (SELECT 1 FROM ordering.plate_set s WHERE s.cause = 'BACKFILL'
                   AND ((s.plate_reuse = 'REUSABLE' AND s.cost = 0) OR (s.plate_reuse = 'PER_RUN' AND s.cost = 1))));
SELECT pg_temp.expect_fail('P6c a PARTIAL set naming a set it replaces (SOAT-CODE-9 #2)', 'ck_plate_set_based_on',
    replace(pg_temp.kept('qa-ps:f2', 'LY-GIAY-DEMO-12OZ-XANH', ', based_on_set_id, base_set_id',
                         ', md5(''qa-ps:a'')::uuid, md5(''qa-ps:a'')::uuid'), '''NEW_DESIGN''', '''PARTIAL'''));
SELECT pg_temp.expect_fail('P7 new plates at another warehouse the company does not bear', 'ck_plate_set_company_borne',
    pg_temp.kept('qa-ps:g', 'LY-GIAY-DEMO-12OZ-XANH') || $q$;
    INSERT INTO ordering.plate_set (id, method_code, plate_reuse, plate_count, cost, cause, company_borne,
                                    based_on_set_id, status, entered_by, entered_at)
    SELECT md5('qa-ps:g2')::uuid, 'FLEXO', 'REUSABLE', 2, 900000, 'REMAKE_PRODUCER', FALSE, md5('qa-ps:g')::uuid,
           'NOT_MADE', user_id, NOW() FROM qa_ref $q$);
SELECT pg_temp.expect_fail('P8 a design''s set with no snapshot', 'ck_plate_set_origin',
    replace(pg_temp.kept('qa-ps:h', 'LY-GIAY-DEMO-12OZ-XANH'), 'c.design_snapshot_id', 'NULL'));
SELECT pg_temp.expect_fail('P9 part of the plates made again on no set', 'ck_plate_set_base',
    replace(pg_temp.kept('qa-ps:i', 'LY-GIAY-DEMO-12OZ-XANH'), '''NEW_DESIGN''', '''PARTIAL'''));
SELECT pg_temp.expect_fail('P10 a set made for every run, kept by a warehouse', 'ck_plate_set_holder', $q$
    INSERT INTO ordering.plate_set (id, method_code, plate_reuse, plate_count, cost, cause, company_borne,
                                    origin_snapshot_id, status, holder_warehouse_id, made_on, entered_by, entered_at)
    SELECT md5('qa-ps:j')::uuid, 'SCREEN', 'PER_RUN', 2, 400000, 'PER_RUN', FALSE, do_snap, 'IN_USE', warehouse_a,
           CURRENT_DATE, user_id, NOW() FROM qa_ref $q$);
SELECT pg_temp.expect_fail('P11 a set nobody entered', 'ck_plate_set_entered_by',
    replace(pg_temp.kept('qa-ps:k', 'LY-GIAY-DEMO-12OZ-XANH'), '(SELECT user_id FROM qa_ref)', 'NULL'));
SELECT pg_temp.expect_fail('P12 a set born with no SKU', 'tg_plate_set_has_sku', $q$
    INSERT INTO ordering.plate_set (id, method_code, plate_reuse, plate_count, cost, cause, company_borne,
                                    origin_snapshot_id, status, entered_by, entered_at)
    SELECT md5('qa-ps:l')::uuid, 'FLEXO', 'REUSABLE', 2, 1500000, 'NEW_DESIGN', FALSE, do_snap, 'NOT_MADE', user_id,
           NOW() FROM qa_ref $q$);
SELECT pg_temp.expect_fail('P13 a second kept set of DO not made', 'tg_plate_set_sku_unique_live',
    pg_temp.kept('qa-ps:m'));
SELECT pg_temp.expect_fail('P14 a second live set of DO made for every run', 'tg_plate_set_sku_unique_live', $q$
    INSERT INTO ordering.plate_set (id, method_code, plate_reuse, plate_count, cost, cause, company_borne,
                                    origin_snapshot_id, status, entered_by, entered_at)
    SELECT md5('qa-ps:n')::uuid, 'SCREEN', 'PER_RUN', 2, 400000, 'PER_RUN', FALSE, do_snap, 'IN_USE', user_id, NOW()
      FROM qa_ref;
    INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku)
    SELECT md5('qa-ps:n')::uuid, do_id, 'LY-GIAY-DEMO-12OZ-DO' FROM qa_ref $q$);
SELECT pg_temp.expect_fail('P15 a method that does not exist', 'fk_plate_set_method',
    replace(pg_temp.kept('qa-ps:o', 'LY-GIAY-DEMO-12OZ-XANH'), '''FLEXO''', '''NO-SUCH-METHOD'''));

-- ---- its SKUs ---------------------------------------------------------------------------------------------------------

SELECT pg_temp.expect_ok('P16 XANH reuses DO''s set (one customer)', $q$
    INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku)
    SELECT md5('qa-ps:a')::uuid, xanh_id, 'LY-GIAY-DEMO-12OZ-XANH' FROM qa_ref $q$);
SELECT pg_temp.expect_fail('P17 another customer''s SKU on DO''s set', 'tg_plate_set_sku', $q$
    INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku)
    SELECT md5('qa-ps:a')::uuid, c.id, c.sku FROM product.customer_skus c, qa_ref r WHERE c.id = r.other_id $q$);
SELECT pg_temp.expect_fail('P18 a code that is not the customer SKU''s', 'tg_plate_set_sku', $q$
    INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku)
    SELECT md5('qa-ps:a')::uuid, do_id, 'LY-GIAY-DEMO-12OZ-XANH' FROM qa_ref $q$);
SELECT pg_temp.expect_fail('P19 a SKU taken off a set', 'append-only', $q$
    DELETE FROM ordering.plate_set_sku WHERE plate_set_id = md5('qa-ps:a')::uuid
       AND sku = 'LY-GIAY-DEMO-12OZ-XANH' $q$);

-- ---- moves and history ------------------------------------------------------------------------------------------------

SELECT pg_temp.expect_fail('P20 made without its MADE row', 'tg_plate_set_change_recorded', $q$
    UPDATE ordering.plate_set SET status = 'IN_USE', holder_warehouse_id = (SELECT warehouse_a FROM qa_ref),
           made_on = CURRENT_DATE WHERE id = md5('qa-ps:a')::uuid $q$);
SELECT pg_temp.expect_ok('P21 made, kept by warehouse A, with its MADE row', $q$
    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, holder_after, changed_by, changed_at)
    SELECT md5('qa-ps:a:made')::uuid, md5('qa-ps:a')::uuid, 'MADE', warehouse_a, user_id, NOW() FROM qa_ref;
    UPDATE ordering.plate_set SET status = 'IN_USE', holder_warehouse_id = (SELECT warehouse_a FROM qa_ref),
           made_on = CURRENT_DATE WHERE id = md5('qa-ps:a')::uuid $q$);
SELECT pg_temp.expect_fail('P22 back to not made', 'tg_plate_set_transition', $q$
    UPDATE ordering.plate_set SET status = 'NOT_MADE', holder_warehouse_id = NULL, made_on = NULL
     WHERE id = md5('qa-ps:a')::uuid $q$);
SELECT pg_temp.expect_fail('P23 the method of a set changed', 'tg_plate_set_transition', $q$
    UPDATE ordering.plate_set SET method_code = 'DRY_OFFSET' WHERE id = md5('qa-ps:a')::uuid $q$);
SELECT pg_temp.expect_fail('P24 the cost of a kept set in use corrected', 'tg_plate_set_transition', $q$
    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, cost_before, cost_after, note, changed_by,
                                           changed_at)
    SELECT gen_random_uuid(), md5('qa-ps:a')::uuid, 'COST_CORRECTED', 1500000, 1600000, 'typo', user_id, NOW()
      FROM qa_ref;
    UPDATE ordering.plate_set SET cost = 1600000 WHERE id = md5('qa-ps:a')::uuid $q$);
SELECT pg_temp.expect_fail('P25 moved to warehouse B without its TRANSFERRED row', 'tg_plate_set_change_recorded', $q$
    UPDATE ordering.plate_set SET holder_warehouse_id = (SELECT warehouse_b FROM qa_ref)
     WHERE id = md5('qa-ps:a')::uuid $q$);
SELECT pg_temp.expect_fail('P26 extended without its EXTENDED row', 'tg_plate_set_change_recorded', $q$
    UPDATE ordering.plate_set SET extended_units = 5000 WHERE id = md5('qa-ps:a')::uuid $q$);
SELECT pg_temp.expect_fail('P27 an extension row with no note', 'ck_plate_set_change_note', $q$
    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, extended_units_after, changed_by, changed_at)
    SELECT gen_random_uuid(), md5('qa-ps:a')::uuid, 'EXTENDED', 5000, user_id, NOW() FROM qa_ref $q$);
SELECT pg_temp.expect_ok('P28 extended by 5000 pieces, with its EXTENDED row', $q$
    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, extended_units_after, note, changed_by,
                                           changed_at)
    SELECT gen_random_uuid(), md5('qa-ps:a')::uuid, 'EXTENDED', 5000, 'still sharp', user_id, NOW() FROM qa_ref;
    UPDATE ordering.plate_set SET extended_units = 5000 WHERE id = md5('qa-ps:a')::uuid $q$);
SELECT pg_temp.expect_fail('P29 a set made for every run extended', 'tg_plate_set_transition', $q$
    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, extended_until_after, note, changed_by,
                                           changed_at)
    SELECT gen_random_uuid(), p.plate_set_id, 'EXTENDED', CURRENT_DATE + 30, 'x', r.user_id, NOW()
      FROM ordering.plate_set_sku p JOIN ordering.plate_set s ON s.id = p.plate_set_id, qa_ref r
     WHERE p.sku = 'LY-GIAY-DEMO-12OZ-XANH' AND s.plate_reuse = 'PER_RUN';
    UPDATE ordering.plate_set s SET extended_until = CURRENT_DATE + 30
      FROM ordering.plate_set_sku p WHERE p.plate_set_id = s.id AND p.sku = 'LY-GIAY-DEMO-12OZ-XANH'
       AND s.plate_reuse = 'PER_RUN' $q$);
SELECT pg_temp.expect_fail('P30 a second live set of DO kept by warehouse A', 'tg_plate_set_sku_unique_live',
    pg_temp.kept('qa-ps:p') || $q$;
    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, holder_after, changed_by, changed_at)
    SELECT gen_random_uuid(), md5('qa-ps:p')::uuid, 'MADE', warehouse_a, user_id, NOW() FROM qa_ref;
    UPDATE ordering.plate_set SET status = 'IN_USE', holder_warehouse_id = (SELECT warehouse_a FROM qa_ref),
           made_on = CURRENT_DATE WHERE id = md5('qa-ps:p')::uuid $q$);
SELECT pg_temp.expect_fail('P31 a history row edited', 'append-only', $q$
    UPDATE ordering.plate_set_change SET note = 'x' WHERE id = md5('qa-ps:a:made')::uuid $q$);
SELECT pg_temp.expect_fail('P32 a history row deleted', 'append-only', $q$
    DELETE FROM ordering.plate_set_change WHERE id = md5('qa-ps:a:made')::uuid $q$);
SELECT pg_temp.expect_fail('P33 retired WORN by nobody, with no reason', 'ck_plate_set_retired', $q$
    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, changed_at)
    VALUES (gen_random_uuid(), md5('qa-ps:a')::uuid, 'RETIRED', NOW());
    UPDATE ordering.plate_set SET status = 'RETIRED', retired_kind = 'WORN', retired_at = NOW()
     WHERE id = md5('qa-ps:a')::uuid $q$);
SELECT pg_temp.expect_ok('P34 retired WORN by the coordinator, with why and its RETIRED row', $q$
    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, note, changed_by, changed_at)
    SELECT gen_random_uuid(), md5('qa-ps:a')::uuid, 'RETIRED', 'worn out', user_id, NOW() FROM qa_ref;
    UPDATE ordering.plate_set SET status = 'RETIRED', retired_kind = 'WORN', retired_reason = 'worn out',
           retired_by = (SELECT user_id FROM qa_ref), retired_at = NOW() WHERE id = md5('qa-ps:a')::uuid $q$);
SELECT pg_temp.expect_fail('P35 a retired set in use again', 'tg_plate_set_transition', $q$
    UPDATE ordering.plate_set SET status = 'IN_USE', retired_kind = NULL, retired_reason = NULL, retired_by = NULL,
           retired_at = NULL WHERE id = md5('qa-ps:a')::uuid $q$);
SELECT pg_temp.expect_fail('P36 a SKU added to a retired set', 'tg_plate_set_sku',
    pg_temp.kept('qa-ps:r') || $q$;
    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, changed_at)
    VALUES (gen_random_uuid(), md5('qa-ps:r')::uuid, 'RETIRED', NOW());
    UPDATE ordering.plate_set SET status = 'RETIRED', retired_kind = 'REPLACED', retired_at = NOW()
     WHERE id = md5('qa-ps:r')::uuid;
    INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku)
    SELECT md5('qa-ps:r')::uuid, xanh_id, 'LY-GIAY-DEMO-12OZ-XANH' FROM qa_ref $q$);

-- ---- remakes (SOAT-CODE-2 #6, #9) --------------------------------------------------------------------------------------

CREATE FUNCTION pg_temp.remake(label TEXT, cause TEXT, base_label TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$
        INSERT INTO ordering.plate_set (id, method_code, plate_reuse, plate_count, cost, cause, company_borne,
                                        based_on_set_id, status, entered_by, entered_at)
        SELECT md5(%L)::uuid, 'FLEXO', 'REUSABLE', 2, 1300000, %L, %L = 'REMAKE_WORKSHOP', md5(%L)::uuid, 'NOT_MADE',
               user_id, NOW() FROM qa_ref;
        INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku)
        SELECT md5(%L)::uuid, do_id, 'LY-GIAY-DEMO-12OZ-DO' FROM qa_ref $f$,
        label, cause, cause, base_label, label)
$$;

SELECT pg_temp.expect_fail('P36a a worn set made again as damaged by the workshop', 'tg_plate_set_remake_base',
    pg_temp.remake('qa-ps:x1', 'REMAKE_WORKSHOP', 'qa-ps:a'));
SELECT pg_temp.expect_fail('P36b a worn set made again as expired', 'tg_plate_set_remake_base',
    pg_temp.remake('qa-ps:x2', 'REMAKE_EXPIRED', 'qa-ps:a'));
SELECT pg_temp.expect_fail('P36c a set retired replaced made again as worn', 'tg_plate_set_remake_base',
    pg_temp.kept('qa-ps:x3', 'LY-GIAY-DEMO-12OZ-XANH') || $q$;
    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, changed_at)
    VALUES (gen_random_uuid(), md5('qa-ps:x3')::uuid, 'RETIRED', NOW());
    UPDATE ordering.plate_set SET status = 'RETIRED', retired_kind = 'REPLACED', retired_at = NOW()
     WHERE id = md5('qa-ps:x3')::uuid;
    $q$ || pg_temp.remake('qa-ps:x3b', 'REMAKE_WORN', 'qa-ps:x3'));
SELECT pg_temp.expect_fail('P36d a set not retired made again as worn', 'tg_plate_set_remake_base',
    pg_temp.kept('qa-ps:x4', 'LY-GIAY-DEMO-12OZ-XANH') || ';' || pg_temp.remake('qa-ps:x5', 'REMAKE_WORN', 'qa-ps:x4'));
SELECT pg_temp.expect_fail('P36e a worn set made again twice', 'uk_plate_set_one_remake',
    pg_temp.remake('qa-ps:x6', 'REMAKE_WORN', 'qa-ps:a') || ';' || pg_temp.remake('qa-ps:x7', 'REMAKE_WORN', 'qa-ps:a'));

-- ---- production order lines -------------------------------------------------------------------------------------------

SELECT pg_temp.expect_true('P37a the demo seed has a line of MOC in production', EXISTS (
    SELECT 1 FROM ordering.production_order_line x JOIN ordering.production_order o ON o.id = x.production_order_id
     WHERE o.production_started_at IS NOT NULL AND x.sku = 'LY-GIAY-DEMO-12OZ-MOC'));
SELECT pg_temp.expect_fail('P37 a line in production given another live set of its SKU',
    'tg_production_order_line_plate_set', pg_temp.kept('qa-ps:s', 'LY-GIAY-DEMO-12OZ-MOC') || $q$;
    UPDATE ordering.production_order_line SET plate_set_id = md5('qa-ps:s')::uuid
     WHERE id = (SELECT x.id FROM ordering.production_order_line x
                   JOIN ordering.production_order o ON o.id = x.production_order_id
                  WHERE o.production_started_at IS NOT NULL AND x.sku = 'LY-GIAY-DEMO-12OZ-MOC'
                  ORDER BY x.id LIMIT 1) $q$);

-- A draft production order of the demo's first, rebuilt by hand with its own triggers off (only its lines are attacked).
CREATE TEMP TABLE qa_po ON COMMIT DROP AS
SELECT p.id, l.id AS line_id, l.sku, l.plate_set_id
  FROM ordering.production_order p
  JOIN ordering.production_order_line l ON l.production_order_id = p.id
 WHERE l.sku = 'LY-GIAY-DEMO-12OZ-MOC'
 ORDER BY p.code LIMIT 1;
SELECT pg_temp.expect_true('P38 the demo seed prints MOC', EXISTS (SELECT 1 FROM qa_po));
ALTER TABLE ordering.production_order DISABLE TRIGGER tg_production_order;
ALTER TABLE ordering.production_order DISABLE TRIGGER tg_production_order_sample;
ALTER TABLE ordering.production_order_line DISABLE TRIGGER tg_production_order_line;
UPDATE ordering.production_order SET production_started_at = NULL, status = 'ACCEPTED'
 WHERE id = (SELECT id FROM qa_po);

SELECT pg_temp.expect_fail('P39 a line printing with a set of another SKU', 'tg_production_order_line_plate_set', $q$
    UPDATE ordering.production_order_line SET plate_set_id = (
               SELECT p.plate_set_id FROM ordering.plate_set_sku p WHERE p.sku = 'LY-GIAY-DEMO-12OZ-XANH'
                ORDER BY p.plate_set_id LIMIT 1)
     WHERE id = (SELECT line_id FROM qa_po) $q$);
SELECT pg_temp.expect_fail('P40 a line printing with a retired set of its SKU', 'tg_production_order_line_plate_set',
    pg_temp.kept('qa-ps:t', 'LY-GIAY-DEMO-12OZ-MOC') || $q$;
    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, changed_at)
    VALUES (gen_random_uuid(), md5('qa-ps:t')::uuid, 'RETIRED', NOW());
    UPDATE ordering.plate_set SET status = 'RETIRED', retired_kind = 'REPLACED', retired_at = NOW()
     WHERE id = md5('qa-ps:t')::uuid;
    UPDATE ordering.production_order_line SET plate_set_id = md5('qa-ps:t')::uuid
     WHERE id = (SELECT line_id FROM qa_po) $q$);
SELECT pg_temp.expect_ok('P41 a line not in production given MOC''s new set (kept, not made)',
    pg_temp.kept('qa-ps:q', 'LY-GIAY-DEMO-12OZ-MOC') || $q$;
    UPDATE ordering.production_order_line SET plate_set_id = md5('qa-ps:q')::uuid
     WHERE id = (SELECT line_id FROM qa_po) $q$);
SELECT pg_temp.expect_true('P41a a set a production order not yet in production prints with is still needed',
    ordering.plate_set_still_needed(md5('qa-ps:q')::uuid));
SELECT pg_temp.expect_fail('P41b retired with its SKUs while its SKU is still sold', 'tg_plate_set_sku_retired', $q$
    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, changed_at)
    VALUES (gen_random_uuid(), md5('qa-ps:q')::uuid, 'RETIRED', NOW());
    UPDATE ordering.plate_set SET status = 'RETIRED', retired_kind = 'SKU_RETIRED', retired_at = NOW()
     WHERE id = md5('qa-ps:q')::uuid $q$);
SELECT pg_temp.expect_fail('P41c retired with its ended SKU while a production order still needs it',
    'tg_plate_set_sku_retired', $q$
    UPDATE product.customer_skus SET status = 'OBSOLETE', obsoleted_at = NOW() WHERE sku = 'LY-GIAY-DEMO-12OZ-MOC';
    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, changed_at)
    VALUES (gen_random_uuid(), md5('qa-ps:q')::uuid, 'RETIRED', NOW());
    UPDATE ordering.plate_set SET status = 'RETIRED', retired_kind = 'SKU_RETIRED', retired_at = NOW()
     WHERE id = md5('qa-ps:q')::uuid $q$);
SELECT pg_temp.expect_fail('P41d sent while its line prints with a retired set', 'tg_production_order_plates_live', $q$
    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, note, changed_by, changed_at)
    SELECT gen_random_uuid(), md5('qa-ps:q')::uuid, 'RETIRED', 'lost', user_id, NOW() FROM qa_ref;
    UPDATE ordering.plate_set SET status = 'RETIRED', retired_kind = 'OTHER', retired_reason = 'lost',
           retired_by = (SELECT user_id FROM qa_ref), retired_at = NOW() WHERE id = md5('qa-ps:q')::uuid;
    UPDATE ordering.production_order SET status = 'SENT', expected_completion_date = NULL, acceptance_note = NULL
     WHERE id = (SELECT id FROM qa_po) $q$);
SELECT pg_temp.expect_fail('P41e into production while its line prints with a retired set',
    'tg_production_order_plates_made', $q$
    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, note, changed_by, changed_at)
    SELECT gen_random_uuid(), md5('qa-ps:q')::uuid, 'RETIRED', 'lost', user_id, NOW() FROM qa_ref;
    UPDATE ordering.plate_set SET status = 'RETIRED', retired_kind = 'OTHER', retired_reason = 'lost',
           retired_by = (SELECT user_id FROM qa_ref), retired_at = NOW() WHERE id = md5('qa-ps:q')::uuid;
    UPDATE ordering.production_order SET production_started_at = NOW(), status = 'IN_PRODUCTION'
     WHERE id = (SELECT id FROM qa_po) $q$);
SELECT pg_temp.expect_fail('P42 into production while the set is not made', 'tg_production_order_plates_made', $q$
    UPDATE ordering.production_order SET production_started_at = NOW(), status = 'IN_PRODUCTION'
     WHERE id = (SELECT id FROM qa_po) $q$);
SELECT pg_temp.expect_ok('P43 into production once the set is made there', $q$
    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, holder_after, production_order_id, changed_by,
                                           changed_at)
    SELECT gen_random_uuid(), md5('qa-ps:q')::uuid, 'MADE', warehouse_a, (SELECT id FROM qa_po), user_id, NOW()
      FROM qa_ref;
    UPDATE ordering.plate_set SET status = 'IN_USE', holder_warehouse_id = (SELECT warehouse_a FROM qa_ref),
           made_on = CURRENT_DATE WHERE id = md5('qa-ps:q')::uuid;
    UPDATE ordering.production_order SET production_started_at = NOW(), status = 'IN_PRODUCTION'
     WHERE id = (SELECT id FROM qa_po) $q$);
ALTER TABLE ordering.production_order ENABLE TRIGGER tg_production_order;
ALTER TABLE ordering.production_order ENABLE TRIGGER tg_production_order_sample;
ALTER TABLE ordering.production_order_line ENABLE TRIGGER tg_production_order_line;
SELECT pg_temp.expect_true('P44 every line names a set: the column is NOT NULL, with its foreign key',
    (SELECT is_nullable = 'NO' FROM information_schema.columns
      WHERE table_schema = 'ordering' AND table_name = 'production_order_line' AND column_name = 'plate_set_id')
    AND EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'fk_production_order_line_plate_set'));

-- ---- methods and the setting ------------------------------------------------------------------------------------------

SELECT pg_temp.expect_true('P45 the seeded methods: FLEXO kept 18 months idle, DRY_OFFSET kept until worn, SCREEN and '
    'OFFSET made for every run',
    (SELECT string_agg(code || ':' || plate_reuse || ':' || coalesce(plate_idle_months::text, '-'), ',' ORDER BY code)
       FROM product.print_methods WHERE code IN ('FLEXO', 'DRY_OFFSET', 'SCREEN', 'OFFSET'))
    = 'DRY_OFFSET:REUSABLE:-,FLEXO:REUSABLE:18,OFFSET:PER_RUN:-,SCREEN:PER_RUN:-');
SELECT pg_temp.expect_fail('P46 a method made for every run with an idle limit', 'ck_print_methods_plate_limits', $q$
    UPDATE product.print_methods SET plate_idle_months = 12 WHERE code = 'SCREEN' $q$);
SELECT pg_temp.expect_fail('P47 an idle limit of 0 months', 'ck_print_methods_plate_limits', $q$
    UPDATE product.print_methods SET plate_idle_months = 0 WHERE code = 'FLEXO' $q$);
SELECT pg_temp.expect_fail('P48 a plate reuse of another kind', 'ck_print_methods_plate_reuse', $q$
    UPDATE product.print_methods SET plate_reuse = 'SOMETIMES' WHERE code = 'DRY_OFFSET' $q$);
SELECT pg_temp.expect_fail('P49 a notice of 0 days', 'ck_plate_setting_notice', $q$
    UPDATE ordering.plate_setting SET expiry_notice_days = 0 $q$);
SELECT pg_temp.expect_fail('P50 a second setting row', 'ck_plate_setting_single', $q$
    INSERT INTO ordering.plate_setting (id, expiry_notice_days) VALUES (2, 30) $q$);

-- ---- SOAT-LUONG-B B-5: the CHECKs no case attacked yet, each alone (the set's triggers off for the statement - before
-- ---- its insert, so no deferred event is pending - and only the CHECK speaks; CHECKs are tried in name order) ------

CREATE FUNCTION pg_temp.bare(label TEXT, assignments TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT 'ALTER TABLE ordering.plate_set DISABLE TRIGGER USER; '
        || pg_temp.kept(label, 'LY-GIAY-DEMO-12OZ-XANH', ', fee_state', $v$, 'OWED'$v$)
        || format($f$; UPDATE ordering.plate_set SET %s WHERE id = md5(%L)::uuid $f$, assignments, label)
$$;

SELECT pg_temp.expect_fail('B5a a set made for every run carrying a fee order', 'ck_plate_set_fee_order',
    pg_temp.bare('qa-ps:b5a', $a$plate_reuse = 'PER_RUN', cause = 'PER_RUN',
                 fee_order_id = (SELECT id FROM ordering.customer_order ORDER BY id LIMIT 1)$a$));
SELECT pg_temp.expect_fail('B5b a set made for every run, not made', 'ck_plate_set_status',
    pg_temp.bare('qa-ps:b5b', $a$plate_reuse = 'PER_RUN', cause = 'PER_RUN', fee_state = 'NONE'$a$));
SELECT pg_temp.expect_fail('B5c an extension of no units', 'ck_plate_set_extension',
    pg_temp.bare('qa-ps:b5c', 'extended_units = 0'));
SELECT pg_temp.expect_fail('B5d a set of 100 plates', 'ck_plate_set_plate_count',
    pg_temp.bare('qa-ps:b5d', 'plate_count = 100'));
SELECT pg_temp.expect_fail('B5e a blank note', 'ck_plate_set_note', pg_temp.bare('qa-ps:b5e', $a$note = '  '$a$));
SELECT pg_temp.expect_fail('B5f a history row of no known action', 'ck_plate_set_change_action', $q$
    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, note, changed_by, changed_at)
    SELECT gen_random_uuid(), md5('qa-ps:a')::uuid, 'LOST', 'qa', user_id, NOW() FROM qa_ref $q$);
-- ck_plate_set_reuse cannot be attacked alone: any reuse but the two breaks ck_plate_set_holder, tried before it.
-- tg_plate_set_unique_live (the UPDATE path) is attacked by P30: a set MADE at the warehouse keeping another.

-- ---- QUYET-DINH-16-12 C5: who pays for a making is the set's stored fee state (ck_plate_set_fee_state,
-- ---- tg_plate_set_fee_state_born, tg_plate_set_fee_state in tg_plate_set_transition) ---------------------------------

SELECT pg_temp.expect_fail('FS1 carried with no fee order', 'ck_plate_set_fee_state',
    pg_temp.bare('qa-ps:fs1', $a$fee_state = 'CARRIED'$a$));
SELECT pg_temp.expect_fail('FS2 a fee order on a making still owed', 'ck_plate_set_fee_state',
    pg_temp.bare('qa-ps:fs2', $a$fee_order_id = (SELECT id FROM ordering.customer_order ORDER BY id LIMIT 1)$a$));
SELECT pg_temp.expect_fail('FS3 the company''s with company_borne false', 'ck_plate_set_fee_state',
    pg_temp.bare('qa-ps:fs3', $a$fee_state = 'BORNE'$a$));
SELECT pg_temp.expect_fail('FS4 nothing to charge on a kept set not made', 'ck_plate_set_fee_state',
    pg_temp.bare('qa-ps:fs4', $a$fee_state = 'NONE'$a$));
SELECT pg_temp.expect_fail('FS5 plates made for every run owed as a making', 'ck_plate_set_fee_state',
    pg_temp.bare('qa-ps:fs5', $a$plate_reuse = 'PER_RUN', cause = 'PER_RUN', status = 'IN_USE'$a$));
SELECT pg_temp.expect_fail('FS5a a fee state of no known kind', 'ck_plate_set_fee_state',
    pg_temp.bare('qa-ps:fs5a', $a$fee_state = 'WAIVED'$a$));

-- A set of XANH written by hand, every live one of the SKU retired first (triggers off for that, before any insert).
CREATE FUNCTION pg_temp.fresh_xanh(label TEXT, extra_cols TEXT DEFAULT '', extra_values TEXT DEFAULT '')
    RETURNS TEXT LANGUAGE sql AS $$
    SELECT $f$ ALTER TABLE ordering.plate_set DISABLE TRIGGER USER;
        UPDATE ordering.plate_set s SET status = 'RETIRED', retired_kind = 'REPLACED', retired_at = NOW()
          FROM ordering.plate_set_sku p
         WHERE p.plate_set_id = s.id AND p.sku = 'LY-GIAY-DEMO-12OZ-XANH' AND s.status <> 'RETIRED';
        ALTER TABLE ordering.plate_set ENABLE TRIGGER USER; $f$
        || pg_temp.kept(label, 'LY-GIAY-DEMO-12OZ-XANH', extra_cols, extra_values)
$$;

-- The fee state of set label once stmt ran; every change undone.
CREATE FUNCTION pg_temp.fee_state_after(stmt TEXT, label TEXT) RETURNS TEXT LANGUAGE plpgsql AS $$
DECLARE
    state TEXT;
BEGIN
    BEGIN
        EXECUTE stmt;
        SET CONSTRAINTS ALL IMMEDIATE;
        SELECT fee_state INTO state FROM ordering.plate_set WHERE id = md5(label)::uuid;
        RAISE EXCEPTION 'qa-undo';
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM <> 'qa-undo' THEN
            RAISE;
        END IF;
    END;
    SET CONSTRAINTS ALL DEFERRED;
    RETURN state;
END $$;

SELECT pg_temp.expect_true('FS6 a kept set written by hand, not made, is born owed',
    pg_temp.fee_state_after(pg_temp.fresh_xanh('qa-ps:fs6'), 'qa-ps:fs6') = 'OWED');
SELECT pg_temp.expect_true('FS6a a set from before the module, written in use, is born owing nothing',
    pg_temp.fee_state_after(replace(replace(pg_temp.fresh_xanh('qa-ps:fs6a', ', holder_warehouse_id, made_on',
        ', (SELECT id FROM warehouse.warehouse ORDER BY prefix LIMIT 1), CURRENT_DATE'), '''NEW_DESIGN''', '''BACKFILL'''),
        '''NOT_MADE''', '''IN_USE'''), 'qa-ps:fs6a') = 'NONE');
SELECT pg_temp.expect_true('FS6b PlateSet.born''s own state is kept, not refilled',
    pg_temp.fee_state_after(pg_temp.fresh_xanh('qa-ps:fs6b', ', fee_state', $v$, 'OWED'$v$), 'qa-ps:fs6b') = 'OWED');
SELECT pg_temp.expect_true('FS7 owed -> carried, with its fee order and history row',
    pg_temp.fee_state_after(pg_temp.fresh_xanh('qa-ps:fs7') || format($f$;
        INSERT INTO ordering.plate_set_change (id, plate_set_id, action, note, changed_by, changed_at)
        VALUES (gen_random_uuid(), md5('qa-ps:fs7')::uuid, 'FEE_RECORDED', 'qa', %L, NOW());
        UPDATE ordering.plate_set SET fee_state = 'CARRIED',
               fee_order_id = (SELECT id FROM ordering.customer_order ORDER BY id LIMIT 1)
         WHERE id = md5('qa-ps:fs7')::uuid $f$, (SELECT user_id FROM qa_ref)), 'qa-ps:fs7') = 'CARRIED');
SELECT pg_temp.expect_fail('FS8 owed -> nothing to charge: a making never stops being owed but by an order',
    'tg_plate_set_fee_state', pg_temp.fresh_xanh('qa-ps:fs8') || $f$;
        UPDATE ordering.plate_set SET status = 'IN_USE', made_on = CURRENT_DATE,
               holder_warehouse_id = (SELECT id FROM warehouse.warehouse ORDER BY prefix LIMIT 1)
         WHERE id = md5('qa-ps:fs8')::uuid;
        UPDATE ordering.plate_set SET fee_state = 'NONE' WHERE id = md5('qa-ps:fs8')::uuid $f$);
SELECT pg_temp.expect_fail('FS9 owed -> the company''s after birth', 'tg_plate_set_fee_state',
    pg_temp.fresh_xanh('qa-ps:fs9') || $f$;
        UPDATE ordering.plate_set SET fee_state = 'BORNE' WHERE id = md5('qa-ps:fs9')::uuid $f$);

-- ---- SOAT-LUONG-A A2, SOAT-CODE-12 F3: the company bears expired plates made again only for the quote or order named --

CREATE TEMP TABLE qa_unquoted ON COMMIT DROP AS
SELECT s.id FROM ordering.plate_set s
 WHERE NOT EXISTS (SELECT 1 FROM ordering.plate_set_sku p
                     JOIN ordering.quote_line l ON l.sku = p.sku JOIN ordering.quote q ON q.id = l.quote_id
                    WHERE p.plate_set_id = s.id AND q.status IN ('SENT', 'ACCEPTED', 'CONVERTED'))
 ORDER BY s.id LIMIT 1;
SELECT pg_temp.expect_true('A2-0 a set none of whose SKUs is on a standing quote',
    EXISTS (SELECT 1 FROM qa_unquoted));
SELECT pg_temp.expect_fail('A2-1 the company bears a remake of expired plates naming no quote or order',
    'tg_plate_set_expired_borne', $q$
    INSERT INTO ordering.plate_set (id, method_code, plate_reuse, plate_count, cost, cause, company_borne,
                                    based_on_set_id, note, status, entered_by, entered_at)
    SELECT md5('qa-ps:eb1')::uuid, 'FLEXO', 'REUSABLE', 2, 1300000, 'REMAKE_EXPIRED', TRUE, (SELECT id FROM qa_unquoted),
           'the coordinator waived it', 'NOT_MADE', user_id, NOW() FROM qa_ref $q$);
SELECT pg_temp.expect_fail('A2-2 the company bears a remake of expired plates with no reason recorded',
    'ck_plate_set_expired_borne', pg_temp.bare('qa-ps:eb2', $a$cause = 'REMAKE_EXPIRED', company_borne = TRUE,
        origin_snapshot_id = NULL, based_on_set_id = (SELECT id FROM qa_unquoted), note = NULL$a$));
SELECT pg_temp.expect_true('A2-3 no company-borne remake of expired plates without its reason',
    NOT EXISTS (SELECT 1 FROM ordering.plate_set WHERE company_borne AND cause = 'REMAKE_EXPIRED' AND note IS NULL));
SELECT pg_temp.expect_fail('A2-3a a company-borne remake of expired plates naming both a quote and an order',
    'ck_plate_set_expiry_standing', pg_temp.bare('qa-ps:eb3', $a$cause = 'REMAKE_EXPIRED', company_borne = TRUE,
        fee_state = 'BORNE', origin_snapshot_id = NULL, based_on_set_id = (SELECT id FROM qa_unquoted),
        note = 'qa', borne_for_quote_id = (SELECT id FROM ordering.quote ORDER BY id LIMIT 1),
        borne_for_order_id = (SELECT id FROM ordering.customer_order ORDER BY id LIMIT 1)$a$));
SELECT pg_temp.expect_fail('A2-3b a set the customer pays for naming a quote it is borne for',
    'ck_plate_set_expiry_standing', pg_temp.bare('qa-ps:eb4',
        $a$borne_for_quote_id = (SELECT id FROM ordering.quote ORDER BY id LIMIT 1)$a$));
SELECT pg_temp.expect_fail('A2-3c the company bears the workshop''s remake naming an order',
    'ck_plate_set_expiry_standing', pg_temp.bare('qa-ps:eb5', $a$cause = 'REMAKE_WORKSHOP', company_borne = TRUE,
        fee_state = 'BORNE', origin_snapshot_id = NULL, based_on_set_id = (SELECT id FROM qa_unquoted),
        borne_for_order_id = (SELECT id FROM ordering.customer_order ORDER BY id LIMIT 1)$a$));


-- ---- A2 / F3: the keep-until day decides, both sides of its edge (ordering.plate_set_expiry_standing) ----------------
-- A quote standing (SENT or ACCEPTED) with a customer SKU, the Vietnam day it was sent, and a kept method with an idle
-- limit. Set E is a kept set of that SKU, made long ago and extended to a chosen day (the later of the two is its
-- keep-until day); the company-borne remake of E naming that quote is then judged by the trigger alone (the statement
-- is undone after it, accepted or not).
-- The demo seed's quotes of customer SKUs are all converted: the first one is put back to SENT (its order forgotten,
-- triggers off) so a quote stands - what a quote sent and not yet converted is.
ALTER TABLE ordering.quote DISABLE TRIGGER USER;
UPDATE ordering.quote SET status = 'SENT', converted_order_id = NULL, converted_at = NULL
 WHERE id = (SELECT q.id FROM ordering.quote q JOIN ordering.quote_line l ON l.quote_id = q.id
               JOIN product.customer_skus c ON c.sku = l.sku
              WHERE q.sent_at IS NOT NULL AND NOT EXISTS (SELECT 1 FROM ordering.quote x
                     WHERE x.status IN ('SENT', 'ACCEPTED') AND x.sent_at IS NOT NULL
                       AND EXISTS (SELECT 1 FROM ordering.quote_line y JOIN product.customer_skus z ON z.sku = y.sku
                                    WHERE y.quote_id = x.id))
              ORDER BY q.id LIMIT 1);
ALTER TABLE ordering.quote ENABLE TRIGGER USER;

CREATE TEMP TABLE qa_quoted ON COMMIT DROP AS
SELECT l.sku, q.id AS quote_id, (q.sent_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date AS sent_on,
       (SELECT code FROM product.print_methods WHERE plate_reuse = 'REUSABLE' AND plate_idle_months IS NOT NULL
         ORDER BY code LIMIT 1) AS method,
       (SELECT plate_idle_months FROM product.print_methods WHERE plate_reuse = 'REUSABLE'
           AND plate_idle_months IS NOT NULL ORDER BY code LIMIT 1) AS idle_months,
       (SELECT id FROM warehouse.warehouse ORDER BY prefix LIMIT 1) AS warehouse
  FROM ordering.quote q JOIN ordering.quote_line l ON l.quote_id = q.id
  JOIN product.customer_skus c ON c.sku = l.sku
 WHERE q.status IN ('SENT', 'ACCEPTED') AND q.sent_at IS NOT NULL
 ORDER BY l.sku, q.id LIMIT 1;

-- Set label of the quoted SKU, made on made_on (NULL: never made) at the QA warehouse, extended to extended (NULL: not
-- extended), and retired REPLACED as a remake of it leaves it; triggers off.
CREATE FUNCTION pg_temp.kept_in_use(label TEXT, made_on TEXT, extended TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$
        ALTER TABLE ordering.plate_set DISABLE TRIGGER USER;
        ALTER TABLE ordering.plate_set_sku DISABLE TRIGGER USER;
        INSERT INTO ordering.plate_set (id, method_code, plate_reuse, plate_count, cost, cause, company_borne,
                                        fee_state, origin_snapshot_id, status, holder_warehouse_id, made_on,
                                        extended_until, retired_kind, retired_at, entered_by, entered_at)
        SELECT md5(%1$L)::uuid, q.method, 'REUSABLE', 2, 1500000, 'NEW_DESIGN', FALSE, 'NONE', c.design_snapshot_id,
               'RETIRED',
               CASE WHEN %2$s IS NULL THEN NULL ELSE q.warehouse END, %2$s, %3$s, 'REPLACED', NOW(),
               (SELECT user_id FROM qa_ref), NOW()
          FROM qa_quoted q JOIN product.customer_skus c ON c.sku = q.sku;
        INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku)
        SELECT md5(%1$L)::uuid, c.id, c.sku FROM qa_quoted q JOIN product.customer_skus c ON c.sku = q.sku;
        ALTER TABLE ordering.plate_set ENABLE TRIGGER USER;
        ALTER TABLE ordering.plate_set_sku ENABLE TRIGGER USER $f$, label, made_on, extended)
$$;

-- The company-borne remake of set label, as the coordinator records it, for the quote quote_sql names.
CREATE FUNCTION pg_temp.borne_remake(label TEXT, quote_sql TEXT DEFAULT 'q.quote_id') RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$
        INSERT INTO ordering.plate_set (id, method_code, plate_reuse, plate_count, cost, cause, company_borne,
                                        based_on_set_id, note, borne_for_quote_id, status, entered_by, entered_at)
        SELECT md5(%1$L || ':r')::uuid, q.method, 'REUSABLE', 2, 1300000, 'REMAKE_EXPIRED', TRUE, md5(%1$L)::uuid,
               'agreed before they expired', %2$s, 'NOT_MADE', (SELECT user_id FROM qa_ref), NOW()
          FROM qa_quoted q $f$, label, quote_sql)
$$;

-- Whether tg_plate_set_expired_borne lets stmt through; every change undone.
CREATE FUNCTION pg_temp.borne_allowed(stmt TEXT) RETURNS BOOLEAN LANGUAGE plpgsql AS $$
DECLARE
    refused_by TEXT;
BEGIN
    BEGIN
        EXECUTE stmt;
        RAISE EXCEPTION 'qa-sentinel';
    EXCEPTION WHEN OTHERS THEN
        GET STACKED DIAGNOSTICS refused_by = CONSTRAINT_NAME;
        IF SQLERRM = 'qa-sentinel' THEN
            RETURN TRUE;
        ELSIF refused_by = 'tg_plate_set_expired_borne' THEN
            RETURN FALSE;
        END IF;
        RAISE EXCEPTION 'refused by something else: % [%]', SQLERRM, refused_by;
    END;
END $$;

SELECT pg_temp.expect_true('A2-4 the demo seed has a standing quote of a customer SKU and a kept method with an idle limit',
    EXISTS (SELECT 1 FROM qa_quoted WHERE method IS NOT NULL AND warehouse IS NOT NULL));
SELECT pg_temp.expect_true('A2-5 kept until the very day the quote was sent: the company may bear it (edge inclusive)',
    pg_temp.borne_allowed(pg_temp.kept_in_use('qa-ps:k5', '(q.sent_on - INTERVAL ''20 years'')::date', 'q.sent_on')
        || ';' || pg_temp.borne_remake('qa-ps:k5')));
SELECT pg_temp.expect_true('A2-6 kept until the day before the quote was sent: the customer''s',
    NOT pg_temp.borne_allowed(pg_temp.kept_in_use('qa-ps:k6', '(q.sent_on - INTERVAL ''20 years'')::date',
        'q.sent_on - 1') || ';' || pg_temp.borne_remake('qa-ps:k6')));
SELECT pg_temp.expect_true('A2-7 kept by its idle limit to a day after the send: the company may bear it',
    pg_temp.borne_allowed(pg_temp.kept_in_use('qa-ps:k7',
        '((q.sent_on - make_interval(months => q.idle_months))::date + 1)', 'NULL') || ';' || pg_temp.borne_remake('qa-ps:k7')));
SELECT pg_temp.expect_true('A2-8 kept by its idle limit to the day before the send: the customer''s',
    NOT pg_temp.borne_allowed(pg_temp.kept_in_use('qa-ps:k8',
        '((q.sent_on - make_interval(months => q.idle_months))::date - 1)', 'NULL') || ';' || pg_temp.borne_remake('qa-ps:k8')));
SELECT pg_temp.expect_true('A2-9 a set never made has no keep-until day, so never the company''s',
    NOT pg_temp.borne_allowed(pg_temp.kept_in_use('qa-ps:k9', 'NULL', 'NULL') || ';'
        || pg_temp.borne_remake('qa-ps:k9')));
SELECT pg_temp.expect_true('A2-10 F3: a quote of another SKU, sent in time, does not stand on the plates',
    NOT pg_temp.borne_allowed(pg_temp.kept_in_use('qa-ps:k10', '(q.sent_on - INTERVAL ''20 years'')::date', 'q.sent_on')
        || ';' || pg_temp.borne_remake('qa-ps:k10', $s$(SELECT x.id FROM ordering.quote x
            WHERE NOT EXISTS (SELECT 1 FROM ordering.quote_line l WHERE l.quote_id = x.id AND l.sku = q.sku)
            ORDER BY x.id LIMIT 1)$s$)));
SELECT pg_temp.expect_true('A2-11 F3: the quote standing, once expired (no longer SENT or ACCEPTED), no longer does',
    NOT pg_temp.borne_allowed(pg_temp.kept_in_use('qa-ps:k11', '(q.sent_on - INTERVAL ''20 years'')::date', 'q.sent_on')
        || $s$; ALTER TABLE ordering.quote DISABLE TRIGGER USER;
               UPDATE ordering.quote SET status = 'EXPIRED' WHERE id = (SELECT quote_id FROM qa_quoted);
               ALTER TABLE ordering.quote ENABLE TRIGGER USER; $s$ || pg_temp.borne_remake('qa-ps:k11')));


-- ---- SOAT-CODE-13: a making follows the order that pays for it until the plates exist (V20270420002830) --------------

-- An order of each kind with a line of a customer SKU: a DRAFT one (a supplement may still take its SKUs off) and one
-- signed and running (neither DRAFT nor CANCELLED).
CREATE TEMP TABLE qa_carrier ON COMMIT DROP AS
SELECT kind, order_id, sku FROM (
    SELECT CASE WHEN o.status = 'DRAFT' THEN 'draft' ELSE 'live' END AS kind, o.id AS order_id, l.sku,
           row_number() OVER (PARTITION BY o.status = 'DRAFT' ORDER BY o.id, l.sku) AS n
      FROM ordering.customer_order o JOIN ordering.order_line l ON l.order_id = o.id
      JOIN product.customer_skus c ON c.sku = l.sku
     WHERE o.status NOT IN ('CANCELLED', 'COMPLETED', 'CLOSED')) x
 WHERE n = 1;
-- 'loose': the DRAFT order again, with a customer SKU it prints nothing with (no line, no plate fee line).
INSERT INTO qa_carrier
SELECT 'loose', d.order_id, (SELECT c.sku FROM product.customer_skus c
                              WHERE c.sku NOT IN (SELECT l.sku FROM ordering.order_line l WHERE l.order_id = d.order_id)
                                AND c.sku NOT IN (SELECT f.sku FROM ordering.order_fee_line f
                                                   WHERE f.order_id = d.order_id AND f.sku IS NOT NULL)
                                AND c.design_snapshot_id IS NOT NULL
                              ORDER BY c.sku LIMIT 1)
  FROM qa_carrier d WHERE d.kind = 'draft';
SELECT pg_temp.expect_true('N0 the demo seed has a DRAFT order and a running one, each with a line of a customer SKU',
    (SELECT count(*) = 3 AND count(sku) = 3 FROM qa_carrier));

-- Set label of the carrier's SKU, kept, not made, its making carried by that order (live sets of the SKU retired
-- first, triggers off for that only).
CREATE FUNCTION pg_temp.carried(label TEXT, carrier TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$
        ALTER TABLE ordering.plate_set DISABLE TRIGGER USER;
        UPDATE ordering.plate_set s SET status = 'RETIRED', retired_kind = 'REPLACED', retired_at = NOW()
          FROM ordering.plate_set_sku p
         WHERE p.plate_set_id = s.id AND p.sku = (SELECT sku FROM qa_carrier WHERE kind = %2$L) AND s.status <> 'RETIRED';
        ALTER TABLE ordering.plate_set ENABLE TRIGGER USER;
        INSERT INTO ordering.plate_set (id, method_code, plate_reuse, plate_count, cost, cause, company_borne,
                                        origin_snapshot_id, status, entered_by, entered_at)
        SELECT md5(%1$L)::uuid, 'FLEXO', 'REUSABLE', 2, 1500000, 'NEW_DESIGN', FALSE, c.design_snapshot_id, 'NOT_MADE',
               (SELECT user_id FROM qa_ref), NOW()
          FROM product.customer_skus c WHERE c.sku = (SELECT sku FROM qa_carrier WHERE kind = %2$L);
        INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku)
        SELECT md5(%1$L)::uuid, c.id, c.sku FROM product.customer_skus c
         WHERE c.sku = (SELECT sku FROM qa_carrier WHERE kind = %2$L);
        INSERT INTO ordering.plate_set_change (id, plate_set_id, action, note, changed_by, changed_at)
        VALUES (gen_random_uuid(), md5(%1$L)::uuid, 'FEE_RECORDED', 'qa', (SELECT user_id FROM qa_ref), NOW());
        UPDATE ordering.plate_set SET fee_state = 'CARRIED',
               fee_order_id = (SELECT order_id FROM qa_carrier WHERE kind = %2$L)
         WHERE id = md5(%1$L)::uuid $f$, label, carrier)
$$;

-- The making of set label given back to OWED, with its history row.
CREATE FUNCTION pg_temp.given_back(label TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$;
        INSERT INTO ordering.plate_set_change (id, plate_set_id, action, note, changed_by, changed_at)
        VALUES (gen_random_uuid(), md5(%1$L)::uuid, 'FEE_RELEASED', 'qa', (SELECT user_id FROM qa_ref),
                NOW() + INTERVAL '1 second');
        UPDATE ordering.plate_set SET fee_state = 'OWED', fee_order_id = NULL WHERE id = md5(%1$L)::uuid $f$, label)
$$;

SELECT pg_temp.expect_ok('N1-0 a never-made set carried by a DRAFT order', pg_temp.carried('qa-ps:n1a', 'draft'));
SELECT pg_temp.expect_fail('N1-1 its making given back while the draft still prints with it',
    'tg_plate_set_fee_given_back', pg_temp.carried('qa-ps:n1b', 'draft') || pg_temp.given_back('qa-ps:n1b'));
SELECT pg_temp.expect_ok('N1-2 given back by a draft that prints nothing with it (a supplement took the SKU off)',
    pg_temp.carried('qa-ps:n1c', 'loose') || pg_temp.given_back('qa-ps:n1c'));
SELECT pg_temp.expect_fail('N1-3 a running order''s making given back, the order not cancelled',
    'tg_plate_set_fee_order', pg_temp.carried('qa-ps:n1d', 'live') || pg_temp.given_back('qa-ps:n1d'));
SELECT pg_temp.expect_fail('N1-4 C6: the plates made for the order, its making given back - that order owes it for good',
    'tg_plate_set_fee_order', pg_temp.carried('qa-ps:n1e', 'draft') || format($f$;
        UPDATE ordering.plate_set SET status = 'IN_USE', made_on = CURRENT_DATE,
               holder_warehouse_id = (SELECT warehouse_a FROM qa_ref)
         WHERE id = md5('qa-ps:n1e')::uuid $f$) || pg_temp.given_back('qa-ps:n1e'));
SELECT pg_temp.expect_fail('N4 the quote or order a borne set is borne for, rewritten', 'tg_plate_set_transition',
    pg_temp.carried('qa-ps:n4', 'draft') || $f$;
        UPDATE ordering.plate_set SET borne_for_order_id = (SELECT order_id FROM qa_carrier WHERE kind = 'live')
         WHERE id = md5('qa-ps:n4')::uuid $f$);

-- Set label, carried, retired OTHER before it was made.
CREATE FUNCTION pg_temp.carried_retired(label TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT pg_temp.carried(label, 'live') || format($f$;
        INSERT INTO ordering.plate_set_change (id, plate_set_id, action, note, changed_by, changed_at)
        VALUES (gen_random_uuid(), md5(%1$L)::uuid, 'RETIRED', 'qa', (SELECT user_id FROM qa_ref),
                NOW() + INTERVAL '1 second');
        UPDATE ordering.plate_set SET status = 'RETIRED', retired_kind = 'OTHER', retired_reason = 'film damaged',
               retired_by = (SELECT user_id FROM qa_ref), retired_at = NOW()
         WHERE id = md5(%1$L)::uuid $f$, label)
$$;

-- The customer's remake of set label, NOT_MADE, of the carrier's SKU.
CREATE FUNCTION pg_temp.remade(label TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$;
        INSERT INTO ordering.plate_set (id, method_code, plate_reuse, plate_count, cost, cause, company_borne,
                                        based_on_set_id, status, entered_by, entered_at)
        SELECT md5(%1$L || ':r')::uuid, 'FLEXO', 'REUSABLE', 2, 1300000, 'REMAKE_WORN', FALSE, md5(%1$L)::uuid,
               'NOT_MADE', user_id, NOW() FROM qa_ref;
        INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku)
        SELECT md5(%1$L || ':r')::uuid, c.id, c.sku FROM product.customer_skus c
         WHERE c.sku = (SELECT sku FROM qa_carrier WHERE kind = 'live') $f$, label)
$$;

SELECT pg_temp.expect_fail('N2-1 made again in place of a never-made set a live order pays for, the making left behind',
    'tg_plate_set_fee_taken_over', pg_temp.carried_retired('qa-ps:n2a') || pg_temp.remade('qa-ps:n2a'));
SELECT pg_temp.expect_ok('N2-2 the remake carries that order, the retired set nothing',
    pg_temp.carried_retired('qa-ps:n2b') || pg_temp.remade('qa-ps:n2b') || $f$;
        INSERT INTO ordering.plate_set_change (id, plate_set_id, action, note, changed_by, changed_at)
        VALUES (gen_random_uuid(), md5('qa-ps:n2b:r')::uuid, 'FEE_RECORDED', 'qa', (SELECT user_id FROM qa_ref),
                NOW() + INTERVAL '2 seconds');
        UPDATE ordering.plate_set SET fee_state = 'CARRIED',
               fee_order_id = (SELECT order_id FROM qa_carrier WHERE kind = 'live')
         WHERE id = md5('qa-ps:n2b:r')::uuid $f$ || replace(pg_temp.given_back('qa-ps:n2b'), '1 second', '3 seconds'));
SELECT pg_temp.expect_fail('N2-3 a retired never-made set''s making given back with no set made in its place',
    'tg_plate_set_fee_order', pg_temp.carried_retired('qa-ps:n2c')
        || replace(pg_temp.given_back('qa-ps:n2c'), '1 second', '3 seconds'));
SELECT pg_temp.expect_fail('N2-4 given back to a remake carrying another order', 'tg_plate_set_fee_order',
    pg_temp.carried_retired('qa-ps:n2d') || pg_temp.remade('qa-ps:n2d') || $f$;
        INSERT INTO ordering.plate_set_change (id, plate_set_id, action, note, changed_by, changed_at)
        VALUES (gen_random_uuid(), md5('qa-ps:n2d:r')::uuid, 'FEE_RECORDED', 'qa', (SELECT user_id FROM qa_ref),
                NOW() + INTERVAL '2 seconds');
        UPDATE ordering.plate_set SET fee_state = 'CARRIED',
               fee_order_id = (SELECT order_id FROM qa_carrier WHERE kind = 'draft')
         WHERE id = md5('qa-ps:n2d:r')::uuid $f$ || replace(pg_temp.given_back('qa-ps:n2d'), '1 second', '3 seconds'));

-- ---- SOAT-CODE-14 M3: the company bears a made set's making after its order's cancellation (V20270420002850) ------

-- Set label carried by the carrier's order, made, with its MADE row (as PlateSetRows.made writes it).
CREATE FUNCTION pg_temp.carried_made(label TEXT, carrier TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT pg_temp.carried(label, carrier) || format($f$;
        INSERT INTO ordering.plate_set_change (id, plate_set_id, action, holder_after, changed_by, changed_at)
        VALUES (gen_random_uuid(), md5(%1$L)::uuid, 'MADE', (SELECT warehouse_a FROM qa_ref),
                (SELECT user_id FROM qa_ref), NOW());
        UPDATE ordering.plate_set SET status = 'IN_USE', made_on = CURRENT_DATE,
               holder_warehouse_id = (SELECT warehouse_a FROM qa_ref)
         WHERE id = md5(%1$L)::uuid $f$, label)
$$;

-- The carrier's order cancelled (triggers off for that only).
CREATE FUNCTION pg_temp.cancelled(carrier TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$;
        ALTER TABLE ordering.customer_order DISABLE TRIGGER USER;
        UPDATE ordering.customer_order SET status = 'CANCELLED', cancellation_reason = 'qa',
               cancellation_reason_code = 'OTHER'
         WHERE id = (SELECT order_id FROM qa_carrier WHERE kind = %1$L);
        ALTER TABLE ordering.customer_order ENABLE TRIGGER USER $f$, carrier)
$$;

-- Set label's making borne by the company after its order, with the FEE_RELEASED row: amount (an SQL expression over
-- the row) borne, the whole cost unless said (SOAT-CODE-15 P1).
CREATE FUNCTION pg_temp.borne_after(label TEXT, amount TEXT DEFAULT 'cost') RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$;
        INSERT INTO ordering.plate_set_change (id, plate_set_id, action, note, changed_by, changed_at)
        VALUES (gen_random_uuid(), md5(%1$L)::uuid, 'FEE_RELEASED', 'qa', (SELECT user_id FROM qa_ref),
                NOW() + INTERVAL '1 second');
        UPDATE ordering.plate_set SET company_borne = TRUE, fee_state = 'BORNE', fee_order_id = NULL,
               borne_reason = 'CARRIER_CANCELLED_AFTER_MADE', borne_after_order_id = fee_order_id,
               borne_amount = %2$s, borne_at = NOW()
         WHERE id = md5(%1$L)::uuid $f$, label, amount)
$$;

SELECT pg_temp.expect_fail('M3-1 borne after an order that is not cancelled', 'tg_plate_set_borne_after',
    pg_temp.carried_made('qa-ps:m3a', 'live') || pg_temp.borne_after('qa-ps:m3a'));
SELECT pg_temp.expect_fail('M3-2 borne after a cancelled order, the plates never made (given back, OWED, instead)',
    'tg_plate_set_borne_after', pg_temp.carried('qa-ps:m3b', 'draft') || pg_temp.cancelled('draft')
        || pg_temp.borne_after('qa-ps:m3b'));
SELECT pg_temp.expect_fail('M3-3 the company takes a making over with no reason recorded', 'tg_plate_set_transition',
    pg_temp.carried_made('qa-ps:m3c', 'live') || pg_temp.cancelled('live') || $f$;
        INSERT INTO ordering.plate_set_change (id, plate_set_id, action, note, changed_by, changed_at)
        VALUES (gen_random_uuid(), md5('qa-ps:m3c')::uuid, 'FEE_RELEASED', 'qa', (SELECT user_id FROM qa_ref),
                NOW() + INTERVAL '1 second');
        UPDATE ordering.plate_set SET company_borne = TRUE, fee_state = 'BORNE', fee_order_id = NULL
         WHERE id = md5('qa-ps:m3c')::uuid $f$);
SELECT pg_temp.expect_fail('M3-4 borne after another order than the one carrying it', 'tg_plate_set_borne_after',
    pg_temp.carried_made('qa-ps:m3d', 'live') || pg_temp.cancelled('live')
        || replace(pg_temp.borne_after('qa-ps:m3d'), 'borne_after_order_id = fee_order_id',
                   'borne_after_order_id = (SELECT order_id FROM qa_carrier WHERE kind = ''draft'')'));
SELECT pg_temp.expect_fail('M3-5 borne after the cancellation with no FEE_RELEASED row', 'tg_plate_set_change_recorded',
    pg_temp.carried_made('qa-ps:m3e', 'live') || pg_temp.cancelled('live') || $f$;
        UPDATE ordering.plate_set SET company_borne = TRUE, fee_state = 'BORNE', fee_order_id = NULL,
               borne_reason = 'CARRIER_CANCELLED_AFTER_MADE', borne_after_order_id = fee_order_id,
               borne_amount = cost, borne_at = NOW()
         WHERE id = md5('qa-ps:m3e')::uuid $f$);
SELECT pg_temp.expect_ok('M3-6 a made set whose order was cancelled keeping nothing: the company bears it',
    pg_temp.carried_made('qa-ps:m3f', 'live') || pg_temp.cancelled('live') || pg_temp.borne_after('qa-ps:m3f'));
SELECT pg_temp.expect_fail('M3-7 the reason the company bears it after its order, rewritten', 'tg_plate_set_transition',
    $f$UPDATE ordering.plate_set SET borne_after_order_id = (SELECT order_id FROM qa_carrier WHERE kind = 'draft')
        WHERE id = md5('qa-ps:m3f')::uuid$f$);
SELECT pg_temp.expect_fail('M3-8 a reason without its order', 'ck_plate_set_borne_reason', $f$
        ALTER TABLE ordering.plate_set DISABLE TRIGGER USER;
        UPDATE ordering.plate_set SET borne_after_order_id = NULL WHERE id = md5('qa-ps:m3f')::uuid$f$);
SELECT pg_temp.expect_fail('M3-9 a reason on a set the company does not bear', 'ck_plate_set_borne_reason',
    pg_temp.carried_made('qa-ps:m3g', 'draft') || $f$;
        SET CONSTRAINTS ALL IMMEDIATE;
        SET CONSTRAINTS ALL DEFERRED;
        ALTER TABLE ordering.plate_set DISABLE TRIGGER USER;
        UPDATE ordering.plate_set SET borne_reason = 'CARRIER_CANCELLED_AFTER_MADE',
               borne_after_order_id = (SELECT order_id FROM qa_carrier WHERE kind = 'live'),
               borne_amount = cost, borne_at = NOW()
         WHERE id = md5('qa-ps:m3g')::uuid$f$);

-- ---- SOAT-CODE-15 P1/P2: what the company bears after a cancellation is the cost less the fee kept (V20270420002880)

SELECT pg_temp.expect_fail('P2-1 borne for more than the plates cost', 'ck_plate_set_borne_reason',
    pg_temp.carried_made('qa-ps:p2a', 'live') || pg_temp.cancelled('live')
        || pg_temp.borne_after('qa-ps:p2a', 'cost + 1'));
SELECT pg_temp.expect_fail('P2-2 borne for nothing (the fee covered it: the order stays the carrier), the trigger off',
    'ck_plate_set_borne_reason',
    pg_temp.carried_made('qa-ps:p2b', 'live') || pg_temp.cancelled('live') || $f$;
        SET CONSTRAINTS ALL IMMEDIATE;
        SET CONSTRAINTS ALL DEFERRED;
        ALTER TABLE ordering.plate_set DISABLE TRIGGER USER $f$ || pg_temp.borne_after('qa-ps:p2b', '0'));
SELECT pg_temp.expect_fail('P2-3 borne for less than the cost when no cancellation fee was kept',
    'tg_plate_set_borne_after',
    pg_temp.carried_made('qa-ps:p2c', 'live') || pg_temp.cancelled('live')
        || pg_temp.borne_after('qa-ps:p2c', 'cost - 1'));
SELECT pg_temp.expect_fail('P2-4 an amount without its reason', 'ck_plate_set_borne_reason', $f$
        ALTER TABLE ordering.plate_set DISABLE TRIGGER USER;
        UPDATE ordering.plate_set SET borne_amount = NULL WHERE id = md5('qa-ps:m3f')::uuid$f$);
SELECT pg_temp.expect_fail('P2-5 the amount borne after a cancellation, rewritten', 'tg_plate_set_transition',
    $f$UPDATE ordering.plate_set SET borne_amount = borne_amount - 1 WHERE id = md5('qa-ps:m3f')::uuid$f$);
SELECT pg_temp.expect_fail('P2-6 the moment it is dated by, rewritten', 'tg_plate_set_transition',
    $f$UPDATE ordering.plate_set SET borne_at = borne_at - INTERVAL '1 day' WHERE id = md5('qa-ps:m3f')::uuid$f$);

-- ---- SOAT-CODE-14 U3: an order stands on expired plates while it has a batch to produce (V20270420002860) ---------

-- An order with a live contract and a batch neither released nor in production; its batches still to produce.
CREATE TEMP TABLE qa_open_batch ON COMMIT DROP AS
SELECT c.order_id, o.shipping_warehouse_id, b.id AS batch_id, b.seq
  FROM ordering.sales_contract c JOIN ordering.delivery_batch b ON b.contract_id = c.id
  JOIN ordering.customer_order o ON o.id = c.order_id
 WHERE c.status <> 'CANCELLED'
   AND c.order_id = (SELECT x.order_id FROM ordering.sales_contract x JOIN ordering.delivery_batch y
                        ON y.contract_id = x.id
                      WHERE x.status <> 'CANCELLED'
                        AND NOT EXISTS (SELECT 1 FROM ordering.delivery_batch_release r WHERE r.delivery_batch_id = y.id)
                        AND NOT EXISTS (SELECT 1 FROM ordering.production_order po WHERE po.delivery_batch_id = y.id
                                          AND po.production_started_at IS NOT NULL AND po.status <> 'CANCELLED')
                      ORDER BY x.order_id LIMIT 1)
   AND NOT EXISTS (SELECT 1 FROM ordering.delivery_batch_release r WHERE r.delivery_batch_id = b.id)
   AND NOT EXISTS (SELECT 1 FROM ordering.production_order po WHERE po.delivery_batch_id = b.id
                     AND po.production_started_at IS NOT NULL AND po.status <> 'CANCELLED');

-- Batches of that order released, as releases record them (the handover rules, which are not the point, off).
CREATE FUNCTION pg_temp.released(which TEXT) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    ALTER TABLE ordering.delivery_batch_release DISABLE TRIGGER USER;
    EXECUTE format($f$
        INSERT INTO ordering.delivery_batch_release (delivery_batch_id, order_id, seq, warehouse_id, released_at,
                                                     released_by)
        SELECT b.batch_id, b.order_id, b.seq,
               coalesce(b.shipping_warehouse_id, (SELECT id FROM warehouse.warehouse ORDER BY id LIMIT 1)), NOW(),
               (SELECT user_id FROM qa_ref)
          FROM qa_open_batch b WHERE %s $f$, which);
    ALTER TABLE ordering.delivery_batch_release ENABLE TRIGGER USER;
END $$;

-- A set a SKU of the last open batch prints with; a set no SKU of the order prints with (SOAT-CODE-15 P4).
CREATE TEMP TABLE qa_u3_sets ON COMMIT DROP AS
SELECT (SELECT p.plate_set_id FROM ordering.plate_set_sku p
          JOIN ordering.order_line ol ON ol.sku = p.sku
          JOIN ordering.delivery_batch_line bl ON bl.order_line_id = ol.id
         WHERE bl.delivery_batch_id = (SELECT batch_id FROM qa_open_batch ORDER BY seq DESC LIMIT 1)
         ORDER BY p.plate_set_id LIMIT 1) AS printing,
       (SELECT s.id FROM ordering.plate_set s
         WHERE NOT EXISTS (SELECT 1 FROM ordering.plate_set_sku p JOIN ordering.order_line ol ON ol.sku = p.sku
                            WHERE ol.order_id = (SELECT DISTINCT order_id FROM qa_open_batch)
                              AND (p.plate_set_id = s.id
                                   OR p.plate_set_id IN (SELECT b.id FROM ordering.plate_set b
                                                          WHERE b.base_set_id = s.id)))
         ORDER BY s.id LIMIT 1) AS other;

SELECT pg_temp.expect_true('U3-0 the demo seed has an order with a batch neither released nor in production, a set '
    || 'its last batch prints with and a set it never prints with',
    EXISTS (SELECT 1 FROM qa_open_batch)
    AND (SELECT printing IS NOT NULL AND other IS NOT NULL FROM qa_u3_sets));
SELECT pg_temp.expect_true('U3-1 such a batch: one to produce with the set it prints with',
    ordering.order_has_batch_printing((SELECT DISTINCT order_id FROM qa_open_batch),
                                      (SELECT printing FROM qa_u3_sets)));
SELECT pg_temp.expect_true('P4-1 the same batches, a set none of them prints with: no batch to produce with it',
    NOT ordering.order_has_batch_printing((SELECT DISTINCT order_id FROM qa_open_batch),
                                          (SELECT other FROM qa_u3_sets)));
SELECT pg_temp.released('b.seq < (SELECT max(seq) FROM qa_open_batch)');
SELECT pg_temp.expect_true('U3-2 every other batch released (earlier batches ran): the last is still to produce',
    ordering.order_has_batch_printing((SELECT DISTINCT order_id FROM qa_open_batch),
                                      (SELECT printing FROM qa_u3_sets)));
SELECT pg_temp.released('b.seq = (SELECT max(seq) FROM qa_open_batch)');
SELECT pg_temp.expect_true('U3-3 the last released too: none left to produce, so no standing on expired plates',
    NOT ordering.order_has_batch_printing((SELECT DISTINCT order_id FROM qa_open_batch),
                                          (SELECT printing FROM qa_u3_sets)));

ROLLBACK;
