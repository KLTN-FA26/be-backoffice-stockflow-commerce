-- =============================================================================
-- product: a catalogue variant carries its own storefront slug, SEO and publication (kltn-docs 13 BR-19,
-- owner decisions Q1, Q2, Q13-Q17 of 2026-12-02).
--
-- The storefront moves from one page per product to one page per variant (quy cách). This migration only ADDS what
-- a variant needs for that; what the storefront shows does not change yet:
--
-- 1. slug, seo_title, seo_description: the variant's own. The slug is born from the SKU as a product's slug is born
--    from its code (ProductRepositoryAdapter.slugFor): lower case, every run of other characters one hyphen, no
--    hyphen at either end; a second variant whose SKU folds to the same slug gets the last 8 hex digits of its id.
-- 2. published_at, published_by: the variant is marked to go on the storefront (Q13: marking needs an approved
--    product, not a published one; the storefront shows a variant when its product is PUBLISHED, it is ACTIVE and it
--    is marked). first_published_at is set by the trigger the first time and never moves: it locks the slug (Q15).
--    An OBSOLETE variant is never marked (its status is final).
-- 3. Backfill (Q16): every ACTIVE variant of a PUBLISHED product - what the storefront shows today - is marked as of
--    its product's publication, with no checklist, so nothing disappears from the storefront. The marker is the
--    product's last editor, else 'migration'.
-- =============================================================================

ALTER TABLE product.variants
    ADD COLUMN slug character varying(255),
    ADD COLUMN seo_title character varying(255),
    ADD COLUMN seo_description text,
    ADD COLUMN published_at timestamp with time zone,
    ADD COLUMN published_by character varying(100),
    ADD COLUMN first_published_at timestamp with time zone;

UPDATE product.variants v
   SET slug = CASE WHEN s.rank = 1 THEN s.base
                   ELSE s.base || '-' || right(replace(v.id::text, '-', ''), 8) END
  FROM (SELECT id,
               trim(BOTH '-' FROM regexp_replace(lower(sku), '[^a-z0-9]+', '-', 'g')) AS base,
               row_number() OVER (PARTITION BY trim(BOTH '-' FROM regexp_replace(lower(sku), '[^a-z0-9]+', '-', 'g'))
                                  ORDER BY created_at, id) AS rank
          FROM product.variants) s
 WHERE s.id = v.id;

UPDATE product.variants v
   SET published_at = p.published_at,
       published_by = COALESCE(p.last_modified_by, 'migration'),
       first_published_at = p.published_at
  FROM product.products p
 WHERE p.id = v.product_id
   AND p.status = 'PUBLISHED'
   AND v.status = 'ACTIVE';

ALTER TABLE product.variants
    ALTER COLUMN slug SET NOT NULL,
    ADD CONSTRAINT uk_variants_slug UNIQUE (slug),
    ADD CONSTRAINT ck_variants_slug CHECK (((slug)::text ~ '^[a-z0-9]+(-[a-z0-9]+)*$'::text)),
    ADD CONSTRAINT ck_variants_publication CHECK ((published_at IS NULL) = (published_by IS NULL)),
    ADD CONSTRAINT ck_variants_first_publication CHECK (published_at IS NULL OR first_published_at IS NOT NULL),
    ADD CONSTRAINT ck_variants_obsolete_unpublished CHECK (((status)::text <> 'OBSOLETE'::text) OR (published_at IS NULL));

COMMENT ON COLUMN product.variants.published_at IS
    'Marked to go on the storefront (kltn-docs 13 BR-19); shown only while its product is PUBLISHED and it is ACTIVE';
COMMENT ON COLUMN product.variants.first_published_at IS
    'First time the variant was marked; never moves, locks the slug (kltn-docs 13 BR-09)';

-- A variant inserted without a slug (a fixture, a seed, a module writing SQL) gets its SKU's, suffixed by its id when
-- taken - the rule of step 1 and of the application. The first marking stamps first_published_at; once set it never
-- changes, and the slug is frozen with it.
CREATE FUNCTION product.preserve_variant_slug() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF TG_OP = 'INSERT' AND NEW.slug IS NULL THEN
        NEW.slug := trim(BOTH '-' FROM regexp_replace(lower(NEW.sku), '[^a-z0-9]+', '-', 'g'));
        IF EXISTS (SELECT 1 FROM product.variants WHERE slug = NEW.slug) THEN
            NEW.slug := NEW.slug || '-' || right(replace(NEW.id::text, '-', ''), 8);
        END IF;
    END IF;
    IF TG_OP = 'UPDATE' AND OLD.first_published_at IS NOT NULL THEN
        IF NEW.first_published_at IS DISTINCT FROM OLD.first_published_at THEN
            RAISE EXCEPTION 'A variant''s first publication never moves' USING ERRCODE = '23514';
        END IF;
        IF NEW.slug IS DISTINCT FROM OLD.slug THEN
            RAISE EXCEPTION 'A slug that has been on the storefront is immutable' USING ERRCODE = '23514';
        END IF;
    END IF;
    IF NEW.published_at IS NOT NULL AND NEW.first_published_at IS NULL THEN
        NEW.first_published_at := NEW.published_at;
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER tg_variants_preserve_slug BEFORE INSERT OR UPDATE ON product.variants
    FOR EACH ROW EXECUTE FUNCTION product.preserve_variant_slug();
