-- =============================================================================
-- Adversarial checks for chat by deal, option A (V20270320000100): a message belongs to at most one deal or the
-- design topic, never a system line; a deal is a STANDARD quote of the conversation's customer, or an order of theirs
-- no standard quote became; a reply quotes a message of the same conversation, is a person's message, and what the
-- customer sees never quotes an internal note; a deal and a quoted message are set once and never changed; the log
-- takes MESSAGE_TAGGED. Each rule is attacked by the statement that breaks only it (expect_fail_by names the rule).
-- Needs the demo seed (quotes of two customers). Rolled back at the end.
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

-- Fixtures: a standard quote of customer A, a standard quote of another customer B; a new general conversation of
-- A (A's open ones are closed first, so the one-open-general rule does not get in the way).
CREATE TEMP TABLE qa AS
SELECT a.id AS quote_a, a.customer_id AS customer_a,
       (SELECT b.id FROM ordering.quote b WHERE b.kind = 'STANDARD' AND b.customer_id <> a.customer_id
         ORDER BY b.id LIMIT 1) AS quote_b
  FROM ordering.quote a
 WHERE a.kind = 'STANDARD'
 ORDER BY a.id
 LIMIT 1;
SELECT pg_temp.expect_true('fixtures: standard quotes of two customers',
    (SELECT quote_a IS NOT NULL AND quote_b IS NOT NULL FROM qa));

ALTER TABLE chat.conversation DISABLE TRIGGER tg_conversation_lifecycle;
UPDATE chat.conversation SET status = 'CLOSED', closed_at = NOW()
 WHERE customer_id = (SELECT customer_a FROM qa) AND status NOT IN ('RESOLVED', 'AUTO_CLOSED', 'CLOSED');
ALTER TABLE chat.conversation ENABLE TRIGGER tg_conversation_lifecycle;
INSERT INTO chat.conversation (id, customer_id, project_id, general, subject, status, opened_by_type,
                               status_changed_at, first_response_due_at, version, created_at)
VALUES (md5('qa-deal:c')::uuid, (SELECT customer_a FROM qa), NULL, true, 'QA deal', 'QUEUED', 'CUSTOMER', NOW(),
        NOW() + INTERVAL '30 minutes', 0, NOW());

CREATE FUNCTION pg_temp.message(id UUID, seq INT, kind TEXT, visibility TEXT, sender TEXT, extra_columns TEXT,
                                extra_values TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format('INSERT INTO chat.message (id, conversation_id, seq, kind, visibility, sender_type, sender_id, '
               || 'body, sent_at, version, created_at%s) VALUES (%L, %L, %s, %L, %L, %L, %L, ''qa'', NOW(), 0, '
               || 'NOW()%s)', extra_columns, id, md5('qa-deal:c')::uuid, seq, kind, visibility, sender,
                  CASE sender WHEN 'SYSTEM' THEN NULL WHEN 'AGENT' THEN md5('demo:user:editor')::uuid
                  ELSE (SELECT u.id FROM identity.app_user u WHERE u.username = 'demo.approver') END, extra_values)
$$;

-- Happy paths: a text of A's deal, a note quoting it, a design text.
SELECT pg_temp.expect_ok('D1 a text of the customer''s deal',
    pg_temp.message(md5('qa-deal:m1')::uuid, 9001, 'TEXT', 'CUSTOMER', 'CUSTOMER', ', deal_quote_id',
                    format(', %L', (SELECT quote_a FROM qa))));
SELECT pg_temp.expect_ok('D2 a note quoting it, of the same deal',
    pg_temp.message(md5('qa-deal:m2')::uuid, 9002, 'INTERNAL_NOTE', 'STAFF', 'AGENT', ', reply_to_id, deal_quote_id',
                    format(', %L, %L', md5('qa-deal:m1')::uuid, (SELECT quote_a FROM qa))));
SELECT pg_temp.expect_ok('D3 a text of the design topic',
    pg_temp.message(md5('qa-deal:m3')::uuid, 9003, 'TEXT', 'CUSTOMER', 'CUSTOMER', ', design_topic', ', true'));

-- One deal at most, and none on a system line.
SELECT pg_temp.expect_fail_by('D4 a deal and the design topic at once', 'ck_message_deal',
    pg_temp.message(md5('qa-deal:x1')::uuid, 9010, 'TEXT', 'CUSTOMER', 'CUSTOMER', ', deal_quote_id, design_topic',
                    format(', %L, true', (SELECT quote_a FROM qa))));
SELECT pg_temp.expect_fail_by('D5 a system line of a deal', 'ck_message_deal',
    pg_temp.message(md5('qa-deal:x2')::uuid, 9011, 'SYSTEM', 'CUSTOMER', 'SYSTEM', ', design_topic', ', true'));

-- A deal is the conversation's customer's standard quote.
SELECT pg_temp.expect_fail_by('D6 another customer''s quote', 'standard quote of the conversation',
    pg_temp.message(md5('qa-deal:x3')::uuid, 9012, 'TEXT', 'CUSTOMER', 'CUSTOMER', ', deal_quote_id',
                    format(', %L', (SELECT quote_b FROM qa))));
SELECT pg_temp.expect_fail_by('D7 another customer''s order', 'deal of its own',
    pg_temp.message(md5('qa-deal:x4')::uuid, 9013, 'TEXT', 'CUSTOMER', 'CUSTOMER', ', deal_order_id',
                    format(', %L', (SELECT o.id FROM ordering.customer_order o
                                     WHERE o.customer_id <> (SELECT customer_a FROM qa) ORDER BY o.id LIMIT 1))));

-- A reply: a person's message, of the same conversation, never a note where the customer reads.
SELECT pg_temp.expect_fail_by('D8 a customer''s text quoting a note', 'does not quote an internal note',
    pg_temp.message(md5('qa-deal:x5')::uuid, 9014, 'TEXT', 'CUSTOMER', 'CUSTOMER', ', reply_to_id',
                    format(', %L', md5('qa-deal:m2')::uuid)));
SELECT pg_temp.expect_fail_by('D9 a system line quoting', 'ck_message_reply_to',
    pg_temp.message(md5('qa-deal:x6')::uuid, 9015, 'SYSTEM', 'CUSTOMER', 'SYSTEM', ', reply_to_id',
                    format(', %L', md5('qa-deal:m1')::uuid)));
SELECT pg_temp.expect_fail_by('D10 a message quoting itself', 'ck_message_reply_to',
    pg_temp.message(md5('qa-deal:x7')::uuid, 9016, 'TEXT', 'CUSTOMER', 'CUSTOMER', ', reply_to_id',
                    format(', %L', md5('qa-deal:x7')::uuid)));
SELECT pg_temp.expect_fail_by('D11 quoting a message of another conversation', 'fk_message_reply_to',
    pg_temp.message(md5('qa-deal:x8')::uuid, 9017, 'TEXT', 'CUSTOMER', 'CUSTOMER', ', reply_to_id',
                    format(', %L', (SELECT m.id FROM chat.message m WHERE m.conversation_id <> md5('qa-deal:c')::uuid
                                     ORDER BY m.id LIMIT 1))));

-- Set once: a deal stays, a quote stays; a message of no deal takes one.
SELECT pg_temp.expect_fail_by('D12 a deal changed', 'set once and stays',
    format('UPDATE chat.message SET deal_quote_id = NULL, design_topic = true WHERE id = %L', md5('qa-deal:m1')::uuid));
SELECT pg_temp.expect_fail_by('D13 a deal taken off', 'set once and stays',
    format('UPDATE chat.message SET design_topic = false WHERE id = %L', md5('qa-deal:m3')::uuid));
SELECT pg_temp.expect_fail_by('D14 what a message quotes changed', 'does not change',
    format('UPDATE chat.message SET reply_to_id = NULL WHERE id = %L', md5('qa-deal:m2')::uuid));
SELECT pg_temp.expect_ok('D15 a message of no deal tagged later',
    pg_temp.message(md5('qa-deal:m4')::uuid, 9004, 'TEXT', 'CUSTOMER', 'CUSTOMER', '', ''));
SELECT pg_temp.expect_ok('D16 ... and tagged',
    format('UPDATE chat.message SET deal_quote_id = %L WHERE id = %L', (SELECT quote_a FROM qa),
           md5('qa-deal:m4')::uuid));

-- The log takes MESSAGE_TAGGED.
SELECT pg_temp.expect_ok('D17 MESSAGE_TAGGED logged',
    format('INSERT INTO chat.conversation_event (id, conversation_id, type, actor_type, occurred_at, created_at) '
           || 'VALUES (%L, %L, ''MESSAGE_TAGGED'', ''SYSTEM'', NOW(), NOW())', md5('qa-deal:e1')::uuid,
           md5('qa-deal:c')::uuid));

ROLLBACK;
