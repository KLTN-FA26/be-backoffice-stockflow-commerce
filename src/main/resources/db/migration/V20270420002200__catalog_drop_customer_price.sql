-- =============================================================================
-- No customer-specific prices any more (owner decision 15/12/2026; ADR-0021; KE-HOACH 1 point 9; THIET-KE-DU-LIEU d;
-- B2.4).
--
-- A quote is priced from the SKU's cost and the margin bands (floor and suggested price), and from nothing kept per
-- customer or per customer group. The customer's own price list (SCRUM-428, kltn-docs 13 §4.2, BR-05) is removed with
-- its screen and its permission:
--
--   catalog.customer_price, catalog.customer_price_tier   rows deleted, then dropped (no archive, QD-1)
--   catalog.check_customer_price_own_sku()                 dropped with its trigger tg_customer_price_own_sku
--   inventory.item_in_use(uuid, varchar)                   rewritten without the customer-price clause: PostgreSQL does
--                                                          not track the tables a function body names, so it would
--                                                          fail at its next call (CLAUDE.md §7)
--   identity.permission catalog-customer-prices:*          deleted with their grants; every role that held one has
--                                                          app_role.version advanced in the same statement (ADR-0008)
--   identity.app_role SALES_MANAGER description            no longer says "internal prices per customer"
--
-- Every other SQL function of every migration was searched for the two tables: item_in_use (latest body
-- V20261231000600) and check_customer_price_own_sku (latest body V20270105000100) are the only ones naming them.
-- The demo files that insert customer prices (db/demo V20261124000600, V20261128000200, V20261210000100,
-- V20261222000300, db/demo-wf05 V20261224900100) and the demo cost sheets that read them (V20270420000500) all run
-- before this file; nothing after it may name the tables. The standard price of a variant (catalog.standard_price)
-- stays, a reference only (P3).
-- Adversarial checks: tools/db/qa/99_customer_price_dropped.sql.
-- =============================================================================

-- 1. "Is this item used?" without the customer prices ------------------------------------------------------------------

CREATE OR REPLACE FUNCTION inventory.item_in_use(p_item_id uuid, p_sku character varying) RETURNS boolean
    LANGUAGE sql STABLE AS $$
    SELECT EXISTS (SELECT 1 FROM inventory.stock_package WHERE inventory_item_id = p_item_id)
        OR EXISTS (SELECT 1 FROM inventory.stock_movement WHERE sku = p_sku)
        OR EXISTS (SELECT 1 FROM inventory.stock_adjustment WHERE sku = p_sku)
        OR EXISTS (SELECT 1 FROM inventory.cycle_count_line WHERE sku = p_sku)
        OR EXISTS (SELECT 1 FROM warehouse.putaway_task WHERE sku = p_sku)
        OR EXISTS (SELECT 1 FROM fulfillment.pick_line WHERE sku = p_sku)
        OR EXISTS (SELECT 1 FROM procurement.goods_receipt_lines WHERE inventory_item_id = p_item_id)
        OR EXISTS (SELECT 1 FROM ordering.production_order_line WHERE sku = p_sku)
        OR EXISTS (SELECT 1 FROM ordering.quote_line WHERE blank_sku = p_sku OR sku = p_sku)
        OR EXISTS (SELECT 1 FROM inventory.stock_reservation WHERE sku = p_sku)
        OR EXISTS (SELECT 1 FROM inventory.stock_lot WHERE sku = p_sku)
$$;

-- 2. The rows, then the tables and their trigger function ---------------------------------------------------------------

DELETE FROM catalog.customer_price_tier;
DELETE FROM catalog.customer_price;

DROP TRIGGER tg_customer_price_own_sku ON catalog.customer_price;
DROP FUNCTION catalog.check_customer_price_own_sku();
DROP TABLE catalog.customer_price_tier;
DROP TABLE catalog.customer_price;

-- 3. The customer-prices screen's permission --------------------------------------------------------------------------

WITH lost AS (
    DELETE FROM identity.role_permission rp
    USING identity.permission p
    WHERE rp.permission_id = p.id
      AND p.resource = 'catalog-customer-prices'
    RETURNING rp.role_id
)
UPDATE identity.app_role r SET version = version + 1
WHERE r.id IN (SELECT DISTINCT role_id FROM lost);

DELETE FROM identity.permission WHERE resource = 'catalog-customer-prices';

-- 4. The Sales Manager's role description (SOAT-CODE-7 #2) --------------------------------------------------------------
-- It still named "internal prices per customer", which the roles screen shows; the role now keeps the margin bands
-- and approves quotes priced below the floor. Only the text V20270316000100 left is replaced, as that file did.

UPDATE identity.app_role
   SET description = 'Product data and publication, margin bands and quote price approvals, print setup, told of production orders sent',
       last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE code = 'SALES_MANAGER'
   AND description = 'Product data and publication, internal prices per customer, print setup, told of production orders sent';
