-- =============================================================================
-- Adversarial checks: the chat overhaul (CHAT-HOP-DONG 2026-12-02 §2.5; V20270210000100..300).
--   CO  chat.conversation: the merge (open, same customer, into an open unmerged one, for good); the snooze (the
--       assigned agent's own, open with an agent); nobody awaits a reply in an ended conversation; an escalation made
--       now names its supervisor; the three new card kinds.
--   CI  chat.internal_request: WAITING_ON_INTERNAL has an open question, checked at commit (deferred); an answer is
--       the person asked's; one open question per person per conversation; a closed question does not change; it
--       moves only into the conversation its own was merged into; nobody asks themselves.
--   CP  identity: chat-internal-requests to the six roles, none to the customer.
-- Needs the demo seed (its customer and the demo editor). Rolled back at the end.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;
-- V20270301000800: a customer has one open general conversation (and one per project). This script places
-- several open conversations of one customer to attack other rules, so the unique index is dropped inside this
-- rolled-back transaction; 99_chat_conversation_project.sql attacks that rule itself.
DROP INDEX chat.uk_conversation_open_general;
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

-- Fixture: open conversations of the demo customer with the demo editor as agent (a, b, m), one queued (q), one
-- resolved (e), and one of another customer (x). Born ASSIGNED (or QUEUED) and moved on with the trigger on.
CREATE FUNCTION pg_temp.conv(tag TEXT) RETURNS uuid LANGUAGE sql AS $$ SELECT md5('qa99co:' || tag)::uuid $$;
CREATE FUNCTION pg_temp.editor() RETURNS uuid LANGUAGE sql AS $$ SELECT md5('demo:user:editor')::uuid $$;
CREATE FUNCTION pg_temp.colleague() RETURNS uuid LANGUAGE sql AS $$
    SELECT id FROM identity.app_user WHERE id <> md5('demo:user:editor')::uuid ORDER BY id LIMIT 1 $$;
CREATE FUNCTION pg_temp.other_customer() RETURNS uuid LANGUAGE sql AS $$
    SELECT id FROM customer.customer WHERE id <> 'c0000000-0000-4000-8000-000000000001' ORDER BY id LIMIT 1 $$;

INSERT INTO chat.conversation (id, customer_id, status, opened_by_type, status_changed_at, assigned_agent_id,
                               assigned_at, version, created_at)
SELECT pg_temp.conv(t), CASE WHEN t = 'x' THEN pg_temp.other_customer()
                             ELSE 'c0000000-0000-4000-8000-000000000001'::uuid END,
       CASE WHEN t = 'q' THEN 'QUEUED' ELSE 'ASSIGNED' END, 'CUSTOMER', NOW(),
       CASE WHEN t = 'q' THEN NULL ELSE pg_temp.editor() END, CASE WHEN t = 'q' THEN NULL ELSE NOW() END, 0, NOW()
  FROM unnest(ARRAY['a', 'b', 'm', 'q', 'e', 'x', 'w']) AS t;
UPDATE chat.conversation SET status = 'ACTIVE' WHERE id IN (pg_temp.conv('a'), pg_temp.conv('b'), pg_temp.conv('m'),
                                                            pg_temp.conv('e'), pg_temp.conv('x'), pg_temp.conv('w'));
UPDATE chat.conversation SET status = 'RESOLVED', resolved_at = NOW(), reopen_until = NOW() + INTERVAL '7 days'
 WHERE id = pg_temp.conv('e');

\echo '--- D7: the merge'
SELECT pg_temp.expect_fail_by('CO1 into another customer''s conversation', 'not a merge', $q$
    UPDATE chat.conversation SET status = 'CLOSED', closed_at = NOW(), merged_into_id = pg_temp.conv('x'),
                                 merged_at = NOW(), merged_by = pg_temp.editor()
     WHERE id = pg_temp.conv('a') $q$);
SELECT pg_temp.expect_fail_by('CO3a into an ended conversation', 'not a merge', $q$
    UPDATE chat.conversation SET status = 'CLOSED', closed_at = NOW(), merged_into_id = pg_temp.conv('e'),
                                 merged_at = NOW(), merged_by = pg_temp.editor()
     WHERE id = pg_temp.conv('a') $q$);
SELECT pg_temp.expect_fail_by('CO3b an ended conversation merged', 'not a merge', $q$
    UPDATE chat.conversation SET status = 'CLOSED', closed_at = NOW(), merged_into_id = pg_temp.conv('a'),
                                 merged_at = NOW(), merged_by = pg_temp.editor()
     WHERE id = pg_temp.conv('e') $q$);
SELECT pg_temp.expect_fail_by('CO4 merged but still active', 'not a merge', $q$
    UPDATE chat.conversation SET merged_into_id = pg_temp.conv('b'), merged_at = NOW(), merged_by = pg_temp.editor()
     WHERE id = pg_temp.conv('a') $q$);
SELECT pg_temp.expect_fail_by('CO4b merged without saying when or by whom', 'ck_conversation_merge', $q$
    UPDATE chat.conversation SET status = 'CLOSED', closed_at = NOW(), merged_into_id = pg_temp.conv('b')
     WHERE id = pg_temp.conv('a') $q$);
SELECT pg_temp.expect_ok('CO6 an open conversation merged into another of the same customer', $q$
    UPDATE chat.conversation SET status = 'CLOSED', closed_at = NOW(), merged_into_id = pg_temp.conv('b'),
                                 merged_at = NOW(), merged_by = pg_temp.editor()
     WHERE id = pg_temp.conv('m') $q$);
SELECT pg_temp.expect_fail_by('CO2 into a conversation merged itself', 'not a merge', $q$
    UPDATE chat.conversation SET status = 'CLOSED', closed_at = NOW(), merged_into_id = pg_temp.conv('m'),
                                 merged_at = NOW(), merged_by = pg_temp.editor()
     WHERE id = pg_temp.conv('a') $q$);
SELECT pg_temp.expect_fail_by('CO5 a merged conversation stays merged', 'stays merged', $q$
    UPDATE chat.conversation SET merged_into_id = pg_temp.conv('a') WHERE id = pg_temp.conv('m') $q$);

\echo '--- D8: the snooze'
SELECT pg_temp.expect_fail_by('CO7a a queued conversation is not snoozed', 'ck_conversation_snooze', $q$
    UPDATE chat.conversation SET snoozed_until = NOW() + INTERVAL '1 hour', snoozed_by = pg_temp.editor()
     WHERE id = pg_temp.conv('q') $q$);
SELECT pg_temp.expect_fail_by('CO7b only by its agent', 'ck_conversation_snooze', $q$
    UPDATE chat.conversation SET snoozed_until = NOW() + INTERVAL '1 hour', snoozed_by = pg_temp.colleague()
     WHERE id = pg_temp.conv('a') $q$);
SELECT pg_temp.expect_fail_by('CO7c a time and who, both or neither', 'ck_conversation_snooze', $q$
    UPDATE chat.conversation SET snoozed_until = NOW() + INTERVAL '1 hour' WHERE id = pg_temp.conv('a') $q$);
SELECT pg_temp.expect_ok('CO7d the agent snoozes their own open conversation', $q$
    UPDATE chat.conversation SET snoozed_until = NOW() + INTERVAL '1 hour', snoozed_by = pg_temp.editor()
     WHERE id = pg_temp.conv('a') $q$);
UPDATE chat.conversation SET snoozed_until = NULL, snoozed_by = NULL WHERE id = pg_temp.conv('a');

\echo '--- D12.1 / D6: waiting'
SELECT pg_temp.expect_fail_by('CO8 nobody awaits a reply in a resolved conversation', 'ck_conversation_awaiting', $q$
    UPDATE chat.conversation SET awaiting_reply_since = NOW() WHERE id = pg_temp.conv('e') $q$);
SELECT pg_temp.expect_fail_by('CO9 an escalation made now names its supervisor', 'ck_conversation_escalated_to', $q$
    UPDATE chat.conversation SET status = 'ESCALATED', escalation_reason = 'Vuot han muc', escalated_at = NOW()
     WHERE id = pg_temp.conv('a') $q$);

\echo '--- D11: the new card kinds'
DO $$
DECLARE
    kind TEXT;
    seq  INT := 100;
BEGIN
    FOREACH kind IN ARRAY ARRAY['CANCELLATION_REQUEST', 'RETURN_REQUEST', 'DELIVERY_FAILURE'] LOOP
        seq := seq + 1;
        INSERT INTO chat.message (id, conversation_id, seq, kind, visibility, sender_type, card_kind, card_payload,
                                  card_state, sent_at, version, created_at)
        VALUES (gen_random_uuid(), pg_temp.conv('b'), seq, 'CARD', 'CUSTOMER', 'SYSTEM', kind, '{}'::jsonb, 'OPEN',
                NOW(), 0, NOW());
    END LOOP;
    RAISE NOTICE 'ok    CO10a CANCELLATION_REQUEST, RETURN_REQUEST, DELIVERY_FAILURE cards';
END $$;
SELECT pg_temp.expect_fail_by('CO10b no shortage card yet (D11.5)', 'ck_message_card_kind', $q$
    INSERT INTO chat.message (id, conversation_id, seq, kind, visibility, sender_type, card_kind, card_payload,
                              card_state, sent_at, version, created_at)
    VALUES (gen_random_uuid(), pg_temp.conv('b'), 200, 'CARD', 'CUSTOMER', 'SYSTEM', 'SHORTAGE_OFFER', '{}'::jsonb,
            'OPEN', NOW(), 0, NOW()) $q$);

\echo '--- D4: internal questions'
CREATE FUNCTION pg_temp.ask(id_tag TEXT, conv TEXT, asked UUID, asked_of UUID) RETURNS text LANGUAGE sql AS $$
    SELECT format('INSERT INTO chat.internal_request (id, conversation_id, asked_by, assignee_id, question, status, '
                  || 'asked_at, version, created_at) VALUES (%L, %L, %L, %L, ''Con no bao nhieu?'', ''OPEN'', NOW(), '
                  || '0, NOW())', md5('qa99co:r:' || id_tag)::uuid, pg_temp.conv(conv), asked, asked_of) $$;
SELECT pg_temp.expect_fail_by('CI1 waiting on another team with no question', 'no open internal question', $q$
    UPDATE chat.conversation SET status = 'WAITING_ON_INTERNAL' WHERE id = pg_temp.conv('w') $q$);
SELECT pg_temp.expect_fail_by('CI8 nobody asks themselves', 'ck_internal_request_not_self',
    pg_temp.ask('self', 'w', pg_temp.editor(), pg_temp.editor()));
SELECT pg_temp.expect_ok('CI2a a question asked', pg_temp.ask('r1', 'w', pg_temp.editor(), pg_temp.colleague()));
SELECT pg_temp.expect_ok('CI2b and the conversation waits on it', $q$
    UPDATE chat.conversation SET status = 'WAITING_ON_INTERNAL' WHERE id = pg_temp.conv('w') $q$);
SELECT pg_temp.expect_fail_by('CI5 a second open question to the same person', 'uk_internal_request_open',
    pg_temp.ask('r2', 'w', pg_temp.editor(), pg_temp.colleague()));
SELECT pg_temp.expect_fail_by('CI4a an answer says something', 'ck_internal_request_answered', $q$
    UPDATE chat.internal_request SET status = 'ANSWERED', answered_by = pg_temp.colleague(), answered_at = NOW()
     WHERE id = md5('qa99co:r:r1')::uuid $q$);
SELECT pg_temp.expect_fail_by('CI4b only the person asked answers', 'ck_internal_request_answered', $q$
    UPDATE chat.internal_request SET status = 'ANSWERED', answer = 'Con 5 trieu', answered_by = pg_temp.editor(),
                                     answered_at = NOW()
     WHERE id = md5('qa99co:r:r1')::uuid $q$);
SELECT pg_temp.expect_fail_by('CI3 the only question answered while still waiting', 'no open internal question', $q$
    UPDATE chat.internal_request SET status = 'ANSWERED', answer = 'Con 5 trieu', answered_by = pg_temp.colleague(),
                                     answered_at = NOW()
     WHERE id = md5('qa99co:r:r1')::uuid $q$);
SELECT pg_temp.expect_fail_by('CI6a an open question keeps what it asked', 'does not change', $q$
    UPDATE chat.internal_request SET question = 'Khac' WHERE id = md5('qa99co:r:r1')::uuid $q$);
SELECT pg_temp.expect_fail_by('CI7 an open question moves only along a merge', 'merged into', $q$
    UPDATE chat.internal_request SET conversation_id = pg_temp.conv('b') WHERE id = md5('qa99co:r:r1')::uuid $q$);
SELECT pg_temp.expect_ok('CI2c answered, and the conversation back to active', $q$
    WITH answered AS (UPDATE chat.internal_request SET status = 'ANSWERED', answer = 'Con 5 trieu',
                                                       answered_by = pg_temp.colleague(), answered_at = NOW()
                       WHERE id = md5('qa99co:r:r1')::uuid RETURNING conversation_id)
    UPDATE chat.conversation SET status = 'ACTIVE' WHERE id IN (SELECT conversation_id FROM answered) $q$);
SELECT pg_temp.expect_fail_by('CI6b an answered question does not change', 'does not change', $q$
    UPDATE chat.internal_request SET answer = 'Khac' WHERE id = md5('qa99co:r:r1')::uuid $q$);
SELECT pg_temp.expect_ok('CI7b an open question follows its conversation''s merge', $q$
    WITH asked AS (INSERT INTO chat.internal_request (id, conversation_id, asked_by, assignee_id, question, status,
                                                      asked_at, version, created_at)
                   VALUES (md5('qa99co:r:r3')::uuid, pg_temp.conv('m'), pg_temp.editor(), pg_temp.colleague(),
                           'Hoi kho', 'OPEN', NOW(), 0, NOW()) RETURNING id)
    SELECT 1 FROM asked $q$);
SELECT pg_temp.expect_ok('CI7c moved to the conversation it was merged into', $q$
    UPDATE chat.internal_request SET conversation_id = pg_temp.conv('b') WHERE id = md5('qa99co:r:r3')::uuid $q$);
SELECT pg_temp.expect_ok('CI9 withdrawn, saying why', $q$
    UPDATE chat.internal_request SET status = 'WITHDRAWN', withdrawn_by = pg_temp.editor(), withdrawn_at = NOW(),
                                     withdrawn_reason = 'BY_STAFF'
     WHERE id = md5('qa99co:r:r3')::uuid $q$);

SELECT pg_temp.expect_ok('CI10a asked again in the merge target', pg_temp.ask('r4', 'b', pg_temp.editor(),
    pg_temp.colleague()));
SELECT pg_temp.expect_fail_by('CI10b withdrawn for a reason that is none of the three', 'ck_internal_request_withdrawn',
    $q$
    UPDATE chat.internal_request SET status = 'WITHDRAWN', withdrawn_by = pg_temp.editor(), withdrawn_at = NOW(),
                                     withdrawn_reason = 'OTHER'
     WHERE id = md5('qa99co:r:r4')::uuid $q$);
SELECT pg_temp.expect_ok('CI10c withdrawn by a merge (V20270210000400)', $q$
    UPDATE chat.internal_request SET status = 'WITHDRAWN', withdrawn_by = pg_temp.editor(), withdrawn_at = NOW(),
                                     withdrawn_reason = 'MERGED'
     WHERE id = md5('qa99co:r:r4')::uuid $q$);

\echo '--- D4: who holds chat-internal-requests'
DO $$
DECLARE
    missing INT;
    customer_holds INT;
BEGIN
    SELECT count(*) INTO missing
      FROM unnest(ARRAY['SALES_STAFF', 'SALES_MANAGER', 'SYSTEM_ADMIN', 'ACCOUNTANT', 'WAREHOUSE_MANAGER',
                        'PRODUCTION_COORDINATOR']) AS role_code
     CROSS JOIN unnest(ARRAY['VIEW_PAGE', 'READ', 'UPDATE']) AS action
     WHERE NOT EXISTS (SELECT 1 FROM identity.role_permission rp
                         JOIN identity.app_role r ON r.id = rp.role_id
                         JOIN identity.permission p ON p.id = rp.permission_id
                        WHERE r.code = role_code AND p.code = 'chat-internal-requests:' || action);
    SELECT count(*) INTO customer_holds
      FROM identity.role_permission rp
      JOIN identity.app_role r ON r.id = rp.role_id
      JOIN identity.permission p ON p.id = rp.permission_id
     WHERE r.code IN ('CUSTOMER', 'WAREHOUSE_STAFF') AND p.resource = 'chat-internal-requests';
    IF missing <> 0 OR customer_holds <> 0 THEN
        RAISE EXCEPTION 'FAIL  CP1 % grant(s) missing, % held by the customer or warehouse staff', missing,
            customer_holds;
    END IF;
    RAISE NOTICE 'ok    CP1 the six roles hold chat-internal-requests VIEW_PAGE, READ, UPDATE; the customer none';
END $$;

ROLLBACK;
