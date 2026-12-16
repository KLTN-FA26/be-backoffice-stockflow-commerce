-- =============================================================================
-- Adversarial checks of what each cost sheet digest listed (quote rework 2026-12-15, ADR-0021; KE-HOACH 3.2c T4;
-- SOAT-CODE-5 F2; V20270420001910__ordering_cost_sheet_digest_item):
--   - a sheet is listed by one digest only (the key);
--   - a digest's sheet_count is the number of sheets it lists, counted from either side (deferred);
--   - a digest lists only a sheet entered before it read; only a digest lists;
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

-- 10:00 in Vietnam on a day of 2031, far from any day a run of the application or a test writes; two sheets of the
-- demo seed, entered when the database was migrated - before that day.
CREATE TEMP TABLE qa_run ON COMMIT DROP AS
SELECT TIMESTAMPTZ '2031-03-04 10:00:00+07' AS at, DATE '2031-03-04' AS day,
       (SELECT id FROM ordering.sku_cost_sheet ORDER BY id LIMIT 1) AS one,
       (SELECT id FROM ordering.sku_cost_sheet ORDER BY id OFFSET 1 LIMIT 1) AS two;

SELECT pg_temp.expect_true('D0 two demo sheets exist', (SELECT one IS NOT NULL AND two IS NOT NULL FROM qa_run));
SELECT pg_temp.expect_ok('D1 a digest telling one sheet, and the sheet it lists', $q$
    INSERT INTO ordering.cost_sheet_notice_run (kind, day, covered_from, covered_until, sheet_count, ran_at)
    SELECT 'DIGEST', day, at - interval '1 day', at, 1, at FROM qa_run;
    INSERT INTO ordering.cost_sheet_digest_item (cost_sheet_id, kind, day) SELECT one, 'DIGEST', day FROM qa_run $q$);
SELECT pg_temp.expect_fail('D2 the same sheet listed by the next digest', 'pk_cost_sheet_digest_item', $q$
    INSERT INTO ordering.cost_sheet_notice_run (kind, day, covered_from, covered_until, sheet_count, ran_at)
    SELECT 'DIGEST', day + 1, at, at + interval '1 day', 1, at FROM qa_run;
    INSERT INTO ordering.cost_sheet_digest_item (cost_sheet_id, kind, day) SELECT one, 'DIGEST', day + 1 FROM qa_run $q$);
SELECT pg_temp.expect_fail('D3 a digest telling two sheets and listing one', 'tg_cost_sheet_digest_counted', $q$
    INSERT INTO ordering.cost_sheet_notice_run (kind, day, covered_from, covered_until, sheet_count, ran_at)
    SELECT 'DIGEST', day + 1, at, at + interval '1 day', 2, at FROM qa_run;
    INSERT INTO ordering.cost_sheet_digest_item (cost_sheet_id, kind, day) SELECT two, 'DIGEST', day + 1 FROM qa_run $q$);
SELECT pg_temp.expect_fail('D4 a digest telling nothing and listing a sheet', 'tg_cost_sheet_digest_counted', $q$
    INSERT INTO ordering.cost_sheet_notice_run (kind, day, covered_from, covered_until, sheet_count, ran_at)
    SELECT 'DIGEST', day + 1, at, at + interval '1 day', 0, at FROM qa_run;
    INSERT INTO ordering.cost_sheet_digest_item (cost_sheet_id, kind, day) SELECT two, 'DIGEST', day + 1 FROM qa_run $q$);
SELECT pg_temp.expect_fail('D5 a sheet added to a digest after it ran', 'tg_cost_sheet_digest_counted', $q$
    INSERT INTO ordering.cost_sheet_digest_item (cost_sheet_id, kind, day) SELECT two, 'DIGEST', day FROM qa_run $q$);
SELECT pg_temp.expect_fail('D6 a digest of 2020 listing a sheet entered since', 'tg_cost_sheet_digest_item_entered', $q$
    INSERT INTO ordering.cost_sheet_notice_run (kind, day, covered_from, covered_until, sheet_count, ran_at)
    VALUES ('DIGEST', DATE '2020-01-01', TIMESTAMPTZ '2019-12-31 10:00:00+07', TIMESTAMPTZ '2020-01-01 10:00:00+07', 1,
            TIMESTAMPTZ '2020-01-01 10:00:00+07');
    INSERT INTO ordering.cost_sheet_digest_item (cost_sheet_id, kind, day) SELECT two, 'DIGEST', DATE '2020-01-01'
      FROM qa_run $q$);
SELECT pg_temp.expect_fail('D7 a sheet listed by the reminder', 'ck_cost_sheet_digest_item_kind', $q$
    INSERT INTO ordering.cost_sheet_notice_run (kind, day, covered_from, covered_until, sheet_count, ran_at)
    SELECT 'EXPIRY_REMINDER', day, NULL, at, 1, at FROM qa_run;
    INSERT INTO ordering.cost_sheet_digest_item (cost_sheet_id, kind, day) SELECT two, 'EXPIRY_REMINDER', day
      FROM qa_run $q$);
SELECT pg_temp.expect_fail('D8 a listed sheet moved to another digest', 'append-only', $q$
    UPDATE ordering.cost_sheet_digest_item SET day = day + 1 WHERE cost_sheet_id = (SELECT one FROM qa_run) $q$);
SELECT pg_temp.expect_fail('D9 a listed sheet forgotten', 'append-only', $q$
    DELETE FROM ordering.cost_sheet_digest_item WHERE cost_sheet_id = (SELECT one FROM qa_run) $q$);
SELECT pg_temp.expect_true('D10 what was listed stands: one sheet, by the digest of the day',
    (SELECT count(*) = 1 AND bool_and(i.day = r.day) FROM ordering.cost_sheet_digest_item i, qa_run r
      WHERE i.cost_sheet_id IN (r.one, r.two)));

ROLLBACK;
