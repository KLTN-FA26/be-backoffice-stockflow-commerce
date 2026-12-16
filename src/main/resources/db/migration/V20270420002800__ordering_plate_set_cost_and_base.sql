-- =============================================================================
-- ordering: two facts of a plate set the reviews found folded into one (SOAT-CODE-8 #3, SOAT-CODE-9 #2-#5; coordinator
-- choices C1, C3 of QUYET-DINH-16-12). Module: order. Each rule is stated in Java too (CLAUDE.md §7): PlateSet,
-- PlateSetService, PlateFeeRule.
--
-- 1. A cost nobody entered is no cost. The backfill of V20270420000800 wrote 0 for a kept set and 1 dong for a PER_RUN
--    set when no plate fee had ever been quoted; read as a real cost, the plate fee rule required a fee of 0 or 1 dong
--    and the making was never charged. Now plate_set.cost is NULL until the Production Coordinator enters it - only a
--    backfilled set may have none (ck_plate_set_cost) - and a quote whose plate fee needs that cost is not sent
--    (PlateFeeRule.Reason.PLATE_COST_MISSING). The placeholders become NULL here, each with its COST_CORRECTED history
--    row. A first cost may be entered on a backfilled set whatever its state, short of retired (tg_plate_set_transition).
--
-- 2. "The base a PARTIAL set completes" and "the set a remake replaces" are two columns:
--      based_on_set_id  the set a remake replaces (REMAKE_*), and only that; never changes.
--      base_set_id      the set whose other plates this one prints with: a PARTIAL set's base, kept by every set made
--                       from it - its remake, new plates at another producer (SOAT-CODE-9 #2) - so a set made from a
--                       PARTIAL set stays partial on the same base; only the full set ("làm đủ bộ") has none. Changes
--                       only when that base is made again (adoption, owner decision D3).
--    Rows: a PARTIAL set's based_on_set_id moves to base_set_id. No set made from a PARTIAL set exists in a database
--    built from the demo seed; one made by the code before this change kept no base and is left as it is.
--
-- 3. ordering.plate_set_printing(set): the set and the chain of bases it prints with (a PARTIAL set may rest on a
--    PARTIAL set). Every rule below that asks "does this line print with plates that exist" walks it.
--
-- 4. Who pays for a making is a stored fact of the set, plate_set.fee_state (QUYET-DINH-16-12 C5; SOAT-CODE-12 F1, F5,
--    F6), no longer inferred from a FEE_RELEASED history row an after-commit listener wrote:
--      NONE     nothing to charge: plates made for every run (charged per run), or a set made before the rule.
--      OWED     the customer's, and no live order carries it - made yet or not; the next quote charges it.
--      CARRIED  an order carries it (fee_order_id).
--      BORNE    the company bears it (company_borne).
--    Moves only OWED -> CARRIED (the conversion of the quote charging it, FEE_RECORDED) and CARRIED -> OWED (its order
--    cancelled before the set was made, FEE_RELEASED), under the plate locks. Rows: the company's BORNE, a set with a
--    fee order CARRIED, plates made for every run NONE, a backfilled set in use NONE (made before the rule), every
--    other set OWED - one not made that no order carries, and one made while no order carried it (given back, or made
--    by an order signed before it was decided: SOAT-CODE-12 F1).
--
-- The rules, functions replaced (the last body of each, from V20270420000800 / 1500 / 2600, changed only where said):
--   ck_plate_set_cost                    cost above 0, or NULL for a backfilled set.
--   ck_plate_set_based_on                a remake, and only a remake, names the set it replaces.
--   ck_plate_set_base                    a PARTIAL set names its base; a remake may; nothing else.
--   ck_plate_set_fee_state (new)         CARRIED exactly with a fee order, BORNE exactly when the company's, NONE
--                                        never on a kept set not made, plates made for every run NONE or BORNE.
--   tg_plate_set_fee_state_born (new)    a set written with no fee state is born with the one its facts give.
--   tg_plate_set_transition              based_on_set_id never changes; base_set_id only from one base to another;
--                                        a backfilled set's first cost may be entered while it is not retired; the
--                                        fee state moves only OWED <-> CARRIED.
--   tg_plate_set_base_adopted            on base_set_id: a live set built on a base moves only from a RETIRED base to
--                                        that base's remake, sharing no SKU with it.
--   tg_plate_set_change_recorded         BASE_ADOPTED when base_set_id changes.
--   tg_plate_set_partial_follows_remake  no live set rests on a base that was made again.
--   tg_plate_set_remake_keeps_base (new) a remake of a set built on a base keeps that base, or the base in force
--                                        - the end of its remake chain (SOAT-CODE-12 F7) - except the full set
--                                        (named to fire after tg_plate_set_remake_base, which says first why a
--                                        remake may not build on a set at all); a full set replaces a PARTIAL set
--                                        retired REPLACED by it, or one retired for its own plates (F7).
--   tg_plate_set_remake_base             the full set: its PARTIAL set's base retired (as before) or expired (still
--                                        IN_USE: the expiry itself is Java's, as for sending) - then REMAKE_WORN only,
--                                        the end of storage being the customer's (SOAT-CODE-9 #5).
--   tg_plate_set_sku_not_on_base         a SKU is never on a set and on its base.
--   production_order_retired_plates      a line printing with a set, or any base of its chain, RETIRED.
--   tg_production_order_plates_made      a start with any base of a line's chain not made.
--   plate_set_still_needed               also true while a live set built on it is still needed (SOAT-CODE-9 #4).
-- =============================================================================

-- 0. The rows change with the rules off; the history rows they need are written beside them. ---------------------------

ALTER TABLE ordering.plate_set DISABLE TRIGGER USER;

-- 1. No cost entered -----------------------------------------------------------------------------------------------------

ALTER TABLE ordering.plate_set ALTER COLUMN cost DROP NOT NULL;
ALTER TABLE ordering.plate_set DROP CONSTRAINT ck_plate_set_cost;

INSERT INTO ordering.plate_set_change (id, plate_set_id, action, cost_before, cost_after, note, changed_at)
SELECT md5('plate-set-no-cost:' || s.id)::uuid, s.id, 'COST_CORRECTED', s.cost, NULL,
       'No cost was ever entered: the backfill''s placeholder cleared (V20270420002800)', NOW()
  FROM ordering.plate_set s
 WHERE s.cause = 'BACKFILL'
   AND ((s.plate_reuse = 'REUSABLE' AND s.cost = 0)
        OR (s.plate_reuse = 'PER_RUN' AND s.cost = 1
            AND s.note = 'Backfilled with no plate fee on record: enter the cost per run'));

UPDATE ordering.plate_set s SET cost = NULL, last_modified_by = 'flyway'
 WHERE s.cause = 'BACKFILL'
   AND ((s.plate_reuse = 'REUSABLE' AND s.cost = 0)
        OR (s.plate_reuse = 'PER_RUN' AND s.cost = 1
            AND s.note = 'Backfilled with no plate fee on record: enter the cost per run'));

ALTER TABLE ordering.plate_set ADD CONSTRAINT ck_plate_set_cost
    CHECK ((cost IS NULL OR cost > 0) AND (cost IS NOT NULL OR cause = 'BACKFILL'));

COMMENT ON COLUMN ordering.plate_set.cost IS 'Whole dong, above 0: what making the set cost, or what every run''s plates cost for a PER_RUN set. The Production Coordinator''s figure; corrected only while NOT_MADE or PER_RUN. NULL only for a backfilled set nobody entered a cost for: "no cost", never 0 (SOAT-CODE-8 #3) - a quote needing it is not sent.';

-- 2. The base and the set replaced, apart --------------------------------------------------------------------------------

ALTER TABLE ordering.plate_set ADD COLUMN base_set_id UUID;
ALTER TABLE ordering.plate_set DROP CONSTRAINT ck_plate_set_based_on;

UPDATE ordering.plate_set SET base_set_id = based_on_set_id, based_on_set_id = NULL, last_modified_by = 'flyway'
 WHERE cause = 'PARTIAL';

ALTER TABLE ordering.plate_set
    ADD CONSTRAINT ck_plate_set_based_on CHECK ((based_on_set_id IS NOT NULL) = (cause LIKE 'REMAKE\_%')
        AND (based_on_set_id IS NULL OR based_on_set_id <> id)),
    ADD CONSTRAINT ck_plate_set_base CHECK ((cause <> 'PARTIAL' OR base_set_id IS NOT NULL)
        AND (base_set_id IS NULL OR cause = 'PARTIAL' OR cause LIKE 'REMAKE\_%')
        AND (base_set_id IS NULL OR base_set_id <> id)),
    ADD CONSTRAINT fk_plate_set_base FOREIGN KEY (base_set_id) REFERENCES ordering.plate_set (id) ON DELETE RESTRICT;
CREATE INDEX ix_plate_set_base ON ordering.plate_set (base_set_id) WHERE base_set_id IS NOT NULL;

COMMENT ON COLUMN ordering.plate_set.based_on_set_id IS 'A remake only: the set it makes again (SOAT-CODE-9 #2). Never changes.';
-- 2b. Who pays for a making (C5) ------------------------------------------------------------------------------------------

ALTER TABLE ordering.plate_set ADD COLUMN fee_state VARCHAR(16);

UPDATE ordering.plate_set s
   SET fee_state = CASE WHEN s.company_borne THEN 'BORNE'
                        WHEN s.fee_order_id IS NOT NULL THEN 'CARRIED'
                        WHEN s.plate_reuse = 'PER_RUN' THEN 'NONE'
                        WHEN s.cause = 'BACKFILL' AND s.status <> 'NOT_MADE' THEN 'NONE'
                        ELSE 'OWED' END,
       last_modified_by = 'flyway';

ALTER TABLE ordering.plate_set
    ALTER COLUMN fee_state SET NOT NULL,
    ADD CONSTRAINT ck_plate_set_fee_state CHECK (fee_state IN ('NONE', 'OWED', 'CARRIED', 'BORNE')
        AND (fee_state = 'CARRIED') = (fee_order_id IS NOT NULL)
        AND (fee_state = 'BORNE') = company_borne
        AND (fee_state <> 'NONE' OR plate_reuse = 'PER_RUN' OR status <> 'NOT_MADE')
        AND (plate_reuse <> 'PER_RUN' OR fee_state IN ('NONE', 'BORNE')));

COMMENT ON COLUMN ordering.plate_set.fee_state IS 'QUYET-DINH-16-12 C5: who pays for this making. NONE nothing to charge (made for every run, or before the rule); OWED the customer''s and no live order carries it - the next quote charges it, the margin report counts it as the company''s until then; CARRIED an order carries it (fee_order_id); BORNE the company''s. Moves only OWED <-> CARRIED (tg_plate_set_transition), under the plate locks.';

COMMENT ON COLUMN ordering.plate_set.base_set_id IS 'The set whose other plates this one prints with: a PARTIAL set''s base (its parent SKU''s set), kept by every set made from it - a remake, new plates at another producer. NULL for a whole set, the full set included. Changes only to that base''s remake (owner decision D3, tg_plate_set_base_adopted).';

ALTER TABLE ordering.plate_set ENABLE TRIGGER USER;

-- 2c. A set written with no fee state is born with the one its facts give ---------------------------------------------

CREATE FUNCTION ordering.fill_plate_set_fee_state() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    -- PlateSet.born writes it; a row written by hand (a seed, a fixture) gets the same: the company's, carried, made
    -- for every run, or in use already (made before the rule) owe nothing to anybody else; a set not made is owed.
    NEW.fee_state := CASE WHEN NEW.company_borne THEN 'BORNE'
                          WHEN NEW.fee_order_id IS NOT NULL THEN 'CARRIED'
                          WHEN NEW.plate_reuse = 'PER_RUN' OR NEW.status <> 'NOT_MADE' THEN 'NONE'
                          ELSE 'OWED' END;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_plate_set_fee_state_born BEFORE INSERT ON ordering.plate_set
    FOR EACH ROW WHEN (NEW.fee_state IS NULL)
    EXECUTE FUNCTION ordering.fill_plate_set_fee_state();

-- 3. What a set prints with ----------------------------------------------------------------------------------------------

CREATE FUNCTION ordering.plate_set_printing(set_id UUID) RETURNS TABLE (id UUID, depth INTEGER)
    LANGUAGE sql STABLE
    AS $$
    WITH RECURSIVE chain AS (
        SELECT s.id, s.base_set_id, 0 AS depth FROM ordering.plate_set s WHERE s.id = set_id
        UNION ALL
        SELECT b.id, b.base_set_id, c.depth + 1
          FROM chain c JOIN ordering.plate_set b ON b.id = c.base_set_id
         WHERE c.depth < 20
    )
    SELECT chain.id, chain.depth FROM chain
$$;

COMMENT ON FUNCTION ordering.plate_set_printing(UUID) IS 'SOAT-CODE-9 #2: the set (depth 0) and the chain of bases it prints with the other plates of (base_set_id), nearest first.';

-- 4. How a set moves (V20270420002600's function: based_on_set_id never changes, base_set_id may, a first cost) ------------

CREATE OR REPLACE FUNCTION ordering.check_plate_set_transition() RETURNS trigger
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
       -- D3: a set built on a base adopts that base's remake (tg_plate_set_base_adopted says when); a whole set never
       -- gets a base, nor a set built on one loses it.
       OR (NEW.base_set_id IS DISTINCT FROM OLD.base_set_id AND (OLD.base_set_id IS NULL OR NEW.base_set_id IS NULL))
       OR NEW.entered_by IS DISTINCT FROM OLD.entered_by OR NEW.entered_at IS DISTINCT FROM OLD.entered_at
       OR (OLD.made_on IS NOT NULL AND NEW.made_on IS DISTINCT FROM OLD.made_on)
       OR (OLD.status = 'RETIRED' AND (NEW.retired_kind IS DISTINCT FROM OLD.retired_kind
           OR NEW.retired_reason IS DISTINCT FROM OLD.retired_reason OR NEW.retired_by IS DISTINCT FROM OLD.retired_by
           OR NEW.retired_at IS DISTINCT FROM OLD.retired_at)) THEN
        RAISE EXCEPTION 'plate set %: what a set is, and when it was made or retired, never changes', NEW.id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_transition';
    END IF;
    -- SOAT-CODE-8 #3: a backfilled set nobody entered a cost for gets its first one in any state but retired.
    IF NEW.cost IS DISTINCT FROM OLD.cost
       AND (OLD.status = 'RETIRED' OR NEW.cost IS NULL
            OR NOT (OLD.status = 'NOT_MADE' OR OLD.plate_reuse = 'PER_RUN' OR OLD.cost IS NULL)) THEN
        RAISE EXCEPTION 'plate set %: the cost is corrected only while NOT_MADE or made for every run, or entered for '
            'the first time', NEW.id USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_transition';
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
    -- C5: who pays for a making moves only with its carrier - OWED -> CARRIED when the order charging it is made,
    -- CARRIED -> OWED when that order is cancelled before the set is made (the rules on fee_order_id below say when).
    IF NEW.fee_state IS DISTINCT FROM OLD.fee_state
       AND (OLD.fee_state, NEW.fee_state) NOT IN (('OWED', 'CARRIED'), ('CARRIED', 'OWED')) THEN
        RAISE EXCEPTION 'plate set %: its fee moves only between owed and carried, not % -> %', NEW.id, OLD.fee_state,
            NEW.fee_state USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_fee_state';
    END IF;
    IF NEW.fee_order_id IS DISTINCT FROM OLD.fee_order_id THEN
        IF OLD.fee_order_id IS NOT NULL AND NEW.fee_order_id IS NOT NULL THEN
            RAISE EXCEPTION 'plate set %: its fee order is never moved to another order', NEW.id
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_fee_order';
        END IF;
        -- SOAT-CODE-8 #5: a retired set is never made (again): its remake carries the fee.
        IF NEW.fee_order_id IS NOT NULL AND (OLD.status = 'RETIRED' OR NEW.status = 'RETIRED') THEN
            RAISE EXCEPTION 'plate set %: a retired set carries no new plate fee', NEW.id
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

-- 5. When a set built on a base changes base ---------------------------------------------------------------------------

DROP TRIGGER tg_plate_set_base_adopted ON ordering.plate_set;

CREATE OR REPLACE FUNCTION ordering.check_plate_set_base_adopted() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    old_base ordering.plate_set;
    new_base ordering.plate_set;
BEGIN
    SELECT * INTO old_base FROM ordering.plate_set WHERE id = OLD.base_set_id;
    SELECT * INTO new_base FROM ordering.plate_set WHERE id = NEW.base_set_id;
    IF OLD.status = 'RETIRED' OR NEW.status = 'RETIRED' THEN
        RAISE EXCEPTION 'plate set %: a retired set keeps the base it printed with', NEW.id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_base_adopted';
    END IF;
    IF old_base.status IS DISTINCT FROM 'RETIRED' THEN
        RAISE EXCEPTION 'plate set %: its base % is not retired, so it is not replaced', NEW.id, OLD.base_set_id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_base_adopted';
    END IF;
    IF new_base.id IS NULL OR new_base.based_on_set_id IS DISTINCT FROM OLD.base_set_id
       OR new_base.cause NOT IN ('REMAKE_EXPIRED', 'REMAKE_WORN', 'REMAKE_WORKSHOP') THEN
        RAISE EXCEPTION 'plate set %: it adopts only the remake of its base %, not %', NEW.id, OLD.base_set_id,
            NEW.base_set_id USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_base_adopted';
    END IF;
    IF EXISTS (SELECT 1 FROM ordering.plate_set_sku p JOIN ordering.plate_set_sku b ON b.sku = p.sku
                WHERE p.plate_set_id = NEW.id AND b.plate_set_id = NEW.base_set_id) THEN
        RAISE EXCEPTION 'plate set %: a SKU of it is on the base % too', NEW.id, NEW.base_set_id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_base_adopted';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_plate_set_base_adopted BEFORE UPDATE OF base_set_id ON ordering.plate_set
    FOR EACH ROW WHEN (OLD.base_set_id IS NOT NULL AND NEW.base_set_id IS DISTINCT FROM OLD.base_set_id)
    EXECUTE FUNCTION ordering.check_plate_set_base_adopted();

-- 6. Every change with its history row (V20270420002600's function, BASE_ADOPTED read from base_set_id) ------------------

CREATE OR REPLACE FUNCTION ordering.check_plate_set_change_recorded() RETURNS trigger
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
    IF NEW.base_set_id IS DISTINCT FROM OLD.base_set_id THEN
        wanted := wanted || 'BASE_ADOPTED'::TEXT;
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

-- 7. No live set rests on a base that was made again (checked at commit) -------------------------------------------------

DROP TRIGGER tg_plate_set_partial_follows_remake ON ordering.plate_set;

CREATE OR REPLACE FUNCTION ordering.check_plate_set_partial_follows_remake() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    left_behind UUID;
    now_row ordering.plate_set;
BEGIN
    -- Deferred: the row as it stands at the commit, not as the event left it (a chain is adopted link by link).
    SELECT * INTO now_row FROM ordering.plate_set WHERE id = NEW.id;
    IF NEW.cause IN ('REMAKE_EXPIRED', 'REMAKE_WORN', 'REMAKE_WORKSHOP') THEN
        SELECT p.id INTO left_behind FROM ordering.plate_set p
         WHERE p.base_set_id = NEW.based_on_set_id AND p.status <> 'RETIRED'
         ORDER BY p.id LIMIT 1;
        IF FOUND THEN
            RAISE EXCEPTION 'plate set %: set % still rests on %, which % makes again', NEW.id, left_behind,
                NEW.based_on_set_id, NEW.id
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_partial_follows_remake';
        END IF;
    END IF;
    IF now_row.base_set_id IS NOT NULL AND now_row.status <> 'RETIRED' THEN
        SELECT r.id INTO left_behind FROM ordering.plate_set r
         WHERE r.based_on_set_id = now_row.base_set_id
           AND r.cause IN ('REMAKE_EXPIRED', 'REMAKE_WORN', 'REMAKE_WORKSHOP')
         LIMIT 1;
        IF FOUND THEN
            RAISE EXCEPTION 'plate set %: it rests on %, which % made again', NEW.id, now_row.base_set_id, left_behind
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_partial_follows_remake';
        END IF;
    END IF;
    RETURN NULL;
END
$$;

-- SOAT-LUONG-B B-2: Hibernate lists every updatable column in its UPDATE, so "UPDATE OF base_set_id" alone would run
-- the check on every save of the set (a fee, MADE, a retirement); it runs when the base really changes, and at birth.
CREATE CONSTRAINT TRIGGER tg_plate_set_partial_follows_remake AFTER INSERT
    ON ordering.plate_set DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
    WHEN (NEW.base_set_id IS NOT NULL OR NEW.cause IN ('REMAKE_EXPIRED', 'REMAKE_WORN', 'REMAKE_WORKSHOP'))
    EXECUTE FUNCTION ordering.check_plate_set_partial_follows_remake();
CREATE CONSTRAINT TRIGGER tg_plate_set_partial_follows_remake_moved AFTER UPDATE OF base_set_id
    ON ordering.plate_set DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
    WHEN (NEW.base_set_id IS DISTINCT FROM OLD.base_set_id)
    EXECUTE FUNCTION ordering.check_plate_set_partial_follows_remake();

-- 8. A remake of a set built on a base keeps that base, except the full set ------------------------------------------------

CREATE FUNCTION ordering.check_plate_set_base_kept() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    replaced ordering.plate_set;
    full_set BOOLEAN;
    in_force UUID;
    next_remake UUID;
    depth INTEGER := 0;
BEGIN
    SELECT * INTO replaced FROM ordering.plate_set WHERE id = NEW.based_on_set_id;
    -- The full set ("làm đủ bộ", D3): REMAKE_WORN / REMAKE_WORKSHOP of a set built on a base, retired REPLACED by it;
    -- or, SOAT-CODE-12 F7, of one retired for its own plates (worn, damaged, another reason) - it prints on no base.
    full_set := NEW.cause IN ('REMAKE_WORN', 'REMAKE_WORKSHOP') AND replaced.base_set_id IS NOT NULL
        AND (replaced.retired_kind = 'REPLACED'
             OR (replaced.retired_kind IN ('WORN', 'DAMAGED_OR_LOST_BY_WORKSHOP', 'OTHER') AND NEW.base_set_id IS NULL));
    IF full_set AND NEW.base_set_id IS NOT NULL THEN
        RAISE EXCEPTION 'plate set %: a full set prints with plates of its own, on no base', NEW.id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_remake_keeps_base';
    END IF;
    -- SOAT-CODE-12 F7: the base in force - the replaced set's base, or the end of that base's remake chain when it was
    -- made again after the replaced set was retired (a retired set adopts nothing).
    in_force := replaced.base_set_id;
    LOOP
        EXIT WHEN in_force IS NULL OR depth >= 20;
        SELECT r.id INTO next_remake FROM ordering.plate_set r
         WHERE r.based_on_set_id = in_force AND r.cause IN ('REMAKE_EXPIRED', 'REMAKE_WORN', 'REMAKE_WORKSHOP');
        EXIT WHEN NOT FOUND;
        in_force := next_remake;
        depth := depth + 1;
    END LOOP;
    IF NOT full_set AND NEW.base_set_id IS DISTINCT FROM replaced.base_set_id
       AND NEW.base_set_id IS DISTINCT FROM in_force THEN
        RAISE EXCEPTION 'plate set %: made from set %, it prints on that set''s base %, or the base in force % (SOAT-CODE-9 #2, SOAT-CODE-12 F7)',
            NEW.id, replaced.id, coalesce(replaced.base_set_id::text, '(none)'), coalesce(in_force::text, '(none)')
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_remake_keeps_base';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_plate_set_remake_keeps_base BEFORE INSERT ON ordering.plate_set
    FOR EACH ROW WHEN (NEW.cause LIKE 'REMAKE\_%')
    EXECUTE FUNCTION ordering.check_plate_set_base_kept();

-- 9. A remake builds on a set in the state its cause names: the full set on an expired base too ----------------------------

CREATE OR REPLACE FUNCTION ordering.check_plate_set_remake_base() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    base ordering.plate_set;
    base_kind VARCHAR(32);
    beneath ordering.plate_set;
BEGIN
    SELECT * INTO base FROM ordering.plate_set s WHERE s.id = NEW.based_on_set_id;
    -- coalesce: a base not retired has no kind, and a NULL would make the whole test NULL, which IF reads as false.
    base_kind := coalesce(base.retired_kind, '');
    IF base.base_set_id IS NULL OR base_kind <> 'REPLACED' OR NEW.cause = 'REMAKE_EXPIRED' THEN
        IF (NEW.cause = 'REMAKE_EXPIRED' AND base_kind = 'REPLACED')
           OR (NEW.cause = 'REMAKE_WORN' AND base_kind IN ('WORN', 'OTHER'))
           OR (NEW.cause = 'REMAKE_WORKSHOP' AND base_kind IN ('DAMAGED_OR_LOST_BY_WORKSHOP', 'OTHER')) THEN
            RETURN NEW;
        END IF;
        RAISE EXCEPTION 'plate set %: a % remake builds on a set retired for that reason, not on one retired %',
            NEW.id, NEW.cause, coalesce(nullif(base_kind, ''), '(not retired)')
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_remake_base';
    END IF;
    -- D3 "làm đủ bộ": a full set replaces a set built on a base (retired REPLACED by it) whose base is retired for a
    -- reason that lets this cause pay, or still in use (expired - Java's to say, as at sending; the end of storage is
    -- the customer's: REMAKE_WORN only, SOAT-CODE-9 #5), and was not made again (else it would have been adopted).
    SELECT * INTO beneath FROM ordering.plate_set s WHERE s.id = base.base_set_id;
    IF ((beneath.status = 'RETIRED'
         AND ((NEW.cause = 'REMAKE_WORN' AND beneath.retired_kind IN ('WORN', 'OTHER', 'SKU_RETIRED'))
              OR (NEW.cause = 'REMAKE_WORKSHOP'
                  AND beneath.retired_kind IN ('DAMAGED_OR_LOST_BY_WORKSHOP', 'OTHER', 'SKU_RETIRED'))))
        OR (beneath.status = 'IN_USE' AND beneath.plate_reuse = 'REUSABLE' AND NEW.cause = 'REMAKE_WORN'))
       AND NOT EXISTS (SELECT 1 FROM ordering.plate_set r WHERE r.based_on_set_id = beneath.id
                          AND r.cause IN ('REMAKE_EXPIRED', 'REMAKE_WORN', 'REMAKE_WORKSHOP')) THEN
        RETURN NEW;
    END IF;
    RAISE EXCEPTION 'plate set %: a % full set replaces a set whose base is retired for that payer, or expired, and not '
        'made again - not one on base % (%)', NEW.id, NEW.cause, beneath.id,
        coalesce(beneath.retired_kind, beneath.status)
        USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_remake_base';
END
$$;

-- 10. A SKU is never on a set and on its base ------------------------------------------------------------------------------

CREATE OR REPLACE FUNCTION ordering.check_plate_set_sku_not_on_base() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM ordering.plate_set s JOIN ordering.plate_set_sku b ON b.plate_set_id = s.base_set_id
                WHERE s.id = NEW.plate_set_id AND b.sku = NEW.sku)
       OR EXISTS (SELECT 1 FROM ordering.plate_set p JOIN ordering.plate_set_sku q ON q.plate_set_id = p.id
                   WHERE p.base_set_id = NEW.plate_set_id AND q.sku = NEW.sku) THEN
        RAISE EXCEPTION 'plate set %: SKU % is on a set and on its base', NEW.plate_set_id, NEW.sku
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_sku_not_on_base';
    END IF;
    RETURN NEW;
END
$$;

-- 11. Sent and started only with every plate of the chain existing, and made ------------------------------------------------

CREATE OR REPLACE FUNCTION ordering.production_order_retired_plates(po_id UUID) RETURNS TEXT
    LANGUAGE sql STABLE
    AS $$
    SELECT 'plate set ' || s.id || ' of SKU ' || l.sku || ' is retired'
      FROM ordering.production_order_line l
      CROSS JOIN LATERAL ordering.plate_set_printing(l.plate_set_id) c
      JOIN ordering.plate_set s ON s.id = c.id
     WHERE l.production_order_id = po_id AND s.status = 'RETIRED'
     ORDER BY l.id, c.depth LIMIT 1
$$;

CREATE OR REPLACE FUNCTION ordering.check_production_order_plates_made() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    unmade  RECORD;
    retired TEXT;
BEGIN
    -- The line's set, or a base of its chain (D3: a remade base is made by the start that needs it).
    SELECT l.sku, s.id, c.depth INTO unmade
      FROM ordering.production_order_line l
      CROSS JOIN LATERAL ordering.plate_set_printing(l.plate_set_id) c
      JOIN ordering.plate_set s ON s.id = c.id
     WHERE l.production_order_id = NEW.id AND s.status = 'NOT_MADE'
     ORDER BY l.id, c.depth LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'production order %: in production while plate set %, %, is not made', NEW.code, unmade.id,
            CASE WHEN unmade.depth > 0 THEN 'the base of SKU ' ELSE 'of SKU ' END || unmade.sku
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_production_order_plates_made';
    END IF;
    retired := ordering.production_order_retired_plates(NEW.id);
    IF retired IS NOT NULL THEN
        RAISE EXCEPTION 'production order %: in production while %', NEW.code, retired
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_production_order_plates_made';
    END IF;
    RETURN NULL;
END
$$;

-- 12. A set is still needed while a live set built on it is (SOAT-CODE-9 #4) ------------------------------------------------

CREATE OR REPLACE FUNCTION ordering.plate_set_still_needed(set_id UUID) RETURNS BOOLEAN
    LANGUAGE sql STABLE
    AS $$
    WITH RECURSIVE built AS (
        SELECT set_id AS id, 0 AS depth
        UNION ALL
        SELECT p.id, b.depth + 1 FROM built b
          JOIN ordering.plate_set p ON p.base_set_id = b.id AND p.status <> 'RETIRED'
         WHERE b.depth < 20
    )
    SELECT EXISTS (SELECT 1 FROM built b JOIN ordering.plate_set_sku p ON p.plate_set_id = b.id
                     JOIN ordering.order_line l ON l.sku = p.sku
                     JOIN ordering.customer_order o ON o.id = l.order_id
                    WHERE o.status NOT IN ('DELIVERED', 'RETURNED', 'REFUNDED', 'PARTIALLY_REFUNDED', 'COMPLETED',
                                           'CANCELLED', 'CLOSED'))
        OR EXISTS (SELECT 1 FROM built b JOIN ordering.production_order_line l ON l.plate_set_id = b.id
                     JOIN ordering.production_order o ON o.id = l.production_order_id
                    WHERE o.production_started_at IS NULL AND o.status NOT IN ('CANCELLED', 'CLOSED'))
$$;

COMMENT ON FUNCTION ordering.plate_set_still_needed(UUID) IS 'SOAT-CODE-2 #4, SOAT-CODE-9 #4: one of the SKUs of the set, or of a live set built on it (a revision printing with its other plates), is on a customer order not finished, or a production order not yet in production prints with one of them. A set an order still needs is not retired with its SKU.';

-- 13. Retired with its SKUs only while no live set built on it prints a SKU still sold (SOAT-CODE-9 #4) ------------------

CREATE OR REPLACE FUNCTION ordering.check_plate_set_sku_retired() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    sold VARCHAR(64);
BEGIN
    WITH RECURSIVE built AS (
        SELECT NEW.id AS id, 0 AS depth
        UNION ALL
        SELECT p.id, b.depth + 1 FROM built b
          JOIN ordering.plate_set p ON p.base_set_id = b.id AND p.status <> 'RETIRED'
         WHERE b.depth < 20
    )
    SELECT p.sku INTO sold
      FROM built b JOIN ordering.plate_set_sku p ON p.plate_set_id = b.id
      JOIN product.customer_skus c ON c.id = p.customer_sku_id
     WHERE c.status <> 'OBSOLETE'
     ORDER BY p.sku LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'plate set %: SKU % still prints with it, so it is not retired with its SKUs', NEW.id, sold
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_sku_retired';
    END IF;
    IF ordering.plate_set_still_needed(NEW.id) THEN
        RAISE EXCEPTION 'plate set %: an order still needs it, so it is not retired with its SKUs', NEW.id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_sku_retired';
    END IF;
    RETURN NEW;
END
$$;
