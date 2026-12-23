-- =============================================================================
-- Adversarial checks of a PARTIAL plate set whose base was retired (owner decision D3, V20270420002600):
--   - a SKU is never on a PARTIAL set and on its base (tg_plate_set_sku_not_on_base);
--   - only a PARTIAL set changes base, only while live, only from a retired base to that base's remake, sharing no SKU
--     with it, and with its BASE_ADOPTED history row (tg_plate_set_transition, tg_plate_set_base_adopted,
--     tg_plate_set_change_recorded);
--   - no live PARTIAL set rests on a set that was made again: not one left behind by the remake, nor one born on it
--     later (tg_plate_set_partial_follows_remake);
--   - "làm đủ bộ": a REMAKE_WORN / REMAKE_WORKSHOP may build on a PARTIAL set retired REPLACED whose base is retired for
--     a reason that lets that cause pay and was not made again - once (tg_plate_set_remake_base,
--     uk_plate_set_one_remake);
--   - a production order goes into production only with a PARTIAL set's base made too
--     (tg_production_order_plates_made);
--   - after the migration no live PARTIAL set rests on a base that was made again.
-- V20270420002800 (SOAT-CODE-9 #2-#5): the base is base_set_id, apart from based_on_set_id (the set a remake replaces):
--   - a remake of a set built on a base, and new plates at another workshop, keep that base; only the full set drops
--     it (tg_plate_set_remake_keeps_base);
--   - a production order is not started while any base of a line's chain is not made (ordering.plate_set_printing);
--   - a full set may replace a PARTIAL set whose base is expired (still IN_USE), the customer paying (REMAKE_WORN);
--   - a set is still needed - not retired with its SKU - while a live set built on it is
--     (plate_set_still_needed, tg_plate_set_sku_retired).
-- Each rule is attacked by the statement that breaks only it (expect_fail names the constraint or trigger, or a phrase
-- of its message, matched in the message or the error's constraint name). Uses the demo customer's SKUs DO, XANH and
-- MOC, the demo production order printing MOC and a workshop of its own that keeps nothing. Rolled back.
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

INSERT INTO warehouse.warehouse (id, name, status, prefix, address, map_unit, map_width, map_height, version, created_at)
VALUES (md5('qb:warehouse')::uuid, 'QA warehouse keeping nothing', 'ACTIVE', 'QBW', 'Somewhere', 'M', 50, 50, 0, NOW());
INSERT INTO ordering.workshop (id, warehouse_id, code, name, created_at)
VALUES (md5('qb:workshop')::uuid, md5('qb:warehouse')::uuid, 'XI-QBW', 'QA workshop keeping nothing', NOW());

CREATE TEMP TABLE qb_ref ON COMMIT DROP AS
SELECT (SELECT id FROM identity.app_user ORDER BY created_at, id LIMIT 1) AS user_id,
       md5('qb:workshop')::uuid AS workshop,
       -- A SKU outside DO, XANH and MOC with no set not made: one more revision, of no matter which customer.
       (SELECT c.sku FROM product.customer_skus c
         WHERE c.sku NOT IN ('LY-GIAY-DEMO-12OZ-DO', 'LY-GIAY-DEMO-12OZ-XANH', 'LY-GIAY-DEMO-12OZ-MOC')
           AND c.design_snapshot_id IS NOT NULL
           AND NOT EXISTS (SELECT 1 FROM ordering.plate_set_sku p JOIN ordering.plate_set s ON s.id = p.plate_set_id
                            WHERE p.sku = c.sku AND s.status = 'NOT_MADE')
         ORDER BY c.sku LIMIT 1) AS spare_sku;

-- A set of SKU sku_code, not made: NEW_DESIGN, or PARTIAL on base_label's set; with its SKU and CREATED row.
CREATE FUNCTION pg_temp.set_of(label TEXT, sku_code TEXT, base_label TEXT DEFAULT NULL) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$
        INSERT INTO ordering.plate_set (id, method_code, plate_reuse, plate_count, cost, cause, company_borne,
                                        origin_snapshot_id, base_set_id, status, entered_by, entered_at)
        SELECT md5(%1$L)::uuid, 'FLEXO', 'REUSABLE', %2$s, %3$s, %4$L, FALSE, c.design_snapshot_id, %5$s, 'NOT_MADE',
               (SELECT user_id FROM qb_ref), NOW()
          FROM product.customer_skus c WHERE c.sku = %6$L;
        INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku)
        SELECT md5(%1$L)::uuid, c.id, c.sku FROM product.customer_skus c WHERE c.sku = %6$L;
        INSERT INTO ordering.plate_set_change (id, plate_set_id, action, cost_after, changed_by, changed_at)
        SELECT gen_random_uuid(), md5(%1$L)::uuid, 'CREATED', 1, user_id, NOW() FROM qb_ref $f$,
        label, CASE WHEN base_label IS NULL THEN 4 ELSE 1 END, CASE WHEN base_label IS NULL THEN 1500000 ELSE 600000 END,
        CASE WHEN base_label IS NULL THEN 'NEW_DESIGN' ELSE 'PARTIAL' END,
        CASE WHEN base_label IS NULL THEN 'NULL' ELSE format('md5(%L)::uuid', base_label) END, sku_code)
$$;

-- Set label retired for kind (a person's reason for WORN, DAMAGED_OR_LOST_BY_WORKSHOP, OTHER), with its history row.
CREATE FUNCTION pg_temp.retire(label TEXT, kind TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT CASE WHEN kind IN ('REPLACED', 'SKU_RETIRED') THEN format($f$
        INSERT INTO ordering.plate_set_change (id, plate_set_id, action, changed_at)
        VALUES (gen_random_uuid(), md5(%1$L)::uuid, 'RETIRED', NOW());
        UPDATE ordering.plate_set SET status = 'RETIRED', retired_kind = %2$L, retired_at = NOW()
         WHERE id = md5(%1$L)::uuid $f$, label, kind)
    ELSE format($f$
        INSERT INTO ordering.plate_set_change (id, plate_set_id, action, note, changed_by, changed_at)
        SELECT gen_random_uuid(), md5(%1$L)::uuid, 'RETIRED', 'qa', user_id, NOW() FROM qb_ref;
        UPDATE ordering.plate_set SET status = 'RETIRED', retired_kind = %2$L, retired_reason = 'qa',
               retired_by = (SELECT user_id FROM qb_ref), retired_at = NOW()
         WHERE id = md5(%1$L)::uuid $f$, label, kind) END
$$;

-- Every live set of SKU sku_code retired REPLACED, with its history rows: a fresh start for a case of its own (one
-- workshop keeps one live set per SKU).
CREATE FUNCTION pg_temp.retire_live(sku_code TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$
        INSERT INTO ordering.plate_set_change (id, plate_set_id, action, changed_at)
        SELECT gen_random_uuid(), s.id, 'RETIRED', NOW()
          FROM ordering.plate_set s JOIN ordering.plate_set_sku p ON p.plate_set_id = s.id
         WHERE p.sku = %1$L AND s.status <> 'RETIRED';
        UPDATE ordering.plate_set s SET status = 'RETIRED', retired_kind = 'REPLACED', retired_at = NOW()
          FROM ordering.plate_set_sku p
         WHERE p.plate_set_id = s.id AND p.sku = %1$L AND s.status <> 'RETIRED' $f$, sku_code)
$$;

-- Set label made by the QA workshop today, with its MADE history row.
CREATE FUNCTION pg_temp.made(label TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$
        INSERT INTO ordering.plate_set_change (id, plate_set_id, action, holder_after, changed_by, changed_at)
        SELECT gen_random_uuid(), md5(%1$L)::uuid, 'MADE', workshop, user_id, NOW() FROM qb_ref;
        UPDATE ordering.plate_set SET status = 'IN_USE', holder_workshop_id = (SELECT workshop FROM qb_ref),
               made_on = CURRENT_DATE WHERE id = md5(%1$L)::uuid $f$, label)
$$;

-- A remake of base_label's set (or a full set of a PARTIAL one) for SKU sku_code, with its SKU and CREATED row;
-- on_base_label: the base it keeps printing with (a remake of a set built on one), none for a whole set or a full set.
CREATE FUNCTION pg_temp.remake(label TEXT, cause TEXT, base_label TEXT, sku_code TEXT, on_base_label TEXT DEFAULT NULL)
    RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$
        INSERT INTO ordering.plate_set (id, method_code, plate_reuse, plate_count, cost, cause, company_borne,
                                        based_on_set_id, base_set_id, status, entered_by, entered_at)
        SELECT md5(%1$L)::uuid, 'FLEXO', 'REUSABLE', 4, 1300000, %2$L, %2$L IN ('REMAKE_WORKSHOP', 'REMAKE_PRODUCER'),
               md5(%3$L)::uuid, %5$s, 'NOT_MADE', user_id, NOW() FROM qb_ref;
        INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku)
        SELECT md5(%1$L)::uuid, c.id, c.sku FROM product.customer_skus c WHERE c.sku = %4$L;
        INSERT INTO ordering.plate_set_change (id, plate_set_id, action, cost_after, changed_by, changed_at)
        SELECT gen_random_uuid(), md5(%1$L)::uuid, 'CREATED', 1300000, user_id, NOW() FROM qb_ref $f$,
        label, cause, base_label, sku_code,
        CASE WHEN on_base_label IS NULL THEN 'NULL' ELSE format('md5(%L)::uuid', on_base_label) END)
$$;

-- PARTIAL set label takes new_base_label's set as its base, with (or without) its BASE_ADOPTED row.
CREATE FUNCTION pg_temp.adopt(label TEXT, new_base_label TEXT, recorded BOOLEAN DEFAULT TRUE) RETURNS TEXT
    LANGUAGE sql AS $$
    SELECT CASE WHEN recorded THEN format($f$
        INSERT INTO ordering.plate_set_change (id, plate_set_id, action, note, changed_by, changed_at)
        SELECT gen_random_uuid(), md5(%1$L)::uuid, 'BASE_ADOPTED', 'qa', user_id, NOW() FROM qb_ref; $f$, label)
        ELSE '' END
        || format($f$
        UPDATE ordering.plate_set SET base_set_id = md5(%2$L)::uuid WHERE id = md5(%1$L)::uuid $f$,
        label, new_base_label)
$$;

-- ---- after the migration ------------------------------------------------------------------------------------------------

SELECT pg_temp.expect_true('PB0 no live PARTIAL set rests on a base that was made again',
    NOT EXISTS (SELECT 1 FROM ordering.plate_set p JOIN ordering.plate_set r ON r.based_on_set_id = p.base_set_id
                 WHERE p.status <> 'RETIRED'
                   AND r.cause IN ('REMAKE_EXPIRED', 'REMAKE_WORN', 'REMAKE_WORKSHOP')));
SELECT pg_temp.expect_true('PB0b every PARTIAL set names its base in base_set_id, and no PARTIAL set a set replaced',
    NOT EXISTS (SELECT 1 FROM ordering.plate_set p
                 WHERE p.cause = 'PARTIAL' AND (p.base_set_id IS NULL OR p.based_on_set_id IS NOT NULL)));
SELECT pg_temp.expect_true('PB0a no SKU is on a PARTIAL set and on its base',
    NOT EXISTS (SELECT 1 FROM ordering.plate_set p
                  JOIN ordering.plate_set_sku a ON a.plate_set_id = p.id
                  JOIN ordering.plate_set_sku b ON b.plate_set_id = p.base_set_id AND b.sku = a.sku));

-- ---- into production with a PARTIAL set's base made --------------------------------------------------------------------

CREATE TEMP TABLE qb_po ON COMMIT DROP AS
SELECT p.id, l.id AS line_id
  FROM ordering.production_order p
  JOIN ordering.production_order_line l ON l.production_order_id = p.id
 WHERE l.sku = 'LY-GIAY-DEMO-12OZ-MOC'
 ORDER BY p.code LIMIT 1;
SELECT pg_temp.expect_true('PB1 the demo seed prints MOC; a spare SKU', EXISTS (SELECT 1 FROM qb_po)
    AND (SELECT spare_sku IS NOT NULL FROM qb_ref));
ALTER TABLE ordering.production_order DISABLE TRIGGER tg_production_order;
ALTER TABLE ordering.production_order DISABLE TRIGGER tg_production_order_sample;
ALTER TABLE ordering.production_order_line DISABLE TRIGGER tg_production_order_line;
UPDATE ordering.production_order SET production_started_at = NULL, status = 'ACCEPTED'
 WHERE id = (SELECT id FROM qb_po);

SELECT pg_temp.expect_ok('PB2 MOC printing with a PARTIAL set, made, on a base of DO not made',
    pg_temp.set_of('qb:pb', 'LY-GIAY-DEMO-12OZ-DO') || ';' || pg_temp.set_of('qb:pm', 'LY-GIAY-DEMO-12OZ-MOC', 'qb:pb')
    || ';' || pg_temp.made('qb:pm') || $q$;
    UPDATE ordering.production_order_line SET plate_set_id = md5('qb:pm')::uuid WHERE id = (SELECT line_id FROM qb_po)
    $q$);
SELECT pg_temp.expect_true('PB2a the base is still needed while the revision built on it is to be printed (9-#4)',
    ordering.plate_set_still_needed(md5('qb:pb')::uuid));
SELECT pg_temp.expect_fail('PB3 into production while the PARTIAL set''s base is not made', 'the base of SKU', $q$
    UPDATE ordering.production_order SET production_started_at = NOW(), status = 'IN_PRODUCTION'
     WHERE id = (SELECT id FROM qb_po) $q$);
SELECT pg_temp.expect_ok('PB4 into production once the base is made there too',
    pg_temp.made('qb:pb') || $q$;
    UPDATE ordering.production_order SET production_started_at = NOW(), status = 'IN_PRODUCTION'
     WHERE id = (SELECT id FROM qb_po) $q$);
ALTER TABLE ordering.production_order ENABLE TRIGGER tg_production_order;
ALTER TABLE ordering.production_order ENABLE TRIGGER tg_production_order_sample;
ALTER TABLE ordering.production_order_line ENABLE TRIGGER tg_production_order_line;

-- ---- a PARTIAL set and its base share no SKU ---------------------------------------------------------------------------

SELECT pg_temp.expect_ok('PB5 a base of DO, and XANH printing with a PARTIAL set on it',
    pg_temp.set_of('qb:base', 'LY-GIAY-DEMO-12OZ-DO') || ';'
    || pg_temp.set_of('qb:p', 'LY-GIAY-DEMO-12OZ-XANH', 'qb:base'));
SELECT pg_temp.expect_fail('PB6 the PARTIAL set takes its base''s SKU', 'tg_plate_set_sku_not_on_base', $q$
    INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku)
    SELECT md5('qb:p')::uuid, c.id, c.sku FROM product.customer_skus c WHERE c.sku = 'LY-GIAY-DEMO-12OZ-DO' $q$);
SELECT pg_temp.expect_fail('PB7 the base takes its PARTIAL set''s SKU', 'tg_plate_set_sku_not_on_base', $q$
    INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku)
    SELECT md5('qb:base')::uuid, c.id, c.sku FROM product.customer_skus c WHERE c.sku = 'LY-GIAY-DEMO-12OZ-XANH' $q$);

-- ---- a PARTIAL set changes base only to its retired base's remake --------------------------------------------------------

SELECT pg_temp.expect_ok('PB8 a set of MOC that is no remake', pg_temp.set_of('qb:other', 'LY-GIAY-DEMO-12OZ-MOC'));
SELECT pg_temp.expect_fail('PB9 a PARTIAL set moved off a base still live', 'tg_plate_set_base_adopted',
    pg_temp.adopt('qb:p', 'qb:other'));
SELECT pg_temp.expect_fail('PB10 a set that is not PARTIAL changes base', 'tg_plate_set_transition', $q$
    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, note, changed_by, changed_at)
    SELECT gen_random_uuid(), md5('qb:other')::uuid, 'BASE_ADOPTED', 'qa', user_id, NOW() FROM qb_ref;
    UPDATE ordering.plate_set SET base_set_id = md5('qb:base')::uuid WHERE id = md5('qb:other')::uuid $q$);
SELECT pg_temp.expect_ok('PB11 the base worn out', pg_temp.retire('qb:base', 'WORN'));
SELECT pg_temp.expect_fail('PB12 a PARTIAL set moved onto a set that is not its base''s remake',
    'tg_plate_set_base_adopted', pg_temp.adopt('qb:p', 'qb:other'));
SELECT pg_temp.expect_fail('PB13 the base made again and the PARTIAL set left on the old one',
    'tg_plate_set_partial_follows_remake', pg_temp.remake('qb:r0', 'REMAKE_WORN', 'qb:base', 'LY-GIAY-DEMO-12OZ-DO'));
SELECT pg_temp.expect_fail('PB14 the remake adopted without its history row', 'tg_plate_set_change_recorded',
    pg_temp.remake('qb:r1', 'REMAKE_WORN', 'qb:base', 'LY-GIAY-DEMO-12OZ-DO') || ';'
    || pg_temp.adopt('qb:p', 'qb:r1', FALSE));
SELECT pg_temp.expect_fail('PB15 a PARTIAL set retired and moved in one step', 'tg_plate_set_base_adopted',
    pg_temp.remake('qb:r2', 'REMAKE_WORN', 'qb:base', 'LY-GIAY-DEMO-12OZ-DO') || $q$;
    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, note, changed_by, changed_at)
    SELECT gen_random_uuid(), md5('qb:p')::uuid, a, 'qa', user_id, NOW() FROM qb_ref,
           unnest(ARRAY['RETIRED', 'BASE_ADOPTED']) a;
    UPDATE ordering.plate_set SET status = 'RETIRED', retired_kind = 'REPLACED', retired_at = NOW(),
           base_set_id = md5('qb:r2')::uuid WHERE id = md5('qb:p')::uuid $q$);
SELECT pg_temp.expect_ok('PB16 the base made again, and its PARTIAL set takes it, in one transaction',
    pg_temp.remake('qb:r', 'REMAKE_WORN', 'qb:base', 'LY-GIAY-DEMO-12OZ-DO') || ';' || pg_temp.adopt('qb:p', 'qb:r'));
SELECT pg_temp.expect_true('PB16a the PARTIAL set rests on the remake',
    (SELECT base_set_id = md5('qb:r')::uuid FROM ordering.plate_set WHERE id = md5('qb:p')::uuid));
SELECT pg_temp.expect_fail('PB17 the remade base takes the PARTIAL set''s SKU', 'tg_plate_set_sku_not_on_base', $q$
    INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku)
    SELECT md5('qb:r')::uuid, c.id, c.sku FROM product.customer_skus c WHERE c.sku = 'LY-GIAY-DEMO-12OZ-XANH' $q$);
SELECT pg_temp.expect_fail('PB18 a PARTIAL set born on a base that was made again',
    'tg_plate_set_partial_follows_remake', pg_temp.set_of('qb:late', (SELECT spare_sku FROM qb_ref), 'qb:base'));

-- ---- "làm đủ bộ" -------------------------------------------------------------------------------------------------------

SELECT pg_temp.expect_fail('PB19 a full set of a PARTIAL set still live', 'tg_plate_set_remake_base',
    pg_temp.remake('qb:f0', 'REMAKE_WORN', 'qb:p', 'LY-GIAY-DEMO-12OZ-XANH'));
SELECT pg_temp.expect_fail('PB20 a full set of a PARTIAL set whose base, made again, is live', 'tg_plate_set_remake_base',
    pg_temp.retire('qb:p', 'REPLACED') || ';' || pg_temp.remake('qb:f1', 'REMAKE_WORN', 'qb:p',
        'LY-GIAY-DEMO-12OZ-XANH'));
SELECT pg_temp.expect_ok('PB21 the PARTIAL set of XANH retired by hand', pg_temp.retire('qb:p', 'OTHER'));

SELECT pg_temp.expect_ok('PB22 a base of MOC lost by the workshop, XANH printing with a PARTIAL set on it',
    pg_temp.retire('qb:other', 'REPLACED') || ';' || pg_temp.set_of('qb:base2', 'LY-GIAY-DEMO-12OZ-MOC') || ';'
    || pg_temp.set_of('qb:q', 'LY-GIAY-DEMO-12OZ-XANH', 'qb:base2') || ';'
    || pg_temp.retire('qb:base2', 'DAMAGED_OR_LOST_BY_WORKSHOP'));
SELECT pg_temp.expect_fail('PB23 the customer pays the full set of a base the workshop lost',
    'tg_plate_set_remake_base', pg_temp.retire('qb:q', 'REPLACED') || ';'
    || pg_temp.remake('qb:f2', 'REMAKE_WORN', 'qb:q', 'LY-GIAY-DEMO-12OZ-XANH'));
SELECT pg_temp.expect_fail('PB24 a full set the company does not bear, as the workshop''s fault',
    'ck_plate_set_company_borne', pg_temp.retire('qb:q', 'REPLACED') || ';'
    || replace(pg_temp.remake('qb:f3', 'REMAKE_WORKSHOP', 'qb:q', 'LY-GIAY-DEMO-12OZ-XANH'),
               '''REMAKE_WORKSHOP'' IN (''REMAKE_WORKSHOP'', ''REMAKE_PRODUCER'')', 'FALSE'));
SELECT pg_temp.expect_ok('PB25 the full set of XANH, the company bearing it, replacing the PARTIAL set',
    pg_temp.retire('qb:q', 'REPLACED') || ';' || pg_temp.remake('qb:f', 'REMAKE_WORKSHOP', 'qb:q',
        'LY-GIAY-DEMO-12OZ-XANH'));
SELECT pg_temp.expect_fail('PB26 a second full set of the same PARTIAL set', 'uk_plate_set_one_remake',
    pg_temp.retire('qb:f', 'REPLACED') || ';' || pg_temp.remake('qb:f4', 'REMAKE_WORKSHOP', 'qb:q',
        'LY-GIAY-DEMO-12OZ-XANH'));
SELECT pg_temp.expect_ok('PB27 the parent''s base still made again afterwards: no PARTIAL set left to follow it',
    pg_temp.remake('qb:r3', 'REMAKE_WORKSHOP', 'qb:base2', 'LY-GIAY-DEMO-12OZ-MOC'));
SELECT pg_temp.expect_true('PB27a the full set rests on the PARTIAL set it replaced, as any remake on its set',
    (SELECT based_on_set_id = md5('qb:q')::uuid AND base_set_id IS NULL AND cause = 'REMAKE_WORKSHOP'
       AND company_borne AND origin_snapshot_id IS NULL AND fee_order_id IS NULL
       FROM ordering.plate_set WHERE id = md5('qb:f')::uuid));

-- ---- a set made from a set built on a base keeps that base (SOAT-CODE-9 #2) ---------------------------------------------

SELECT pg_temp.expect_ok('PB28 a base of DO in use, and the PARTIAL set of XANH on it, worn out',
    pg_temp.retire_live('LY-GIAY-DEMO-12OZ-DO') || ';' || pg_temp.retire_live('LY-GIAY-DEMO-12OZ-XANH') || ';'
    || pg_temp.set_of('qb:b5', 'LY-GIAY-DEMO-12OZ-DO') || ';' || pg_temp.made('qb:b5') || ';'
    || pg_temp.set_of('qb:p5', 'LY-GIAY-DEMO-12OZ-XANH', 'qb:b5') || ';' || pg_temp.made('qb:p5') || ';'
    || pg_temp.retire('qb:p5', 'WORN'));
-- Whether stmt is accepted, deferred checks included; every change undone.
CREATE FUNCTION pg_temp.accepted(stmt TEXT) RETURNS BOOLEAN LANGUAGE plpgsql AS $$
DECLARE
    ok BOOLEAN := FALSE;
BEGIN
    BEGIN
        EXECUTE stmt;
        SET CONSTRAINTS ALL IMMEDIATE;
        ok := TRUE;
        RAISE EXCEPTION 'qa-undo';
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM <> 'qa-undo' THEN
            RAISE NOTICE 'refused: %', SQLERRM;
        END IF;
    END;
    SET CONSTRAINTS ALL DEFERRED;
    RETURN ok;
END $$;

SELECT pg_temp.expect_true('PB29 SOAT-CODE-12 F7: its remake on no base is the full set, its own plates whole',
    pg_temp.accepted(pg_temp.remake('qb:p5r0', 'REMAKE_WORN', 'qb:p5', 'LY-GIAY-DEMO-12OZ-XANH')));
SELECT pg_temp.expect_true('PB29a F7: the base made again after the PARTIAL set wore out - its remake is born on the '
    || 'base in force', pg_temp.accepted(pg_temp.retire('qb:b5', 'WORN') || ';'
        || pg_temp.remake('qb:b5r', 'REMAKE_WORN', 'qb:b5', 'LY-GIAY-DEMO-12OZ-DO') || ';'
        || pg_temp.remake('qb:p5r9', 'REMAKE_WORN', 'qb:p5', 'LY-GIAY-DEMO-12OZ-XANH', 'qb:b5r')));
SELECT pg_temp.expect_fail('PB29b F7: never on a set that is not the base, nor its chain of remakes',
    'tg_plate_set_remake_keeps_base', pg_temp.retire('qb:b5', 'WORN') || ';'
        || pg_temp.remake('qb:b5r', 'REMAKE_WORN', 'qb:b5', 'LY-GIAY-DEMO-12OZ-DO') || ';'
        || pg_temp.remake('qb:p5r8', 'REMAKE_WORN', 'qb:p5', 'LY-GIAY-DEMO-12OZ-XANH', 'qb:pb'));
SELECT pg_temp.expect_fail('PB30 its remake prints on another base', 'tg_plate_set_remake_keeps_base',
    pg_temp.remake('qb:p5r1', 'REMAKE_WORN', 'qb:p5', 'LY-GIAY-DEMO-12OZ-XANH', 'qb:pb'));
SELECT pg_temp.expect_ok('PB31 its remake keeps the base', pg_temp.remake('qb:p5r', 'REMAKE_WORN', 'qb:p5',
    'LY-GIAY-DEMO-12OZ-XANH', 'qb:b5'));
SELECT pg_temp.expect_fail('PB32 new plates at another workshop of a set built on a base, on no base',
    'tg_plate_set_remake_keeps_base', pg_temp.made('qb:p5r') || ';'
    || pg_temp.remake('qb:p5n0', 'REMAKE_PRODUCER', 'qb:p5r', 'LY-GIAY-DEMO-12OZ-XANH'));
SELECT pg_temp.expect_ok('PB33 new plates at another workshop keep the base', pg_temp.made('qb:p5r') || ';'
    || pg_temp.remake('qb:p5n', 'REMAKE_PRODUCER', 'qb:p5r', 'LY-GIAY-DEMO-12OZ-XANH', 'qb:b5'));
SELECT pg_temp.expect_true('PB33a every set built on DO''s base reads it in its printing chain',
    (SELECT array_agg(id ORDER BY depth) FROM ordering.plate_set_printing(md5('qb:p5n')::uuid))
        = ARRAY[md5('qb:p5n')::uuid, md5('qb:b5')::uuid]);

-- ---- a full set on an expired base: the customer's (SOAT-CODE-9 #5) ---------------------------------------------------

SELECT pg_temp.expect_ok('PB34 a base of MOC in use, the PARTIAL set of the spare SKU on it, replaced',
    pg_temp.retire_live('LY-GIAY-DEMO-12OZ-MOC') || ';' || pg_temp.retire_live((SELECT spare_sku FROM qb_ref)) || ';'
    || pg_temp.set_of('qb:b6', 'LY-GIAY-DEMO-12OZ-MOC') || ';' || pg_temp.made('qb:b6') || ';'
    || pg_temp.set_of('qb:p6', (SELECT spare_sku FROM qb_ref), 'qb:b6') || ';' || pg_temp.retire('qb:p6', 'REPLACED'));
SELECT pg_temp.expect_fail('PB35 the company bears the full set of a base still in use', 'tg_plate_set_remake_base',
    pg_temp.remake('qb:f6w', 'REMAKE_WORKSHOP', 'qb:p6', (SELECT spare_sku FROM qb_ref)));
SELECT pg_temp.expect_ok('PB36 the customer''s full set of a base still in use (expired: Java says when)',
    pg_temp.remake('qb:f6', 'REMAKE_WORN', 'qb:p6', (SELECT spare_sku FROM qb_ref)));

ROLLBACK;
