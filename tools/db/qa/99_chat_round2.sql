-- =============================================================================
-- Adversarial checks: chat fixes of audit round 2 (2026-12-03), V20270307000100.
--   CM  chat.conversation: a merge stays inside one project (tg_conversation_merge_project) - never a general
--       conversation into a project's, a project's into the general one, nor one project's into another's.
-- Needs the demo seed (its customer and the demo editor). Rolled back at the end.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;
-- One open conversation per project and one general per customer (V20270301000800) would leave no pair the rule
-- could judge as allowed; the two unique indexes are dropped inside this rolled-back transaction so the allowed merge
-- (two general ones) is written too. 99_chat_conversation_project.sql attacks those indexes themselves.
DROP INDEX chat.uk_conversation_open_general;
DROP INDEX chat.uk_conversation_open_project;
CREATE FUNCTION pg_temp.expect_fail_by(label TEXT, rule TEXT, stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    BEGIN
        EXECUTE stmt;
        SET CONSTRAINTS ALL IMMEDIATE;
        SET CONSTRAINTS ALL DEFERRED;
    EXCEPTION WHEN OTHERS THEN
        SET CONSTRAINTS ALL DEFERRED;
        IF SQLERRM NOT LIKE '%' || rule || '%' THEN
            RAISE EXCEPTION 'FAIL  %: refused, but not by %: %', label, rule, SQLERRM;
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
EXCEPTION WHEN OTHERS THEN
    RAISE EXCEPTION 'FAIL  %: %', label, SQLERRM;
END $$;

CREATE FUNCTION pg_temp.conv(tag TEXT) RETURNS uuid LANGUAGE sql AS $$ SELECT md5('qa99r2:' || tag)::uuid $$;
CREATE FUNCTION pg_temp.project(tag TEXT) RETURNS uuid LANGUAGE sql AS $$ SELECT md5('qa99r2:p:' || tag)::uuid $$;
CREATE FUNCTION pg_temp.editor() RETURNS uuid LANGUAGE sql AS $$ SELECT md5('demo:user:editor')::uuid $$;

INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, created_at)
SELECT pg_temp.project(t), 'c0000000-0000-4000-8000-000000000001', pg_temp.editor(), 'QA r2 ' || t, 'ACTIVE', NOW()
  FROM unnest(ARRAY['a', 'b']) AS t;

-- g1, g2: general; pa1, pa2: project a; pb: project b. All the demo customer's, ACTIVE, with the demo editor.
INSERT INTO chat.conversation (id, customer_id, status, opened_by_type, status_changed_at, assigned_agent_id,
                               assigned_at, version, created_at, project_id, general)
SELECT pg_temp.conv(t), 'c0000000-0000-4000-8000-000000000001', 'ASSIGNED', 'CUSTOMER', NOW(), pg_temp.editor(),
       NOW(), 0, NOW(),
       CASE WHEN t LIKE 'pa%' THEN pg_temp.project('a') WHEN t = 'pb' THEN pg_temp.project('b') END,
       t LIKE 'g%'
  FROM unnest(ARRAY['g1', 'g2', 'pa1', 'pa2', 'pb']) AS t;
UPDATE chat.conversation SET status = 'ACTIVE'
 WHERE id IN (pg_temp.conv('g1'), pg_temp.conv('g2'), pg_temp.conv('pa1'), pg_temp.conv('pa2'), pg_temp.conv('pb'));

\echo '--- C1: a merge stays inside one project'
SELECT pg_temp.expect_fail_by('CM1 the general conversation into a project''s', 'same project', $q$
    UPDATE chat.conversation SET status = 'CLOSED', closed_at = NOW(), merged_into_id = pg_temp.conv('pa1'),
                                 merged_at = NOW(), merged_by = pg_temp.editor()
     WHERE id = pg_temp.conv('g1') $q$);
SELECT pg_temp.expect_fail_by('CM2 a project''s conversation into the general one', 'same project', $q$
    UPDATE chat.conversation SET status = 'CLOSED', closed_at = NOW(), merged_into_id = pg_temp.conv('g1'),
                                 merged_at = NOW(), merged_by = pg_temp.editor()
     WHERE id = pg_temp.conv('pa1') $q$);
SELECT pg_temp.expect_fail_by('CM3 one project''s conversation into another''s', 'same project', $q$
    UPDATE chat.conversation SET status = 'CLOSED', closed_at = NOW(), merged_into_id = pg_temp.conv('pb'),
                                 merged_at = NOW(), merged_by = pg_temp.editor()
     WHERE id = pg_temp.conv('pa1') $q$);
SELECT pg_temp.expect_ok('CM4 two conversations of the same project', $q$
    UPDATE chat.conversation SET status = 'CLOSED', closed_at = NOW(), merged_into_id = pg_temp.conv('pa2'),
                                 merged_at = NOW(), merged_by = pg_temp.editor()
     WHERE id = pg_temp.conv('pa1') $q$);
SELECT pg_temp.expect_ok('CM5 two general conversations', $q$
    UPDATE chat.conversation SET status = 'CLOSED', closed_at = NOW(), merged_into_id = pg_temp.conv('g2'),
                                 merged_at = NOW(), merged_by = pg_temp.editor()
     WHERE id = pg_temp.conv('g1') $q$);

ROLLBACK;
