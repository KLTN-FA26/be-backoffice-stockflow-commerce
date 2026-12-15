-- =============================================================================
-- Adversarial checks of the pricing settings (pricing plan 2026-12-03 sections 1 and 3, Q6; migrations
-- ordering_price_approval_setting, ordering_plate_fee_default, identity_pricing_settings_permissions):
--   - the price-approval threshold is gone with B2.3 (a price is measured against its margin band, ADR-0021);
--   - a default plate fee is whole VND 0 or more, for 1..12 colours or any, with its own VAT rate in [0, 100) or none,
--     one row per (product or every product, colours or any) - nulls included - and goes when its product goes;
--   - its log rows have the shape of their action (CREATE: no before; DELETE: no after; UPDATE: something moved),
--     and are append-only;
--   - sales-pricing-settings:READ is held by SALES_STAFF, SALES_MANAGER and SYSTEM_ADMIN, :UPDATE by the last two only.
-- Each rule is attacked by the statement that breaks only it (expect_fail_by names the rule). Needs a user and a
-- product. Rolled back at the end.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;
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
SELECT (SELECT id FROM identity.app_user ORDER BY id LIMIT 1) AS user_id,
       (SELECT id FROM product.products ORDER BY id LIMIT 1) AS product_id;

SELECT pg_temp.expect_true('P0 a user and a product exist',
    (SELECT user_id IS NOT NULL AND product_id IS NOT NULL FROM qa_ref));

-- ---- the threshold (Q6) is gone (B2.3, V20270420001100) ------------------------------------------------------------

SELECT pg_temp.expect_true('T1 the price-approval threshold and its log are dropped',
    to_regclass('ordering.price_approval_setting') IS NULL
    AND to_regclass('ordering.price_approval_setting_change') IS NULL);

-- ---- default plate fees (section 3) -----------------------------------------------------------------------------------

DELETE FROM ordering.plate_fee_default;

SELECT pg_temp.expect_fail_by('F1 a negative plate fee', 'ck_plate_fee_default_amount', $q$
    INSERT INTO ordering.plate_fee_default (id, amount, updated_by)
    SELECT gen_random_uuid(), -1, user_id FROM qa_ref $q$);
SELECT pg_temp.expect_fail_by('F2 a plate fee in part dong', 'ck_plate_fee_default_amount', $q$
    INSERT INTO ordering.plate_fee_default (id, amount, updated_by)
    SELECT gen_random_uuid(), 100.5, user_id FROM qa_ref $q$);
SELECT pg_temp.expect_fail_by('F3 0 colours', 'ck_plate_fee_default_colours', $q$
    INSERT INTO ordering.plate_fee_default (id, colour_count, amount, updated_by)
    SELECT gen_random_uuid(), 0, 1, user_id FROM qa_ref $q$);
SELECT pg_temp.expect_fail_by('F4 13 colours', 'ck_plate_fee_default_colours', $q$
    INSERT INTO ordering.plate_fee_default (id, colour_count, amount, updated_by)
    SELECT gen_random_uuid(), 13, 1, user_id FROM qa_ref $q$);
SELECT pg_temp.expect_fail_by('F5 a VAT rate of 100 %', 'ck_plate_fee_default_tax_rate', $q$
    INSERT INTO ordering.plate_fee_default (id, amount, tax_rate, updated_by)
    SELECT gen_random_uuid(), 1, 100, user_id FROM qa_ref $q$);
SELECT pg_temp.expect_fail_by('F6 a product that does not exist', 'fk_plate_fee_default_product', $q$
    INSERT INTO ordering.plate_fee_default (id, product_id, amount, updated_by)
    SELECT gen_random_uuid(), gen_random_uuid(), 1, user_id FROM qa_ref $q$);
SELECT pg_temp.expect_fail_by('F7 kept by nobody', 'updated_by', $q$
    INSERT INTO ordering.plate_fee_default (id, amount, updated_by) VALUES (gen_random_uuid(), 1, NULL) $q$);
SELECT pg_temp.expect_ok('F8 four rows of different specificity, 0 VND allowed', $q$
    INSERT INTO ordering.plate_fee_default (id, product_id, colour_count, amount, tax_rate, updated_by)
    SELECT gen_random_uuid(), p, c, a, r, user_id FROM qa_ref,
           (VALUES (NULL::uuid, NULL::smallint, 500000, NULL::numeric), (NULL, 2, 600000, 8),
                   ((SELECT product_id FROM qa_ref), NULL, 0, NULL),
                   ((SELECT product_id FROM qa_ref), 2, 800000, 10)) v(p, c, a, r) $q$);
SELECT pg_temp.expect_fail_by('F9 every product, any colours, twice (nulls do not escape the key)',
    'uk_plate_fee_default_key', $q$
    INSERT INTO ordering.plate_fee_default (id, amount, updated_by)
    SELECT gen_random_uuid(), 1, user_id FROM qa_ref $q$);
SELECT pg_temp.expect_fail_by('F10 the same product and colours twice', 'uk_plate_fee_default_key', $q$
    INSERT INTO ordering.plate_fee_default (id, product_id, colour_count, amount, updated_by)
    SELECT gen_random_uuid(), product_id, 2, 1, user_id FROM qa_ref $q$);

SELECT pg_temp.expect_fail_by('F11 a log CREATE with a before', 'ck_plate_fee_default_change_shape', $q$
    INSERT INTO ordering.plate_fee_default_change (id, plate_fee_default_id, action, amount_before, amount_after,
                                                   changed_at, changed_by)
    SELECT gen_random_uuid(), gen_random_uuid(), 'CREATE', 1, 2, NOW(), user_id FROM qa_ref $q$);
SELECT pg_temp.expect_fail_by('F12 a log DELETE with an after', 'ck_plate_fee_default_change_shape', $q$
    INSERT INTO ordering.plate_fee_default_change (id, plate_fee_default_id, action, amount_before, amount_after,
                                                   changed_at, changed_by)
    SELECT gen_random_uuid(), gen_random_uuid(), 'DELETE', 1, 2, NOW(), user_id FROM qa_ref $q$);
SELECT pg_temp.expect_fail_by('F13 a log UPDATE that moves nothing', 'ck_plate_fee_default_change_shape', $q$
    INSERT INTO ordering.plate_fee_default_change (id, plate_fee_default_id, action, amount_before, amount_after,
                                                   tax_rate_before, tax_rate_after, changed_at, changed_by)
    SELECT gen_random_uuid(), gen_random_uuid(), 'UPDATE', 1, 1, 8, 8, NOW(), user_id FROM qa_ref $q$);
SELECT pg_temp.expect_fail_by('F14 a log action that is not one', 'ck_plate_fee_default_change_action', $q$
    INSERT INTO ordering.plate_fee_default_change (id, plate_fee_default_id, action, amount_after, changed_at,
                                                   changed_by)
    SELECT gen_random_uuid(), gen_random_uuid(), 'MERGE', 1, NOW(), user_id FROM qa_ref $q$);
SELECT pg_temp.expect_fail_by('F15 a log row with a negative amount', 'ck_plate_fee_default_change_values', $q$
    INSERT INTO ordering.plate_fee_default_change (id, plate_fee_default_id, action, amount_after, changed_at,
                                                   changed_by)
    SELECT gen_random_uuid(), gen_random_uuid(), 'CREATE', -1, NOW(), user_id FROM qa_ref $q$);
SELECT pg_temp.expect_ok('F16 an UPDATE that moves only the VAT rate is a change', $q$
    INSERT INTO ordering.plate_fee_default_change (id, plate_fee_default_id, action, amount_before, amount_after,
                                                   tax_rate_before, tax_rate_after, changed_at, changed_by)
    SELECT md5('qa:pricing:plate-change')::uuid, gen_random_uuid(), 'UPDATE', 1, 1, NULL, 8, NOW(), user_id
      FROM qa_ref $q$);
SELECT pg_temp.expect_fail_by('F17 a log row updated', 'append-only', $q$
    UPDATE ordering.plate_fee_default_change SET note = 'x' WHERE id = md5('qa:pricing:plate-change')::uuid $q$);
SELECT pg_temp.expect_fail_by('F18 a log row deleted', 'append-only', $q$
    DELETE FROM ordering.plate_fee_default_change WHERE id = md5('qa:pricing:plate-change')::uuid $q$);

-- ---- permissions ------------------------------------------------------------------------------------------------------

SELECT pg_temp.expect_true('G1 sales-pricing-settings:READ is held by SALES_STAFF, SALES_MANAGER and SYSTEM_ADMIN',
    (SELECT array_agg(r.code ORDER BY r.code) FROM identity.role_permission rp
       JOIN identity.app_role r ON r.id = rp.role_id JOIN identity.permission p ON p.id = rp.permission_id
      WHERE p.code = 'sales-pricing-settings:READ')
    = ARRAY['SALES_MANAGER', 'SALES_STAFF', 'SYSTEM_ADMIN']::varchar[]);
SELECT pg_temp.expect_true('G2 sales-pricing-settings:UPDATE is held by SALES_MANAGER and SYSTEM_ADMIN only',
    (SELECT array_agg(r.code ORDER BY r.code) FROM identity.role_permission rp
       JOIN identity.app_role r ON r.id = rp.role_id JOIN identity.permission p ON p.id = rp.permission_id
      WHERE p.code = 'sales-pricing-settings:UPDATE')
    = ARRAY['SALES_MANAGER', 'SYSTEM_ADMIN']::varchar[]);

ROLLBACK;
