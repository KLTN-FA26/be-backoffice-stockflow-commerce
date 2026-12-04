-- =============================================================================
-- A catalogue variant's slug, SEO and publication (V20270220110100, kltn-docs 13 BR-09, BR-19; the mark became the
-- PUBLISHED status with V20270316000100, kltn-docs 01 §5, chốt lại 2026-12-04). Needs the demo seed; rolled back.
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
END $$;

CREATE FUNCTION pg_temp.expect_true(label TEXT, condition BOOLEAN) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF condition IS NOT TRUE THEN
        RAISE EXCEPTION 'FAIL  %', label;
    END IF;
    RAISE NOTICE 'ok    %', label;
END $$;

CREATE TEMP TABLE qa_variant AS
SELECT v.id, v.slug FROM product.variants v JOIN product.products p ON p.id = v.product_id
 WHERE p.status = 'PUBLISHED' AND v.status = 'PUBLISHED' ORDER BY v.sku LIMIT 1;

-- VP1: the demo storefront is still on it - a published variant of a published product exists, and every PUBLISHED
-- variant carries when and by whom.
SELECT pg_temp.expect_true('VP1 the demo has a published variant, and every published one is dated',
    EXISTS (SELECT 1 FROM qa_variant)
    AND NOT EXISTS (SELECT 1 FROM product.variants WHERE status = 'PUBLISHED' AND published_at IS NULL));
SELECT pg_temp.expect_true('VP2 every variant has a slug of lower-case words',
    NOT EXISTS (SELECT 1 FROM product.variants WHERE slug IS NULL OR slug !~ '^[a-z0-9]+(-[a-z0-9]+)*$'));
SELECT pg_temp.expect_fail('VP3 a slug in capitals', $q$
    UPDATE product.variants SET slug = 'Ly-Giay' WHERE id = (SELECT id FROM qa_variant) $q$);
SELECT pg_temp.expect_fail('VP4 two variants with one slug', $q$
    UPDATE product.variants SET slug = (SELECT slug FROM product.variants WHERE id <> (SELECT id FROM qa_variant)
                                         ORDER BY sku LIMIT 1)
     WHERE id = (SELECT id FROM qa_variant) $q$);
SELECT pg_temp.expect_fail('VP5 a slug that has been on the storefront changes', $q$
    UPDATE product.variants SET slug = 'qa-moved' WHERE id = (SELECT id FROM qa_variant) $q$);
SELECT pg_temp.expect_fail('VP6 the first publication moves', $q$
    UPDATE product.variants SET first_published_at = now() - interval '1 day' WHERE id = (SELECT id FROM qa_variant) $q$);
SELECT pg_temp.expect_fail('VP7 published with no one publishing it', $q$
    UPDATE product.variants SET published_by = NULL WHERE id = (SELECT id FROM qa_variant) $q$);
SELECT pg_temp.expect_fail('VP8 an obsolete variant still published', $q$
    UPDATE product.variants SET status = 'OBSOLETE', obsoleted_at = now() WHERE id = (SELECT id FROM qa_variant) $q$);
SELECT pg_temp.expect_ok('VP9 unpublishing keeps the first publication and the slug', $q$
    UPDATE product.variants SET status = 'UNPUBLISHED', unpublished_cause = 'OWN', published_at = NULL,
                                published_by = NULL
     WHERE id = (SELECT id FROM qa_variant) $q$);
SELECT pg_temp.expect_true('VP10 ... the first publication is still there',
    (SELECT first_published_at IS NOT NULL FROM product.variants WHERE id = (SELECT id FROM qa_variant)));

ROLLBACK;
\echo 'PASS 99_variant_publication'
