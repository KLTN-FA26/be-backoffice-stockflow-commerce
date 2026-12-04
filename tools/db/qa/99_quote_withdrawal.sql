-- =============================================================================
-- Adversarial checks + happy paths: why a quote the customer was sent is a draft again (flow audit 2026-12-03 §5,
-- V20270301000200) - ck_quote_revision_cause. Each refusal names the rule. Needs the demo seed: a customer and a
-- back-office user. Rolled back at the end.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;
-- Quotes here are not about projects (99_quote_project.sql is): written as legacy ones, outside tg_quote_project.
ALTER TABLE ordering.quote ALTER COLUMN legacy_no_project SET DEFAULT true;
-- Sending is checked by tg_quote_send_ready (address, warehouse, batches: 99_quote_freight_budget.sql); a quote with
-- none of them is sent again here to reach ck_quote_revision_cause alone.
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

INSERT INTO ordering.quote (id, quote_number, request_id, customer_id, status, valid_until, sent_at, sent_by)
SELECT md5('qa:qw:sent')::uuid, 'QT-QA-QW-1', gen_random_uuid(), (SELECT id FROM customer.customer ORDER BY id LIMIT 1),
       'SENT', NOW() + interval '7 days', NOW(), (SELECT id FROM identity.app_user ORDER BY id LIMIT 1);
INSERT INTO ordering.quote (id, quote_number, request_id, customer_id, status, valid_until)
SELECT md5('qa:qw:draft')::uuid, 'QT-QA-QW-2', gen_random_uuid(), (SELECT id FROM customer.customer ORDER BY id LIMIT 1),
       'DRAFT', NOW() + interval '7 days';

\echo '--- a cause exactly while a quote the customer was sent is a draft again'
SELECT pg_temp.expect_fail_by('QW1 a sent quote back to draft with no cause', 'ck_quote_revision_cause', $q$
    UPDATE ordering.quote SET status = 'DRAFT' WHERE id = md5('qa:qw:sent')::uuid $q$);
SELECT pg_temp.expect_fail_by('QW2 a cause on a draft never sent', 'ck_quote_revision_cause', $q$
    UPDATE ordering.quote SET revision_cause = 'CUSTOMER_CHANGES' WHERE id = md5('qa:qw:draft')::uuid $q$);
SELECT pg_temp.expect_fail_by('QW3 a cause on a sent quote', 'ck_quote_revision_cause', $q$
    UPDATE ordering.quote SET revision_cause = 'CUSTOMER_CHANGES' WHERE id = md5('qa:qw:sent')::uuid $q$);
SELECT pg_temp.expect_fail_by('QW4 a cause that does not exist', 'ck_quote_revision_cause', $q$
    UPDATE ordering.quote SET status = 'DRAFT', revision_cause = 'SOMETHING' WHERE id = md5('qa:qw:sent')::uuid $q$);

\echo '--- Sales give a reason, and only they'
SELECT pg_temp.expect_fail_by('QW5 taken back by Sales with no reason', 'ck_quote_revision_cause', $q$
    UPDATE ordering.quote SET status = 'DRAFT', revision_cause = 'SALES_WITHDRAWN'
     WHERE id = md5('qa:qw:sent')::uuid $q$);
SELECT pg_temp.expect_fail_by('QW6 taken back by Sales with a blank reason', 'ck_quote_revision_cause', $q$
    UPDATE ordering.quote SET status = 'DRAFT', revision_cause = 'SALES_WITHDRAWN', revision_note = '   '
     WHERE id = md5('qa:qw:sent')::uuid $q$);
SELECT pg_temp.expect_fail_by('QW7 a reason on a draft the customer asked to change', 'ck_quote_revision_cause', $q$
    UPDATE ordering.quote SET status = 'DRAFT', revision_cause = 'CUSTOMER_CHANGES', revision_note = 'Sai gia'
     WHERE id = md5('qa:qw:sent')::uuid $q$);
SELECT pg_temp.expect_fail_by('QW8 a reason with no cause', 'ck_quote_revision_cause', $q$
    UPDATE ordering.quote SET revision_note = 'Sai gia' WHERE id = md5('qa:qw:draft')::uuid $q$);

\echo '--- happy paths'
SELECT pg_temp.expect_ok('QW9 Sales take a sent quote back with a reason', $q$
    UPDATE ordering.quote SET status = 'DRAFT', revision = revision + 1, revision_cause = 'SALES_WITHDRAWN',
           revision_note = 'Sai don gia thung' WHERE id = md5('qa:qw:sent')::uuid $q$);
SELECT pg_temp.expect_fail_by('QW10 sent again still marked as being revised', 'ck_quote_revision_cause', $q$
    UPDATE ordering.quote SET status = 'SENT' WHERE id = md5('qa:qw:sent')::uuid $q$);
SELECT pg_temp.expect_ok('QW11 sent again, the cause and the reason cleared', $q$
    UPDATE ordering.quote SET status = 'SENT', revision_cause = NULL, revision_note = NULL
     WHERE id = md5('qa:qw:sent')::uuid $q$);
SELECT pg_temp.expect_ok('QW12 reopened after the customer asked for changes', $q$
    UPDATE ordering.quote SET status = 'DRAFT', revision = revision + 1, revision_cause = 'CUSTOMER_CHANGES'
     WHERE id = md5('qa:qw:sent')::uuid $q$);
SELECT pg_temp.expect_ok('QW13 a draft being revised is cancelled, its cause cleared', $q$
    UPDATE ordering.quote SET status = 'CANCELLED', cancellation_reason = 'Khach chon noi khac', revision_cause = NULL
     WHERE id = md5('qa:qw:sent')::uuid $q$);

ROLLBACK;
\echo 'PASS 99_quote_withdrawal'
