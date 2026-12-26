-- =============================================================================
-- A design's print choice, the frozen print rule, return issues, reduced images, the Sales step and the image-rights
-- commitment (V20270411000100 / 000200 demo / 000300 / 000400 / 000500; data design THIET-KE-DU-LIEU.md c9-c14, d, e,
-- f, i2, i5; task 2.14, 3.6). Needs the demo seed; rolled back.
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

-- A demo customer with its account and a project, and the demo paper cup template.
CREATE TEMP TABLE qa_who ON COMMIT DROP AS
SELECT c.id AS customer_id, u.id AS user_id, ct.id AS template_id, ct.code AS template_code, v.id AS variant_id,
       v.sku, v.product_id
  FROM customer.customer c
  JOIN identity.app_user u ON u.id = c.user_id
  JOIN product.customization_templates ct ON ct.id = md5('demo:wf02:template:LY-GIAY-DEMO-12OZ')::uuid
  JOIN product.variants v ON v.id = ct.variant_id
 ORDER BY c.id
 LIMIT 1;
SELECT pg_temp.expect_true('PC0 a demo customer and the demo cup template', (SELECT count(*) = 1 FROM qa_who));

INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, version, created_at)
SELECT md5('qa:print-choice:project')::uuid, customer_id, user_id, 'QA print choice', 'ACTIVE', 0, NOW() FROM qa_who;
INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, version, created_at)
SELECT md5('qa:print-choice:project2')::uuid, customer_id, user_id, 'QA print choice 2', 'ACTIVE', 0, NOW() FROM qa_who;

-- A statement inserting a draft on the template; each case changes one value of it.
CREATE FUNCTION pg_temp.draft(n TEXT, status TEXT, method TEXT, layout TEXT, counted INT, flags TEXT,
                              requested BOOLEAN DEFAULT TRUE, on_template BOOLEAN DEFAULT TRUE) RETURNS TEXT
    LANGUAGE sql AS $$
    SELECT format($f$INSERT INTO design.design_draft (id, customer_id, product_id, owner_user_id, status, created_at,
                         current_artifacts, project_id, variant_id, sku, template_id, template_code, review_requested_at,
                         print_method_code, print_layout, counted_colours, review_flags)
                  SELECT md5(%L)::uuid, customer_id, product_id, user_id, %L, NOW(), '{}'::jsonb,
                         md5('qa:print-choice:project')::uuid, %s, %s, %s, %s, %s, %L, %L, %s, %L::jsonb FROM qa_who$f$,
                  'qa:print-choice:' || n, status,
                  CASE WHEN on_template THEN 'variant_id' ELSE 'NULL' END,
                  CASE WHEN on_template THEN 'sku' ELSE 'NULL' END,
                  CASE WHEN on_template THEN 'template_id' ELSE 'NULL' END,
                  CASE WHEN on_template THEN 'template_code' ELSE 'NULL' END,
                  CASE WHEN requested THEN 'NOW()' ELSE 'NULL' END,
                  method, layout, COALESCE(counted::text, 'NULL'), flags)
$$;

\echo '--- design_draft: the print choice and the submission''s count'
SELECT pg_temp.expect_ok('D0 a draft on the template with a print choice, nothing counted',
    pg_temp.draft('d0', 'DRAFT', 'SCREEN', 'ONE_SIDE', NULL, NULL));
SELECT pg_temp.expect_ok('D0b a draft with no print choice yet',
    pg_temp.draft('d0b', 'DRAFT', NULL, NULL, NULL, NULL));
-- A design waiting for the coordinator has an open round row Sales forwarded (V20270411000500).
INSERT INTO design.design_review_round (id, project_id, submitted_by, submitted_at, version, created_at,
                                        image_rights_terms)
SELECT md5('qa:print-choice:round0')::uuid, md5('qa:print-choice:project')::uuid, user_id, NOW(), 0, NOW(),
       'IMAGE-RIGHTS/1' FROM qa_who;
SELECT pg_temp.expect_ok('D0c waiting for review with a choice and a count',
    pg_temp.draft('d0c', 'PENDING_REVIEW', 'SCREEN', 'ONE_SIDE', 2, '[]') || $q$;
    INSERT INTO design.design_review_round_design (round_id, draft_id, sales_outcome, sales_decided_at,
                                                   sales_decided_by)
    SELECT md5('qa:print-choice:round0')::uuid, md5('qa:print-choice:d0c')::uuid, 'FORWARDED', NOW(), user_id
      FROM qa_who $q$);
SELECT pg_temp.expect_fail('D1 a print method without a layout',
    pg_temp.draft('d1', 'DRAFT', 'SCREEN', NULL, NULL, NULL));
SELECT pg_temp.expect_fail('D2 a layout THREE_SIDES',
    pg_temp.draft('d2', 'DRAFT', 'SCREEN', 'THREE_SIDES', NULL, NULL));
SELECT pg_temp.expect_fail('D3 a print method on a draft without a template',
    pg_temp.draft('d3', 'DRAFT', 'SCREEN', 'ONE_SIDE', NULL, NULL, TRUE, FALSE));
SELECT pg_temp.expect_ok('D3b a draft without a template has no print choice and need not',
    pg_temp.draft('d3b', 'APPROVED', NULL, NULL, NULL, NULL, TRUE, FALSE));
SELECT pg_temp.expect_fail('D4 waiting for review on a template without a print method',
    pg_temp.draft('d4', 'PENDING_REVIEW', NULL, NULL, 2, '[]'));
SELECT pg_temp.expect_fail('D4b approved on a template without the count',
    pg_temp.draft('d4b', 'APPROVED', 'SCREEN', 'ONE_SIDE', NULL, NULL));
SELECT pg_temp.expect_fail('D5 a count without flags',
    pg_temp.draft('d5', 'PENDING_REVIEW', 'SCREEN', 'ONE_SIDE', 2, NULL));
SELECT pg_temp.expect_fail('D6 a draft with a count',
    pg_temp.draft('d6', 'DRAFT', 'SCREEN', 'ONE_SIDE', 2, '[]'));
SELECT pg_temp.expect_fail('D7 review_flags that is an object',
    pg_temp.draft('d7', 'PENDING_REVIEW', 'SCREEN', 'ONE_SIDE', 2, '{}'));
SELECT pg_temp.expect_fail('D7b a negative count',
    pg_temp.draft('d7b', 'PENDING_REVIEW', 'SCREEN', 'ONE_SIDE', -1, '[]'));
SELECT pg_temp.expect_fail('D10 a print method that does not exist',
    pg_temp.draft('d10', 'DRAFT', 'GRAVURE', 'ONE_SIDE', NULL, NULL));
SELECT pg_temp.expect_ok('D11 a returned design is a draft again: its count goes', $q$
    UPDATE design.design_draft SET status = 'DRAFT', counted_colours = NULL, review_flags = NULL
     WHERE id = md5('qa:print-choice:d0c')::uuid $q$);

-- The layout document's print block and the draft's columns.
CREATE FUNCTION pg_temp.document(n TEXT, doc TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$INSERT INTO design.design_document (draft_id, document, checksum, updated_at)
                  VALUES (md5(%L)::uuid, %L, encode(sha256(convert_to(%L, 'UTF8')), 'hex'), NOW())$f$,
                  'qa:print-choice:' || n, doc, doc)
$$;
SELECT pg_temp.expect_ok('D8a a document whose print block is the draft''s choice',
    pg_temp.document('d0', '{"schemaVersion": 2, "print": {"methodCode": "SCREEN", "layout": "ONE_SIDE"}}'));
SELECT pg_temp.expect_fail('D8 a document naming another method than the draft (refused at commit)', $q$
    UPDATE design.design_document
       SET document = '{"schemaVersion": 2, "print": {"methodCode": "DRY_OFFSET", "layout": "ONE_SIDE"}}',
           checksum = encode(sha256(convert_to('{"schemaVersion": 2, "print": {"methodCode": "DRY_OFFSET", "layout": "ONE_SIDE"}}', 'UTF8')), 'hex')
     WHERE draft_id = md5('qa:print-choice:d0')::uuid $q$);
SELECT pg_temp.expect_fail('D8b the draft''s method changed and its document not', $q$
    UPDATE design.design_draft SET print_layout = 'TWO_SIDES' WHERE id = md5('qa:print-choice:d0')::uuid $q$);
SELECT pg_temp.expect_ok('D8c the draft and its document changed together', $q$
    UPDATE design.design_draft SET print_layout = 'TWO_SIDES' WHERE id = md5('qa:print-choice:d0')::uuid;
    UPDATE design.design_document
       SET document = '{"schemaVersion": 2, "print": {"methodCode": "SCREEN", "layout": "TWO_SIDES"}}',
           checksum = encode(sha256(convert_to('{"schemaVersion": 2, "print": {"methodCode": "SCREEN", "layout": "TWO_SIDES"}}', 'UTF8')), 'hex')
     WHERE draft_id = md5('qa:print-choice:d0')::uuid $q$);
SELECT pg_temp.expect_fail('D9 a version 1 document (no print block) while the draft has a method', $q$
    UPDATE design.design_document
       SET document = '{"schemaVersion": 1}', checksum = encode(sha256(convert_to('{"schemaVersion": 1}', 'UTF8')), 'hex')
     WHERE draft_id = md5('qa:print-choice:d0')::uuid $q$);
SELECT pg_temp.expect_fail('D8d a document inserted naming a method its draft has not chosen (refused at commit)',
    pg_temp.document('d0b', '{"schemaVersion": 2, "print": {"methodCode": "SCREEN", "layout": "ONE_SIDE"}}'));
SELECT pg_temp.expect_ok('D9b a version 1 document on a draft without a choice',
    pg_temp.document('d0b', '{"schemaVersion": 1}'));

\echo '--- design_draft: the Sales step'
SELECT pg_temp.expect_fail('SR1 waiting for Sales without a submission time',
    pg_temp.draft('sr1', 'SALES_REVIEW', 'SCREEN', 'ONE_SIDE', 2, '[]', FALSE));
SELECT pg_temp.expect_fail('SR8 waiting for Sales without an open review round row (refused at commit)',
    pg_temp.draft('sr8', 'SALES_REVIEW', 'SCREEN', 'ONE_SIDE', 2, '[]'));
INSERT INTO design.design_review_round (id, project_id, submitted_by, submitted_at, version, created_at,
                                        image_rights_terms)
SELECT md5('qa:print-choice:round')::uuid, md5('qa:print-choice:project')::uuid, user_id, NOW(), 0, NOW(),
       'IMAGE-RIGHTS/1' FROM qa_who;
SELECT pg_temp.expect_ok('SR8b waiting for Sales with an open row Sales have not handled', $q$
    INSERT INTO design.design_draft (id, customer_id, product_id, owner_user_id, status, created_at, current_artifacts,
                                     project_id, variant_id, sku, template_id, template_code, review_requested_at,
                                     print_method_code, print_layout, counted_colours, review_flags)
    SELECT md5('qa:print-choice:sr8b')::uuid, customer_id, product_id, user_id, 'SALES_REVIEW', NOW(), '{}'::jsonb,
           md5('qa:print-choice:project')::uuid, variant_id, sku, template_id, template_code, NOW(), 'SCREEN',
           'ONE_SIDE', 2, '[]'::jsonb FROM qa_who;
    INSERT INTO design.design_review_round_design (round_id, draft_id)
    VALUES (md5('qa:print-choice:round')::uuid, md5('qa:print-choice:sr8b')::uuid) $q$);
SELECT pg_temp.expect_fail('SR8c Sales forward the row while the design still waits for Sales', $q$
    UPDATE design.design_review_round_design
       SET sales_outcome = 'FORWARDED', sales_decided_at = NOW(), sales_decided_by = (SELECT user_id FROM qa_who)
     WHERE draft_id = md5('qa:print-choice:sr8b')::uuid $q$);
SELECT pg_temp.expect_ok('SR8d Sales forward the row and the design waits for the coordinator', $q$
    UPDATE design.design_review_round_design
       SET sales_outcome = 'FORWARDED', sales_decided_at = NOW(), sales_decided_by = (SELECT user_id FROM qa_who)
     WHERE draft_id = md5('qa:print-choice:sr8b')::uuid;
    UPDATE design.design_draft SET status = 'PENDING_REVIEW' WHERE id = md5('qa:print-choice:sr8b')::uuid $q$);
SELECT pg_temp.expect_ok('PJ0 another design waiting for Sales, in the round', $q$
    INSERT INTO design.design_draft (id, customer_id, product_id, owner_user_id, status, created_at, current_artifacts,
                                     project_id, variant_id, sku, template_id, template_code, review_requested_at,
                                     print_method_code, print_layout, counted_colours, review_flags)
    SELECT md5('qa:print-choice:pj1')::uuid, customer_id, product_id, user_id, 'SALES_REVIEW', NOW(), '{}'::jsonb,
           md5('qa:print-choice:project')::uuid, variant_id, sku, template_id, template_code, NOW(), 'SCREEN',
           'ONE_SIDE', 2, '[]'::jsonb FROM qa_who;
    INSERT INTO design.design_review_round_design (round_id, draft_id)
    VALUES (md5('qa:print-choice:round')::uuid, md5('qa:print-choice:pj1')::uuid) $q$);
SELECT pg_temp.expect_fail('PJ1 a design waiting for Sales cannot change project', $q$
    UPDATE design.design_draft SET project_id = md5('qa:print-choice:project2')::uuid
     WHERE id = md5('qa:print-choice:pj1')::uuid $q$);
SELECT pg_temp.expect_fail('SR3 Sales return a design while its row stays open', $q$
    UPDATE design.design_review_round_design
       SET sales_outcome = 'RETURNED', sales_decided_at = NOW(), sales_decided_by = (SELECT user_id FROM qa_who)
     WHERE draft_id = md5('qa:print-choice:sr8b')::uuid $q$);
SELECT pg_temp.expect_fail('SR3b a forwarded design''s Sales outcome changed to RETURNED (tg_..._sales_frozen)', $q$
    UPDATE design.design_review_round_design
       SET sales_outcome = 'RETURNED', sales_decided_at = '2027-04-11 10:00+07', sales_decided_by = (SELECT user_id FROM qa_who),
           outcome = 'RETURNED', decided_at = '2027-04-11 10:00+07'
     WHERE draft_id = md5('qa:print-choice:sr8b')::uuid;
    UPDATE design.design_draft SET status = 'DRAFT', counted_colours = NULL, review_flags = NULL
     WHERE id = md5('qa:print-choice:sr8b')::uuid $q$);
SELECT pg_temp.expect_fail('SR3c ... nor its time (tg_..._sales_frozen)', $q$
    UPDATE design.design_review_round_design SET sales_decided_at = sales_decided_at + interval '1 minute'
     WHERE draft_id = md5('qa:print-choice:sr8b')::uuid $q$);
SELECT pg_temp.expect_fail('SR3d ... nor who decided (tg_..._sales_frozen)', $q$
    UPDATE design.design_review_round_design
       SET sales_decided_by = (SELECT id FROM identity.app_user WHERE id <> (SELECT user_id FROM qa_who) ORDER BY id LIMIT 1)
     WHERE draft_id = md5('qa:print-choice:sr8b')::uuid $q$);
SELECT pg_temp.expect_ok('SR3e the coordinator still decides a forwarded row: the Sales columns unchanged', $q$
    UPDATE design.design_review_round_design SET outcome = 'RETURNED', decided_at = NOW()
     WHERE draft_id = md5('qa:print-choice:sr8b')::uuid;
    UPDATE design.design_draft SET status = 'DRAFT', counted_colours = NULL, review_flags = NULL
     WHERE id = md5('qa:print-choice:sr8b')::uuid $q$);
SELECT pg_temp.expect_ok('SR3f Sales return a design waiting for them: its row closes RETURNED at the same moment', $q$
    INSERT INTO design.design_draft (id, customer_id, product_id, owner_user_id, status, created_at, current_artifacts,
                                     project_id, variant_id, sku, template_id, template_code, review_requested_at,
                                     print_method_code, print_layout, counted_colours, review_flags)
    SELECT md5('qa:print-choice:sr3f')::uuid, customer_id, product_id, user_id, 'SALES_REVIEW', NOW(), '{}'::jsonb,
           md5('qa:print-choice:project')::uuid, variant_id, sku, template_id, template_code, NOW(), 'SCREEN',
           'ONE_SIDE', 2, '[]'::jsonb FROM qa_who;
    INSERT INTO design.design_review_round_design (round_id, draft_id)
    VALUES (md5('qa:print-choice:round')::uuid, md5('qa:print-choice:sr3f')::uuid);
    SET CONSTRAINTS ALL IMMEDIATE;
    SET CONSTRAINTS ALL DEFERRED;
    UPDATE design.design_review_round_design
       SET sales_outcome = 'RETURNED', sales_decided_at = '2027-04-11 10:00+07', sales_decided_by = (SELECT user_id FROM qa_who),
           outcome = 'RETURNED', decided_at = '2027-04-11 10:00+07'
     WHERE draft_id = md5('qa:print-choice:sr3f')::uuid;
    UPDATE design.design_draft SET status = 'DRAFT', counted_colours = NULL, review_flags = NULL
     WHERE id = md5('qa:print-choice:sr3f')::uuid $q$);
-- SR9 and SR10 insert a row of their own, so only the CHECK under test can refuse it (d0b is a draft: no step rule).
SELECT pg_temp.expect_fail('SR9 a Sales outcome without who decided (ck_..._sales)', $q$
    INSERT INTO design.design_review_round_design (round_id, draft_id, sales_outcome, sales_decided_at)
    VALUES (md5('qa:print-choice:round')::uuid, md5('qa:print-choice:d0b')::uuid, 'FORWARDED', NOW()) $q$);
SELECT pg_temp.expect_fail('SR10 a Sales outcome that is not FORWARDED or RETURNED (ck_..._sales)', $q$
    INSERT INTO design.design_review_round_design (round_id, draft_id, sales_outcome, sales_decided_at,
                                                   sales_decided_by)
    SELECT md5('qa:print-choice:round')::uuid, md5('qa:print-choice:d0b')::uuid, 'APPROVED', NOW(), user_id
      FROM qa_who $q$);
SELECT pg_temp.expect_ok('SR10b the same row, FORWARDED, is accepted (the two above failed on their CHECK alone)', $q$
    INSERT INTO design.design_review_round_design (round_id, draft_id, sales_outcome, sales_decided_at,
                                                   sales_decided_by)
    SELECT md5('qa:print-choice:round')::uuid, md5('qa:print-choice:d0b')::uuid, 'FORWARDED', NOW(), user_id
      FROM qa_who;
    DELETE FROM design.design_review_round_design
     WHERE round_id = md5('qa:print-choice:round')::uuid AND draft_id = md5('qa:print-choice:d0b')::uuid $q$);
SELECT pg_temp.expect_fail('SR11 the open row of a design waiting for Sales moved to another design (refused at commit)', $q$
    INSERT INTO design.design_draft (id, customer_id, product_id, owner_user_id, status, created_at, current_artifacts,
                                     project_id, variant_id, sku, template_id, template_code, review_requested_at,
                                     print_method_code, print_layout, counted_colours, review_flags)
    SELECT md5('qa:print-choice:sr11')::uuid, customer_id, product_id, user_id, 'SALES_REVIEW', NOW(), '{}'::jsonb,
           md5('qa:print-choice:project')::uuid, variant_id, sku, template_id, template_code, NOW(), 'SCREEN',
           'ONE_SIDE', 2, '[]'::jsonb FROM qa_who;
    INSERT INTO design.design_review_round_design (round_id, draft_id)
    VALUES (md5('qa:print-choice:round')::uuid, md5('qa:print-choice:sr11')::uuid);
    SET CONSTRAINTS ALL IMMEDIATE;
    SET CONSTRAINTS ALL DEFERRED;
    UPDATE design.design_review_round_design SET draft_id = md5('qa:print-choice:d0b')::uuid
     WHERE draft_id = md5('qa:print-choice:sr11')::uuid $q$);
-- pj1 still waits for Sales, its row not handled.
SELECT pg_temp.expect_fail('SR2 the coordinator decides a row Sales did not handle', $q$
    UPDATE design.design_review_round_design SET outcome = 'APPROVED', decided_at = NOW()
     WHERE draft_id = md5('qa:print-choice:pj1')::uuid $q$);
SELECT pg_temp.expect_fail('SR4 waiting for the coordinator while its row was not forwarded (refused at commit)', $q$
    UPDATE design.design_draft SET status = 'PENDING_REVIEW' WHERE id = md5('qa:print-choice:pj1')::uuid $q$);
SELECT pg_temp.expect_fail('SR4b waiting for the coordinator with no open row at all (refused at commit)',
    pg_temp.draft('sr4b', 'PENDING_REVIEW', 'SCREEN', 'ONE_SIDE', 2, '[]'));
SELECT pg_temp.expect_ok('SR2b Sales forward pj1, then the coordinator approves it', $q$
    UPDATE design.design_review_round_design
       SET sales_outcome = 'FORWARDED', sales_decided_at = NOW(), sales_decided_by = (SELECT user_id FROM qa_who)
     WHERE draft_id = md5('qa:print-choice:pj1')::uuid;
    UPDATE design.design_draft SET status = 'PENDING_REVIEW' WHERE id = md5('qa:print-choice:pj1')::uuid;
    UPDATE design.design_review_round_design SET outcome = 'APPROVED', decided_at = NOW()
     WHERE draft_id = md5('qa:print-choice:pj1')::uuid;
    UPDATE design.design_draft SET status = 'APPROVED' WHERE id = md5('qa:print-choice:pj1')::uuid $q$);

\echo '--- design_review_round: the image-rights commitment (task 3.6)'
SELECT pg_temp.expect_fail('IR1 a round without the commitment', $q$
    INSERT INTO design.design_review_round (id, project_id, submitted_by, submitted_at, version, created_at)
    SELECT gen_random_uuid(), md5('qa:print-choice:project')::uuid, user_id, NOW(), 0, NOW() FROM qa_who $q$);
SELECT pg_temp.expect_fail('IR2 a commitment that names no wording version', $q$
    INSERT INTO design.design_review_round (id, project_id, submitted_by, submitted_at, version, created_at,
                                            image_rights_terms)
    SELECT gen_random_uuid(), md5('qa:print-choice:project')::uuid, user_id, NOW(), 0, NOW(), 'yes' FROM qa_who $q$);
SELECT pg_temp.expect_true('IR3 every round carries a commitment',
    NOT EXISTS (SELECT 1 FROM design.design_review_round WHERE image_rights_terms IS NULL));

\echo '--- design_decision: decision types, suggestions, return issues'
CREATE FUNCTION pg_temp.decision(n TEXT, kind TEXT, method TEXT, layout TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$INSERT INTO design.design_decision (id, draft_id, actor_id, decision, notes, draft_version, version,
                         created_at, suggested_print_method_code, suggested_print_layout)
                  SELECT md5(%L)::uuid, md5('qa:print-choice:d0')::uuid, user_id, %L, 'qa', 0, 0, NOW(), %L, %L
                    FROM qa_who$f$,
                  'qa:print-choice:decision:' || n, kind, method, layout)
$$;
SELECT pg_temp.expect_ok('SR5a a return suggesting another method',
    pg_temp.decision('returned', 'RETURNED', 'DRY_OFFSET', 'FULL_WRAP'));
SELECT pg_temp.expect_ok('SR5b a Sales return, no suggestion',
    pg_temp.decision('sales-returned', 'SALES_RETURNED', NULL, NULL));
SELECT pg_temp.expect_ok('SR5c a Sales forward',
    pg_temp.decision('sales-forwarded', 'SALES_FORWARDED', NULL, NULL));
SELECT pg_temp.expect_ok('SR5d an approval', pg_temp.decision('approved', 'APPROVED', NULL, NULL));
SELECT pg_temp.expect_fail('SR5 a suggested method on an approval',
    pg_temp.decision('x1', 'APPROVED', 'SCREEN', 'ONE_SIDE'));
SELECT pg_temp.expect_fail('SR6 a suggested method without a layout',
    pg_temp.decision('x2', 'SALES_RETURNED', 'SCREEN', NULL));
SELECT pg_temp.expect_fail('SR6b a suggested layout THREE_SIDES',
    pg_temp.decision('x3', 'RETURNED', 'SCREEN', 'THREE_SIDES'));
SELECT pg_temp.expect_fail('SR6c a suggested method that does not exist',
    pg_temp.decision('x4', 'RETURNED', 'GRAVURE', 'ONE_SIDE'));
SELECT pg_temp.expect_fail('SR7 a decision type FOO', pg_temp.decision('x5', 'FOO', NULL, NULL));

CREATE FUNCTION pg_temp.issue(n TEXT, pos INT, kind TEXT, rule TEXT, surface TEXT, element TEXT) RETURNS TEXT
    LANGUAGE sql AS $$
    SELECT format($f$INSERT INTO design.design_decision_issue (decision_id, position, decision, rule, surface_code,
                         element_id, note)
                  VALUES (md5(%L)::uuid, %s, %L, %L, %L, %L, NULL)$f$,
                  'qa:print-choice:decision:' || n, pos, kind, rule, surface, element)
$$;
SELECT pg_temp.expect_ok('I0 an issue of a return, on an element',
    pg_temp.issue('returned', 0, 'RETURNED', 'COLOR_COUNT_EXCEEDED', 'BODY', 'logo-1'));
SELECT pg_temp.expect_ok('I0b an issue of a Sales return, of the whole design',
    pg_temp.issue('sales-returned', 0, 'SALES_RETURNED', 'OTHER', NULL, NULL));
SELECT pg_temp.expect_ok('I0c issues on the lid and the base of a box (V20270426000200)',
    pg_temp.issue('returned', 8, 'RETURNED', 'TEXT_TOO_SMALL', 'TOP', 'text-1') || ';'
    || pg_temp.issue('returned', 9, 'RETURNED', 'OTHER', 'BOTTOM', NULL));
SELECT pg_temp.expect_fail('I1 an issue attached to an approval',
    pg_temp.issue('approved', 0, 'APPROVED', 'OTHER', NULL, NULL));
SELECT pg_temp.expect_fail('I1b an issue claiming RETURNED on a Sales return',
    pg_temp.issue('sales-returned', 1, 'RETURNED', 'OTHER', NULL, NULL));
SELECT pg_temp.expect_fail('I2 a rule in lower case',
    pg_temp.issue('returned', 1, 'RETURNED', 'on_seam', 'BODY', NULL));
SELECT pg_temp.expect_fail('I3 an element without a surface',
    pg_temp.issue('returned', 2, 'RETURNED', 'ON_SEAM', NULL, 'logo-1'));
SELECT pg_temp.expect_fail('I3b a surface that is not a print area code',
    pg_temp.issue('returned', 3, 'RETURNED', 'ON_SEAM', 'WRAP', NULL));
SELECT pg_temp.expect_fail('I3c the same position twice',
    pg_temp.issue('returned', 0, 'RETURNED', 'ON_SEAM', 'BODY', NULL));
SELECT pg_temp.expect_fail('I4 an issue is never changed', $q$
    UPDATE design.design_decision_issue SET note = 'other'
     WHERE decision_id = md5('qa:print-choice:decision:returned')::uuid $q$);
SELECT pg_temp.expect_fail('I4b ... nor removed', $q$
    DELETE FROM design.design_decision_issue WHERE decision_id = md5('qa:print-choice:decision:returned')::uuid $q$);

\echo '--- design_asset: reduced images'
INSERT INTO design.design_asset (draft_id, id, storage_key, original_name, content_type, size_bytes, checksum, width_px,
                                 height_px, created_at)
VALUES (md5('qa:print-choice:d0')::uuid, md5('qa:print-choice:asset:a')::uuid, 'design-assets/2027/04/qa-pc-a.png',
        'logo.png', 'image/png', 10, repeat('a', 64), 10, 10, NOW()),
       (md5('qa:print-choice:d0b')::uuid, md5('qa:print-choice:asset:b')::uuid, 'design-assets/2027/04/qa-pc-b.png',
        'logo.png', 'image/png', 10, repeat('a', 64), 10, 10, NOW());
CREATE FUNCTION pg_temp.reduced(draft TEXT, from_asset TEXT, colours INT, own_id TEXT DEFAULT NULL) RETURNS TEXT
    LANGUAGE sql AS $$
    SELECT format($f$INSERT INTO design.design_asset (draft_id, id, storage_key, original_name, content_type,
                         size_bytes, checksum, width_px, height_px, created_at, reduced_from_asset_id, reduced_colours)
                  VALUES (md5(%L)::uuid, %s, 'design-assets/2027/04/qa-pc-r.png', 'logo-2c.png', 'image/png', 10,
                          repeat('b', 64), 10, 10, NOW(), %s, %s)$f$,
                  'qa:print-choice:' || draft,
                  COALESCE(quote_literal(md5(own_id)) || '::uuid', 'gen_random_uuid()'),
                  CASE WHEN from_asset IS NULL THEN 'NULL' ELSE quote_literal(md5(from_asset)) || '::uuid' END,
                  COALESCE(colours::text, 'NULL'))
$$;
SELECT pg_temp.expect_ok('R0 an image reduced to 2 colours from one of the same design',
    pg_temp.reduced('d0', 'qa:print-choice:asset:a', 2));
SELECT pg_temp.expect_fail('R1 reduced from an image of another design',
    pg_temp.reduced('d0', 'qa:print-choice:asset:b', 2));
SELECT pg_temp.expect_fail('R2 a colour count without an original',
    pg_temp.reduced('d0', NULL, 2));
SELECT pg_temp.expect_fail('R2b an original without a colour count',
    pg_temp.reduced('d0', 'qa:print-choice:asset:a', NULL));
SELECT pg_temp.expect_fail('R2c reduced to 13 colours',
    pg_temp.reduced('d0', 'qa:print-choice:asset:a', 13));
SELECT pg_temp.expect_fail('R3 reduced from itself',
    pg_temp.reduced('d0', 'qa:print-choice:asset:self', 2, 'qa:print-choice:asset:self'));

\echo '--- design_artifact: the rule fingerprint'
CREATE FUNCTION pg_temp.artifact(checksum TEXT, template_version BIGINT, fingerprint TEXT) RETURNS TEXT
    LANGUAGE sql AS $$
    SELECT format($f$INSERT INTO design.design_artifact (id, draft_id, storage_key, original_name, content_type,
                         size_bytes, stored_at, checksum, version, created_at, artifact_role, document_checksum,
                         template_version, print_rule_fingerprint)
                  VALUES (gen_random_uuid(), md5('qa:print-choice:d0')::uuid, 'design-renders/qa-pc-' || gen_random_uuid() || '.png', 'p.png',
                          'image/png', 10, NOW(), repeat('c', 64), 0, NOW(), 'CUSTOMER_PREVIEW', %L, %s, %L)$f$,
                  checksum, COALESCE(template_version::text, 'NULL'), fingerprint)
$$;
SELECT pg_temp.expect_ok('A0 a file rendered from the layout, with its template version and rule fingerprint',
    pg_temp.artifact(repeat('d', 64), 1,
                     product.print_rule_fingerprint(product.effective_print_rule(
                         md5('demo:wf02:template:LY-GIAY-DEMO-12OZ')::uuid, 'SCREEN', 'ONE_SIDE'))));
SELECT pg_temp.expect_ok('A0b an uploaded file: none of the three', pg_temp.artifact(NULL, NULL, NULL));
SELECT pg_temp.expect_fail('A1 a file rendered from the layout without a fingerprint',
    pg_temp.artifact(repeat('d', 64), 1, NULL));
SELECT pg_temp.expect_fail('A1b a fingerprint on a file not rendered from the layout',
    pg_temp.artifact(NULL, NULL, repeat('e', 64)));
SELECT pg_temp.expect_fail('A2 a fingerprint that is not lower-case hex',
    pg_temp.artifact(repeat('d', 64), 1, repeat('E', 64)));

\echo '--- design_snapshot: what was approved to print'
CREATE TEMP TABLE qa_rule ON COMMIT DROP AS
SELECT product.effective_print_rule(md5('demo:wf02:template:LY-GIAY-DEMO-12OZ')::uuid, 'SCREEN', 'ONE_SIDE') AS rule;
CREATE FUNCTION pg_temp.snapshot(method TEXT, layout TEXT, colours INT, plates INT, reason TEXT, rule_sql TEXT)
    RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$INSERT INTO design.design_snapshot (id, draft_id, checksum, artifact_url, confirmed_at, created_at,
                         artifact_manifest, print_method_code, print_layout, colour_count, plate_count,
                         over_limit_reason, print_rule)
                  SELECT gen_random_uuid(), md5('qa:print-choice:d0')::uuid, repeat('e', 64), 'design-renders/qa.png',
                         NOW(), NOW(), '[]'::jsonb, %L, %L, %s, %s, %L, %s FROM qa_rule$f$,
                  method, layout, COALESCE(colours::text, 'NULL'), COALESCE(plates::text, 'NULL'), reason, rule_sql)
$$;
SELECT pg_temp.expect_ok('S0 SCREEN one side, 2 colours on 2 plates, the rule frozen',
    pg_temp.snapshot('SCREEN', 'ONE_SIDE', 2, 2, NULL, 'rule'));
SELECT pg_temp.expect_ok('S0b white that does not count and an underbase: 2 colours on 4 plates',
    pg_temp.snapshot('SCREEN', 'ONE_SIDE', 2, 4, NULL, 'rule'));
SELECT pg_temp.expect_ok('S0c no counted colour (white only) still prints on one plate',
    pg_temp.snapshot('SCREEN', 'ONE_SIDE', 0, 1, NULL, 'rule'));
SELECT pg_temp.expect_fail('S1 a snapshot without a print method',
    pg_temp.snapshot(NULL, 'ONE_SIDE', 2, 2, NULL, 'rule'));
SELECT pg_temp.expect_fail('S1b ... without a frozen rule',
    pg_temp.snapshot('SCREEN', 'ONE_SIDE', 2, 2, NULL, 'NULL'));
SELECT pg_temp.expect_fail('S1c ... without the colour count',
    pg_temp.snapshot('SCREEN', 'ONE_SIDE', NULL, 2, NULL, 'rule'));
SELECT pg_temp.expect_fail('S2 a frozen rule of another method than the column',
    pg_temp.snapshot('SCREEN', 'ONE_SIDE', 2, 2, NULL, $r$rule || '{"methodCode": "OFFSET"}'$r$));
SELECT pg_temp.expect_fail('S2b a frozen rule of another layout than the column',
    pg_temp.snapshot('SCREEN', 'TWO_SIDES', 2, 2, NULL, 'rule'));
-- Under a REVIEW rule with a reason, so the colour bound alone refuses it.
SELECT pg_temp.expect_fail('S3 13 colours (ck_design_snapshot_colours)',
    pg_temp.snapshot('SCREEN', 'ONE_SIDE', 13, 13, 'Khách chấp nhận', $r$rule || '{"overLimitPolicy": "REVIEW"}'$r$));
SELECT pg_temp.expect_ok('S3b 12 colours under the same rule and reason',
    pg_temp.snapshot('SCREEN', 'ONE_SIDE', 12, 12, 'Khách chấp nhận', $r$rule || '{"overLimitPolicy": "REVIEW"}'$r$));
SELECT pg_temp.expect_fail('S4 fewer plates than colours',
    pg_temp.snapshot('SCREEN', 'ONE_SIDE', 2, 1, NULL, 'rule'));
SELECT pg_temp.expect_fail('S4b no plate at all',
    pg_temp.snapshot('SCREEN', 'ONE_SIDE', 0, 0, NULL, 'rule'));
SELECT pg_temp.expect_fail('S5 more plates than colours + 2',
    pg_temp.snapshot('SCREEN', 'ONE_SIDE', 2, 5, NULL, 'rule'));
SELECT pg_temp.expect_fail('S6 over the limit without a reason',
    pg_temp.snapshot('SCREEN', 'ONE_SIDE', 4, 4, NULL, $r$rule || '{"overLimitPolicy": "REVIEW"}'$r$));
SELECT pg_temp.expect_ok('S6b over the limit with a reason under a REVIEW rule',
    pg_temp.snapshot('SCREEN', 'ONE_SIDE', 4, 4, 'Khách chấp nhận in 4 màu',
                     $r$rule || '{"overLimitPolicy": "REVIEW"}'$r$));
SELECT pg_temp.expect_fail('S7 a reason under a BLOCK rule',
    pg_temp.snapshot('SCREEN', 'ONE_SIDE', 4, 4, 'Khách chấp nhận in 4 màu', 'rule'));
SELECT pg_temp.expect_fail('S7b a blank reason',
    pg_temp.snapshot('SCREEN', 'ONE_SIDE', 4, 4, '  ', $r$rule || '{"overLimitPolicy": "REVIEW"}'$r$));
SELECT pg_temp.expect_fail('S8 a reason while within the limit',
    pg_temp.snapshot('SCREEN', 'ONE_SIDE', 2, 2, 'Không cần', $r$rule || '{"overLimitPolicy": "REVIEW"}'$r$));
SELECT pg_temp.expect_fail('S9 a frozen rule missing bleedMm',
    pg_temp.snapshot('SCREEN', 'ONE_SIDE', 2, 2, NULL, $r$rule - 'bleedMm'$r$));
SELECT pg_temp.expect_fail('S9b a frozen rule that is an array',
    pg_temp.snapshot('SCREEN', 'ONE_SIDE', 2, 2, NULL, $r$'[]'::jsonb$r$));
SELECT pg_temp.expect_fail('S11 a frozen limit that is JSON null (ck_design_snapshot_print_rule)',
    pg_temp.snapshot('SCREEN', 'ONE_SIDE', 4, 4, NULL, $r$rule || '{"maxColours": null}'$r$));
SELECT pg_temp.expect_fail('S11b a frozen limit that is a string (ck_design_snapshot_print_rule)',
    pg_temp.snapshot('SCREEN', 'ONE_SIDE', 2, 2, NULL, $r$rule || '{"maxColours": "3"}'$r$));
SELECT pg_temp.expect_fail('S11c a frozen policy that is JSON null, with a reason (ck_design_snapshot_print_rule)',
    pg_temp.snapshot('SCREEN', 'ONE_SIDE', 4, 4, 'Khách chấp nhận', $r$rule || '{"overLimitPolicy": null}'$r$));
SELECT pg_temp.expect_fail('S11d a frozen method that is JSON null (ck_design_snapshot_print_rule)',
    pg_temp.snapshot('SCREEN', 'ONE_SIDE', 2, 2, NULL, $r$rule || '{"methodCode": null}'$r$));
SELECT pg_temp.expect_fail('S12 a method that does not exist, column and rule alike (fk_design_snapshot_print_method)',
    pg_temp.snapshot('GRAVURE', 'ONE_SIDE', 2, 2, NULL, $r$rule || '{"methodCode": "GRAVURE"}'$r$));
SELECT pg_temp.expect_fail('S10 a snapshot is still never changed', $q$
    UPDATE design.design_snapshot SET colour_count = 3
     WHERE id = (SELECT id FROM design.design_snapshot ORDER BY id LIMIT 1) $q$);

\echo '--- the effective rule and its fingerprint'
SELECT pg_temp.expect_true('FP1 the same rule gives the same fingerprint',
    (SELECT product.print_rule_fingerprint(rule) = product.print_rule_fingerprint(rule) FROM qa_rule));
SELECT pg_temp.expect_true('FP1b changing maxColours changes the fingerprint',
    (SELECT product.print_rule_fingerprint(rule)
            <> product.print_rule_fingerprint(rule || '{"maxColours": 4}') FROM qa_rule));
SELECT pg_temp.expect_true('FP1c a frame of 60 and of 60.00 give the same fingerprint',
    (SELECT product.print_rule_fingerprint(rule || '{"frameWidthMm": 60}')
            = product.print_rule_fingerprint(rule || '{"frameWidthMm": 60.00}') FROM qa_rule));
SELECT pg_temp.expect_true('FP1d bleed is in the fingerprint',
    (SELECT product.print_rule_fingerprint(rule)
            <> product.print_rule_fingerprint(rule || '{"bleedMm": 5}') FROM qa_rule));
SELECT pg_temp.expect_true('FP1e names, the note, the type and the sources are not',
    (SELECT product.print_rule_fingerprint(rule)
            = product.print_rule_fingerprint(rule || '{"methodName": "x", "customerNote": "y", "productTypeCode": "Z", "sources": {}}')
       FROM qa_rule));
SELECT pg_temp.expect_true('FP1f an absent value and JSON null are both "-"',
    (SELECT product.print_rule_fingerprint(rule - 'seamMode') = product.print_rule_fingerprint(rule) FROM qa_rule));
SELECT pg_temp.expect_true('FP2 the canonical string of the demo rule, by hand',
    (SELECT product.print_rule_fingerprint(rule) = encode(sha256(convert_to(
        'print-rule/1|SCREEN|ONE_SIDE|SPOT|3|true|true|true|SOLID|0.35|8.00|0.50|10.00|true|BLOCK|RECT_MEDIAN|60.00|-|-|-|3.00|3.00|3.00|0.00',
        'UTF8')), 'hex') FROM qa_rule));
SELECT pg_temp.expect_true('FP3 the demo template offers SCREEN one side, not SCREEN all round (no paper cell)',
    product.effective_print_rule(md5('demo:wf02:template:LY-GIAY-DEMO-12OZ')::uuid, 'SCREEN', 'ONE_SIDE') IS NOT NULL
    AND product.effective_print_rule(md5('demo:wf02:template:LY-GIAY-DEMO-12OZ')::uuid, 'SCREEN', 'FULL_WRAP') IS NULL);
\echo '--- the demo backfill'
-- (the four cups produced before print by FLEXO all round since V20270420002890, kept plates: QUYET-DINH-16-12 C4 B-1)
SELECT pg_temp.expect_true('BK1 every demo snapshot has SCREEN one side (FLEXO all round for a cup produced before), '
        || '2 colours on 2 plates and a valid rule',
    NOT EXISTS (SELECT 1 FROM design.design_snapshot s
                 WHERE s.draft_id <> md5('qa:print-choice:d0')::uuid
                   AND NOT ((s.print_method_code, s.print_layout) IN (('SCREEN', 'ONE_SIDE'), ('FLEXO', 'FULL_WRAP'))
                            AND s.colour_count = 2
                            AND s.plate_count = 2 AND s.print_rule ->> 'productTypeCode' = 'CUP_PAPER_WHITE'))
    AND (SELECT count(*) >= 8 FROM design.design_snapshot WHERE draft_id <> md5('qa:print-choice:d0')::uuid));
SELECT pg_temp.expect_true('BK2 every approved demo design on a template carries SCREEN and its count',
    NOT EXISTS (SELECT 1 FROM design.design_draft
                 WHERE status = 'APPROVED' AND template_id IS NOT NULL
                   AND (print_method_code IS NULL OR counted_colours IS NULL)));

\echo '--- permissions'
SELECT pg_temp.expect_true('PE1 Sales Staff and the Sales Manager hold the three design-sales-reviews permissions',
    (SELECT count(*) = 6 FROM identity.role_permission rp
       JOIN identity.app_role r ON r.id = rp.role_id
       JOIN identity.permission p ON p.id = rp.permission_id
      WHERE p.code LIKE 'design-sales-reviews:%' AND r.code IN ('SALES_STAFF', 'SALES_MANAGER')));
SELECT pg_temp.expect_true('PE2 nobody else but the System Admin, who holds every permission',
    NOT EXISTS (SELECT 1 FROM identity.role_permission rp
                  JOIN identity.app_role r ON r.id = rp.role_id
                  JOIN identity.permission p ON p.id = rp.permission_id
                 WHERE p.code LIKE 'design-sales-reviews:%'
                   AND r.code NOT IN ('SALES_STAFF', 'SALES_MANAGER', 'SYSTEM_ADMIN')));

\echo '--- an INACTIVE method'
UPDATE product.print_methods SET status = 'INACTIVE' WHERE code = 'SCREEN';
SELECT pg_temp.expect_true('FP3b an INACTIVE method is offered nowhere',
    product.effective_print_rule(md5('demo:wf02:template:LY-GIAY-DEMO-12OZ')::uuid, 'SCREEN', 'ONE_SIDE') IS NULL);

ROLLBACK;
\echo 'PASS 99_design_print_choice'
