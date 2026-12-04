-- =============================================================================
-- Adversarial checks + happy paths: a customer's ask to merge designs into a quote of the same project (flow audit
-- 2026-12-03 §4, V20270301000400) - ck_dpqr_merge_outcome, ck_dpqr_merge_shape, ck_dpqr_line_on_existing,
-- uk_design_project_quote_request_merge_pending, uk_design_project_quote_request_open_address (a waiting merge ask is
-- not the address's request), tg_dpqr_merge_target, tg_dpqr_line_on_existing. Each refusal names the rule. Needs the
-- demo seed: a design project with an approved design, and a user. Rolled back at the end.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;
-- Quotes here are about merge asks, not about sending: their lines and delivery plan are not needed.
ALTER TABLE ordering.quote DISABLE TRIGGER tg_quote_send_ready;

CREATE FUNCTION pg_temp.expect_fail_by(label TEXT, rule TEXT, stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    BEGIN
        EXECUTE stmt;
        SET CONSTRAINTS ALL IMMEDIATE;
        SET CONSTRAINTS ALL DEFERRED;
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM NOT LIKE '%' || rule || '%' THEN
            RAISE EXCEPTION 'FAIL  %: refused, but not by %: %', label, rule, SQLERRM;
        END IF;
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
EXCEPTION WHEN OTHERS THEN
    RAISE EXCEPTION 'FAIL  %: %', label, SQLERRM;
END $$;

CREATE TEMP TABLE qa_mq ON COMMIT DROP AS
SELECT p.id AS project, p.customer_id AS customer, d.id AS design,
       (SELECT id FROM identity.app_user ORDER BY id LIMIT 1) AS person
  FROM design.design_project p JOIN design.design_draft d ON d.project_id = p.id AND d.status = 'APPROVED'
 ORDER BY p.id, d.id LIMIT 1;
DO $$ BEGIN
    IF NOT EXISTS (SELECT 1 FROM qa_mq) THEN
        RAISE EXCEPTION 'FAIL  the demo seed has no design project with an approved design';
    END IF;
END $$;

INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, created_at)
SELECT md5('qa:mq:other-project')::uuid, customer, person, 'QA du an khac', 'ACTIVE', NOW() FROM qa_mq;
INSERT INTO ordering.quote (id, quote_number, request_id, customer_id, status, valid_until, project_id)
SELECT md5('qa:mq:quote')::uuid, 'QT-QA-MQ-1', gen_random_uuid(), customer, 'DRAFT', NOW() + interval '7 days', project
  FROM qa_mq;
INSERT INTO ordering.quote (id, quote_number, request_id, customer_id, status, valid_until, project_id)
SELECT md5('qa:mq:other-quote')::uuid, 'QT-QA-MQ-2', gen_random_uuid(), customer, 'DRAFT', NOW() + interval '7 days',
       md5('qa:mq:other-project')::uuid FROM qa_mq;

CREATE FUNCTION pg_temp.ask(label TEXT, quote TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$INSERT INTO design.design_project_quote_request (id, project_id, requested_by, version, created_at,
                                                               address_key, merge_quote_id)
                     SELECT md5(%L)::uuid, project, person, 0, NOW(), '00000000-0000-0000-0000-000000000000', %s
                       FROM qa_mq$f$, 'qa:mq:req:' || label, quote)
$$;

\echo '--- the quote a merge ask names is of its project and customer, and stays'
SELECT pg_temp.expect_fail_by('MQ1 a merge ask naming a quote of another project', 'tg_dpqr_merge_target',
    pg_temp.ask('foreign', $s$md5('qa:mq:other-quote')::uuid$s$));
SELECT pg_temp.expect_ok('MQ2 a merge ask naming a quote of its project, waiting',
    pg_temp.ask('one', $s$md5('qa:mq:quote')::uuid$s$));
SELECT pg_temp.expect_fail_by('MQ3 another merge ask waiting on the same quote',
    'uk_design_project_quote_request_merge_pending', pg_temp.ask('two', $s$md5('qa:mq:quote')::uuid$s$));
SELECT pg_temp.expect_fail_by('MQ4 the quote a merge ask names changed', 'tg_dpqr_merge_target', $q$
    UPDATE design.design_project_quote_request SET merge_quote_id = md5('qa:mq:other-quote')::uuid
     WHERE id = md5('qa:mq:req:one')::uuid $q$);

\echo '--- what became of it has its shape'
SELECT pg_temp.expect_fail_by('MQ5 an outcome that does not exist', 'ck_dpqr_merge_outcome', $q$
    UPDATE design.design_project_quote_request SET merge_outcome = 'IGNORED', merge_decided_at = NOW()
     WHERE id = md5('qa:mq:req:one')::uuid $q$);
SELECT pg_temp.expect_fail_by('MQ6 an outcome with no moment it was decided', 'ck_dpqr_merge_shape', $q$
    UPDATE design.design_project_quote_request SET merge_outcome = 'WITHDRAWN'
     WHERE id = md5('qa:mq:req:one')::uuid $q$);
SELECT pg_temp.expect_fail_by('MQ7 merged while the request is still open', 'ck_dpqr_merge_shape', $q$
    UPDATE design.design_project_quote_request SET merge_outcome = 'ABSORBED', merge_decided_at = NOW(),
                                                   merged_into_quote_id = md5('qa:mq:quote')::uuid
     WHERE id = md5('qa:mq:req:one')::uuid $q$);
SELECT pg_temp.expect_fail_by('MQ8 merged into no quote', 'ck_dpqr_merge_shape', $q$
    UPDATE design.design_project_quote_request SET merge_outcome = 'ABSORBED', merge_decided_at = NOW(),
                                                   status = 'CLOSED', closed_at = NOW()
     WHERE id = md5('qa:mq:req:one')::uuid $q$);
SELECT pg_temp.expect_fail_by('MQ9 declined without a reason', 'ck_dpqr_merge_shape', $q$
    UPDATE design.design_project_quote_request SET merge_outcome = 'DECLINED', merge_decided_at = NOW(),
                                                   merge_decline_reason = '  '
     WHERE id = md5('qa:mq:req:one')::uuid $q$);
SELECT pg_temp.expect_fail_by('MQ10 a quote that took the lines on a request not merged', 'ck_dpqr_merge_shape', $q$
    UPDATE design.design_project_quote_request SET merged_into_quote_id = md5('qa:mq:quote')::uuid
     WHERE id = md5('qa:mq:req:one')::uuid $q$);
SELECT pg_temp.expect_fail_by('MQ11 merged into a quote of another project', 'tg_dpqr_merge_target', $q$
    UPDATE design.design_project_quote_request SET merge_outcome = 'ABSORBED', merge_decided_at = NOW(),
                                                   merged_into_quote_id = md5('qa:mq:other-quote')::uuid,
                                                   status = 'CLOSED', closed_at = NOW()
     WHERE id = md5('qa:mq:req:one')::uuid $q$);

\echo '--- a line says what to do with a design on the quote only on a merge ask'
SELECT pg_temp.expect_fail_by('MQ12 a choice that does not exist', 'ck_dpqr_line_on_existing', $q$
    INSERT INTO design.design_project_quote_request_line (request_id, draft_id, cartons, on_existing)
    SELECT md5('qa:mq:req:one')::uuid, design, 10, 'KEEP' FROM qa_mq $q$);
SELECT pg_temp.expect_ok('MQ13 a merge ask''s line replaces the cartons on the quote', $q$
    INSERT INTO design.design_project_quote_request_line (request_id, draft_id, cartons, on_existing)
    SELECT md5('qa:mq:req:one')::uuid, design, 10, 'REPLACE' FROM qa_mq $q$);
-- An ordinary request of a fresh project, so it meets no request the demo seed keeps open.
INSERT INTO design.design_project_quote_request (id, project_id, requested_by, version, created_at, address_key)
SELECT md5('qa:mq:req:ordinary')::uuid, md5('qa:mq:other-project')::uuid, person, 0, NOW(),
       '00000000-0000-0000-0000-000000000000' FROM qa_mq;
SELECT pg_temp.expect_fail_by('MQ14 a choice on an ordinary request''s line', 'tg_dpqr_line_on_existing', $q$
    INSERT INTO design.design_project_quote_request_line (request_id, draft_id, cartons, on_existing)
    SELECT md5('qa:mq:req:ordinary')::uuid, design, 10, 'ADD' FROM qa_mq $q$);
SELECT pg_temp.expect_fail_by('MQ15 an outcome on an ordinary request', 'ck_dpqr_merge_shape', $q$
    UPDATE design.design_project_quote_request SET merge_outcome = 'WITHDRAWN', merge_decided_at = NOW()
     WHERE id = md5('qa:mq:req:ordinary')::uuid $q$);

\echo '--- a waiting merge ask is not its address''s request; once decided, an open one is'
SELECT pg_temp.expect_ok('MQ16 the ordinary request of an address beside the merge ask waiting there', $q$
    UPDATE design.design_project_quote_request SET status = 'CLOSED', closed_at = NOW()
     WHERE project_id = (SELECT project FROM qa_mq) AND status = 'OPEN' AND merge_quote_id IS NULL
       AND address_key = '00000000-0000-0000-0000-000000000000';
    INSERT INTO design.design_project_quote_request (id, project_id, requested_by, version, created_at, address_key)
    SELECT md5('qa:mq:req:beside')::uuid, project, person, 0, NOW(), '00000000-0000-0000-0000-000000000000'
      FROM qa_mq $q$);
SELECT pg_temp.expect_fail_by('MQ17 declined into a second open request of the address',
    'uk_design_project_quote_request_open_address', $q$
    UPDATE design.design_project_quote_request SET merge_outcome = 'DECLINED', merge_decided_at = NOW(),
                                                   merge_decline_reason = 'Da co yeu cau rieng'
     WHERE id = md5('qa:mq:req:one')::uuid $q$);
SELECT pg_temp.expect_ok('MQ18 declined and closed beside it', $q$
    UPDATE design.design_project_quote_request SET merge_outcome = 'DECLINED', merge_decided_at = NOW(),
                                                   merge_decline_reason = 'Da co yeu cau rieng',
                                                   status = 'CLOSED', closed_at = NOW()
     WHERE id = md5('qa:mq:req:one')::uuid $q$);
SELECT pg_temp.expect_ok('MQ19 a new merge ask on the quote once the first is decided, then merged', $q$
    INSERT INTO design.design_project_quote_request (id, project_id, requested_by, version, created_at, address_key,
                                                     merge_quote_id)
    SELECT md5('qa:mq:req:three')::uuid, project, person, 0, NOW(), '00000000-0000-0000-0000-000000000000',
           md5('qa:mq:quote')::uuid FROM qa_mq;
    UPDATE design.design_project_quote_request SET merge_outcome = 'ABSORBED', merge_decided_at = NOW(),
                                                   merged_into_quote_id = md5('qa:mq:quote')::uuid,
                                                   status = 'CLOSED', closed_at = NOW()
     WHERE id = md5('qa:mq:req:three')::uuid $q$);

ROLLBACK;
\echo 'PASS 99_quote_request_merge'
