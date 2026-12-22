-- =============================================================================
-- Adversarial checks of the quote expiry reminder (quote follow-up A1, V20270422000100):
--   - one row per quote revision (pk_quote_expiry_reminder): a second reminder of the same sending is refused;
--   - a revision is 1 or more (ck_quote_expiry_reminder_revision);
--   - a reminder is before the validity it reminds of (ck_quote_expiry_reminder_before_expiry);
--   - the row is append-only: no update, no delete of its own (tg_quote_expiry_reminder_append_only).
-- Each rule is attacked by the statement that breaks only it. Needs the demo seed; rolled back.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;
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

CREATE TEMP TABLE qa_ref ON COMMIT DROP AS
SELECT (SELECT id FROM ordering.quote ORDER BY id LIMIT 1) AS quote_id;

SELECT pg_temp.expect_true('L0 the demo seed holds a quote', (SELECT quote_id IS NOT NULL FROM qa_ref));

SELECT pg_temp.expect_ok('R0 a reminder before the validity it reminds of',
    format($q$INSERT INTO ordering.quote_expiry_reminder (quote_id, revision, valid_until, reminded_at)
              VALUES (%L, 41, now() + interval '2 days', now())$q$, (SELECT quote_id FROM qa_ref)));

SELECT pg_temp.expect_fail_by('R1 the same sending reminded twice', 'pk_quote_expiry_reminder',
    format($q$INSERT INTO ordering.quote_expiry_reminder (quote_id, revision, valid_until, reminded_at)
              VALUES (%L, 41, now() + interval '2 days', now())$q$, (SELECT quote_id FROM qa_ref)));

SELECT pg_temp.expect_fail_by('R2 a revision 0', 'ck_quote_expiry_reminder_revision',
    format($q$INSERT INTO ordering.quote_expiry_reminder (quote_id, revision, valid_until, reminded_at)
              VALUES (%L, 0, now() + interval '2 days', now())$q$, (SELECT quote_id FROM qa_ref)));

SELECT pg_temp.expect_fail_by('R3 a reminder at the moment the validity ends', 'ck_quote_expiry_reminder_before_expiry',
    format($q$INSERT INTO ordering.quote_expiry_reminder (quote_id, revision, valid_until, reminded_at)
              VALUES (%L, 42, now(), now())$q$, (SELECT quote_id FROM qa_ref)));

SELECT pg_temp.expect_fail_by('R4 a reminder rewritten', 'append-only',
    format($q$UPDATE ordering.quote_expiry_reminder SET reminded_at = reminded_at - interval '1 hour'
               WHERE quote_id = %L AND revision = 41$q$, (SELECT quote_id FROM qa_ref)));

SELECT pg_temp.expect_fail_by('R5 a reminder deleted on its own', 'append-only',
    format($q$DELETE FROM ordering.quote_expiry_reminder WHERE quote_id = %L AND revision = 41$q$,
           (SELECT quote_id FROM qa_ref)));

ROLLBACK;
