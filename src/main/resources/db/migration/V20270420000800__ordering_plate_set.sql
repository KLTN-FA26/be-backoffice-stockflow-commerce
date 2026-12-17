-- =============================================================================
-- ordering: plate sets, kept by the Production Coordinator (quote rework 2026-12-15, KE-HOACH 3.11; THIET-KE-DU-LIEU
-- c.12, migration 7c; ADR-0021). Module: order.
--
-- A customer's own SKU is printed with a plate set: the plates of its approved design, with what making them cost (or,
-- for a PER_RUN method, what every run's plates cost), why they were made, and - once the first production order
-- printing with them went into production - the producer that keeps them. A set may be shared by several SKUs (a
-- revision that reuses its parent's plates). Every production order line names the set it prints with.
--
--   plate_set          status NOT_MADE -> IN_USE -> RETIRED, or NOT_MADE -> RETIRED. EXPIRED is never stored: it is a
--                      function of the day and of the pieces printed, worked out when the set is read (the method's
--                      plate_idle_months / plate_life_units, V20270420000700, plus what the coordinator extended).
--   plate_set_sku      which SKUs print with a set; written with the set, or when a revision reuses it.
--   plate_set_change   the history, append-only: every change of cost, keeper, status, extension or fee order comes
--                      with its row in the same transaction (checked at commit).
--   plate_setting      one row: how many days before a set's keep-until day it is announced (P18: 30).
--
-- Stated twice (CLAUDE.md §7): the PlateSet aggregate states every rule below; here the CHECKs and triggers.
--
--   tg_plate_set_insert          a set is born NOT_MADE, or IN_USE when it is a PER_RUN set or a backfilled one; with
--                                no fee order unless backfilled.
--   tg_plate_set_transition      the status moves only forward; what a set is never changes; the cost only while
--                                NOT_MADE or PER_RUN; the keeper only while IN_USE; an extension only on a kept set in
--                                use; the fee order is set once and cleared only when its order is cancelled and the
--                                set was never made.
--   tg_plate_set_change_recorded deferred: each such change has its history row in the same transaction (the history
--                                rows note themselves in a transaction-local setting, the pattern of
--                                stockflow.cost_sheets_born).
--   tg_plate_set_sku_unique_live deferred: per SKU at most one live (not RETIRED) set per keeper, one NOT_MADE set and
--                                one live PER_RUN set. Takes the advisory lock plate-set:<sku>, the lock every Java
--                                writer of plate_set takes before the row (KE-HOACH 5.2), then counts again.
--   tg_plate_set_has_sku         deferred: a set is born with at least one SKU.
--   tg_production_order_line_plate_set  a line prints with a set of its SKU that is not RETIRED when assigned; the
--                                assignment changes only until its production order goes into production.
--   tg_production_order_plates_made     deferred: a production order goes into production only once every line's set
--                                is made (PlateSetService.markMade runs on all three paths into production). UPDATE
--                                only, so a QA script inserting a started production order directly is not refused.
--
-- No trigger asks that a customer SKU have a set (SOAT-THIET-KE #3): the rule is Java's - the design approval writes
-- the set in its own transaction through design :: spi PlateSets - plus the QA check "every demo SKU has a set"; a
-- production order drawn up for a SKU with no usable set is refused (PLATE_SET_STATE_INVALID).
--
-- Backfill (rows exist on every database built from the demo seed): one set per customer SKU, from its snapshot's
-- method and plate count, cause BACKFILL, entered by nobody:
--   - a PER_RUN method: a PER_RUN set, IN_USE, cost the SKU's latest plate fee quoted, else 1 with a note to enter it;
--   - a SKU printed already (a production order not cancelled went into production): IN_USE, kept by the producer of
--     the first such order, made on its start day, cost the latest plate fee quoted else 0;
--   - any other: NOT_MADE, same cost, fee order = the latest order not cancelled converted from a quote with a plate
--     fee line of the SKU that carries the fee (order_fee_line PLATE_FEE of the SKU);
--   - an OBSOLETE SKU's set is then RETIRED (SKU_RETIRED);
--   - every production order line names its SKU's set.
-- The triggers are created after the backfill, which writes one CREATED history row per set.
--
-- Also here (SOAT-THIET-KE #6): sku_cost_sheet.copied_for_plate_set_id - a cost sheet copied from the parent SKU's
-- (COPIED_FROM_PARENT) names the plate set the two SKUs share, the reason the copy is allowed - and the plate part of
-- tg_sku_cost_sheet_origin.
-- =============================================================================

-- 1. The sets -----------------------------------------------------------------------------------------------------------

CREATE TABLE ordering.plate_set (
    id                 UUID          NOT NULL,
    method_code        VARCHAR(32)   NOT NULL,
    plate_reuse        VARCHAR(16)   NOT NULL,
    plate_count        SMALLINT      NOT NULL,
    cost               NUMERIC(19,0) NOT NULL,
    cause              VARCHAR(24)   NOT NULL,
    company_borne      BOOLEAN       NOT NULL,
    fee_order_id       UUID,
    origin_snapshot_id UUID,
    based_on_set_id    UUID,
    status             VARCHAR(16)   NOT NULL,
    holder_producer_id UUID,
    made_on            DATE,
    extended_until     DATE,
    extended_units     BIGINT,
    retired_kind       VARCHAR(32),
    retired_reason     VARCHAR(500),
    retired_by         UUID,
    retired_at         TIMESTAMPTZ,
    note               VARCHAR(500),
    entered_by         UUID,
    entered_at         TIMESTAMPTZ   NOT NULL,
    version            BIGINT        NOT NULL DEFAULT 0,
    created_at         TIMESTAMPTZ   NOT NULL DEFAULT NOW(),
    created_by         VARCHAR(100),
    last_modified_at   TIMESTAMPTZ,
    last_modified_by   VARCHAR(100),
    CONSTRAINT pk_plate_set PRIMARY KEY (id),
    CONSTRAINT ck_plate_set_reuse CHECK (plate_reuse IN ('REUSABLE', 'PER_RUN')),
    CONSTRAINT ck_plate_set_plate_count CHECK (plate_count BETWEEN 0 AND 99),
    CONSTRAINT ck_plate_set_cause CHECK (cause IN ('NEW_DESIGN', 'PARTIAL', 'PER_RUN', 'REMAKE_EXPIRED', 'REMAKE_WORN',
        'REMAKE_WORKSHOP', 'REMAKE_PRODUCER', 'BACKFILL')
        -- A PER_RUN set is made for a PER_RUN method, at the approval or by the backfill; nothing else is.
        AND ((cause = 'PER_RUN') <= (plate_reuse = 'PER_RUN'))
        AND (plate_reuse = 'REUSABLE' OR cause IN ('PER_RUN', 'BACKFILL'))),
    -- Whole dong. A set someone made has a cost above 0; a backfilled kept set may have none on record.
    CONSTRAINT ck_plate_set_cost CHECK (cost >= 0 AND (cost > 0 OR (cause = 'BACKFILL' AND plate_reuse = 'REUSABLE'))),
    -- The company bears a remake the workshop or a change of producer made necessary, and may bear one of an expired
    -- set when the quote was already agreed (the service decides); never anything else.
    CONSTRAINT ck_plate_set_company_borne CHECK (
        (cause IN ('REMAKE_WORKSHOP', 'REMAKE_PRODUCER') AND company_borne)
        OR cause = 'REMAKE_EXPIRED'
        OR (cause NOT IN ('REMAKE_WORKSHOP', 'REMAKE_PRODUCER', 'REMAKE_EXPIRED') AND NOT company_borne)),
    -- A set the company bears, or one made for every run, is never charged as a plate fee once.
    CONSTRAINT ck_plate_set_fee_order CHECK (fee_order_id IS NULL OR (NOT company_borne AND plate_reuse = 'REUSABLE')),
    -- Born of an approved design, except a remake; a part made again, or a remake, names the set it builds on.
    CONSTRAINT ck_plate_set_origin CHECK ((origin_snapshot_id IS NULL) = (cause LIKE 'REMAKE\_%')),
    CONSTRAINT ck_plate_set_based_on CHECK (((based_on_set_id IS NOT NULL) = (cause IN ('PARTIAL', 'REMAKE_EXPIRED',
        'REMAKE_WORN', 'REMAKE_WORKSHOP', 'REMAKE_PRODUCER'))) AND (based_on_set_id IS NULL OR based_on_set_id <> id)),
    CONSTRAINT ck_plate_set_status CHECK (status IN ('NOT_MADE', 'IN_USE', 'RETIRED')
        AND (plate_reuse = 'REUSABLE' OR status <> 'NOT_MADE')),
    -- Kept by the producer that first printed with it; a set made for every run is kept by nobody.
    CONSTRAINT ck_plate_set_holder CHECK (
        (plate_reuse = 'PER_RUN' AND holder_producer_id IS NULL AND made_on IS NULL)
        OR (plate_reuse = 'REUSABLE' AND (holder_producer_id IS NULL) = (made_on IS NULL)
            AND (status <> 'NOT_MADE' OR holder_producer_id IS NULL)
            AND (status <> 'IN_USE' OR holder_producer_id IS NOT NULL))),
    CONSTRAINT ck_plate_set_extension CHECK ((extended_units IS NULL OR extended_units >= 1)
        AND (plate_reuse = 'REUSABLE' OR (extended_until IS NULL AND extended_units IS NULL))),
    CONSTRAINT ck_plate_set_retired CHECK (
        (status = 'RETIRED') = (retired_kind IS NOT NULL)
        AND (retired_kind IS NULL) = (retired_at IS NULL)
        AND (retired_kind IS NULL OR retired_kind IN ('WORN', 'DAMAGED_OR_LOST_BY_WORKSHOP', 'OTHER', 'REPLACED',
            'SKU_RETIRED'))
        -- The coordinator says why; the system retires a replaced set, or one whose SKUs ended, by itself.
        AND (retired_kind NOT IN ('WORN', 'DAMAGED_OR_LOST_BY_WORKSHOP', 'OTHER')
            OR (retired_reason IS NOT NULL AND retired_by IS NOT NULL))
        AND (retired_reason IS NULL OR btrim(retired_reason) <> '')
        AND (retired_kind IS NOT NULL OR (retired_reason IS NULL AND retired_by IS NULL))),
    CONSTRAINT ck_plate_set_note CHECK (note IS NULL OR btrim(note) <> ''),
    -- Somebody entered it; only the backfill is nobody's.
    CONSTRAINT ck_plate_set_entered_by CHECK (entered_by IS NOT NULL OR cause = 'BACKFILL'),
    CONSTRAINT fk_plate_set_method FOREIGN KEY (method_code) REFERENCES product.print_methods (code)
        ON DELETE RESTRICT,
    CONSTRAINT fk_plate_set_fee_order FOREIGN KEY (fee_order_id) REFERENCES ordering.customer_order (id)
        ON DELETE RESTRICT,
    CONSTRAINT fk_plate_set_origin_snapshot FOREIGN KEY (origin_snapshot_id) REFERENCES design.design_snapshot (id)
        ON DELETE RESTRICT,
    CONSTRAINT fk_plate_set_based_on FOREIGN KEY (based_on_set_id) REFERENCES ordering.plate_set (id)
        ON DELETE RESTRICT,
    CONSTRAINT fk_plate_set_holder FOREIGN KEY (holder_producer_id) REFERENCES ordering.producer (id)
        ON DELETE RESTRICT,
    CONSTRAINT fk_plate_set_retired_by FOREIGN KEY (retired_by) REFERENCES identity.app_user (id),
    CONSTRAINT fk_plate_set_entered_by FOREIGN KEY (entered_by) REFERENCES identity.app_user (id)
);
CREATE INDEX ix_plate_set_holder ON ordering.plate_set (holder_producer_id) WHERE holder_producer_id IS NOT NULL;
CREATE INDEX ix_plate_set_based_on ON ordering.plate_set (based_on_set_id) WHERE based_on_set_id IS NOT NULL;
CREATE INDEX ix_plate_set_fee_order ON ordering.plate_set (fee_order_id) WHERE fee_order_id IS NOT NULL;
CREATE INDEX ix_plate_set_status ON ordering.plate_set (status);

COMMENT ON TABLE ordering.plate_set IS 'KE-HOACH 3.11 (ADR-0021): a set of printing plates of customers'' SKUs - what making it cost (per run for a PER_RUN method), why it was made, who keeps it. EXPIRED is never stored: worked out when read from the method''s limits, the production orders that printed with it and the extension.';
COMMENT ON COLUMN ordering.plate_set.cost IS 'Whole dong: what making the set cost, or what every run''s plates cost for a PER_RUN set. The Production Coordinator''s figure; corrected only while NOT_MADE or PER_RUN.';
COMMENT ON COLUMN ordering.plate_set.holder_producer_id IS 'The producer of the first production order printing with the set that went into production; changed only by a transfer. Null while NOT_MADE and for a PER_RUN set.';
COMMENT ON COLUMN ordering.plate_set.made_on IS 'Vietnam day the first production order printing with the set went into production; kept sets only.';
COMMENT ON COLUMN ordering.plate_set.fee_order_id IS 'The order that carries the plate fee of this making (B2.5); set once, cleared only when that order is cancelled before the set was made.';
COMMENT ON COLUMN ordering.plate_set.extended_until IS '"Vẫn dùng được" by day: kept at least until this day whatever the idle limit says.';
COMMENT ON COLUMN ordering.plate_set.extended_units IS '"Vẫn dùng được" by pieces: added to the method''s plate_life_units.';

-- 2. Which SKUs print with a set ---------------------------------------------------------------------------------------

CREATE TABLE ordering.plate_set_sku (
    plate_set_id    UUID        NOT NULL,
    customer_sku_id UUID        NOT NULL,
    sku             VARCHAR(64) NOT NULL,
    CONSTRAINT pk_plate_set_sku PRIMARY KEY (plate_set_id, customer_sku_id),
    CONSTRAINT fk_plate_set_sku_set FOREIGN KEY (plate_set_id) REFERENCES ordering.plate_set (id) ON DELETE CASCADE,
    CONSTRAINT fk_plate_set_sku_customer_sku FOREIGN KEY (customer_sku_id) REFERENCES product.customer_skus (id)
        ON DELETE RESTRICT,
    CONSTRAINT fk_plate_set_sku_sku FOREIGN KEY (sku) REFERENCES product.customer_skus (sku) ON DELETE RESTRICT
);
CREATE INDEX ix_plate_set_sku_sku ON ordering.plate_set_sku (sku);
CREATE INDEX ix_plate_set_sku_customer_sku ON ordering.plate_set_sku (customer_sku_id);

COMMENT ON TABLE ordering.plate_set_sku IS 'The SKUs printing with a plate set: its own SKU, and the revisions that reuse it. Rows leave only with their set.';

-- 3. The history ---------------------------------------------------------------------------------------------------------

CREATE TABLE ordering.plate_set_change (
    id                    UUID          NOT NULL,
    plate_set_id          UUID          NOT NULL,
    action                VARCHAR(24)   NOT NULL,
    cost_before           NUMERIC(19,0),
    cost_after            NUMERIC(19,0),
    holder_before         UUID,
    holder_after          UUID,
    extended_until_before DATE,
    extended_until_after  DATE,
    extended_units_before BIGINT,
    extended_units_after  BIGINT,
    note                  VARCHAR(500),
    production_order_id   UUID,
    changed_by            UUID,
    changed_at            TIMESTAMPTZ   NOT NULL,
    created_at            TIMESTAMPTZ   NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_plate_set_change PRIMARY KEY (id),
    CONSTRAINT ck_plate_set_change_action CHECK (action IN ('CREATED', 'COST_CORRECTED', 'MADE', 'EXTENDED',
        'TRANSFERRED', 'RETIRED', 'SKU_ADDED', 'FEE_RECORDED', 'FEE_RELEASED')),
    CONSTRAINT ck_plate_set_change_note CHECK ((note IS NULL OR btrim(note) <> '')
        AND (note IS NOT NULL OR action NOT IN ('COST_CORRECTED', 'EXTENDED'))
        AND (note IS NOT NULL OR action <> 'RETIRED' OR changed_by IS NULL)),
    CONSTRAINT fk_plate_set_change_holder_before FOREIGN KEY (holder_before) REFERENCES ordering.producer (id),
    CONSTRAINT fk_plate_set_change_holder_after FOREIGN KEY (holder_after) REFERENCES ordering.producer (id),
    CONSTRAINT fk_plate_set_change_by FOREIGN KEY (changed_by) REFERENCES identity.app_user (id)
);
CREATE INDEX ix_plate_set_change_set ON ordering.plate_set_change (plate_set_id, changed_at DESC, id DESC);

COMMENT ON TABLE ordering.plate_set_change IS 'KE-HOACH 3.11: the history of a plate set - created, cost corrected, made, extended, transferred, retired, a SKU added, its fee order recorded or released; who (null: the system) and when. Append-only; plate_set_id and production_order_id have no FK, like the other logs.';

-- 4. The setting -----------------------------------------------------------------------------------------------------------

CREATE TABLE ordering.plate_setting (
    id                 SMALLINT    NOT NULL,
    expiry_notice_days SMALLINT    NOT NULL,
    version            BIGINT      NOT NULL DEFAULT 0,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    created_by         VARCHAR(100),
    last_modified_at   TIMESTAMPTZ,
    last_modified_by   VARCHAR(100),
    CONSTRAINT pk_plate_setting PRIMARY KEY (id),
    CONSTRAINT ck_plate_setting_single CHECK (id = 1),
    CONSTRAINT ck_plate_setting_notice CHECK (expiry_notice_days BETWEEN 1 AND 365)
);
INSERT INTO ordering.plate_setting (id, expiry_notice_days, created_by) VALUES (1, 30, 'flyway');

COMMENT ON TABLE ordering.plate_setting IS 'One row (id = 1): days before a plate set''s keep-until day the coordinator and the customer''s Sales are told (P18: 30). Edited by the Production Coordinator.';

-- 5. The production order line names its set -----------------------------------------------------------------------------

ALTER TABLE ordering.production_order_line ADD COLUMN plate_set_id UUID;

-- 6. Backfill ------------------------------------------------------------------------------------------------------------

CREATE TEMP TABLE plate_backfill ON COMMIT DROP AS
SELECT c.id AS customer_sku_id, c.sku, c.status AS sku_status, c.design_snapshot_id,
       md5('plate-set:' || c.sku)::uuid AS set_id,
       s.print_method_code AS method_code, m.plate_reuse, LEAST(s.plate_count, 99)::smallint AS plate_count,
       (SELECT f.amount FROM ordering.quote_fee_line f JOIN ordering.quote q ON q.id = f.quote_id
         WHERE f.kind = 'PLATE_FEE' AND f.sku = c.sku AND f.amount IS NOT NULL
         ORDER BY q.created_at DESC, q.id DESC LIMIT 1) AS quoted_fee,
       (SELECT o.producer_id FROM ordering.production_order_line l
          JOIN ordering.production_order o ON o.id = l.production_order_id
         WHERE l.sku = c.sku AND o.production_started_at IS NOT NULL AND o.status <> 'CANCELLED'
         ORDER BY o.production_started_at, o.id LIMIT 1) AS first_producer,
       (SELECT (o.production_started_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date
          FROM ordering.production_order_line l
          JOIN ordering.production_order o ON o.id = l.production_order_id
         WHERE l.sku = c.sku AND o.production_started_at IS NOT NULL AND o.status <> 'CANCELLED'
         ORDER BY o.production_started_at, o.id LIMIT 1) AS first_made_on,
       (SELECT co.id FROM ordering.customer_order co
          JOIN ordering.quote q ON q.converted_order_id = co.id
         WHERE co.status <> 'CANCELLED'
           AND EXISTS (SELECT 1 FROM ordering.quote_fee_line f
                        WHERE f.quote_id = q.id AND f.kind = 'PLATE_FEE' AND f.sku = c.sku)
           AND EXISTS (SELECT 1 FROM ordering.order_fee_line ofl
                        WHERE ofl.order_id = co.id AND ofl.kind = 'PLATE_FEE' AND ofl.sku = c.sku)
         ORDER BY co.placed_at DESC, co.id DESC LIMIT 1) AS fee_order
  FROM product.customer_skus c
  JOIN design.design_snapshot s ON s.id = c.design_snapshot_id
  JOIN product.print_methods m ON m.code = s.print_method_code;

INSERT INTO ordering.plate_set (id, method_code, plate_reuse, plate_count, cost, cause, company_borne, fee_order_id,
                                origin_snapshot_id, status, holder_producer_id, made_on, note, entered_by, entered_at,
                                created_by)
SELECT b.set_id, b.method_code, b.plate_reuse, b.plate_count,
       CASE WHEN b.plate_reuse = 'PER_RUN' THEN GREATEST(coalesce(round(b.quoted_fee), 0), 1)
            ELSE coalesce(round(b.quoted_fee), 0) END,
       'BACKFILL', FALSE,
       CASE WHEN b.plate_reuse = 'REUSABLE' AND b.first_producer IS NULL THEN b.fee_order END,
       b.design_snapshot_id,
       CASE WHEN b.plate_reuse = 'PER_RUN' OR b.first_producer IS NOT NULL THEN 'IN_USE' ELSE 'NOT_MADE' END,
       CASE WHEN b.plate_reuse = 'REUSABLE' THEN b.first_producer END,
       CASE WHEN b.plate_reuse = 'REUSABLE' THEN b.first_made_on END,
       CASE WHEN b.plate_reuse = 'PER_RUN' AND coalesce(round(b.quoted_fee), 0) < 1
            THEN 'Backfilled with no plate fee on record: enter the cost per run' END,
       NULL, NOW(), 'flyway'
  FROM plate_backfill b;

INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku)
SELECT b.set_id, b.customer_sku_id, b.sku FROM plate_backfill b;

INSERT INTO ordering.plate_set_change (id, plate_set_id, action, cost_after, holder_after, note, changed_at)
SELECT md5('plate-set-created:' || b.sku)::uuid, s.id, 'CREATED', s.cost, s.holder_producer_id,
       'Backfilled from the SKU''s approved design (V20270420000800)', NOW()
  FROM plate_backfill b JOIN ordering.plate_set s ON s.id = b.set_id;

UPDATE ordering.plate_set s
   SET status = 'RETIRED', retired_kind = 'SKU_RETIRED', retired_at = NOW(), last_modified_by = 'flyway'
  FROM plate_backfill b
 WHERE b.set_id = s.id AND b.sku_status = 'OBSOLETE';

INSERT INTO ordering.plate_set_change (id, plate_set_id, action, changed_at)
SELECT md5('plate-set-retired:' || b.sku)::uuid, b.set_id, 'RETIRED', NOW()
  FROM plate_backfill b WHERE b.sku_status = 'OBSOLETE';

UPDATE ordering.production_order_line l
   SET plate_set_id = md5('plate-set:' || l.sku)::uuid
 WHERE l.plate_set_id IS NULL;

DO $$
DECLARE
    stray RECORD;
BEGIN
    SELECT l.id, l.sku INTO stray FROM ordering.production_order_line l
     WHERE NOT EXISTS (SELECT 1 FROM ordering.plate_set s WHERE s.id = l.plate_set_id) LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'production order line % prints SKU %, which is no customer SKU: no plate set for it',
            stray.id, stray.sku;
    END IF;
END $$;

-- The updates above queued the existing deferred checks of the lines; they run now, before the table is altered.
SET CONSTRAINTS ALL IMMEDIATE;
SET CONSTRAINTS ALL DEFERRED;

ALTER TABLE ordering.production_order_line
    ALTER COLUMN plate_set_id SET NOT NULL,
    ADD CONSTRAINT fk_production_order_line_plate_set FOREIGN KEY (plate_set_id) REFERENCES ordering.plate_set (id)
        ON DELETE RESTRICT;
CREATE INDEX ix_production_order_line_plate_set ON ordering.production_order_line (plate_set_id);

COMMENT ON COLUMN ordering.production_order_line.plate_set_id IS 'KE-HOACH 3.11: the plate set the line prints with, chosen when the line is drawn up (the set kept by the order''s producer first); changed only until the order goes into production.';

-- 7. The rules, now that every row keeps them ----------------------------------------------------------------------------

-- 7a. What a set is born as.
CREATE FUNCTION ordering.check_plate_set_insert() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF NOT (NEW.status = 'NOT_MADE'
            OR (NEW.status = 'IN_USE' AND (NEW.plate_reuse = 'PER_RUN' OR NEW.cause = 'BACKFILL'))) THEN
        RAISE EXCEPTION 'plate set %: a set is born NOT_MADE (IN_USE only made for every run, or backfilled), not %',
            NEW.id, NEW.status USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_insert';
    END IF;
    IF NEW.fee_order_id IS NOT NULL AND NEW.cause <> 'BACKFILL' THEN
        RAISE EXCEPTION 'plate set %: no order carries the fee of a set not made yet', NEW.id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_insert';
    END IF;
    IF NEW.extended_until IS NOT NULL OR NEW.extended_units IS NOT NULL THEN
        RAISE EXCEPTION 'plate set %: a new set is extended by nobody', NEW.id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_insert';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_plate_set_insert BEFORE INSERT ON ordering.plate_set
    FOR EACH ROW EXECUTE FUNCTION ordering.check_plate_set_insert();

-- 7b. How a set moves.
CREATE FUNCTION ordering.check_plate_set_transition() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    order_status VARCHAR(32);
BEGIN
    IF NEW.status IS DISTINCT FROM OLD.status
       AND NOT ((OLD.status = 'NOT_MADE' AND NEW.status IN ('IN_USE', 'RETIRED'))
                OR (OLD.status = 'IN_USE' AND NEW.status = 'RETIRED')) THEN
        RAISE EXCEPTION 'plate set %: % -> % is not a move of a plate set', NEW.id, OLD.status, NEW.status
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_transition';
    END IF;
    IF NEW.method_code IS DISTINCT FROM OLD.method_code OR NEW.plate_reuse IS DISTINCT FROM OLD.plate_reuse
       OR NEW.plate_count IS DISTINCT FROM OLD.plate_count OR NEW.cause IS DISTINCT FROM OLD.cause
       OR NEW.company_borne IS DISTINCT FROM OLD.company_borne
       OR NEW.origin_snapshot_id IS DISTINCT FROM OLD.origin_snapshot_id
       OR NEW.based_on_set_id IS DISTINCT FROM OLD.based_on_set_id
       OR NEW.entered_by IS DISTINCT FROM OLD.entered_by OR NEW.entered_at IS DISTINCT FROM OLD.entered_at
       OR (OLD.made_on IS NOT NULL AND NEW.made_on IS DISTINCT FROM OLD.made_on)
       OR (OLD.status = 'RETIRED' AND (NEW.retired_kind IS DISTINCT FROM OLD.retired_kind
           OR NEW.retired_reason IS DISTINCT FROM OLD.retired_reason OR NEW.retired_by IS DISTINCT FROM OLD.retired_by
           OR NEW.retired_at IS DISTINCT FROM OLD.retired_at)) THEN
        RAISE EXCEPTION 'plate set %: what a set is, and when it was made or retired, never changes', NEW.id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_transition';
    END IF;
    IF NEW.cost IS DISTINCT FROM OLD.cost
       AND (OLD.status = 'RETIRED' OR NOT (OLD.status = 'NOT_MADE' OR OLD.plate_reuse = 'PER_RUN')) THEN
        RAISE EXCEPTION 'plate set %: the cost is corrected only while NOT_MADE or made for every run', NEW.id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_transition';
    END IF;
    IF NEW.holder_producer_id IS DISTINCT FROM OLD.holder_producer_id
       AND NOT (OLD.status = 'IN_USE' AND NEW.status = 'IN_USE')
       AND NOT (OLD.status = 'NOT_MADE' AND NEW.status = 'IN_USE') THEN
        RAISE EXCEPTION 'plate set %: the keeper changes when the set is made or transferred while in use', NEW.id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_transition';
    END IF;
    IF (NEW.extended_until IS DISTINCT FROM OLD.extended_until OR NEW.extended_units IS DISTINCT FROM OLD.extended_units)
       AND NOT (OLD.status = 'IN_USE' AND NEW.status = 'IN_USE' AND OLD.plate_reuse = 'REUSABLE') THEN
        RAISE EXCEPTION 'plate set %: only a kept set in use is extended', NEW.id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_transition';
    END IF;
    IF NEW.fee_order_id IS DISTINCT FROM OLD.fee_order_id THEN
        IF OLD.fee_order_id IS NOT NULL AND NEW.fee_order_id IS NOT NULL THEN
            RAISE EXCEPTION 'plate set %: its fee order is never moved to another order', NEW.id
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_fee_order';
        END IF;
        IF NEW.fee_order_id IS NULL THEN
            SELECT o.status INTO order_status FROM ordering.customer_order o WHERE o.id = OLD.fee_order_id;
            IF order_status IS DISTINCT FROM 'CANCELLED' OR NEW.status <> 'NOT_MADE' THEN
                RAISE EXCEPTION 'plate set %: its fee order is released only when that order is cancelled before '
                    'the set was made', NEW.id USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_fee_order';
            END IF;
        END IF;
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_plate_set_transition BEFORE UPDATE ON ordering.plate_set
    FOR EACH ROW EXECUTE FUNCTION ordering.check_plate_set_transition();

-- 7c. Every change comes with its history row, in the same transaction.
CREATE FUNCTION ordering.note_plate_set_change() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    PERFORM set_config('stockflow.plate_set_changes',
        coalesce(nullif(current_setting('stockflow.plate_set_changes', true), ''), '') || ','
            || NEW.plate_set_id::text || ':' || NEW.action, true);
    RETURN NULL;
END
$$;

CREATE TRIGGER tg_plate_set_change_noted AFTER INSERT ON ordering.plate_set_change
    FOR EACH ROW EXECUTE FUNCTION ordering.note_plate_set_change();

CREATE FUNCTION ordering.check_plate_set_change_recorded() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    noted TEXT := coalesce(current_setting('stockflow.plate_set_changes', true), '') || ',';
    wanted TEXT[] := ARRAY[]::TEXT[];
    action TEXT;
BEGIN
    IF OLD.status = 'NOT_MADE' AND NEW.status = 'IN_USE' THEN
        wanted := wanted || 'MADE'::TEXT;
    END IF;
    IF NEW.status = 'RETIRED' AND OLD.status <> 'RETIRED' THEN
        wanted := wanted || 'RETIRED'::TEXT;
    END IF;
    IF OLD.status = 'IN_USE' AND NEW.holder_producer_id IS DISTINCT FROM OLD.holder_producer_id THEN
        wanted := wanted || 'TRANSFERRED'::TEXT;
    END IF;
    IF NEW.cost IS DISTINCT FROM OLD.cost THEN
        wanted := wanted || 'COST_CORRECTED'::TEXT;
    END IF;
    IF NEW.extended_until IS DISTINCT FROM OLD.extended_until OR NEW.extended_units IS DISTINCT FROM OLD.extended_units THEN
        wanted := wanted || 'EXTENDED'::TEXT;
    END IF;
    IF OLD.fee_order_id IS NULL AND NEW.fee_order_id IS NOT NULL THEN
        wanted := wanted || 'FEE_RECORDED'::TEXT;
    END IF;
    IF OLD.fee_order_id IS NOT NULL AND NEW.fee_order_id IS NULL THEN
        wanted := wanted || 'FEE_RELEASED'::TEXT;
    END IF;
    FOREACH action IN ARRAY wanted LOOP
        IF position(',' || NEW.id::text || ':' || action || ',' IN noted) = 0 THEN
            RAISE EXCEPTION 'plate set %: % without its history row in the same transaction', NEW.id, action
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_change_recorded';
        END IF;
    END LOOP;
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER tg_plate_set_change_recorded AFTER UPDATE ON ordering.plate_set
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ordering.check_plate_set_change_recorded();

CREATE TRIGGER tg_plate_set_change_append_only BEFORE DELETE OR UPDATE ON ordering.plate_set_change
    FOR EACH ROW EXECUTE FUNCTION platform.append_only();

-- 7d. A SKU of a set is a customer SKU, named consistently, of the set's customer; a set's SKUs stay with it.
CREATE FUNCTION ordering.check_plate_set_sku() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    customer UUID;
BEGIN
    SELECT c.customer_id INTO customer FROM product.customer_skus c WHERE c.id = NEW.customer_sku_id AND c.sku = NEW.sku;
    IF customer IS NULL THEN
        RAISE EXCEPTION 'plate set %: SKU % is not the code of customer SKU %', NEW.plate_set_id, NEW.sku,
            NEW.customer_sku_id USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_sku';
    END IF;
    IF EXISTS (SELECT 1 FROM ordering.plate_set_sku p JOIN product.customer_skus c ON c.id = p.customer_sku_id
                WHERE p.plate_set_id = NEW.plate_set_id AND c.customer_id <> customer) THEN
        RAISE EXCEPTION 'plate set %: its SKUs are one customer''s', NEW.plate_set_id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_sku';
    END IF;
    IF EXISTS (SELECT 1 FROM ordering.plate_set s WHERE s.id = NEW.plate_set_id AND s.status = 'RETIRED') THEN
        RAISE EXCEPTION 'plate set %: a retired set takes no SKU', NEW.plate_set_id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_sku';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_plate_set_sku BEFORE INSERT ON ordering.plate_set_sku
    FOR EACH ROW EXECUTE FUNCTION ordering.check_plate_set_sku();
CREATE TRIGGER tg_plate_set_sku_append_only BEFORE DELETE OR UPDATE ON ordering.plate_set_sku
    FOR EACH ROW EXECUTE FUNCTION platform.append_only('ordering.plate_set', 'plate_set_id');

-- 7e. Per SKU: one live set per keeper, one NOT_MADE, one live PER_RUN. Checked at commit under plate-set:<sku>, the
-- advisory lock every Java writer takes before the set's row.
CREATE FUNCTION ordering.check_plate_set_sku_live(sku_code VARCHAR) RETURNS void
    LANGUAGE plpgsql
    AS $$
DECLARE
    keeper UUID;
BEGIN
    PERFORM pg_advisory_xact_lock(hashtextextended('plate-set:' || sku_code, 0));
    SELECT s.holder_producer_id INTO keeper
      FROM ordering.plate_set_sku p JOIN ordering.plate_set s ON s.id = p.plate_set_id
     WHERE p.sku = sku_code AND s.status <> 'RETIRED' AND s.holder_producer_id IS NOT NULL
     GROUP BY s.holder_producer_id HAVING count(*) > 1 LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'SKU %: two live plate sets kept by producer %', sku_code, keeper
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_sku_unique_live';
    END IF;
    IF (SELECT count(*) FROM ordering.plate_set_sku p JOIN ordering.plate_set s ON s.id = p.plate_set_id
         WHERE p.sku = sku_code AND s.status = 'NOT_MADE') > 1 THEN
        RAISE EXCEPTION 'SKU %: two plate sets not made yet', sku_code
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_sku_unique_live';
    END IF;
    IF (SELECT count(*) FROM ordering.plate_set_sku p JOIN ordering.plate_set s ON s.id = p.plate_set_id
         WHERE p.sku = sku_code AND s.status <> 'RETIRED' AND s.plate_reuse = 'PER_RUN') > 1 THEN
        RAISE EXCEPTION 'SKU %: two live plate sets made for every run', sku_code
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_sku_unique_live';
    END IF;
END
$$;

CREATE FUNCTION ordering.check_plate_set_sku_unique_live() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    code VARCHAR(64);
BEGIN
    IF TG_TABLE_NAME = 'plate_set_sku' THEN
        PERFORM ordering.check_plate_set_sku_live(NEW.sku);
    ELSE
        FOR code IN SELECT p.sku FROM ordering.plate_set_sku p WHERE p.plate_set_id = NEW.id ORDER BY p.sku LOOP
            PERFORM ordering.check_plate_set_sku_live(code);
        END LOOP;
    END IF;
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER tg_plate_set_sku_unique_live AFTER INSERT ON ordering.plate_set_sku
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ordering.check_plate_set_sku_unique_live();
CREATE CONSTRAINT TRIGGER tg_plate_set_unique_live AFTER UPDATE OF status, holder_producer_id ON ordering.plate_set
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ordering.check_plate_set_sku_unique_live();

-- 7f. A set is born with a SKU.
CREATE FUNCTION ordering.check_plate_set_has_sku() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM ordering.plate_set s WHERE s.id = NEW.id)
       AND NOT EXISTS (SELECT 1 FROM ordering.plate_set_sku p WHERE p.plate_set_id = NEW.id) THEN
        RAISE EXCEPTION 'plate set %: a set is born with the SKU it prints', NEW.id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_has_sku';
    END IF;
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER tg_plate_set_has_sku AFTER INSERT ON ordering.plate_set
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ordering.check_plate_set_has_sku();

-- 7g. A production order line prints with a live set of its SKU, chosen until its order goes into production.
CREATE FUNCTION ordering.check_production_order_line_plate_set() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    started TIMESTAMPTZ;
    po_status VARCHAR(24);
BEGIN
    IF TG_OP = 'UPDATE' AND NEW.plate_set_id IS NOT DISTINCT FROM OLD.plate_set_id THEN
        RETURN NEW;
    END IF;
    IF TG_OP = 'UPDATE' THEN
        SELECT p.production_started_at, p.status INTO started, po_status
          FROM ordering.production_order p WHERE p.id = NEW.production_order_id;
        IF started IS NOT NULL OR po_status IN ('CANCELLED', 'CLOSED') THEN
            RAISE EXCEPTION 'production order line %: the plate set is chosen until the order goes into production',
                NEW.id USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_production_order_line_plate_set';
        END IF;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM ordering.plate_set_sku p JOIN ordering.plate_set s ON s.id = p.plate_set_id
                    WHERE p.plate_set_id = NEW.plate_set_id AND p.sku = NEW.sku AND s.status <> 'RETIRED') THEN
        RAISE EXCEPTION 'production order line %: plate set % is not a live set of SKU %', NEW.id, NEW.plate_set_id,
            NEW.sku USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_production_order_line_plate_set';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_production_order_line_plate_set BEFORE INSERT OR UPDATE OF plate_set_id, sku
    ON ordering.production_order_line
    FOR EACH ROW EXECUTE FUNCTION ordering.check_production_order_line_plate_set();

-- 7h. A production order goes into production with every line's set made (or made for every run).
CREATE FUNCTION ordering.check_production_order_plates_made() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    unmade RECORD;
BEGIN
    SELECT l.sku, s.id INTO unmade
      FROM ordering.production_order_line l JOIN ordering.plate_set s ON s.id = l.plate_set_id
     WHERE l.production_order_id = NEW.id AND s.status = 'NOT_MADE'
     LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'production order %: in production while plate set % of SKU % is not made', NEW.code,
            unmade.id, unmade.sku USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_production_order_plates_made';
    END IF;
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER tg_production_order_plates_made AFTER UPDATE OF production_started_at
    ON ordering.production_order DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
    WHEN (OLD.production_started_at IS NULL AND NEW.production_started_at IS NOT NULL)
    EXECUTE FUNCTION ordering.check_production_order_plates_made();

-- 8. A cost sheet copied from the parent SKU names the plate set the two share (SOAT-THIET-KE #6) ------------------------

ALTER TABLE ordering.sku_cost_sheet
    ADD COLUMN copied_for_plate_set_id UUID,
    ADD CONSTRAINT fk_sku_cost_sheet_copied_for_plate_set FOREIGN KEY (copied_for_plate_set_id)
        REFERENCES ordering.plate_set (id) ON DELETE RESTRICT,
    ADD CONSTRAINT ck_sku_cost_sheet_copied_for_plate_set
        CHECK ((copied_for_plate_set_id IS NOT NULL) = (origin = 'COPIED_FROM_PARENT'));

COMMENT ON COLUMN ordering.sku_cost_sheet.copied_for_plate_set_id IS 'COPIED_FROM_PARENT only: the plate set the SKU shares with its parent SKU, the reason its parent''s cost is copied (a revision that reuses the plates). Set at the insert, never changed.';

DROP TRIGGER tg_sku_cost_sheet_immutable ON ordering.sku_cost_sheet;
CREATE TRIGGER tg_sku_cost_sheet_immutable BEFORE UPDATE ON ordering.sku_cost_sheet
    FOR EACH ROW EXECUTE FUNCTION platform.forbid_update_of('customer_sku_id', 'sku', 'customer_id', 'valid_from',
        'valid_until', 'entered_by', 'entered_at', 'origin', 'source_sheet_id', 'superseded_at', 'superseded_by_id',
        'copied_for_plate_set_id');

CREATE OR REPLACE FUNCTION ordering.check_sku_cost_sheet_origin() RETURNS trigger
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
    -- The reason a copy is allowed: the revision reuses its parent's plates, so the two SKUs print with one set.
    IF (SELECT count(DISTINCT p.customer_sku_id) FROM ordering.plate_set_sku p
         WHERE p.plate_set_id = NEW.copied_for_plate_set_id
           AND p.customer_sku_id IN (NEW.customer_sku_id, parent_sku_id)) <> 2 THEN
        RAISE EXCEPTION 'cost sheet %: a copy is for a plate set the SKU shares with its parent, and % is not',
            NEW.id, NEW.copied_for_plate_set_id USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_sku_cost_sheet_origin';
    END IF;
    RETURN NULL;
END
$$;
