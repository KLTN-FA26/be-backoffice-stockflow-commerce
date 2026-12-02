-- =============================================================================
-- catalog: one catalog entry per variant marked for the storefront, carrying the variant's own page (kltn-docs 13
-- chốt lại 2026-12-02, BR-19; owner decisions Q1-Q3 of 2026-12-02).
--
-- Until now an entry only listed a published product's SKU: a made-up id, a placeholder slug ('sku-' || id) and the
-- product's title, description and SEO. From now on the projection writes the variant's: its id, its slug, title
-- (product · variant), description (the variant's own, else the product's) and SEO.
--
-- 1. search_document: generated from title (A) and description (C), accent-folded like product_listing's, with a GIN
--    index; a trigram index on the folded title serves the typo fallback.
-- 2. The entries are a projection: they are deleted here and every product's listing is marked stale
--    (projected_revision = -1), so the startup repair (CatalogProjectionListener) re-projects every published product
--    with the new content. Nothing references catalog_entry.
-- =============================================================================

ALTER TABLE catalog.catalog_entry
    ADD COLUMN search_document tsvector GENERATED ALWAYS AS (
        setweight(to_tsvector('simple'::regconfig,
                  catalog.immutable_unaccent((COALESCE(title, ''::character varying))::text)), 'A'::"char")
        || setweight(to_tsvector('simple'::regconfig,
                  catalog.immutable_unaccent(COALESCE(description, ''::text))), 'C'::"char")) STORED;

CREATE INDEX ix_catalog_entry_search_document ON catalog.catalog_entry USING gin (search_document);
CREATE INDEX ix_catalog_entry_title_trgm ON catalog.catalog_entry
    USING gin (catalog.immutable_unaccent(lower((title)::text)) public.gin_trgm_ops);

DELETE FROM catalog.catalog_entry;
UPDATE catalog.product_listing SET projected_revision = -1;
