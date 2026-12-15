-- =============================================================================
-- The customer's own prices are gone (V20270420002200__catalog_drop_customer_price; B2.4, owner decision 15/12/2026:
-- a quote is priced from the SKU's cost and the margin bands, never per customer): the two tables, their trigger and
-- its function, every SQL function body naming them, the catalog-customer-prices permission and every grant of it; and
-- inventory.item_in_use, rewritten without them, still answers for an item in use and one not. Needs the demo seed.
-- Rolled back.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;
CREATE FUNCTION pg_temp.expect_true(label TEXT, condition BOOLEAN) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF condition IS NOT TRUE THEN
        RAISE EXCEPTION 'FAIL  %', label;
    END IF;
    RAISE NOTICE 'ok    %', label;
END $$;

CREATE FUNCTION pg_temp.expect_fail(label TEXT, stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    BEGIN
        EXECUTE stmt;
    EXCEPTION WHEN OTHERS THEN
        RAISE NOTICE 'ok    %  [%]', label, left(SQLERRM, 110);
        RETURN;
    END;
    RAISE EXCEPTION 'FAIL  %: the database accepted it', label;
END $$;

\echo '--- the tables and their trigger are gone'
SELECT pg_temp.expect_true('CP1 catalog.customer_price and catalog.customer_price_tier do not exist',
    to_regclass('catalog.customer_price') IS NULL AND to_regclass('catalog.customer_price_tier') IS NULL);
SELECT pg_temp.expect_true('CP2 no trigger tg_customer_price_own_sku and no function catalog.check_customer_price_own_sku',
    NOT EXISTS (SELECT 1 FROM pg_trigger WHERE tgname = 'tg_customer_price_own_sku')
    AND NOT EXISTS (SELECT 1 FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
                     WHERE n.nspname = 'catalog' AND p.proname = 'check_customer_price_own_sku'));
SELECT pg_temp.expect_true('CP3 no SQL function body names the dropped tables (they would fail at their next call)',
    NOT EXISTS (SELECT 1 FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
                 WHERE n.nspname NOT IN ('pg_catalog', 'information_schema') AND n.nspname NOT LIKE 'pg_temp%'
                   AND p.prosrc ~* 'customer_price'));
SELECT pg_temp.expect_true('CP4 no constraint, index or sequence is left of them',
    NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname ~ '^(pk|uk|fk|ck)_customer_price')
    AND to_regclass('catalog.ix_customer_price_sku') IS NULL);
SELECT pg_temp.expect_fail('CP5 a customer price cannot be written anywhere', $q$
    INSERT INTO catalog.customer_price (id, customer_id, sku, currency, version, created_at)
    VALUES (gen_random_uuid(), 'c0000000-0000-4000-8000-000000000001', 'LY-GIAY-DEMO-12OZ-DO', 'VND', 0, NOW()) $q$);

\echo '--- the permission is gone'
SELECT pg_temp.expect_true('CP6 no catalog-customer-prices permission',
    NOT EXISTS (SELECT 1 FROM identity.permission
                 WHERE resource = 'catalog-customer-prices' OR code LIKE 'catalog-customer-prices:%'));
SELECT pg_temp.expect_true('CP7 no role holds a grant on a resource without a permission row (none left dangling)',
    NOT EXISTS (SELECT 1 FROM identity.role_permission rp
                 WHERE NOT EXISTS (SELECT 1 FROM identity.permission p WHERE p.id = rp.permission_id)));
SELECT pg_temp.expect_true('CP8 the standard price (a reference, P3) and its permission stay',
    to_regclass('catalog.standard_price') IS NOT NULL AND to_regclass('catalog.standard_price_tier') IS NOT NULL
    AND EXISTS (SELECT 1 FROM identity.permission WHERE code = 'catalog-standard-prices:READ'));

\echo '--- inventory.item_in_use still answers'
SELECT pg_temp.expect_true('CP9 the demo has an item with a carton and a SKU on a quote line (the fixtures below)',
    EXISTS (SELECT 1 FROM inventory.inventory_items i
             WHERE EXISTS (SELECT 1 FROM inventory.stock_package p WHERE p.inventory_item_id = i.id))
    AND EXISTS (SELECT 1 FROM ordering.quote_line WHERE sku IS NOT NULL));
SELECT pg_temp.expect_true('CP10 an item with a carton is in use',
    (SELECT bool_and(inventory.item_in_use(i.id, i.sku))
       FROM inventory.inventory_items i
      WHERE EXISTS (SELECT 1 FROM inventory.stock_package p WHERE p.inventory_item_id = i.id)));
SELECT pg_temp.expect_true('CP11 a SKU on a quote line is in use, whatever its item',
    (SELECT bool_and(inventory.item_in_use(gen_random_uuid(), q.sku))
       FROM (SELECT DISTINCT sku FROM ordering.quote_line WHERE sku IS NOT NULL) q));
SELECT pg_temp.expect_true('CP12 a SKU nothing names, with an item nothing names, is not in use',
    inventory.item_in_use(gen_random_uuid(), 'QA99-CP-NOTHING') IS FALSE);
SELECT pg_temp.expect_true('CP13 a customer''s SKU that only a customer price named before is not in use now',
    NOT EXISTS (SELECT 1 FROM product.customer_skus c
                 WHERE inventory.item_in_use(NULL, c.sku)
                   AND NOT EXISTS (SELECT 1 FROM inventory.stock_movement WHERE sku = c.sku)
                   AND NOT EXISTS (SELECT 1 FROM inventory.stock_adjustment WHERE sku = c.sku)
                   AND NOT EXISTS (SELECT 1 FROM inventory.cycle_count_line WHERE sku = c.sku)
                   AND NOT EXISTS (SELECT 1 FROM warehouse.putaway_task WHERE sku = c.sku)
                   AND NOT EXISTS (SELECT 1 FROM fulfillment.pick_line WHERE sku = c.sku)
                   AND NOT EXISTS (SELECT 1 FROM ordering.production_order_line WHERE sku = c.sku)
                   AND NOT EXISTS (SELECT 1 FROM ordering.quote_line WHERE blank_sku = c.sku OR sku = c.sku)
                   AND NOT EXISTS (SELECT 1 FROM inventory.stock_reservation WHERE sku = c.sku)
                   AND NOT EXISTS (SELECT 1 FROM inventory.stock_lot WHERE sku = c.sku)));

SELECT pg_temp.expect_true('CP14 no role describes itself as keeping prices per customer',
    NOT EXISTS (SELECT 1 FROM identity.app_role WHERE description ILIKE '%prices per customer%'));
SELECT pg_temp.expect_true('CP15 the Sales Manager keeps the margin bands and approves quote prices',
    (SELECT description FROM identity.app_role WHERE code = 'SALES_MANAGER')
        = 'Product data and publication, margin bands and quote price approvals, print setup, told of production orders sent');

ROLLBACK;
\echo 'PASS 99_customer_price_dropped'
