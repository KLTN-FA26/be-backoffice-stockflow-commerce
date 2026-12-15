-- =============================================================================
-- Cost sheets, the SKU's own margin band and their history (quote rework 2026-12-15, ADR-0021; plan THIET-KE-DU-LIEU
-- c.3, c.4, c.5, c.7). Module: order.
--
-- A cost sheet is what the Accountant knows a customer's SKU costs: 1 to 10 carton breaks ("from N cartons, one unit
-- costs X VND") and a validity, Vietnam days. It holds no percent (BR-Q14) and no plate cost (the plate set's, a later
-- migration). It never changes: a new cost is a new sheet, and the sheet in force is SUPERSEDED by it, so a quote sent
-- on the old one still names the sheet it was priced on. At most one sheet is in force per SKU.
--
--   origin ENTERED             the Accountant typed it; source_sheet_id = the sheet copied into the form ("copy from
--                              another code", T3), or null;
--          EXTENDED            "extend the cost" (T1b): the same breaks and costs as the SKU's previous sheet, a new
--                              validity, whoever clicked recorded;
--          COPIED_FROM_PARENT  a revision approved with "reuse the older SKU's plates" (T2): the older SKU's sheet in
--                              force, copied in the approval's transaction, same breaks, costs and last day, nobody's
--                              entry (entered_by null) - the one sheet nobody typed, and only figures someone typed.
--                              The plate set it was copied for (copied_for_plate_set_id) arrives with ordering.plate_set
--                              in the plate set migration, which replaces check_sku_cost_sheet_origin() to check it.
--
-- "In force" (valid) is read, never stored: ACTIVE and valid_until >= today in Vietnam (ordering.cost_sheet_valid).
--
-- A sheet's carton breaks are written with it, in the transaction that inserts it, and never after
-- (tg_sku_cost_break_born_with_sheet): the sheet's insert trigger names it in the transaction-local setting
-- stockflow.cost_sheets_born, which a rolled-back savepoint undoes with the insert.
--
-- Layer (c) of the margin policy is sku_margin_override: one markup pair for every break of a sheet in force, with a
-- reason, and optionally a pair of its own per break (sku_margin_override_break). It is tied to the sheet, not to the
-- SKU (P12): a new cost is looked at again; "keep as the previous sheet" copies it (kept_from_override_id). Once its
-- sheet is SUPERSEDED it stays as it was, for the record.
--
-- The SKU's own band set from a price review ("approve and keep as the SKU's band", KE-HOACH 3.10 c) names the review
-- and takes its reason (tg_sku_margin_override_from_review). That the review had no break below cost is checked by the
-- price review migration, which adds quote_price_review.below_cost.
-- =============================================================================

-- 1. The sheet -------------------------------------------------------------------------------------------------------

CREATE TABLE ordering.sku_cost_sheet (
    id               UUID         NOT NULL,
    customer_sku_id  UUID         NOT NULL,
    sku              VARCHAR(64)  NOT NULL,
    customer_id      UUID         NOT NULL,
    status           VARCHAR(16)  NOT NULL,
    valid_from       DATE         NOT NULL,
    valid_until      DATE         NOT NULL,
    origin           VARCHAR(24)  NOT NULL,
    source_sheet_id  UUID,
    entered_by       UUID,
    entered_at       TIMESTAMPTZ  NOT NULL,
    superseded_at    TIMESTAMPTZ,
    superseded_by_id UUID,
    note             VARCHAR(500),
    version          BIGINT       NOT NULL DEFAULT 0,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    created_by       VARCHAR(100),
    last_modified_at TIMESTAMPTZ,
    last_modified_by VARCHAR(100),
    CONSTRAINT pk_sku_cost_sheet PRIMARY KEY (id),
    CONSTRAINT ck_sku_cost_sheet_status CHECK (status IN ('ACTIVE', 'SUPERSEDED')),
    CONSTRAINT ck_sku_cost_sheet_validity CHECK (valid_until >= valid_from),
    CONSTRAINT ck_sku_cost_sheet_origin CHECK (origin IN ('ENTERED', 'EXTENDED', 'COPIED_FROM_PARENT')
        AND (origin = 'ENTERED' OR source_sheet_id IS NOT NULL)
        AND (source_sheet_id IS NULL OR source_sheet_id <> id)
        AND ((entered_by IS NULL) = (origin = 'COPIED_FROM_PARENT'))),
    CONSTRAINT ck_sku_cost_sheet_superseded CHECK ((status = 'SUPERSEDED') = (superseded_at IS NOT NULL)
        AND (superseded_at IS NULL) = (superseded_by_id IS NULL)
        AND (superseded_by_id IS NULL OR superseded_by_id <> id)),
    CONSTRAINT ck_sku_cost_sheet_note CHECK (note IS NULL OR btrim(note) <> ''),
    -- One sheet in force per SKU. Deferred, so the old sheet may be superseded after the new one is inserted, in
    -- whichever order the persistence layer flushes them.
    CONSTRAINT uk_sku_cost_sheet_active EXCLUDE USING btree (customer_sku_id WITH =) WHERE (status = 'ACTIVE')
        DEFERRABLE INITIALLY DEFERRED,
    CONSTRAINT fk_sku_cost_sheet_customer_sku FOREIGN KEY (customer_sku_id)
        REFERENCES product.customer_skus (id) ON DELETE RESTRICT,
    CONSTRAINT fk_sku_cost_sheet_sku FOREIGN KEY (sku) REFERENCES product.customer_skus (sku) ON DELETE RESTRICT,
    CONSTRAINT fk_sku_cost_sheet_customer FOREIGN KEY (customer_id) REFERENCES customer.customer (id)
        ON DELETE RESTRICT,
    CONSTRAINT fk_sku_cost_sheet_source FOREIGN KEY (source_sheet_id) REFERENCES ordering.sku_cost_sheet (id)
        ON DELETE RESTRICT,
    CONSTRAINT fk_sku_cost_sheet_superseded_by FOREIGN KEY (superseded_by_id) REFERENCES ordering.sku_cost_sheet (id)
        ON DELETE RESTRICT DEFERRABLE INITIALLY DEFERRED,
    CONSTRAINT fk_sku_cost_sheet_entered_by FOREIGN KEY (entered_by) REFERENCES identity.app_user (id)
);
CREATE INDEX ix_sku_cost_sheet_customer_sku ON ordering.sku_cost_sheet (customer_sku_id, entered_at DESC);
CREATE INDEX ix_sku_cost_sheet_customer ON ordering.sku_cost_sheet (customer_id) WHERE status = 'ACTIVE';
CREATE INDEX ix_sku_cost_sheet_valid_until ON ordering.sku_cost_sheet (valid_until) WHERE status = 'ACTIVE';
CREATE INDEX ix_sku_cost_sheet_source ON ordering.sku_cost_sheet (source_sheet_id) WHERE source_sheet_id IS NOT NULL;

COMMENT ON TABLE ordering.sku_cost_sheet IS 'ADR-0021: the unit cost of a customer''s SKU by carton break, with a validity, entered by the Accountant (sales-cost-sheets:CREATE). Never changes: a new cost is a new sheet superseding the one in force; at most one ACTIVE per SKU. No percent, no plate cost.';
COMMENT ON COLUMN ordering.sku_cost_sheet.sku IS 'The SKU''s code, to read in ordering without a join; matches customer_sku_id (tg_sku_cost_sheet_sku_matches).';
COMMENT ON COLUMN ordering.sku_cost_sheet.valid_until IS 'Last Vietnam day the sheet prices a quote; in force = ACTIVE and valid_until >= today (ordering.cost_sheet_valid).';
COMMENT ON COLUMN ordering.sku_cost_sheet.origin IS 'ENTERED (typed; source = the sheet copied into the form), EXTENDED (T1b: the SKU''s previous sheet, new validity), COPIED_FROM_PARENT (T2: the older SKU''s sheet, copied at a revision''s approval).';
COMMENT ON COLUMN ordering.sku_cost_sheet.entered_by IS 'Who typed or extended it; null exactly for COPIED_FROM_PARENT, which nobody typed.';

-- A SKU's code, owner and id agree: the sheet names a SKU three ways (id for the key, code and customer to read and
-- filter without a join). Shared with ordering.cost_request.
CREATE FUNCTION ordering.check_customer_sku_matches() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM product.customer_skus s
                    WHERE s.id = NEW.customer_sku_id AND s.sku = NEW.sku AND s.customer_id = NEW.customer_id) THEN
        RAISE EXCEPTION '%.%: SKU % and customer % are not those of customer SKU %', TG_TABLE_SCHEMA, TG_TABLE_NAME,
            NEW.sku, NEW.customer_id, NEW.customer_sku_id
            USING ERRCODE = 'check_violation', CONSTRAINT = TG_ARGV[0];
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_sku_cost_sheet_sku_matches BEFORE INSERT ON ordering.sku_cost_sheet
    FOR EACH ROW EXECUTE FUNCTION ordering.check_customer_sku_matches('tg_sku_cost_sheet_sku_matches');

-- What a sheet says never changes; only ACTIVE -> SUPERSEDED, once (the CHECK ties the three columns together, and
-- superseded_at / superseded_by_id may go from null to a value, never back).
CREATE TRIGGER tg_sku_cost_sheet_immutable BEFORE UPDATE ON ordering.sku_cost_sheet
    FOR EACH ROW EXECUTE FUNCTION platform.forbid_update_of('customer_sku_id', 'sku', 'customer_id', 'valid_from',
        'valid_until', 'entered_by', 'entered_at', 'origin', 'source_sheet_id', 'superseded_at', 'superseded_by_id');

CREATE FUNCTION ordering.note_cost_sheet_born() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    PERFORM set_config('stockflow.cost_sheets_born',
        coalesce(nullif(current_setting('stockflow.cost_sheets_born', true), ''), '') || ',' || NEW.id::text, true);
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_sku_cost_sheet_born AFTER INSERT ON ordering.sku_cost_sheet
    FOR EACH ROW EXECUTE FUNCTION ordering.note_cost_sheet_born();

-- 2. Its carton breaks -----------------------------------------------------------------------------------------------

CREATE TABLE ordering.sku_cost_break (
    cost_sheet_id UUID          NOT NULL,
    min_cartons   INTEGER       NOT NULL,
    unit_cost     NUMERIC(19,0) NOT NULL,
    CONSTRAINT pk_sku_cost_break PRIMARY KEY (cost_sheet_id, min_cartons),
    CONSTRAINT ck_sku_cost_break_min_cartons CHECK (min_cartons BETWEEN 1 AND 1000000),
    CONSTRAINT ck_sku_cost_break_unit_cost CHECK (unit_cost > 0),
    CONSTRAINT fk_sku_cost_break_sheet FOREIGN KEY (cost_sheet_id) REFERENCES ordering.sku_cost_sheet (id)
        ON DELETE CASCADE
);

COMMENT ON TABLE ordering.sku_cost_break IS 'ADR-0021: one carton break of a cost sheet - from min_cartons cartons, one unit costs unit_cost VND (whole). A break of N cartons reads the largest break <= N; below the lowest there is no cost. Written with its sheet, never changed.';

CREATE TRIGGER tg_sku_cost_break_append_only BEFORE DELETE OR UPDATE ON ordering.sku_cost_break
    FOR EACH ROW EXECUTE FUNCTION platform.append_only('ordering.sku_cost_sheet', 'cost_sheet_id');

CREATE FUNCTION ordering.check_cost_break_born_with_sheet() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF position(',' || NEW.cost_sheet_id::text || ','
                IN coalesce(current_setting('stockflow.cost_sheets_born', true), '') || ',') = 0 THEN
        RAISE EXCEPTION 'cost sheet %: its carton breaks are written with it, never added later', NEW.cost_sheet_id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_sku_cost_break_born_with_sheet';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_sku_cost_break_born_with_sheet BEFORE INSERT ON ordering.sku_cost_break
    FOR EACH ROW EXECUTE FUNCTION ordering.check_cost_break_born_with_sheet();

-- 1 to 10 breaks, at commit (the breaks follow their sheet in the same transaction).
CREATE FUNCTION ordering.check_cost_sheet_breaks() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    breaks INTEGER;
BEGIN
    SELECT count(*) INTO breaks FROM ordering.sku_cost_break b WHERE b.cost_sheet_id = NEW.id;
    IF breaks NOT BETWEEN 1 AND 10 THEN
        RAISE EXCEPTION 'cost sheet %: % carton breaks, a sheet has 1 to 10', NEW.id, breaks
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_sku_cost_sheet_has_breaks';
    END IF;
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER tg_sku_cost_sheet_has_breaks AFTER INSERT ON ordering.sku_cost_sheet
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ordering.check_cost_sheet_breaks();

-- An extended or copied sheet carries exactly the breaks and costs of its source; an extension is of the same SKU; a
-- copy is of the parent SKU's sheet in force (the parent of the SKU's approved snapshot - product.customer_skus ->
-- design.design_snapshot -> design.design_draft.parent_snapshot_id), ends the day it ends and comes with no band of
-- its own. Checked at commit, once the breaks are in.
CREATE FUNCTION ordering.check_sku_cost_sheet_origin() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    source ordering.sku_cost_sheet;
    parent_sku_id UUID;
BEGIN
    IF NEW.origin = 'ENTERED' THEN
        RETURN NULL;
    END IF;
    SELECT * INTO source FROM ordering.sku_cost_sheet s WHERE s.id = NEW.source_sheet_id;
    IF EXISTS (SELECT b.min_cartons, b.unit_cost FROM ordering.sku_cost_break b WHERE b.cost_sheet_id = NEW.id
               EXCEPT SELECT b.min_cartons, b.unit_cost FROM ordering.sku_cost_break b WHERE b.cost_sheet_id = source.id)
       OR EXISTS (SELECT b.min_cartons, b.unit_cost FROM ordering.sku_cost_break b WHERE b.cost_sheet_id = source.id
               EXCEPT SELECT b.min_cartons, b.unit_cost FROM ordering.sku_cost_break b WHERE b.cost_sheet_id = NEW.id) THEN
        RAISE EXCEPTION 'cost sheet % (%): its breaks and costs are not those of its source %', NEW.id, NEW.origin,
            source.id USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_sku_cost_sheet_origin';
    END IF;
    IF NEW.origin = 'EXTENDED' THEN
        IF source.customer_sku_id <> NEW.customer_sku_id THEN
            RAISE EXCEPTION 'cost sheet %: an extension extends a sheet of the same SKU', NEW.id
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_sku_cost_sheet_origin';
        END IF;
        RETURN NULL;
    END IF;
    -- COPIED_FROM_PARENT
    SELECT p.id INTO parent_sku_id
      FROM product.customer_skus c
      JOIN design.design_snapshot s ON s.id = c.design_snapshot_id
      JOIN design.design_draft d ON d.id = s.draft_id
      JOIN product.customer_skus p ON p.design_snapshot_id = d.parent_snapshot_id
     WHERE c.id = NEW.customer_sku_id;
    IF parent_sku_id IS NULL OR source.customer_sku_id <> parent_sku_id THEN
        RAISE EXCEPTION 'cost sheet %: a copy is of the sheet of the SKU its design revises', NEW.id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_sku_cost_sheet_origin';
    END IF;
    IF NOT ordering.cost_sheet_valid(source.id, (now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date) THEN
        RAISE EXCEPTION 'cost sheet %: a copy is of a sheet in force, and % is not', NEW.id, source.id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_sku_cost_sheet_origin';
    END IF;
    IF NEW.valid_until <> source.valid_until THEN
        RAISE EXCEPTION 'cost sheet %: a copy ends the day its source ends (%)', NEW.id, source.valid_until
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_sku_cost_sheet_origin';
    END IF;
    IF EXISTS (SELECT 1 FROM ordering.sku_margin_override o WHERE o.cost_sheet_id = NEW.id) THEN
        RAISE EXCEPTION 'cost sheet %: a copy comes with no band of its own', NEW.id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_sku_cost_sheet_origin';
    END IF;
    RETURN NULL;
END
$$;

-- A sheet is superseded by another sheet of the same SKU.
CREATE FUNCTION ordering.check_sku_cost_sheet_superseded() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF NEW.superseded_by_id IS NOT NULL AND NOT EXISTS (
            SELECT 1 FROM ordering.sku_cost_sheet s
             WHERE s.id = NEW.superseded_by_id AND s.customer_sku_id = NEW.customer_sku_id) THEN
        RAISE EXCEPTION 'cost sheet %: superseded by %, which is not a sheet of the same SKU', NEW.id,
            NEW.superseded_by_id USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_sku_cost_sheet_superseded';
    END IF;
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER tg_sku_cost_sheet_superseded AFTER UPDATE OF superseded_by_id ON ordering.sku_cost_sheet
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ordering.check_sku_cost_sheet_superseded();

CREATE FUNCTION ordering.cost_sheet_valid(sheet_id UUID, on_day DATE) RETURNS BOOLEAN
    LANGUAGE sql STABLE
    AS $$
    SELECT EXISTS (SELECT 1 FROM ordering.sku_cost_sheet s
                    WHERE s.id = sheet_id AND s.status = 'ACTIVE' AND s.valid_until >= on_day)
$$;

COMMENT ON FUNCTION ordering.cost_sheet_valid(UUID, DATE) IS 'ADR-0021: whether a cost sheet prices a quote on that Vietnam day - ACTIVE and not past its last day. The rule CostSheet states in Java.';

-- 3. Layer (c): the band of one sheet in force ---------------------------------------------------------------------

CREATE TABLE ordering.sku_margin_override (
    id                    UUID         NOT NULL,
    cost_sheet_id         UUID         NOT NULL,
    min_markup_percent    NUMERIC(6,2) NOT NULL,
    target_markup_percent NUMERIC(6,2) NOT NULL,
    reason                VARCHAR(500) NOT NULL,
    set_by                UUID         NOT NULL,
    set_at                TIMESTAMPTZ  NOT NULL,
    kept_from_override_id UUID,
    from_price_review_id  UUID,
    version               BIGINT       NOT NULL DEFAULT 0,
    created_at            TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    created_by            VARCHAR(100),
    last_modified_at      TIMESTAMPTZ,
    last_modified_by      VARCHAR(100),
    CONSTRAINT pk_sku_margin_override PRIMARY KEY (id),
    CONSTRAINT uk_sku_margin_override_sheet UNIQUE (cost_sheet_id),
    CONSTRAINT ck_sku_margin_override_markup CHECK (min_markup_percent >= 0
        AND target_markup_percent >= min_markup_percent AND target_markup_percent <= 1000),
    CONSTRAINT ck_sku_margin_override_reason CHECK (btrim(reason) <> ''),
    CONSTRAINT ck_sku_margin_override_origin CHECK (kept_from_override_id IS NULL OR from_price_review_id IS NULL),
    CONSTRAINT ck_sku_margin_override_kept_from CHECK (kept_from_override_id IS NULL OR kept_from_override_id <> id),
    CONSTRAINT fk_sku_margin_override_sheet FOREIGN KEY (cost_sheet_id) REFERENCES ordering.sku_cost_sheet (id)
        ON DELETE RESTRICT,
    CONSTRAINT fk_sku_margin_override_set_by FOREIGN KEY (set_by) REFERENCES identity.app_user (id),
    CONSTRAINT fk_sku_margin_override_kept_from FOREIGN KEY (kept_from_override_id)
        REFERENCES ordering.sku_margin_override (id) ON DELETE RESTRICT,
    CONSTRAINT fk_sku_margin_override_review FOREIGN KEY (from_price_review_id)
        REFERENCES ordering.quote_price_review (id) ON DELETE RESTRICT
);
CREATE INDEX ix_sku_margin_override_kept_from ON ordering.sku_margin_override (kept_from_override_id)
    WHERE kept_from_override_id IS NOT NULL;
CREATE INDEX ix_sku_margin_override_review ON ordering.sku_margin_override (from_price_review_id)
    WHERE from_price_review_id IS NOT NULL;

COMMENT ON TABLE ordering.sku_margin_override IS 'ADR-0021 layer (c): the Sales Manager''s markup pair for every break of one cost sheet in force, with a reason (sales-margin-policies:UPDATE). Tied to the sheet, not the SKU; kept unchanged once the sheet is superseded.';
COMMENT ON COLUMN ordering.sku_margin_override.kept_from_override_id IS '"Keep as the previous sheet": the band of the superseded sheet this one copies.';
COMMENT ON COLUMN ordering.sku_margin_override.from_price_review_id IS '"Approve and keep as the SKU''s band": the approved price review it came from; reason is then that review''s reason.';

CREATE TABLE ordering.sku_margin_override_break (
    override_id           UUID         NOT NULL,
    cost_sheet_id         UUID         NOT NULL,
    min_cartons           INTEGER      NOT NULL,
    min_markup_percent    NUMERIC(6,2) NOT NULL,
    target_markup_percent NUMERIC(6,2) NOT NULL,
    CONSTRAINT pk_sku_margin_override_break PRIMARY KEY (override_id, min_cartons),
    CONSTRAINT ck_sku_margin_override_break_markup CHECK (min_markup_percent >= 0
        AND target_markup_percent >= min_markup_percent AND target_markup_percent <= 1000),
    CONSTRAINT fk_sku_margin_override_break_override FOREIGN KEY (override_id)
        REFERENCES ordering.sku_margin_override (id) ON DELETE CASCADE,
    CONSTRAINT fk_sku_margin_override_break_break FOREIGN KEY (cost_sheet_id, min_cartons)
        REFERENCES ordering.sku_cost_break (cost_sheet_id, min_cartons) ON DELETE RESTRICT
);
CREATE INDEX ix_sku_margin_override_break_break ON ordering.sku_margin_override_break (cost_sheet_id, min_cartons);

COMMENT ON TABLE ordering.sku_margin_override_break IS 'ADR-0021 layer (c): a markup pair of its own for one carton break of the band''s sheet; the other breaks take the band''s pair.';

-- A band is set, changed or removed only while its sheet is in force (the sheet's row read under FOR SHARE, so a
-- supersede waits); a pair per break names a break of the band's own sheet.
CREATE FUNCTION ordering.check_sku_margin_override_sheet_active() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    sheet_status VARCHAR(16);
    sheet UUID := CASE WHEN TG_OP = 'DELETE' THEN OLD.cost_sheet_id ELSE NEW.cost_sheet_id END;
BEGIN
    IF TG_OP = 'UPDATE' AND NEW.cost_sheet_id <> OLD.cost_sheet_id THEN
        RAISE EXCEPTION 'band %: it stays on the sheet it was set on', OLD.id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_sku_margin_override_sheet_active';
    END IF;
    SELECT s.status INTO sheet_status FROM ordering.sku_cost_sheet s WHERE s.id = sheet FOR SHARE;
    IF sheet_status IS DISTINCT FROM 'ACTIVE' THEN
        RAISE EXCEPTION 'cost sheet % is %: its band is kept as it was', sheet, coalesce(sheet_status, 'missing')
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_sku_margin_override_sheet_active';
    END IF;
    RETURN CASE WHEN TG_OP = 'DELETE' THEN OLD ELSE NEW END;
END
$$;

CREATE TRIGGER tg_sku_margin_override_sheet_active BEFORE INSERT OR UPDATE OR DELETE ON ordering.sku_margin_override
    FOR EACH ROW EXECUTE FUNCTION ordering.check_sku_margin_override_sheet_active();

CREATE FUNCTION ordering.check_sku_margin_override_break() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    band_sheet UUID;
    sheet_status VARCHAR(16);
BEGIN
    IF TG_OP = 'DELETE' THEN
        SELECT o.cost_sheet_id INTO band_sheet FROM ordering.sku_margin_override o WHERE o.id = OLD.override_id;
        IF band_sheet IS NULL THEN
            RETURN OLD;                                       -- cascading from its band, checked there
        END IF;
    ELSE
        SELECT o.cost_sheet_id INTO band_sheet FROM ordering.sku_margin_override o WHERE o.id = NEW.override_id;
        IF band_sheet IS DISTINCT FROM NEW.cost_sheet_id THEN
            RAISE EXCEPTION 'band %: a pair per break names a break of the band''s own sheet %', NEW.override_id,
                band_sheet USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_sku_margin_override_break_sheet';
        END IF;
    END IF;
    SELECT s.status INTO sheet_status FROM ordering.sku_cost_sheet s WHERE s.id = band_sheet FOR SHARE;
    IF sheet_status IS DISTINCT FROM 'ACTIVE' THEN
        RAISE EXCEPTION 'cost sheet % is %: its band is kept as it was', band_sheet, coalesce(sheet_status, 'missing')
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_sku_margin_override_break_sheet';
    END IF;
    RETURN CASE WHEN TG_OP = 'DELETE' THEN OLD ELSE NEW END;
END
$$;

CREATE TRIGGER tg_sku_margin_override_break_sheet BEFORE INSERT OR UPDATE OR DELETE
    ON ordering.sku_margin_override_break
    FOR EACH ROW EXECUTE FUNCTION ordering.check_sku_margin_override_break();

-- A band set from a price review: the review was approved, and the band's reason is the review's (QuoteService writes
-- the approver's note there). At commit, as the review is closed in the same transaction.
CREATE FUNCTION ordering.check_sku_margin_override_from_review() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF NEW.from_price_review_id IS NOT NULL AND NOT EXISTS (
            SELECT 1 FROM ordering.quote_price_review r
             WHERE r.id = NEW.from_price_review_id AND r.outcome = 'APPROVED' AND r.reason = NEW.reason) THEN
        RAISE EXCEPTION 'band %: a band from a price review needs the review approved and its reason', NEW.id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_sku_margin_override_from_review';
    END IF;
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER tg_sku_margin_override_from_review AFTER INSERT OR UPDATE ON ordering.sku_margin_override
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ordering.check_sku_margin_override_from_review();

-- The origin check of a sheet reads its bands, so it is created once they exist.
CREATE CONSTRAINT TRIGGER tg_sku_cost_sheet_origin AFTER INSERT ON ordering.sku_cost_sheet
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ordering.check_sku_cost_sheet_origin();

-- 4. The sheets' history ---------------------------------------------------------------------------------------------

CREATE TABLE ordering.sku_cost_sheet_change (
    id            UUID         NOT NULL,
    cost_sheet_id UUID         NOT NULL,
    sku           VARCHAR(64)  NOT NULL,
    action        VARCHAR(24)  NOT NULL,
    changed_by    UUID,
    changed_at    TIMESTAMPTZ  NOT NULL,
    note          VARCHAR(500),
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_sku_cost_sheet_change PRIMARY KEY (id),
    CONSTRAINT ck_sku_cost_sheet_change_action CHECK (action IN ('ENTERED', 'EXTENDED', 'COPIED_FROM_PARENT',
        'SUPERSEDED')),
    CONSTRAINT ck_sku_cost_sheet_change_by CHECK (changed_by IS NOT NULL OR action = 'COPIED_FROM_PARENT'),
    CONSTRAINT ck_sku_cost_sheet_change_note CHECK (note IS NULL OR btrim(note) <> ''),
    CONSTRAINT fk_sku_cost_sheet_change_sku FOREIGN KEY (sku) REFERENCES product.customer_skus (sku)
        ON DELETE RESTRICT,
    CONSTRAINT fk_sku_cost_sheet_change_by FOREIGN KEY (changed_by) REFERENCES identity.app_user (id)
);
CREATE INDEX ix_sku_cost_sheet_change_sku ON ordering.sku_cost_sheet_change (sku, changed_at DESC, id DESC);
CREATE INDEX ix_sku_cost_sheet_change_sheet ON ordering.sku_cost_sheet_change (cost_sheet_id);
CREATE TRIGGER tg_sku_cost_sheet_change_append_only BEFORE DELETE OR UPDATE
    ON ordering.sku_cost_sheet_change FOR EACH ROW EXECUTE FUNCTION platform.append_only();

COMMENT ON TABLE ordering.sku_cost_sheet_change IS 'ADR-0021: the history of a SKU''s cost sheets - entered, extended, copied from the parent SKU, superseded; who and when. Append-only; cost_sheet_id has no FK, like the other logs. Band changes are in margin_policy_change.';
COMMENT ON COLUMN ordering.sku_cost_sheet_change.changed_by IS 'Who did it; null only for a copy made at a revision''s approval, which nobody typed.';
