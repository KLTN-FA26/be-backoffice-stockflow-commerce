-- =============================================================================
-- The product category tree goes (owner decision 2026-12-10, kltn-docs open-questions A12). Module: product.
--
-- Why: since kltn-docs 13 (chốt lại 2026-12-02) every storefront entry is a variant and a product only groups its
-- variants, so a category above the product filed nothing - each demo category held one product of the same name.
-- Publishing a product now needs a brand and a tax class only (01 BR-05), the duplicate warning compares the products
-- of one brand (01 §4.3), and the storefront filters by keyword (13 §4.1). The per-category attribute template that
-- pre-filled the product form goes with the tree. A removed feature is dropped, with no archive (CLAUDE.md section 7,
-- owner decision QD-1).
--
-- Kept: product-taxonomy:CREATE / :UPDATE, which now cover brands alone (their description says so below).
-- No view or SQL function outside these tables names them: check_category_tree is their own trigger's, dropped here;
-- tg_categories_immutable uses the shared platform.forbid_update_of, which stays. Children before the parent: the
-- foreign keys run only between these three tables and product.products / product.attributes.
-- =============================================================================

DROP TABLE product.product_categories;
DROP TABLE product.category_attributes;
DROP TABLE product.categories;
DROP FUNCTION product.check_category_tree();

UPDATE identity.permission
   SET description = 'Brands', version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE code IN ('product-taxonomy:CREATE', 'product-taxonomy:UPDATE');
