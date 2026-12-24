-- =============================================================================
-- Adversarial checks of the plate price list and of what a listed price does to a plate set (owner decision 2026-12-23,
-- V20270422000530, V20270422000540, V20270422000550):
--   - one price per method, and one per method and print product type; above 0; what it is for never changes;
--   - its history says a create, a change or a removal, each with the figures that kind has; append-only;
--   - the Sales Manager writes the list, Sales Staff, the coordinator and the accountant read it;
--   - a plate set may have no cost yet, whatever it was made for, never 0; its unit price times its plates is its cost;
--   - a unit price moves under the rule of the cost - not made, made for every run, or the first one - and each change
--     needs its history row.
-- Each rule is attacked by the statement that breaks only it (expect_fail names the constraint or trigger). Uses the
-- demo SKU XANH, whose live sets are retired first. Rolled back.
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
       (SELECT id FROM product.print_product_types ORDER BY code LIMIT 1) AS type_id,
       (SELECT id FROM ordering.workshop ORDER BY code LIMIT 1) AS workshop_a;

-- ---- the demo seed ----------------------------------------------------------------------------------------------------

SELECT pg_temp.expect_true('L0 every demo method in use has a general price',
    NOT EXISTS (SELECT 1 FROM ordering.plate_set s
                 WHERE s.status <> 'RETIRED'
                   AND NOT EXISTS (SELECT 1 FROM ordering.plate_price p
                                    WHERE p.method_code = s.method_code AND p.print_product_type_id IS NULL)));
SELECT pg_temp.expect_true('L0a no live demo set waits for a price',
    NOT EXISTS (SELECT 1 FROM ordering.plate_set s
                 WHERE s.status <> 'RETIRED' AND s.cost IS NULL AND s.plate_count > 0));
SELECT pg_temp.expect_true('L0b every price has the CREATE row it began with',
    NOT EXISTS (SELECT 1 FROM ordering.plate_price p
                 WHERE NOT EXISTS (SELECT 1 FROM ordering.plate_price_change c
                                    WHERE c.plate_price_id = p.id AND c.action = 'CREATE')));

-- ---- who may (V20270422000550) ----------------------------------------------------------------------------------------

SELECT pg_temp.expect_true('L1 the Sales Manager and the system admin write the list, nobody else',
    (SELECT array_agg(DISTINCT r.code::text ORDER BY r.code::text)
       FROM identity.role_permission rp JOIN identity.app_role r ON r.id = rp.role_id
       JOIN identity.permission p ON p.id = rp.permission_id
      WHERE p.resource = 'sales-plate-prices' AND p.action = 'UPDATE') = ARRAY['SALES_MANAGER', 'SYSTEM_ADMIN']);
SELECT pg_temp.expect_true('L1a Sales, the coordinator and the accountant read it',
    (SELECT array_agg(DISTINCT r.code::text ORDER BY r.code::text)
       FROM identity.role_permission rp JOIN identity.app_role r ON r.id = rp.role_id
       JOIN identity.permission p ON p.id = rp.permission_id
      WHERE p.resource = 'sales-plate-prices' AND p.action = 'READ')
    = ARRAY['ACCOUNTANT', 'PRODUCTION_COORDINATOR', 'SALES_MANAGER', 'SALES_STAFF', 'SYSTEM_ADMIN']);

-- ---- a price ----------------------------------------------------------------------------------------------------------

DELETE FROM ordering.plate_price;

CREATE FUNCTION pg_temp.price(label TEXT, unit_price TEXT, type_id TEXT DEFAULT 'NULL', method TEXT DEFAULT 'FLEXO')
    RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$
        INSERT INTO ordering.plate_price (id, method_code, print_product_type_id, unit_price, updated_by)
        SELECT md5(%L)::uuid, %L, %s, %s, user_id FROM qa_ref $f$, label, method, type_id, unit_price)
$$;

SELECT pg_temp.expect_ok('L2 a price for every product type', pg_temp.price('qa-pp:a', '500000'));
SELECT pg_temp.expect_ok('L2a and one for a product type', pg_temp.price('qa-pp:b', '700000', 'type_id'));
SELECT pg_temp.expect_fail('L3 a second general price: NULL is one type, not many', 'uk_plate_price_key',
    pg_temp.price('qa-pp:c', '600000'));
SELECT pg_temp.expect_fail('L3a a second price for a product type', 'uk_plate_price_key',
    pg_temp.price('qa-pp:d', '600000', 'type_id'));
SELECT pg_temp.expect_fail('L4 a price of 0', 'ck_plate_price_unit_price',
    pg_temp.price('qa-pp:e', '0', 'NULL', 'OFFSET'));
SELECT pg_temp.expect_fail('L4a a price beyond what a set can cost', 'ck_plate_price_unit_price',
    pg_temp.price('qa-pp:f', '1000000000001', 'NULL', 'OFFSET'));
SELECT pg_temp.expect_fail('L5 a method that does not exist', 'fk_plate_price_method',
    pg_temp.price('qa-pp:g', '500000', 'NULL', 'NO-SUCH-METHOD'));
SELECT pg_temp.expect_fail('L6 a general price made one type''s', 'tg_plate_price_key_frozen', $q$
    UPDATE ordering.plate_price SET print_product_type_id = (SELECT type_id FROM qa_ref), method_code = method_code
     WHERE id = md5('qa-pp:a')::uuid $q$);
SELECT pg_temp.expect_fail('L6a a price moved to another method', 'tg_plate_price_key_frozen', $q$
    UPDATE ordering.plate_price SET method_code = 'OFFSET' WHERE id = md5('qa-pp:a')::uuid $q$);
SELECT pg_temp.expect_ok('L6b the figure itself changes', $q$
    UPDATE ordering.plate_price SET unit_price = 520000 WHERE id = md5('qa-pp:a')::uuid $q$);

-- ---- its history ------------------------------------------------------------------------------------------------------

CREATE FUNCTION pg_temp.logged(label TEXT, action TEXT, price_before TEXT, price_after TEXT, note TEXT DEFAULT 'NULL')
    RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$
        INSERT INTO ordering.plate_price_change (id, plate_price_id, action, method_code, unit_price_before,
                                                 unit_price_after, note, changed_by, changed_at)
        SELECT md5(%L)::uuid, md5('qa-pp:a')::uuid, %L, 'FLEXO', %s, %s, %s, user_id, NOW() FROM qa_ref $f$,
        label, action, price_before, price_after, note)
$$;

SELECT pg_temp.expect_ok('L7 a change, before and after', pg_temp.logged('qa-pc:a', 'UPDATE', '500000', '520000'));
SELECT pg_temp.expect_fail('L7a a change that changes nothing', 'ck_plate_price_change_shape',
    pg_temp.logged('qa-pc:b', 'UPDATE', '500000', '500000'));
SELECT pg_temp.expect_fail('L7b a creation with a price before', 'ck_plate_price_change_shape',
    pg_temp.logged('qa-pc:c', 'CREATE', '500000', '520000'));
SELECT pg_temp.expect_fail('L7c a removal with a price after', 'ck_plate_price_change_shape',
    pg_temp.logged('qa-pc:d', 'DELETE', '500000', '520000'));
SELECT pg_temp.expect_fail('L7d a change of no known kind', 'ck_plate_price_change_action',
    pg_temp.logged('qa-pc:e', 'RAISE', '500000', '520000'));
SELECT pg_temp.expect_fail('L7e a creation at 0', 'ck_plate_price_change_values',
    pg_temp.logged('qa-pc:f', 'CREATE', 'NULL', '0'));
SELECT pg_temp.expect_fail('L7f a blank note', 'ck_plate_price_change_note',
    pg_temp.logged('qa-pc:g', 'CREATE', 'NULL', '500000', $n$' '$n$));
SELECT pg_temp.expect_fail('L8 a history row edited', 'append-only', $q$
    UPDATE ordering.plate_price_change SET note = 'x' WHERE id = md5('qa-pc:a')::uuid $q$);
SELECT pg_temp.expect_fail('L8a a history row deleted', 'append-only', $q$
    DELETE FROM ordering.plate_price_change WHERE id = md5('qa-pc:a')::uuid $q$);
SELECT pg_temp.expect_ok('L9 a price removed keeps its history', $q$
    DELETE FROM ordering.plate_price WHERE id = md5('qa-pp:a')::uuid $q$);
SELECT pg_temp.expect_true('L9a the row is still there',
    EXISTS (SELECT 1 FROM ordering.plate_price_change WHERE plate_price_id = md5('qa-pp:a')::uuid));

-- ---- a plate set's cost and unit price --------------------------------------------------------------------------------

-- A new design's set of XANH, two plates, every live one of the SKU retired first (triggers off for that alone).
CREATE FUNCTION pg_temp.xanh(label TEXT, cost TEXT, unit_price TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$
        ALTER TABLE ordering.plate_set DISABLE TRIGGER USER;
        UPDATE ordering.plate_set s SET status = 'RETIRED', retired_kind = 'REPLACED', retired_at = NOW()
          FROM ordering.plate_set_sku p
         WHERE p.plate_set_id = s.id AND p.sku = 'LY-GIAY-DEMO-12OZ-XANH' AND s.status <> 'RETIRED';
        ALTER TABLE ordering.plate_set ENABLE TRIGGER USER;
        INSERT INTO ordering.plate_set (id, method_code, plate_reuse, plate_count, cost, unit_price, cause,
                                        company_borne, origin_snapshot_id, status, entered_by, entered_at)
        SELECT md5(%L)::uuid, 'FLEXO', 'REUSABLE', 2, %s, %s, 'NEW_DESIGN', FALSE, c.design_snapshot_id, 'NOT_MADE',
               (SELECT user_id FROM qa_ref), NOW()
          FROM product.customer_skus c WHERE c.sku = 'LY-GIAY-DEMO-12OZ-XANH';
        INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku)
        SELECT md5(%L)::uuid, c.id, c.sku FROM product.customer_skus c WHERE c.sku = 'LY-GIAY-DEMO-12OZ-XANH' $f$,
        label, cost, unit_price, label)
$$;

-- Set label changed as said, its COST_CORRECTED row written first when recorded.
CREATE FUNCTION pg_temp.priced(label TEXT, assignments TEXT, recorded BOOLEAN DEFAULT TRUE) RETURNS TEXT
    LANGUAGE sql AS $$
    SELECT CASE WHEN recorded THEN format($f$
        INSERT INTO ordering.plate_set_change (id, plate_set_id, action, cost_after, note, changed_by, changed_at)
        SELECT gen_random_uuid(), md5(%L)::uuid, 'COST_CORRECTED', 1000000, 'qa', user_id, NOW() FROM qa_ref; $f$,
        label) ELSE '' END
        || format($f$ UPDATE ordering.plate_set SET %s WHERE id = md5(%L)::uuid $f$, assignments, label)
$$;

CREATE FUNCTION pg_temp.made(label TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$
        INSERT INTO ordering.plate_set_change (id, plate_set_id, action, holder_after, changed_by, changed_at)
        SELECT gen_random_uuid(), md5(%L)::uuid, 'MADE', workshop_a, user_id, NOW() FROM qa_ref;
        UPDATE ordering.plate_set SET status = 'IN_USE', holder_workshop_id = (SELECT workshop_a FROM qa_ref),
               made_on = CURRENT_DATE WHERE id = md5(%L)::uuid $f$, label, label)
$$;

SELECT pg_temp.expect_fail('S1 a unit price that is not the cost', 'ck_plate_set_unit_price',
    pg_temp.xanh('qa-pu:a', '1000001', '500000'));
SELECT pg_temp.expect_fail('S2 a unit price of a set with no cost', 'ck_plate_set_unit_price',
    pg_temp.xanh('qa-pu:b', 'NULL', '500000'));
SELECT pg_temp.expect_fail('S3 a unit price of 0', 'ck_plate_set_unit_price',
    pg_temp.xanh('qa-pu:c', '1000000', '0'));
SELECT pg_temp.expect_fail('S4 a set at no cost, which is not a set with none', 'ck_plate_set_cost',
    pg_temp.xanh('qa-pu:d', '0', 'NULL'));
SELECT pg_temp.expect_ok('S5 a new design''s set priced by the list', pg_temp.xanh('qa-pu:e', '1000000', '500000'));
SELECT pg_temp.expect_ok('S6 one with no price yet', pg_temp.xanh('qa-pu:f', 'NULL', 'NULL'));

SELECT pg_temp.expect_fail('S7 priced without its history row', 'tg_plate_set_change_recorded',
    pg_temp.priced('qa-pu:f', 'cost = 1000000, unit_price = 500000', FALSE));
SELECT pg_temp.expect_ok('S8 priced when the list has a price', pg_temp.priced('qa-pu:f',
    'cost = 1000000, unit_price = 500000'));
SELECT pg_temp.expect_fail('S9 its cost moved and not its unit price', 'ck_plate_set_unit_price',
    pg_temp.priced('qa-pu:f', 'cost = 1200000'));
SELECT pg_temp.expect_ok('S10 the price changed while it is not made', pg_temp.priced('qa-pu:f',
    'cost = 1200000, unit_price = 600000'));
SELECT pg_temp.expect_fail('S11 its cost taken away again', 'tg_plate_set_transition',
    pg_temp.priced('qa-pu:f', 'cost = NULL, unit_price = NULL'));
SELECT pg_temp.expect_ok('S12 corrected by hand: off the list', pg_temp.priced('qa-pu:f',
    'cost = 1100000, unit_price = NULL'));

SELECT pg_temp.expect_ok('S13 made with no price', pg_temp.xanh('qa-pu:g', 'NULL', 'NULL') || ';'
    || pg_temp.made('qa-pu:g'));
SELECT pg_temp.expect_ok('S14 and priced afterwards, its first cost', pg_temp.priced('qa-pu:g',
    'cost = 1000000, unit_price = 500000'));
SELECT pg_temp.expect_fail('S15 a made set moved by a changed price', 'tg_plate_set_transition',
    pg_temp.priced('qa-pu:g', 'cost = 1200000, unit_price = 600000'));
SELECT pg_temp.expect_fail('S16 a made set taken off the list, its cost kept', 'tg_plate_set_transition',
    pg_temp.priced('qa-pu:g', 'unit_price = NULL'));
SELECT pg_temp.expect_ok('S17 a set with no price, replaced by another before it was priced',
    pg_temp.xanh('qa-pu:h', 'NULL', 'NULL'));
SELECT pg_temp.expect_ok('S17a the one in its place', pg_temp.xanh('qa-pu:i', 'NULL', 'NULL'));
SELECT pg_temp.expect_fail('S17b the retired one priced', 'tg_plate_set_transition',
    pg_temp.priced('qa-pu:h', 'cost = 1000000, unit_price = 500000'));

ROLLBACK;
