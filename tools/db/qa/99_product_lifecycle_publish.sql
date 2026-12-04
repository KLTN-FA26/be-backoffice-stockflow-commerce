-- =============================================================================
-- The product lifecycle without approval (V20270316000100; kltn-docs 01 §5, 13 BR-19, 12 BR-02, chốt lại 2026-12-04,
-- vòng đời mới). Needs the demo seed (its two PUBLISHED products, each with PUBLISHED variants); rolled back.
--
-- Every expect_* makes the deferred constraint triggers fire at once (SET CONSTRAINTS ALL IMMEDIATE), as a commit
-- would: a PUBLISHED variant's product must be PUBLISHED, from either side.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;
CREATE FUNCTION pg_temp.expect_fail(label TEXT, stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    BEGIN
        EXECUTE stmt;
        SET CONSTRAINTS ALL IMMEDIATE;
        SET CONSTRAINTS ALL DEFERRED;
    EXCEPTION WHEN OTHERS THEN
        RAISE NOTICE 'ok    %  [%]', label, left(SQLERRM, 110);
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

CREATE FUNCTION pg_temp.holders(code TEXT) RETURNS TEXT[] LANGUAGE sql AS $$
    SELECT coalesce(array_agg(r.code ORDER BY r.code), '{}')
      FROM identity.role_permission rp
      JOIN identity.app_role r ON r.id = rp.role_id
      JOIN identity.permission p ON p.id = rp.permission_id
     WHERE p.code = $1 AND r.code IN ('SALES_STAFF', 'SALES_MANAGER', 'SYSTEM_ADMIN', 'ACCOUNTANT',
                                      'PRODUCTION_COORDINATOR', 'WAREHOUSE_MANAGER', 'WAREHOUSE_STAFF')
$$;

CREATE TEMP TABLE qa_p AS
SELECT p.id AS product_id, (SELECT v.id FROM product.variants v WHERE v.product_id = p.id AND v.status = 'PUBLISHED'
                             ORDER BY v.sku LIMIT 1) AS variant_id
  FROM product.products p WHERE p.code = 'HOP-GIAY-DEMO';

SELECT pg_temp.expect_true('LP0 the demo box is PUBLISHED with a PUBLISHED variant',
    (SELECT variant_id IS NOT NULL FROM qa_p)
    AND (SELECT status = 'PUBLISHED' FROM product.products WHERE id = (SELECT product_id FROM qa_p)));

\echo '--- what the old flow wrote is gone'
SELECT pg_temp.expect_true('LP1 no submitted_*, approved_*, self_approved, rejection_reason or suspend* column',
    NOT EXISTS (SELECT 1 FROM information_schema.columns
                 WHERE table_schema = 'product' AND table_name = 'products'
                   AND column_name IN ('submitted_by', 'submitted_at', 'approved_by', 'approved_at', 'self_approved',
                                       'rejection_reason', 'suspended_at', 'suspend_reason')));
SELECT pg_temp.expect_true('LP2 the unmarking trigger of V20270312000100 is gone with its function',
    NOT EXISTS (SELECT 1 FROM pg_trigger WHERE tgname = 'tg_products_unmark_variants')
    AND to_regproc('product.unmark_variants_of_unpublished_product') IS NULL);
SELECT pg_temp.expect_true('LP3 every product and variant has a status of the new lifecycle',
    NOT EXISTS (SELECT 1 FROM product.products WHERE status NOT IN ('DRAFT', 'PUBLISHED', 'UNPUBLISHED', 'DISCONTINUED'))
    AND NOT EXISTS (SELECT 1 FROM product.variants WHERE status NOT IN ('DRAFT', 'PUBLISHED', 'UNPUBLISHED', 'OBSOLETE')));

\echo '--- products'
INSERT INTO product.products (id, code, name, status, version, created_at)
VALUES (md5('qa:lp:draft')::uuid, 'QA-LP-DRAFT', 'QA lifecycle', 'DRAFT', 0, NOW());
SELECT pg_temp.expect_fail('LP4 APPROVED is no product status any more', $q$
    UPDATE product.products SET status = 'APPROVED' WHERE id = md5('qa:lp:draft')::uuid $q$);
SELECT pg_temp.expect_fail('LP4 INACTIVE is no product status any more', $q$
    UPDATE product.products SET status = 'INACTIVE' WHERE id = md5('qa:lp:draft')::uuid $q$);
SELECT pg_temp.expect_fail('LP5 UNPUBLISHED with a blank reason', $q$
    UPDATE product.products SET status = 'UNPUBLISHED', unpublished_at = NOW(), unpublish_reason = '  '
     WHERE id = md5('qa:lp:draft')::uuid $q$);
SELECT pg_temp.expect_fail('LP6 a reason with no date', $q$
    UPDATE product.products SET unpublish_reason = 'QA' WHERE id = md5('qa:lp:draft')::uuid $q$);
SELECT pg_temp.expect_fail('LP7 PUBLISHED with no date', $q$
    UPDATE product.products SET status = 'PUBLISHED' WHERE id = md5('qa:lp:draft')::uuid $q$);
SELECT pg_temp.expect_ok('LP8 DRAFT straight to PUBLISHED, no approval, no variant needed', $q$
    UPDATE product.products SET status = 'PUBLISHED', published_at = NOW() WHERE id = md5('qa:lp:draft')::uuid $q$);

\echo '--- variants'
SELECT pg_temp.expect_fail('LP9 ACTIVE is no variant status any more', $q$
    UPDATE product.variants SET status = 'ACTIVE', published_at = NULL, published_by = NULL
     WHERE id = (SELECT variant_id FROM qa_p) $q$);
SELECT pg_temp.expect_fail('LP9 BLOCKED is no variant status any more', $q$
    UPDATE product.variants SET status = 'BLOCKED', published_at = NULL, published_by = NULL
     WHERE id = (SELECT variant_id FROM qa_p) $q$);
SELECT pg_temp.expect_fail('LP10 UNPUBLISHED with no cause', $q$
    UPDATE product.variants SET status = 'UNPUBLISHED', published_at = NULL, published_by = NULL
     WHERE id = (SELECT variant_id FROM qa_p) $q$);
SELECT pg_temp.expect_fail('LP10 a cause that is neither PRODUCT nor OWN', $q$
    UPDATE product.variants SET status = 'UNPUBLISHED', unpublished_cause = 'SYSTEM', published_at = NULL,
                                published_by = NULL
     WHERE id = (SELECT variant_id FROM qa_p) $q$);
SELECT pg_temp.expect_fail('LP11 a PUBLISHED variant keeps a cause', $q$
    UPDATE product.variants SET unpublished_cause = 'OWN' WHERE id = (SELECT variant_id FROM qa_p) $q$);
SELECT pg_temp.expect_fail('LP12 PUBLISHED with no date', $q$
    UPDATE product.variants SET published_at = NULL, published_by = NULL WHERE id = (SELECT variant_id FROM qa_p) $q$);
SELECT pg_temp.expect_fail('LP12 UNPUBLISHED still dated', $q$
    UPDATE product.variants SET status = 'UNPUBLISHED', unpublished_cause = 'OWN' WHERE id = (SELECT variant_id FROM qa_p) $q$);

\echo '--- a PUBLISHED variant needs its product PUBLISHED (checked at commit)'
SELECT pg_temp.expect_fail('LP13 the product unpublished while a variant stays PUBLISHED', $q$
    UPDATE product.products SET status = 'UNPUBLISHED', unpublished_at = NOW(), unpublish_reason = 'QA'
     WHERE id = (SELECT product_id FROM qa_p) $q$);
SELECT pg_temp.expect_ok('LP14 the product unpublished with its variants, the product written first', $q$
    UPDATE product.products SET status = 'UNPUBLISHED', unpublished_at = NOW(), unpublish_reason = 'QA'
     WHERE id = (SELECT product_id FROM qa_p);
    UPDATE product.variants SET status = 'UNPUBLISHED', unpublished_cause = 'PRODUCT', published_at = NULL,
                                published_by = NULL
     WHERE product_id = (SELECT product_id FROM qa_p) AND status = 'PUBLISHED' $q$);
SELECT pg_temp.expect_fail('LP15 a variant published under an UNPUBLISHED product', $q$
    UPDATE product.variants SET status = 'PUBLISHED', unpublished_cause = NULL, published_at = NOW(),
                                published_by = 'qa'
     WHERE id = (SELECT variant_id FROM qa_p) $q$);
SELECT pg_temp.expect_fail('LP15 a variant inserted PUBLISHED under a DRAFT product', $q$
    INSERT INTO product.products (id, code, name, status, version, created_at)
    VALUES (md5('qa:lp:draft2')::uuid, 'QA-LP-DRAFT2', 'QA lifecycle 2', 'DRAFT', 0, NOW());
    INSERT INTO product.variants (id, product_id, sku, name, status, is_default, attribute_signature, position,
                                  version, created_at, published_at, published_by)
    VALUES (md5('qa:lp:draft2:v')::uuid, md5('qa:lp:draft2')::uuid, 'QA-LP-DRAFT2-V', 'x', 'PUBLISHED', TRUE,
            'DEFAULT', 0, 0, NOW(), NOW(), 'qa') $q$);
SELECT pg_temp.expect_ok('LP16 republished: the product, then the variants its unpublication took down', $q$
    UPDATE product.products SET status = 'PUBLISHED', published_at = NOW(), unpublished_at = NULL,
                                unpublish_reason = NULL
     WHERE id = (SELECT product_id FROM qa_p);
    UPDATE product.variants SET status = 'PUBLISHED', unpublished_cause = NULL, published_at = NOW(),
                                published_by = 'qa'
     WHERE product_id = (SELECT product_id FROM qa_p) AND unpublished_cause = 'PRODUCT' $q$);
SELECT pg_temp.expect_true('LP17 ... first_published_at survived the round trip',
    (SELECT first_published_at IS NOT NULL FROM product.variants WHERE id = (SELECT variant_id FROM qa_p)));
SELECT pg_temp.expect_fail('LP18 the SKU code of a variant once published never changes', $q$
    UPDATE product.variants SET status = 'UNPUBLISHED', unpublished_cause = 'OWN', published_at = NULL,
                                published_by = NULL, sku = 'QA-LP-RENAMED'
     WHERE id = (SELECT variant_id FROM qa_p) $q$);

\echo '--- history'
SELECT pg_temp.expect_ok('LP19 PUBLISHED and UNPUBLISHED are change types; a variant moves PUBLISHED -> UNPUBLISHED', $q$
    INSERT INTO product.product_change_log (id, product_id, change_type, from_status, to_status)
    VALUES (gen_random_uuid(), md5('qa:lp:draft')::uuid, 'PUBLISHED', 'DRAFT', 'PUBLISHED');
    INSERT INTO product.product_change_log (id, product_id, change_type, from_status, to_status, reason)
    VALUES (gen_random_uuid(), md5('qa:lp:draft')::uuid, 'UNPUBLISHED', 'PUBLISHED', 'UNPUBLISHED', 'QA');
    INSERT INTO product.product_change_log (id, product_id, subject_type, change_type, from_status, to_status)
    VALUES (gen_random_uuid(), md5('qa:lp:draft')::uuid, 'VARIANT', 'VARIANT_STATUS', 'PUBLISHED', 'UNPUBLISHED') $q$);
SELECT pg_temp.expect_fail('LP20 UNPUBLISHED in the history without a reason', $q$
    INSERT INTO product.product_change_log (id, product_id, change_type, from_status, to_status)
    VALUES (gen_random_uuid(), md5('qa:lp:draft')::uuid, 'UNPUBLISHED', 'PUBLISHED', 'UNPUBLISHED') $q$);

\echo '--- roles (01 §5: only the Sales Manager and the administrator write products)'
SELECT pg_temp.expect_true('LP21 Sales Staff no longer create or edit products and variants',
    NOT 'SALES_STAFF' = ANY (pg_temp.holders('product-products:CREATE'))
    AND NOT 'SALES_STAFF' = ANY (pg_temp.holders('product-products:UPDATE'))
    AND NOT 'SALES_STAFF' = ANY (pg_temp.holders('product-variants:CREATE'))
    AND NOT 'SALES_STAFF' = ANY (pg_temp.holders('product-variants:UPDATE')));
SELECT pg_temp.expect_true('LP22 ... but still read them to quote',
    'SALES_STAFF' = ANY (pg_temp.holders('product-products:READ'))
    AND 'SALES_STAFF' = ANY (pg_temp.holders('product-variants:READ')));
SELECT pg_temp.expect_true('LP23 product-products:APPROVE (publish, unpublish, discontinue) is the manager''s and the admin''s',
    pg_temp.holders('product-products:APPROVE') = ARRAY['SALES_MANAGER', 'SYSTEM_ADMIN']);
SELECT pg_temp.expect_true('LP24 product-lifecycle is retired, row and grants',
    NOT EXISTS (SELECT 1 FROM identity.permission WHERE code LIKE 'product-lifecycle:%'));

ROLLBACK;
\echo 'PASS 99_product_lifecycle_publish'
