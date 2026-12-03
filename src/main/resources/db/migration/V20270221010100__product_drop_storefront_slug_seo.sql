-- A product has no storefront slug or SEO of its own any more: the storefront shows its variants, each with its own
-- page, slug and SEO (kltn-docs 13 chốt lại 2026-12-02, Q2). The product pages and their search are gone (BE #594), so
-- the columns that fed them go too.
--
-- 1. product.products: slug (with its trigger, function and constraints), seo_title, seo_description and
--    ever_published, which only froze the slug.
-- 2. catalog.product_listing: the product page's slug, SEO and search document (with its indexes). The row stays as
--    the projection's bookkeeping: revision, projected_revision, enabled, ever_published, published title and
--    description.
-- Triggers and functions go first: plpgsql naming NEW.slug would not stop the drop, it would fail at runtime.

DROP TRIGGER tg_products_commerce_slug ON product.products;
DROP FUNCTION product.preserve_commerce_slug();
ALTER TABLE product.products
    DROP CONSTRAINT uk_products_slug,
    DROP CONSTRAINT ck_products_slug,
    DROP COLUMN slug,
    DROP COLUMN seo_title,
    DROP COLUMN seo_description,
    DROP COLUMN ever_published;

DROP TRIGGER trg_catalog_slug ON catalog.product_listing;
DROP FUNCTION catalog.preserve_published_slug();
DROP INDEX catalog.ix_product_listing_search_document;
DROP INDEX catalog.ix_product_listing_title_trgm;
ALTER TABLE catalog.product_listing
    DROP COLUMN search_document,
    DROP CONSTRAINT product_listing_slug_key,
    DROP CONSTRAINT ck_listing_slug,
    DROP COLUMN slug,
    DROP COLUMN seo_title,
    DROP COLUMN seo_description,
    DROP COLUMN published_seo_title,
    DROP COLUMN published_seo_description;

COMMENT ON TABLE catalog.product_listing IS
    'A product''s projection progress onto the storefront; the pages are its marked variants (catalog.catalog_entry)';
