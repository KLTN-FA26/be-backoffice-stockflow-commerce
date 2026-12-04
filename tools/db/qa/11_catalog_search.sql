-- =============================================================================
-- Catalog search on PostgreSQL (SCRUM-170/181/182, V20261014000800, ADR-0009).
-- Needs the demo seed (a listing row is made here for a demo product when the application has not
-- yet projected one, so the script also runs against a freshly migrated database). Rolled back at the end.
-- Rule ids S1..S8 (not used by another script).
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

CREATE FUNCTION pg_temp.expect_true(label TEXT, query TEXT) RETURNS void LANGUAGE plpgsql AS $$
DECLARE ok BOOLEAN;
BEGIN
    EXECUTE query INTO ok;
    IF ok IS DISTINCT FROM TRUE THEN
        RAISE EXCEPTION 'FAIL  %: expected true, got %', label, ok;
    END IF;
    RAISE NOTICE 'ok    %', label;
END $$;

\echo '--- the search document is generated: no writer can store one that disagrees with the title'
-- The storefront searches variant pages (kltn-docs 13 chốt lại 2026-12-02): one QA entry, rolled back with the rest.
INSERT INTO product.products (id, code, name, status, version, created_at)
VALUES (md5('qa11:product')::uuid, 'QA11', 'QA 11', 'DRAFT', 0, NOW());
INSERT INTO product.variants (id, product_id, sku, name, status, attribute_signature, version, created_at)
VALUES (md5('qa11:entry')::uuid, md5('qa11:product')::uuid, 'QA11-CUP', 'QA 11 cup', 'ACTIVE', '', 0, NOW());
INSERT INTO catalog.catalog_entry (id, sku, title, slug, description, published, version, created_at)
VALUES (md5('qa11:entry')::uuid, 'QA11-CUP', 'Ly giấy', 'qa11-cup', NULL, false, 0, NOW());

SELECT pg_temp.expect_fail('S1 writing search_document directly (update)', $q$
    UPDATE catalog.catalog_entry SET search_document = to_tsvector('simple', 'forged')
    WHERE id = md5('qa11:entry')::uuid $q$);
SELECT pg_temp.expect_fail('S1b writing search_document directly (insert)', $q$
    INSERT INTO catalog.catalog_entry (id, sku, title, slug, published, version, created_at, search_document)
    VALUES (gen_random_uuid(), 'QA11-FORGED', 'x', 'qa11-forged', false, 0, NOW(), to_tsvector('simple', 'forged')) $q$);

\echo '--- the accent fold is a pure, Vietnamese-aware function'
SELECT pg_temp.expect_true('S2 immutable_unaccent(Ly nhựa) = Ly nhua', $q$
    SELECT catalog.immutable_unaccent('Ly nhựa') = 'Ly nhua' $q$);
SELECT pg_temp.expect_true('S3 every Vietnamese vowel and đ fold to ASCII', $q$
    SELECT catalog.immutable_unaccent('Bàn ăn gỗ sồi, Đà Nẵng, ướt ỷ ữ') = 'Ban an go soi, Da Nang, uot y u' $q$);
SELECT pg_temp.expect_true('S4 the fold is IMMUTABLE and PARALLEL SAFE (it sits in an index and a generated column)', $q$
    SELECT provolatile = 'i' AND proparallel = 's' FROM pg_proc
    WHERE oid = 'catalog.immutable_unaccent(text)'::regprocedure $q$);

\echo '--- the document follows the title, accent-folded, title heavier than description'
UPDATE catalog.catalog_entry SET title = 'Ly giấy in logo', description = 'Chất liệu đặc biệt'
WHERE id = md5('qa11:entry')::uuid;
SELECT pg_temp.expect_true('S5 a title is searchable without its accents, with weight A', $q$
    SELECT search_document::text LIKE '%''ly'':1A%' AND search_document::text LIKE '%''giay'':2A%'
       AND search_document @@ to_tsquery('simple', 'ly & gia:*')
    FROM catalog.catalog_entry WHERE id = md5('qa11:entry')::uuid $q$);
SELECT pg_temp.expect_true('S6 a description word is searchable with weight C', $q$
    SELECT search_document::text LIKE '%''dac'':%C%'
    FROM catalog.catalog_entry WHERE id = md5('qa11:entry')::uuid $q$);

\echo '--- the indexes exist and are GIN'
SELECT pg_temp.expect_true('S8 GIN on search_document, trigram on title and on sku', $q$
    SELECT count(*) = 3 FROM pg_indexes
    WHERE schemaname = 'catalog'
      AND ((indexname = 'ix_catalog_entry_search_document' AND indexdef LIKE '%USING gin (search_document)%')
        OR (indexname = 'ix_catalog_entry_title_trgm' AND indexdef LIKE '%gin_trgm_ops%')
        OR (indexname = 'ix_catalog_entry_sku_trgm' AND indexdef LIKE '%gin_trgm_ops%')) $q$);

ROLLBACK;
\echo 'PASS 10_catalog_search'
