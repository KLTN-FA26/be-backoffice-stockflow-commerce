-- =============================================================================
-- The days the two cost sheet notices ran (quote rework 2026-12-15, ADR-0021; KE-HOACH 3.2c T1, T4; B2.8). Module:
-- order.
--
--   EXPIRY_REMINDER  CostSheetExpiryReminderJob: once a working day, the Accountant is told of the sheets in force that
--                    end within pricing_policy.cost_expiry_notice_days (event CostSheetsExpiring);
--   DIGEST           CostSheetDigestJob: once a working day at pricing_policy.cost_digest_time, the Sales Manager is
--                    told of the sheets saved since the last digest (event CostSheetDigestDue).
--
-- One row per notice and Vietnam day, written in the transaction that publishes the event - whether or not there was
-- anything to tell (sheet_count 0: nothing published). The primary key is what makes a second run of the day, or a
-- second instance after ShedLock let go, publish nothing: it inserts ON CONFLICT DO NOTHING and stops when it inserted
-- nothing. A digest covers (covered_from, covered_until]: covered_from is the previous digest's covered_until, so a day
-- the application was down loses no sheet - the next digest takes it in. The reminder covers no window
-- (covered_from null): it reads the sheets in force as they are.
--
-- Append-only: what was told is not rewritten.
-- =============================================================================

CREATE TABLE ordering.cost_sheet_notice_run (
    kind          VARCHAR(24)  NOT NULL,
    day           DATE         NOT NULL,
    covered_from  TIMESTAMPTZ,
    covered_until TIMESTAMPTZ  NOT NULL,
    sheet_count   INTEGER      NOT NULL,
    ran_at        TIMESTAMPTZ  NOT NULL,
    CONSTRAINT pk_cost_sheet_notice_run PRIMARY KEY (kind, day),
    CONSTRAINT ck_cost_sheet_notice_run_kind CHECK (kind IN ('EXPIRY_REMINDER', 'DIGEST')),
    CONSTRAINT ck_cost_sheet_notice_run_count CHECK (sheet_count >= 0),
    CONSTRAINT ck_cost_sheet_notice_run_window CHECK (
        (kind = 'DIGEST' AND covered_from IS NOT NULL AND covered_from < covered_until)
        OR (kind = 'EXPIRY_REMINDER' AND covered_from IS NULL)),
    CONSTRAINT ck_cost_sheet_notice_run_day CHECK (day = (covered_until AT TIME ZONE 'Asia/Ho_Chi_Minh')::date)
);
CREATE INDEX ix_cost_sheet_notice_run_until ON ordering.cost_sheet_notice_run (kind, covered_until DESC);

CREATE TRIGGER tg_cost_sheet_notice_run_append_only BEFORE DELETE OR UPDATE ON ordering.cost_sheet_notice_run
    FOR EACH ROW EXECUTE FUNCTION platform.append_only();

COMMENT ON TABLE ordering.cost_sheet_notice_run IS 'ADR-0021 T1/T4: one row per cost sheet notice (EXPIRY_REMINDER, DIGEST) and Vietnam day it ran, written with the event it published (none when sheet_count = 0). The key makes a second run of the day publish nothing. Append-only.';
COMMENT ON COLUMN ordering.cost_sheet_notice_run.covered_from IS 'DIGEST: the previous digest''s covered_until - the digest tells the sheets entered after it and up to covered_until. Null for EXPIRY_REMINDER.';
COMMENT ON COLUMN ordering.cost_sheet_notice_run.covered_until IS 'The moment the run read the sheets; its Vietnam day is the row''s day.';
COMMENT ON COLUMN ordering.cost_sheet_notice_run.sheet_count IS 'How many sheets the notice listed; 0: nothing was published that day.';
