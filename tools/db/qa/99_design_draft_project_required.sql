-- =============================================================================
-- Every design is in a design project (V20270203000100, kltn-docs 12 BR-23.1): the table refuses a design with no
-- project, in any status, and refuses taking one out of its project; the seed holds none. Builds its own project and
-- design on a demo customer; rolled back.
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

-- A demo customer with its account, and a project of theirs.
CREATE TEMP TABLE qa_who ON COMMIT DROP AS
SELECT c.id AS customer_id, u.id AS user_id,
       (SELECT p.id FROM product.products p ORDER BY p.code LIMIT 1) AS product_id
  FROM customer.customer c
  JOIN identity.app_user u ON u.id = c.user_id
 ORDER BY c.id
 LIMIT 1;

SELECT pg_temp.expect_true('PR0 a demo customer with a user to own the project', (SELECT count(*) = 1 FROM qa_who));

INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, version, created_at)
SELECT md5('qa:project-required:project')::uuid, customer_id, user_id, 'QA project required', 'ACTIVE', 0, NOW()
  FROM qa_who;

SELECT pg_temp.expect_fail('PR1 a draft in no project', $q$
    INSERT INTO design.design_draft (id, customer_id, product_id, owner_user_id, status, created_at,
                                     current_artifacts)
    SELECT md5('qa:project-required:lone')::uuid, customer_id, product_id, user_id, 'DRAFT', NOW(), '{}'::jsonb
      FROM qa_who $q$);
SELECT pg_temp.expect_fail('PR2 an archived design in no project', $q$
    INSERT INTO design.design_draft (id, customer_id, product_id, owner_user_id, status, created_at, archived_at,
                                     current_artifacts)
    SELECT md5('qa:project-required:archived')::uuid, customer_id, product_id, user_id, 'ARCHIVED', NOW(), NOW(),
           '{}'::jsonb FROM qa_who $q$);
SELECT pg_temp.expect_ok('PR3 a draft in its customer''s project', $q$
    INSERT INTO design.design_draft (id, customer_id, product_id, owner_user_id, status, created_at,
                                     current_artifacts, project_id)
    SELECT md5('qa:project-required:in')::uuid, customer_id, product_id, user_id, 'DRAFT', NOW(), '{}'::jsonb,
           md5('qa:project-required:project')::uuid FROM qa_who $q$);
SELECT pg_temp.expect_fail('PR4 taken out of its project', $q$
    UPDATE design.design_draft SET project_id = NULL WHERE id = md5('qa:project-required:in')::uuid $q$);
SELECT pg_temp.expect_true('PR5 no design of the seed stands alone',
    NOT EXISTS (SELECT 1 FROM design.design_draft WHERE project_id IS NULL));
SELECT pg_temp.expect_true('PR6 every design is in a project of its own customer',
    NOT EXISTS (SELECT 1 FROM design.design_draft d
                  JOIN design.design_project p ON p.id = d.project_id
                 WHERE p.customer_id <> d.customer_id));

-- A customer's default project (BR-23.2): at most one.
SELECT pg_temp.expect_ok('PR7 a default project of the customer', $q$
    UPDATE design.design_project SET is_default = TRUE WHERE id = md5('qa:project-required:project')::uuid $q$);
SELECT pg_temp.expect_fail('PR8 a second default of the same customer', $q$
    INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, version, created_at, is_default)
    SELECT md5('qa:project-required:second-default')::uuid, customer_id, user_id, 'QA default 2', 'ACTIVE', 0, NOW(),
           TRUE FROM qa_who $q$);
SELECT pg_temp.expect_true('PR9 no customer of the seed holds two defaults',
    NOT EXISTS (SELECT 1 FROM design.design_project WHERE is_default GROUP BY customer_id HAVING count(*) > 1));

ROLLBACK;
