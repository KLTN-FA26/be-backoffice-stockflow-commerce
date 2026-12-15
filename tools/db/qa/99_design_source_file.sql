-- =============================================================================
-- A design's source files (V20270413000100, task 4.3; data design c15 and design_snapshot.source_files of c12).
-- Needs the demo seed; rolled back.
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

-- A demo customer with its account and a project, two drafts of theirs, one image on each.
CREATE TEMP TABLE qa_who ON COMMIT DROP AS
SELECT c.id AS customer_id, u.id AS user_id,
       (SELECT p.id FROM product.products p ORDER BY p.code LIMIT 1) AS product_id
  FROM customer.customer c
  JOIN identity.app_user u ON u.id = c.user_id
 ORDER BY c.id
 LIMIT 1;
SELECT pg_temp.expect_true('SF0 a demo customer with a user to own the drafts', (SELECT count(*) = 1 FROM qa_who));

INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, version, created_at)
SELECT md5('qa:source-file:project')::uuid, customer_id, user_id, 'QA source files', 'ACTIVE', 0, NOW() FROM qa_who;
INSERT INTO design.design_draft (id, customer_id, product_id, owner_user_id, status, created_at, current_artifacts,
                                 project_id)
SELECT md5('qa:source-file:' || n)::uuid, customer_id, product_id, user_id, 'DRAFT', NOW(), '{}'::jsonb,
       md5('qa:source-file:project')::uuid
  FROM qa_who CROSS JOIN (VALUES ('a'), ('b')) AS d(n);
INSERT INTO design.design_asset (draft_id, id, storage_key, original_name, content_type, size_bytes, checksum, width_px,
                                 height_px, created_at)
SELECT md5('qa:source-file:' || n)::uuid, md5('qa:source-file:asset:' || n)::uuid,
       'design-assets/2027/04/qa-sf-' || n || '.png', 'logo.png', 'image/png', 10, repeat('a', 64), 10, 10, NOW()
  FROM (VALUES ('a'), ('b')) AS d(n);

-- A statement inserting one source file into draft a; each case changes one value of it.
CREATE FUNCTION pg_temp.source_file(fmt TEXT, type TEXT, skey TEXT, size BIGINT, asset UUID) RETURNS TEXT
    LANGUAGE sql AS $$
    SELECT format($f$INSERT INTO design.design_source_file (draft_id, id, asset_id, format, storage_key, original_name,
                         content_type, size_bytes, checksum, upload_key, created_at)
                  VALUES (md5('qa:source-file:a')::uuid, gen_random_uuid(), %L, %L, %L, 'logo', %L, %s, %L, NULL,
                          NOW())$f$,
                  asset, fmt, skey, type, size, repeat('b', 64))
$$;

SELECT pg_temp.expect_ok('SF0a an AI file of the draft, with the image drawn from it',
    pg_temp.source_file('AI', 'application/illustrator', 'design-sources/2027/04/qa-1.ai', 1024,
                        md5('qa:source-file:asset:a')::uuid));
SELECT pg_temp.expect_ok('SF0b a CDR file with no image',
    pg_temp.source_file('CDR', 'application/vnd.corel-draw', 'design-sources/2027/04/qa-2', 52428800, NULL));
SELECT pg_temp.expect_fail('SF1 a key outside design-sources/',
    pg_temp.source_file('PDF', 'application/pdf', 'design-assets/2027/04/qa-3.pdf', 1024, NULL));
SELECT pg_temp.expect_ok('SF1b the same stored file in another design (a revision shares its source''s files)', $q$
    INSERT INTO design.design_source_file (draft_id, id, format, storage_key, original_name, content_type, size_bytes,
                                           checksum, created_at)
    VALUES (md5('qa:source-file:b')::uuid, gen_random_uuid(), 'CDR', 'design-sources/2027/04/qa-2', 'logo',
            'application/vnd.corel-draw', 52428800, repeat('b', 64), NOW()) $q$);
SELECT pg_temp.expect_fail('SF2 a DOCX',
    pg_temp.source_file('DOCX', 'application/pdf', 'design-sources/2027/04/qa-4.docx', 1024, NULL));
SELECT pg_temp.expect_fail('SF2b a PDF stored under the SVG type',
    pg_temp.source_file('PDF', 'image/svg+xml', 'design-sources/2027/04/qa-5.svg', 1024, NULL));
SELECT pg_temp.expect_fail('SF2c an AI file under the PDF type (its download would be renamed .pdf)',
    pg_temp.source_file('AI', 'application/pdf', 'design-sources/2027/04/qa-6.pdf', 1024, NULL));
SELECT pg_temp.expect_fail('SF3 an empty file',
    pg_temp.source_file('EPS', 'application/postscript', 'design-sources/2027/04/qa-7.eps', 0, NULL));
SELECT pg_temp.expect_fail('SF3b a file over 50 MB',
    pg_temp.source_file('EPS', 'application/postscript', 'design-sources/2027/04/qa-8.eps', 52428801, NULL));
SELECT pg_temp.expect_fail('SF4 the image of another design',
    pg_temp.source_file('SVG', 'image/svg+xml', 'design-sources/2027/04/qa-9.svg', 1024,
                        md5('qa:source-file:asset:b')::uuid));
SELECT pg_temp.expect_fail('SF4b a checksum that is not a SHA-256', $q$
    INSERT INTO design.design_source_file (draft_id, id, format, storage_key, original_name, content_type, size_bytes,
                                           checksum, created_at)
    VALUES (md5('qa:source-file:a')::uuid, gen_random_uuid(), 'PDF', 'design-sources/2027/04/qa-10.pdf', 'x.pdf',
            'application/pdf', 10, 'ABC', NOW()) $q$);
SELECT pg_temp.expect_ok('SF4c an upload key, once per draft', $q$
    INSERT INTO design.design_source_file (draft_id, id, format, storage_key, original_name, content_type, size_bytes,
                                           checksum, upload_key, created_at)
    VALUES (md5('qa:source-file:a')::uuid, gen_random_uuid(), 'PDF', 'design-sources/2027/04/qa-11.pdf', 'x.pdf',
            'application/pdf', 10, repeat('c', 64), 'u:source:key:1', NOW()) $q$);
SELECT pg_temp.expect_fail('SF4d the same upload key again in the draft', $q$
    INSERT INTO design.design_source_file (draft_id, id, format, storage_key, original_name, content_type, size_bytes,
                                           checksum, upload_key, created_at)
    VALUES (md5('qa:source-file:a')::uuid, gen_random_uuid(), 'PDF', 'design-sources/2027/04/qa-12.pdf', 'x.pdf',
            'application/pdf', 10, repeat('c', 64), 'u:source:key:1', NOW()) $q$);
SELECT pg_temp.expect_fail('SF5 a source file is never changed', $q$
    UPDATE design.design_source_file SET original_name = 'other' WHERE draft_id = md5('qa:source-file:a')::uuid $q$);
SELECT pg_temp.expect_fail('SF5b ... nor removed', $q$
    DELETE FROM design.design_source_file WHERE draft_id = md5('qa:source-file:a')::uuid $q$);
SELECT pg_temp.expect_fail('SF5c only a draft takes a source file', $q$
    INSERT INTO design.design_source_file (draft_id, id, format, storage_key, original_name, content_type, size_bytes,
                                           checksum, created_at)
    SELECT d.id, gen_random_uuid(), 'PDF', 'design-sources/2027/04/qa-13.pdf', 'x.pdf', 'application/pdf', 10,
           repeat('d', 64), NOW()
      FROM design.design_draft d WHERE d.status = 'APPROVED' ORDER BY d.id LIMIT 1 $q$);

-- The snapshot side: every demo snapshot got an empty list without an UPDATE; a snapshot is still immutable.
SELECT pg_temp.expect_true('SF6a every existing snapshot freezes no source file',
    NOT EXISTS (SELECT 1 FROM design.design_snapshot WHERE source_files <> '[]'::jsonb));
SELECT pg_temp.expect_fail('SF6 source_files that is not an array', $q$
    INSERT INTO design.design_snapshot (id, draft_id, checksum, artifact_url, confirmed_at, created_at,
                                        artifact_manifest, document, document_checksum, assets, template, source_files,
                                        print_method_code, print_layout, colour_count, plate_count, print_rule)
    SELECT gen_random_uuid(), md5('qa:source-file:b')::uuid, repeat('e', 64), 'design-renders/qa.png', NOW(), NOW(),
           '[]'::jsonb, '{}', encode(sha256(convert_to('{}', 'UTF8')), 'hex'), '[]'::jsonb, '{}'::jsonb,
           '{"fileId": "x"}'::jsonb, 'SCREEN', 'ONE_SIDE', 2, 2,
           product.effective_print_rule(md5('demo:wf02:template:LY-GIAY-DEMO-12OZ')::uuid, 'SCREEN', 'ONE_SIDE') $q$);
SELECT pg_temp.expect_fail('SF6b a staff-workflow snapshot (no layout) freezing source files', $q$
    INSERT INTO design.design_snapshot (id, draft_id, checksum, artifact_url, confirmed_at, created_at,
                                        artifact_manifest, source_files, print_method_code, print_layout,
                                        colour_count, plate_count, print_rule)
    SELECT gen_random_uuid(), md5('qa:source-file:b')::uuid, repeat('e', 64), 'design-renders/qa.png', NOW(), NOW(),
           '[]'::jsonb, '[{"sourceFileId": "x"}]'::jsonb, 'SCREEN', 'ONE_SIDE', 2, 2,
           product.effective_print_rule(md5('demo:wf02:template:LY-GIAY-DEMO-12OZ')::uuid, 'SCREEN', 'ONE_SIDE') $q$);
SELECT pg_temp.expect_ok('SF6c a customer design''s snapshot freezing a list', $q$
    INSERT INTO design.design_snapshot (id, draft_id, checksum, artifact_url, confirmed_at, created_at,
                                        artifact_manifest, document, document_checksum, assets, template, source_files,
                                        print_method_code, print_layout, colour_count, plate_count, print_rule)
    SELECT md5('qa:source-file:snapshot')::uuid, md5('qa:source-file:b')::uuid, repeat('e', 64),
           'design-renders/qa.png', NOW(), NOW(), '[]'::jsonb, '{}', encode(sha256(convert_to('{}', 'UTF8')), 'hex'),
           '[]'::jsonb, '{}'::jsonb, '[{"sourceFileId": "x", "format": "AI"}]'::jsonb, 'SCREEN', 'ONE_SIDE', 2, 2,
           product.effective_print_rule(md5('demo:wf02:template:LY-GIAY-DEMO-12OZ')::uuid, 'SCREEN', 'ONE_SIDE') $q$);
SELECT pg_temp.expect_fail('SF6d the frozen list is never changed', $q$
    UPDATE design.design_snapshot SET source_files = '[]'::jsonb WHERE id = md5('qa:source-file:snapshot')::uuid $q$);

ROLLBACK;
\echo 'PASS 99_design_source_file'
