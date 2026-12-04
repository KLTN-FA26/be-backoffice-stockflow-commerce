-- =============================================================================
-- Adversarial checks for one conversation per design project plus one general conversation (V20270301000800; design
-- §7.0, owner decision Q8, kltn-docs 16): a customer has at most one open conversation of each project and one open
-- general one; a conversation's project is its customer's and never changes; general is exactly "no project"; the
-- event log takes MESSAGE_MOVED. Each rule is attacked by the statement that breaks only it (expect_fail_by names
-- the rule). Needs the demo seed (two design projects of two customers). Rolled back at the end.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;
-- Refused by the named rule: a statement that breaks something else proves nothing.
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

CREATE FUNCTION pg_temp.expect_true(label TEXT, condition BOOLEAN) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF condition IS NOT TRUE THEN
        RAISE EXCEPTION 'FAIL  %', label;
    END IF;
    RAISE NOTICE 'ok    %', label;
END $$;

-- Fixtures: the demo customer (A) with an order, another customer (B) with an order and a quote, the demo editor as

-- Two demo projects of two customers with no open conversation (the demo seeds none for them).
CREATE TEMP TABLE qa AS
SELECT (array_agg(p.id ORDER BY p.id))[1] AS p1, (array_agg(p.customer_id ORDER BY p.id))[1] AS c1,
       (array_agg(p.id ORDER BY p.id))[2] AS p2, (array_agg(p.customer_id ORDER BY p.id))[2] AS c2
  FROM design.design_project p
 WHERE NOT EXISTS (SELECT 1 FROM chat.conversation c WHERE c.customer_id = p.customer_id
                      AND c.status NOT IN ('RESOLVED', 'AUTO_CLOSED', 'CLOSED'));
SELECT pg_temp.expect_true('fixtures: two projects of two customers', (SELECT p2 IS NOT NULL AND c1 <> c2 FROM qa));

CREATE FUNCTION pg_temp.open_conversation(id UUID, customer UUID, project UUID, is_general BOOLEAN) RETURNS TEXT
    LANGUAGE sql AS $$
    SELECT format('INSERT INTO chat.conversation (id, customer_id, project_id, general, subject, status, opened_by_type, '
               || 'status_changed_at, first_response_due_at, version, created_at) VALUES (%L, %L, %L, %L, ''QA project'', '
               || '''QUEUED'', ''CUSTOMER'', NOW(), NOW() + INTERVAL ''30 minutes'', 0, NOW())',
                  id, customer, project, is_general)
$$;

-- Happy paths: one general and one project conversation of the same customer side by side.
SELECT pg_temp.expect_ok('CP1 a general conversation',
    pg_temp.open_conversation(md5('qa-cp:g1')::uuid, (SELECT c1 FROM qa), NULL, true));
SELECT pg_temp.expect_ok('CP2 a conversation of the customer''s project beside it',
    pg_temp.open_conversation(md5('qa-cp:p1')::uuid, (SELECT c1 FROM qa), (SELECT p1 FROM qa), false));

-- One open of each scope.
SELECT pg_temp.expect_fail_by('CP3 a second open general conversation', 'uk_conversation_open_general',
    pg_temp.open_conversation(md5('qa-cp:g2')::uuid, (SELECT c1 FROM qa), NULL, true));
SELECT pg_temp.expect_fail_by('CP4 a second open conversation of the project', 'uk_conversation_open_project',
    pg_temp.open_conversation(md5('qa-cp:p2')::uuid, (SELECT c1 FROM qa), (SELECT p1 FROM qa), false));

-- general is exactly "no project".
SELECT pg_temp.expect_fail_by('CP5 general with a project', 'ck_conversation_general_project',
    pg_temp.open_conversation(md5('qa-cp:x1')::uuid, (SELECT c2 FROM qa), (SELECT p2 FROM qa), true));
SELECT pg_temp.expect_fail_by('CP6 not general without a project', 'ck_conversation_general_project',
    pg_temp.open_conversation(md5('qa-cp:x2')::uuid, (SELECT c2 FROM qa), NULL, false));

-- The project is the customer's.
SELECT pg_temp.expect_fail_by('CP7 another customer''s project', 'is not customer',
    pg_temp.open_conversation(md5('qa-cp:x3')::uuid, (SELECT c1 FROM qa), (SELECT p2 FROM qa), false));

-- A conversation keeps its project.
SELECT pg_temp.expect_fail_by('CP8 the project taken off', 'keeps its project',
    format('UPDATE chat.conversation SET project_id = NULL, general = true WHERE id = %L', md5('qa-cp:p1')::uuid));
SELECT pg_temp.expect_fail_by('CP9 a project put on a general conversation', 'keeps its project',
    format('UPDATE chat.conversation SET project_id = %L, general = false WHERE id = %L', (SELECT p1 FROM qa),
           md5('qa-cp:g1')::uuid));

-- An ended conversation leaves its scope free: closing the project's lets a new one open.
ALTER TABLE chat.conversation DISABLE TRIGGER tg_conversation_lifecycle;
UPDATE chat.conversation SET status = 'CLOSED', closed_at = NOW() WHERE id = md5('qa-cp:p1')::uuid;
ALTER TABLE chat.conversation ENABLE TRIGGER tg_conversation_lifecycle;
SELECT pg_temp.expect_ok('CP10 a new conversation of the project once the last one ended',
    pg_temp.open_conversation(md5('qa-cp:p3')::uuid, (SELECT c1 FROM qa), (SELECT p1 FROM qa), false));

-- The log takes MESSAGE_MOVED, and still refuses a type nobody writes.
SELECT pg_temp.expect_ok('CP11 MESSAGE_MOVED logged',
    format('INSERT INTO chat.conversation_event (id, conversation_id, type, actor_type, occurred_at, created_at) '
           || 'VALUES (%L, %L, ''MESSAGE_MOVED'', ''SYSTEM'', NOW(), NOW())', md5('qa-cp:e1')::uuid, md5('qa-cp:p3')::uuid));
SELECT pg_temp.expect_fail_by('CP12 an unknown event type', 'ck_conversation_event_type',
    format('INSERT INTO chat.conversation_event (id, conversation_id, type, actor_type, occurred_at, created_at) '
           || 'VALUES (%L, %L, ''MESSAGE_TELEPORTED'', ''SYSTEM'', NOW(), NOW())', md5('qa-cp:e2')::uuid,
           md5('qa-cp:p3')::uuid));

ROLLBACK;
