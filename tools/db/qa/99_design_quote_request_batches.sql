-- =============================================================================
-- Adversarial checks of a quote request's desired batch count (V20270421004000, HOP-DONG-API §10): 1 to 20, and equal
-- to the count of the desired dates when there are two or more. Rolled back at the end.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;

CREATE FUNCTION pg_temp.expect_fail(label TEXT, rule TEXT, stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
DECLARE
    refused_by TEXT;
BEGIN
    BEGIN
        EXECUTE stmt;
        SET CONSTRAINTS ALL IMMEDIATE;
        SET CONSTRAINTS ALL DEFERRED;
    EXCEPTION WHEN OTHERS THEN
        GET STACKED DIAGNOSTICS refused_by = CONSTRAINT_NAME;
        IF position(rule IN SQLERRM) = 0 AND refused_by IS DISTINCT FROM rule THEN
            RAISE EXCEPTION 'FAIL  %: refused, but not by %: % [%]', label, rule, SQLERRM, refused_by;
        END IF;
        RAISE NOTICE 'ok    %  [%]', label, rule;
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

INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, created_at)
SELECT md5('qa-dqb:project')::uuid, c.id, u.id, 'QA batches', 'ACTIVE', NOW()
  FROM (SELECT id FROM customer.customer ORDER BY id LIMIT 1) c
 CROSS JOIN (SELECT id FROM identity.app_user ORDER BY id LIMIT 1) u;
INSERT INTO design.design_project_quote_request (id, project_id, requested_by, created_at)
SELECT md5('qa-dqb:request')::uuid, md5('qa-dqb:project')::uuid, u.id, NOW()
  FROM (SELECT id FROM identity.app_user ORDER BY id LIMIT 1) u;

SELECT pg_temp.expect_ok('B1 three deliveries asked without dates', $q$
    UPDATE design.design_project_quote_request SET desired_batch_count = 3
     WHERE id = md5('qa-dqb:request')::uuid $q$);
SELECT pg_temp.expect_fail('B2 no delivery at all', 'ck_design_project_quote_request_batch_count', $q$
    UPDATE design.design_project_quote_request SET desired_batch_count = 0
     WHERE id = md5('qa-dqb:request')::uuid $q$);
SELECT pg_temp.expect_fail('B3 more deliveries than a pricing request takes',
    'ck_design_project_quote_request_batch_count', $q$
    UPDATE design.design_project_quote_request SET desired_batch_count = 21
     WHERE id = md5('qa-dqb:request')::uuid $q$);
SELECT pg_temp.expect_ok('B4 two dates, two deliveries', $q$
    UPDATE design.design_project_quote_request
       SET desired_delivery_date = CURRENT_DATE + 10,
           desired_delivery_dates = ARRAY[CURRENT_DATE + 10, CURRENT_DATE + 20],
           desired_batch_count = 2
     WHERE id = md5('qa-dqb:request')::uuid $q$);
SELECT pg_temp.expect_fail('B5 two dates, three deliveries', 'ck_design_project_quote_request_batches', $q$
    UPDATE design.design_project_quote_request SET desired_batch_count = 3
     WHERE id = md5('qa-dqb:request')::uuid $q$);

ROLLBACK;
