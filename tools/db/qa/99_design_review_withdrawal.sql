-- =============================================================================
-- A customer withdraws a design waiting for Sales (V20270414000110, owner item 5): its round row closes WITHDRAWN,
-- with no Sales outcome, and the design is a draft again; the history knows WITHDRAWN. Needs the demo seed; rolled
-- back.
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

-- A demo customer with its account, a project and a round, on the demo paper cup template.
CREATE TEMP TABLE qa_who ON COMMIT DROP AS
SELECT c.id AS customer_id, u.id AS user_id, ct.id AS template_id, ct.code AS template_code, v.id AS variant_id,
       v.sku, v.product_id
  FROM customer.customer c
  JOIN identity.app_user u ON u.id = c.user_id
  JOIN product.customization_templates ct ON ct.id = md5('demo:wf02:template:LY-GIAY-DEMO-12OZ')::uuid
  JOIN product.variants v ON v.id = ct.variant_id
 ORDER BY c.id
 LIMIT 1;
SELECT pg_temp.expect_true('WD0 a demo customer and the demo cup template', (SELECT count(*) = 1 FROM qa_who));

INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, version, created_at)
SELECT md5('qa:withdrawal:project')::uuid, customer_id, user_id, 'QA withdrawal', 'ACTIVE', 0, NOW() FROM qa_who;
INSERT INTO design.design_review_round (id, project_id, submitted_by, submitted_at, version, created_at,
                                        image_rights_terms)
SELECT md5('qa:withdrawal:round')::uuid, md5('qa:withdrawal:project')::uuid, user_id, NOW(), 0, NOW(),
       'IMAGE-RIGHTS/1' FROM qa_who;

-- A design waiting for Sales in the round.
CREATE FUNCTION pg_temp.waiting(n TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$INSERT INTO design.design_draft (id, customer_id, product_id, owner_user_id, status, created_at,
                         current_artifacts, project_id, variant_id, sku, template_id, template_code, review_requested_at,
                         print_method_code, print_layout, counted_colours, review_flags)
                  SELECT md5(%L)::uuid, customer_id, product_id, user_id, 'SALES_REVIEW', NOW(), '{}'::jsonb,
                         md5('qa:withdrawal:project')::uuid, variant_id, sku, template_id, template_code, NOW(),
                         'SCREEN', 'ONE_SIDE', 2, '[]'::jsonb FROM qa_who;
                  INSERT INTO design.design_review_round_design (round_id, draft_id)
                  VALUES (md5('qa:withdrawal:round')::uuid, md5(%L)::uuid)$f$,
                  'qa:withdrawal:' || n, 'qa:withdrawal:' || n)
$$;

SELECT pg_temp.expect_ok('WD1 a design waiting for Sales', pg_temp.waiting('w1'));
SELECT pg_temp.expect_ok('WD2 the customer withdraws it: the row closes WITHDRAWN, the design is a draft', $q$
    UPDATE design.design_review_round_design SET outcome = 'WITHDRAWN', decided_at = NOW()
     WHERE draft_id = md5('qa:withdrawal:w1')::uuid;
    UPDATE design.design_draft SET status = 'DRAFT', counted_colours = NULL, review_flags = NULL
     WHERE id = md5('qa:withdrawal:w1')::uuid $q$);
SELECT pg_temp.expect_ok('WD3 the history records WITHDRAWN', $q$
    INSERT INTO design.design_decision (id, draft_id, actor_id, decision, notes, draft_version, created_at)
    SELECT md5('qa:withdrawal:decision')::uuid, md5('qa:withdrawal:w1')::uuid, user_id, 'WITHDRAWN',
           'Withdrawn by the customer', 0, NOW() FROM qa_who $q$);
SELECT pg_temp.expect_fail('WD4 a decision type that is not on the list', $q$
    INSERT INTO design.design_decision (id, draft_id, actor_id, decision, notes, draft_version, created_at)
    SELECT md5('qa:withdrawal:decision2')::uuid, md5('qa:withdrawal:w1')::uuid, user_id, 'CANCELLED', 'x', 0, NOW()
      FROM qa_who $q$);

SELECT pg_temp.expect_ok('WD5 another design waiting for Sales', pg_temp.waiting('w2'));
SELECT pg_temp.expect_fail('WD6 withdrawn while the design still waits for Sales (tg_design_draft_review_step)', $q$
    UPDATE design.design_review_round_design SET outcome = 'WITHDRAWN', decided_at = NOW()
     WHERE draft_id = md5('qa:withdrawal:w2')::uuid $q$);
SELECT pg_temp.expect_fail('WD7 withdrawn without the time (ck_design_review_round_design_decided)', $q$
    UPDATE design.design_review_round_design SET outcome = 'WITHDRAWN'
     WHERE draft_id = md5('qa:withdrawal:w2')::uuid;
    UPDATE design.design_draft SET status = 'DRAFT', counted_colours = NULL, review_flags = NULL
     WHERE id = md5('qa:withdrawal:w2')::uuid $q$);
SELECT pg_temp.expect_fail('WD8 an outcome that is not APPROVED, RETURNED or WITHDRAWN', $q$
    UPDATE design.design_review_round_design SET outcome = 'CANCELLED', decided_at = NOW()
     WHERE draft_id = md5('qa:withdrawal:w2')::uuid;
    UPDATE design.design_draft SET status = 'DRAFT', counted_colours = NULL, review_flags = NULL
     WHERE id = md5('qa:withdrawal:w2')::uuid $q$);
SELECT pg_temp.expect_fail('WD9 APPROVED with no Sales outcome is still refused (ck_..._order)', $q$
    UPDATE design.design_review_round_design SET outcome = 'APPROVED', decided_at = NOW()
     WHERE draft_id = md5('qa:withdrawal:w2')::uuid $q$);

-- Forwarded by Sales: no longer the customer's to take back.
SELECT pg_temp.expect_ok('WD10 Sales forward the second design', $q$
    UPDATE design.design_review_round_design
       SET sales_outcome = 'FORWARDED', sales_decided_at = NOW(), sales_decided_by = (SELECT user_id FROM qa_who)
     WHERE draft_id = md5('qa:withdrawal:w2')::uuid;
    UPDATE design.design_draft SET status = 'PENDING_REVIEW' WHERE id = md5('qa:withdrawal:w2')::uuid $q$);
SELECT pg_temp.expect_fail('WD11 a forwarded row closed WITHDRAWN (ck_design_review_round_design_withdrawn)', $q$
    UPDATE design.design_review_round_design SET outcome = 'WITHDRAWN', decided_at = NOW()
     WHERE draft_id = md5('qa:withdrawal:w2')::uuid;
    UPDATE design.design_draft SET status = 'DRAFT', counted_colours = NULL, review_flags = NULL
     WHERE id = md5('qa:withdrawal:w2')::uuid $q$);
SELECT pg_temp.expect_fail('WD12 a withdrawn row given a Sales outcome afterwards (tg_..._sales_frozen / ck_..._withdrawn)', $q$
    UPDATE design.design_review_round_design
       SET sales_outcome = 'RETURNED', sales_decided_at = NOW(), sales_decided_by = (SELECT user_id FROM qa_who)
     WHERE draft_id = md5('qa:withdrawal:w1')::uuid $q$);
-- WD13 and WD13b insert a row for a draft of its own (a draft: no step rule), so only the CHECK under test refuses.
SELECT pg_temp.expect_ok('WD12b a draft that is in no round', $q$
    INSERT INTO design.design_draft (id, customer_id, product_id, owner_user_id, status, created_at,
                                     current_artifacts, project_id, variant_id, sku, template_id, template_code,
                                     print_method_code, print_layout)
    SELECT md5('qa:withdrawal:w3')::uuid, customer_id, product_id, user_id, 'DRAFT', NOW(), '{}'::jsonb,
           md5('qa:withdrawal:project')::uuid, variant_id, sku, template_id, template_code, 'SCREEN', 'ONE_SIDE'
      FROM qa_who $q$);
SELECT pg_temp.expect_fail('WD13 a row inserted withdrawn with a Sales outcome (ck_design_review_round_design_withdrawn)', $q$
    INSERT INTO design.design_review_round_design (round_id, draft_id, outcome, decided_at, sales_outcome,
                                                   sales_decided_at, sales_decided_by)
    SELECT md5('qa:withdrawal:round')::uuid, md5('qa:withdrawal:w3')::uuid, 'WITHDRAWN', NOW(), 'FORWARDED', NOW(),
           user_id FROM qa_who $q$);
SELECT pg_temp.expect_ok('WD13b the same row withdrawn with no Sales outcome is accepted', $q$
    INSERT INTO design.design_review_round_design (round_id, draft_id, outcome, decided_at)
    VALUES (md5('qa:withdrawal:round')::uuid, md5('qa:withdrawal:w3')::uuid, 'WITHDRAWN', NOW()) $q$);

SELECT pg_temp.expect_true('WD14 the constraints are the ones the migration wrote', (
    SELECT count(*) = 3 FROM pg_constraint
     WHERE conname IN ('ck_design_review_round_design_outcome', 'ck_design_review_round_design_order',
                       'ck_design_review_round_design_withdrawn')
       AND pg_get_constraintdef(oid) LIKE '%WITHDRAWN%'));
ROLLBACK;
