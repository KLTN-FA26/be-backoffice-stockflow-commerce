-- =============================================================================
-- Adversarial checks: no base price, no group price, no promotion, no price on a storefront entry (V20261110000100,
-- team plan 5-3; kltn-docs 13 BR-04, BR-06, BR-10, D14), and since V20270420002200 (B2.4) no customer's own price
-- either: a quote is priced from the SKU's cost and the margin bands. The standard price of a variant is the one price
-- the catalogue keeps, a reference only. Needs the demo seed. Rolled back at the end.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;

-- Every design is in a design project (kltn-docs 12 BR-23.1, V20270203000100): a design row below is written into
-- its customer's QA project, made here once per customer.
CREATE FUNCTION pg_temp.qa_design_project(p_customer UUID) RETURNS UUID LANGUAGE sql AS $f$
    INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, created_at)
    SELECT md5('qa:design-project:' || c.id)::uuid, c.id,
           COALESCE(c.user_id, (SELECT u.id FROM identity.app_user u ORDER BY u.id LIMIT 1)), 'QA project', 'ACTIVE',
           NOW()
      FROM customer.customer c WHERE c.id = p_customer
    ON CONFLICT (id) DO NOTHING;
    SELECT md5('qa:design-project:' || p_customer)::uuid;
$f$;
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

-- Fixtures: a customizable product with a variant (quy cách), the first customer's own SKU drawn on it, and another
-- customer.
INSERT INTO product.products (id, code, name, status, kind, tax_class, version, created_at)
VALUES (md5('qa30:product')::uuid, 'QAPRC', 'QA ly gia', 'DRAFT', 'CUSTOMIZABLE', 'STANDARD', 0, NOW());
INSERT INTO product.variants (id, product_id, sku, name, status, is_default, attribute_signature, position, version,
                              created_at)
VALUES (md5('qa30:blank')::uuid, md5('qa30:product')::uuid, 'QA-PRC-BLANK', 'QA ly', 'DRAFT', TRUE, 'DEFAULT', 0, 0,
        NOW());
INSERT INTO design.design_draft (id, customer_id, product_id, status, created_at, current_artifacts, project_id)
SELECT md5('qa30:draft')::uuid, c.id, md5('qa30:product')::uuid, 'DRAFT', NOW(), '{}'::jsonb, pg_temp.qa_design_project(c.id)
  FROM customer.customer c ORDER BY c.id LIMIT 1;
INSERT INTO design.design_snapshot (id, draft_id, checksum, artifact_url, confirmed_at, created_at, artifact_manifest,
                                    print_method_code, print_layout, colour_count, plate_count, print_rule)
VALUES (md5('qa30:snapshot')::uuid, md5('qa30:draft')::uuid, repeat('c', 64), 'https://example.com/c.pdf', NOW(), NOW(),
        '[]'::jsonb, 'SCREEN', 'ONE_SIDE', 2, 2,
        product.effective_print_rule(md5('demo:wf02:template:LY-GIAY-DEMO-12OZ')::uuid, 'SCREEN', 'ONE_SIDE'));
INSERT INTO product.customer_skus (id, product_id, sku, name, status, version, created_at, customer_id,
                                  design_snapshot_id, variant_id)
SELECT md5('qa30:own')::uuid, md5('qa30:product')::uuid, 'QA-PRC-OWN', 'QA ly rieng', 'ACTIVE', 0, NOW(),
       c.id, md5('qa30:snapshot')::uuid, md5('qa30:blank')::uuid
  FROM customer.customer c ORDER BY c.id LIMIT 1;
INSERT INTO customer.customer (id, full_name, email, status, version, created_at)
VALUES (md5('qa30:other')::uuid, 'QA other customer', 'qa30-other@example.test', 'ACTIVE', 0, NOW());

\echo '--- base, group and promotion prices are gone'
SELECT pg_temp.expect_true('PR1 catalog.pricing_rule (base and group prices) is gone',
    to_regclass('catalog.pricing_rule') IS NULL);
SELECT pg_temp.expect_true('PR2 catalog.promotion is gone', to_regclass('catalog.promotion') IS NULL);
SELECT pg_temp.expect_fail('PR3 a base price cannot be written anywhere', $q$
    INSERT INTO catalog.pricing_rule (id, name, sku, price, currency, active, created_at)
    VALUES (gen_random_uuid(), 'BASE:QA-PRC-BLANK', 'QA-PRC-BLANK', 12500000, 'VND', TRUE, NOW()) $q$);

\echo '--- a storefront entry carries no price'
SELECT pg_temp.expect_true('PR4 catalog.catalog_entry has neither price nor currency',
    NOT EXISTS (SELECT 1 FROM information_schema.columns
                 WHERE table_schema = 'catalog' AND table_name = 'catalog_entry'
                   AND column_name IN ('price', 'currency')));
SELECT pg_temp.expect_fail('PR5 an entry cannot be written with a price', $q$
    INSERT INTO catalog.catalog_entry (id, sku, title, slug, description, price, published, version, created_at)
    VALUES (gen_random_uuid(), 'QA-PRC-BLANK', 'QA', 'qa30-priced', NULL, 100, TRUE, 0, NOW()) $q$);
SELECT pg_temp.expect_ok('PR6 an entry is listed without a price', $q$
    INSERT INTO catalog.catalog_entry (id, sku, title, slug, description, published, version, created_at, product_id,
                                       source_revision)
    VALUES (gen_random_uuid(), 'QA-PRC-BLANK', 'QA', 'qa30-entry', NULL, TRUE, 0, NOW(), md5('qa30:product')::uuid, 0) $q$);

\echo '--- a sales unit is the SKU''s carton, never a price'
SELECT pg_temp.expect_true('PR16 no price column on a unit: product.variant_sales_units is gone (V20261226000100, QA 44) '
    'and inventory.uom_conversions has none',
    to_regclass('product.variant_sales_units') IS NULL
    AND NOT EXISTS (SELECT 1 FROM information_schema.columns
                     WHERE table_schema = 'inventory' AND table_name = 'uom_conversions' AND column_name ~ 'price'));

\echo '--- no customer''s own price any more (V20270420002200, B2.4)'
SELECT pg_temp.expect_true('PR7 catalog.customer_price and catalog.customer_price_tier are gone',
    to_regclass('catalog.customer_price') IS NULL AND to_regclass('catalog.customer_price_tier') IS NULL);
SELECT pg_temp.expect_fail('PR8 a customer price on the customer''s own SKU cannot be written anywhere', $q$
    INSERT INTO catalog.customer_price (id, customer_id, sku, currency, version, created_at)
    SELECT gen_random_uuid(), v.customer_id, 'QA-PRC-OWN', 'VND', 0, NOW()
      FROM product.customer_skus v WHERE v.sku = 'QA-PRC-OWN' $q$);

\echo '--- "is this item used?" no longer reads a dropped table'
SELECT pg_temp.expect_true('PR12 inventory.item_in_use runs, and a SKU nothing uses is not in use',
    inventory.item_in_use(NULL, 'QA-PRC-OWN') IS FALSE);
SELECT pg_temp.expect_true('PR13 no SQL function names the price rules or the customer prices any more',
    NOT EXISTS (SELECT 1 FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
                 WHERE p.prosrc ~* '(pricing_rule|catalog\.promotion|customer_price)'));

\echo '--- the group-price permission is gone'
SELECT pg_temp.expect_true('PR14 no catalog-segment-prices permission, and no role holds one',
    NOT EXISTS (SELECT 1 FROM identity.permission WHERE resource = 'catalog-segment-prices' OR code LIKE 'catalog-segment-prices:%')
    AND NOT EXISTS (SELECT 1 FROM identity.role_permission rp JOIN identity.permission p ON p.id = rp.permission_id
                     WHERE p.code LIKE 'catalog-segment-prices:%'));
SELECT pg_temp.expect_true('PR15 no catalog-customer-prices permission either (B2.4), and no role holds one',
    NOT EXISTS (SELECT 1 FROM identity.permission WHERE resource = 'catalog-customer-prices'
                   OR code LIKE 'catalog-customer-prices:%'));

ROLLBACK;
