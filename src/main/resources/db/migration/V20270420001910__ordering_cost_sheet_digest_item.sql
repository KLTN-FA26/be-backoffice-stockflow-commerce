-- =============================================================================
-- The cost sheets each daily digest listed (quote rework 2026-12-15, ADR-0021; KE-HOACH 3.2c T4; SOAT-CODE-5 F2).
-- Module: order.
--
-- The digest used to list the sheets whose entered_at fell in (previous digest's covered_until, now]. entered_at is
-- taken by the saving transaction before it commits - before its wait on the cost-sheet:<sku> lock, or early in a
-- design approval that copies a sheet - so a sheet could carry an entered_at before a digest's read and commit after
-- it: that digest did not see it, and the next one started after its entered_at. It was in no digest.
--
-- Now what was told is kept: one row per sheet a digest listed, written in the digest's transaction with its run row.
-- A digest lists the sheets entered up to its moment that no digest listed yet - a sheet committed after one digest's
-- read is in the next one - and a sheet is listed once (the primary key). The oldest a digest looks is the first
-- digest's covered_from, so the sheets saved before the digest existed are never sent as news.
--
-- Stated again here: the run's sheet_count is the number of its rows (tg_cost_sheet_digest_counted, deferred, on both
-- tables), and a sheet is listed only by a digest that ran after it was entered (tg_cost_sheet_digest_item_entered).
-- Append-only; the rows leave only with their sheet.
-- =============================================================================

CREATE TABLE ordering.cost_sheet_digest_item (
    cost_sheet_id UUID        NOT NULL,
    kind          VARCHAR(24) NOT NULL DEFAULT 'DIGEST',
    day           DATE        NOT NULL,
    CONSTRAINT pk_cost_sheet_digest_item PRIMARY KEY (cost_sheet_id),
    CONSTRAINT ck_cost_sheet_digest_item_kind CHECK (kind = 'DIGEST'),
    CONSTRAINT fk_cost_sheet_digest_item_sheet FOREIGN KEY (cost_sheet_id) REFERENCES ordering.sku_cost_sheet (id)
        ON DELETE CASCADE,
    CONSTRAINT fk_cost_sheet_digest_item_run FOREIGN KEY (kind, day)
        REFERENCES ordering.cost_sheet_notice_run (kind, day)
);
CREATE INDEX ix_cost_sheet_digest_item_run ON ordering.cost_sheet_digest_item (kind, day);

CREATE FUNCTION ordering.check_cost_sheet_digest_item_entered() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM ordering.sku_cost_sheet s JOIN ordering.cost_sheet_notice_run r
                     ON r.kind = NEW.kind AND r.day = NEW.day
                    WHERE s.id = NEW.cost_sheet_id AND s.entered_at <= r.covered_until) THEN
        RAISE EXCEPTION 'cost sheet %: a digest lists only a sheet entered before it read (%)', NEW.cost_sheet_id,
            NEW.day USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_cost_sheet_digest_item_entered';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_cost_sheet_digest_item_entered BEFORE INSERT ON ordering.cost_sheet_digest_item
    FOR EACH ROW EXECUTE FUNCTION ordering.check_cost_sheet_digest_item_entered();
CREATE TRIGGER tg_cost_sheet_digest_item_append_only BEFORE DELETE OR UPDATE ON ordering.cost_sheet_digest_item
    FOR EACH ROW EXECUTE FUNCTION platform.append_only('ordering.sku_cost_sheet', 'cost_sheet_id');

-- Fired by a run row and by an item row: both carry kind and day.
CREATE FUNCTION ordering.check_cost_sheet_digest_counted() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    told    INTEGER;
    listed  BIGINT;
BEGIN
    IF NEW.kind <> 'DIGEST' THEN
        RETURN NULL;
    END IF;
    SELECT r.sheet_count INTO told FROM ordering.cost_sheet_notice_run r WHERE r.kind = NEW.kind AND r.day = NEW.day;
    SELECT count(*) INTO listed FROM ordering.cost_sheet_digest_item i WHERE i.kind = NEW.kind AND i.day = NEW.day;
    IF told IS DISTINCT FROM listed THEN
        RAISE EXCEPTION 'digest of %: it told % sheets and lists %', NEW.day, told, listed
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_cost_sheet_digest_counted';
    END IF;
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER tg_cost_sheet_digest_counted AFTER INSERT ON ordering.cost_sheet_notice_run
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ordering.check_cost_sheet_digest_counted();
CREATE CONSTRAINT TRIGGER tg_cost_sheet_digest_counted AFTER INSERT ON ordering.cost_sheet_digest_item
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ordering.check_cost_sheet_digest_counted();

COMMENT ON TABLE ordering.cost_sheet_digest_item IS 'ADR-0021 T4 (SOAT-CODE-5 F2): one row per cost sheet a daily digest listed, written with its run row. A digest lists the sheets entered up to its moment that have no row yet, so a sheet committed after one digest read is in the next, and none is listed twice. Append-only; leaves only with its sheet.';
COMMENT ON COLUMN ordering.cost_sheet_digest_item.day IS 'The Vietnam day of the digest (cost_sheet_notice_run, kind DIGEST) that listed the sheet.';
COMMENT ON COLUMN ordering.cost_sheet_notice_run.covered_from IS 'DIGEST: the previous digest''s covered_until - the sheets entered after it are the day''s news; a sheet entered earlier but committed after the previous digest read is listed too (cost_sheet_digest_item says what each digest listed). The first digest''s covered_from is the oldest any digest looks. Null for EXPIRY_REMINDER.';
