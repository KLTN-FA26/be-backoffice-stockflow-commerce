-- =============================================================================
-- Adversarial checks of the cost sheet notices' run days (quote rework 2026-12-15, ADR-0021; B2.8;
-- V20270420001600__ordering_cost_sheet_notice_run):
--   - one run per notice and Vietnam day (the key a second run of the day stops on);
--   - only the two notices; a count never below 0;
--   - a digest covers a window that ends after it starts, the reminder none;
--   - the row's day is the Vietnam day of covered_until;
--   - append-only.
-- Each rule is attacked by the statement that breaks only it (expect_fail names the constraint or trigger). Rolled back.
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

-- 10:00 in Vietnam on a day of 2031, far from any day a run of the application or a test writes.
CREATE TEMP TABLE qa_run ON COMMIT DROP AS
SELECT TIMESTAMPTZ '2031-03-04 10:00:00+07' AS at, DATE '2031-03-04' AS day;

SELECT pg_temp.expect_ok('N1 a reminder of the day, no window', $q$
    INSERT INTO ordering.cost_sheet_notice_run (kind, day, covered_from, covered_until, sheet_count, ran_at)
    SELECT 'EXPIRY_REMINDER', day, NULL, at, 3, at FROM qa_run $q$);
SELECT pg_temp.expect_ok('N2 a digest of the same day, its window', $q$
    INSERT INTO ordering.cost_sheet_notice_run (kind, day, covered_from, covered_until, sheet_count, ran_at)
    SELECT 'DIGEST', day, at - interval '1 day', at, 0, at FROM qa_run $q$);
SELECT pg_temp.expect_fail('N3 a second reminder the same day', 'pk_cost_sheet_notice_run', $q$
    INSERT INTO ordering.cost_sheet_notice_run (kind, day, covered_from, covered_until, sheet_count, ran_at)
    SELECT 'EXPIRY_REMINDER', day, NULL, at + interval '1 hour', 0, at FROM qa_run $q$);
SELECT pg_temp.expect_fail('N4 a notice that does not exist', 'ck_cost_sheet_notice_run_kind', $q$
    INSERT INTO ordering.cost_sheet_notice_run (kind, day, covered_from, covered_until, sheet_count, ran_at)
    SELECT 'WEEKLY', day + 1, NULL, at + interval '1 day', 0, at FROM qa_run $q$);
SELECT pg_temp.expect_fail('N5 a count below 0', 'ck_cost_sheet_notice_run_count', $q$
    INSERT INTO ordering.cost_sheet_notice_run (kind, day, covered_from, covered_until, sheet_count, ran_at)
    SELECT 'EXPIRY_REMINDER', day + 1, NULL, at + interval '1 day', -1, at FROM qa_run $q$);
SELECT pg_temp.expect_fail('N6 a digest without a window', 'ck_cost_sheet_notice_run_window', $q$
    INSERT INTO ordering.cost_sheet_notice_run (kind, day, covered_from, covered_until, sheet_count, ran_at)
    SELECT 'DIGEST', day + 1, NULL, at + interval '1 day', 0, at FROM qa_run $q$);
SELECT pg_temp.expect_fail('N7 a digest window ending where it starts', 'ck_cost_sheet_notice_run_window', $q$
    INSERT INTO ordering.cost_sheet_notice_run (kind, day, covered_from, covered_until, sheet_count, ran_at)
    SELECT 'DIGEST', day + 1, at + interval '1 day', at + interval '1 day', 0, at FROM qa_run $q$);
SELECT pg_temp.expect_fail('N8 a reminder with a window', 'ck_cost_sheet_notice_run_window', $q$
    INSERT INTO ordering.cost_sheet_notice_run (kind, day, covered_from, covered_until, sheet_count, ran_at)
    SELECT 'EXPIRY_REMINDER', day + 1, at, at + interval '1 day', 0, at FROM qa_run $q$);
SELECT pg_temp.expect_fail('N9 a day that is not the Vietnam day of its moment', 'ck_cost_sheet_notice_run_day', $q$
    INSERT INTO ordering.cost_sheet_notice_run (kind, day, covered_from, covered_until, sheet_count, ran_at)
    SELECT 'EXPIRY_REMINDER', day + 1, NULL, TIMESTAMPTZ '2031-03-04 23:30:00+07', 0, at FROM qa_run $q$);
SELECT pg_temp.expect_ok('N10 17:30 UTC is already the next Vietnam day', $q$
    INSERT INTO ordering.cost_sheet_notice_run (kind, day, covered_from, covered_until, sheet_count, ran_at)
    SELECT 'EXPIRY_REMINDER', DATE '2031-03-06', NULL, TIMESTAMPTZ '2031-03-05 17:30:00+00', 0, at FROM qa_run $q$);
SELECT pg_temp.expect_fail('N11 a run rewritten', 'append-only', $q$
    UPDATE ordering.cost_sheet_notice_run SET sheet_count = 9 WHERE kind = 'EXPIRY_REMINDER' AND day = '2031-03-04' $q$);
SELECT pg_temp.expect_fail('N12 a run deleted', 'append-only', $q$
    DELETE FROM ordering.cost_sheet_notice_run WHERE kind = 'DIGEST' AND day = '2031-03-04' $q$);
SELECT pg_temp.expect_true('N13 the rows written stand', (SELECT count(*) = 3 FROM ordering.cost_sheet_notice_run
    WHERE day BETWEEN '2031-03-04' AND '2031-03-06'));

ROLLBACK;
