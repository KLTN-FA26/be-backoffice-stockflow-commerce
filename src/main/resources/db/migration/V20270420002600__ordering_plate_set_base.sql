-- =============================================================================
-- ordering: a PARTIAL plate set whose base was retired has two ways out (owner decision D3 of 2026-12-16,
-- QUYET-DINH-16-12; LUONG-NGHIEP-VU 4.1, 4.3). Module: order. Each rule is stated in Java too (CLAUDE.md §7):
-- PlateSetService.remake / fullSet / markMade, PlateSet.baseAdopted, PlateRetiredKind.fullSetCauses.
--
-- A PARTIAL set ("Làm thêm một phần") prints with the plates made for its revision SKU and the other plates of its
-- base (based_on_set_id), its parent SKU's set. While the base is RETIRED a production order of the revision is not
-- sent or started (V20270420001500, unchanged). Until now nothing led out of that:
--
--   1. The base is made again (a remake: REMAKE_EXPIRED, REMAKE_WORN, REMAKE_WORKSHOP): every live PARTIAL set built on
--      it takes the remake as its base in the same transaction (history row BASE_ADOPTED). The remake is NOT_MADE; the
--      revision's production orders are sent again at once, and the first one going into production makes it, as it
--      makes its own set not made yet - production never starts while a PARTIAL set's base is not made.
--   2. The base is not made again: the coordinator makes the revision a full set of its own ("làm đủ bộ"). It is
--      modelled exactly as a remake of the PARTIAL set: cause REMAKE_WORN (the customer pays) or REMAKE_WORKSHOP (the
--      company bears it), based_on_set_id = the PARTIAL set, which is retired REPLACED in the same transaction - as a
--      REMAKE_EXPIRED retires the set it replaces. Who pays follows why the base was retired: WORN -> REMAKE_WORN,
--      DAMAGED_OR_LOST_BY_WORKSHOP -> REMAKE_WORKSHOP, OTHER or SKU_RETIRED -> the coordinator chooses. No new cause:
--      a rule reading "is this making charged" reads cause and company_borne as for any remake.
--
-- The rules:
--   ck_plate_set_change_action       + BASE_ADOPTED.
--   tg_plate_set_transition          (function replaced: body of V20270420000800, one line changed) a PARTIAL set's
--                                    base may change; nothing else's.
--   tg_plate_set_base_adopted        a PARTIAL set changes base only while live, from a RETIRED base to that base's
--                                    remake, and shares no SKU with it.
--   tg_plate_set_change_recorded     (function replaced) a base adopted comes with its BASE_ADOPTED history row.
--   tg_plate_set_partial_follows_remake  deferred: no live PARTIAL set rests on a set that was made again - neither one
--                                    left on it by the remake's transaction, nor one born or moved onto it later.
--   tg_plate_set_remake_base         (function replaced) a REMAKE_WORN / REMAKE_WORKSHOP may also build on a PARTIAL set
--                                    retired REPLACED whose base is retired for a reason that lets that cause pay, and
--                                    was not made again: the full set. The rules of V20270420001500 are unchanged.
--   tg_plate_set_sku_not_on_base     a SKU is never both on a PARTIAL set and on its base. The approval never writes
--                                    that (a PARTIAL set's SKU is the new revision; REUSE_PARENT adds a new SKU), and
--                                    it is what makes the per-SKU "one set not made" rule (tg_plate_set_sku_unique_live)
--                                    hold through 1.: a remade base NOT_MADE and its PARTIAL set NOT_MADE never count
--                                    against one SKU. That rule was what the hand-over of the plate fixes thought
--                                    would refuse the remake; it only could in a world the application cannot make.
--   tg_production_order_plates_made  (function replaced) also refuses a start while a line's PARTIAL set's base is
--                                    not made.
--
-- Existing rows: a live PARTIAL set whose base was retired and made again before this migration takes the end of that
-- remake chain as its base here, with its BASE_ADOPTED row (the demo seed has no PARTIAL set; a database built from
-- it changes nothing).
-- =============================================================================

-- 1. The history knows a base adopted --------------------------------------------------------------------------------------

ALTER TABLE ordering.plate_set_change DROP CONSTRAINT ck_plate_set_change_action;
ALTER TABLE ordering.plate_set_change ADD CONSTRAINT ck_plate_set_change_action CHECK (action IN ('CREATED',
    'COST_CORRECTED', 'MADE', 'EXTENDED', 'TRANSFERRED', 'RETIRED', 'SKU_ADDED', 'FEE_RECORDED', 'FEE_RELEASED',
    'BASE_ADOPTED'));

-- 2. A PARTIAL set's base may change (V20270420000800's function, the based_on_set_id line changed) ------------------------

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
       -- D3: a PARTIAL set adopts its base's remake (tg_plate_set_base_adopted says when); nothing else's base moves.
       OR (NEW.based_on_set_id IS DISTINCT FROM OLD.based_on_set_id AND OLD.cause <> 'PARTIAL')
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

-- 3. When a PARTIAL set changes base ----------------------------------------------------------------------------------------

CREATE FUNCTION ordering.check_plate_set_base_adopted() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    old_base ordering.plate_set;
    new_base ordering.plate_set;
BEGIN
    SELECT * INTO old_base FROM ordering.plate_set WHERE id = OLD.based_on_set_id;
    SELECT * INTO new_base FROM ordering.plate_set WHERE id = NEW.based_on_set_id;
    IF OLD.status = 'RETIRED' OR NEW.status = 'RETIRED' THEN
        RAISE EXCEPTION 'plate set %: a retired PARTIAL set keeps the base it printed with', NEW.id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_base_adopted';
    END IF;
    IF old_base.status IS DISTINCT FROM 'RETIRED' THEN
        RAISE EXCEPTION 'plate set %: its base % is not retired, so it is not replaced', NEW.id, OLD.based_on_set_id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_base_adopted';
    END IF;
    IF new_base.id IS NULL OR new_base.based_on_set_id IS DISTINCT FROM OLD.based_on_set_id
       OR new_base.cause NOT IN ('REMAKE_EXPIRED', 'REMAKE_WORN', 'REMAKE_WORKSHOP') THEN
        RAISE EXCEPTION 'plate set %: it adopts only the remake of its base %, not %', NEW.id, OLD.based_on_set_id,
            NEW.based_on_set_id USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_base_adopted';
    END IF;
    IF EXISTS (SELECT 1 FROM ordering.plate_set_sku p JOIN ordering.plate_set_sku b ON b.sku = p.sku
                WHERE p.plate_set_id = NEW.id AND b.plate_set_id = NEW.based_on_set_id) THEN
        RAISE EXCEPTION 'plate set %: a SKU of it is on the base % too', NEW.id, NEW.based_on_set_id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_base_adopted';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_plate_set_base_adopted BEFORE UPDATE OF based_on_set_id ON ordering.plate_set
    FOR EACH ROW WHEN (OLD.cause = 'PARTIAL' AND NEW.based_on_set_id IS DISTINCT FROM OLD.based_on_set_id)
    EXECUTE FUNCTION ordering.check_plate_set_base_adopted();

-- 4. Every change with its history row: a base adopted too (V20270420000800's function plus BASE_ADOPTED) -----------------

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
    IF NEW.based_on_set_id IS DISTINCT FROM OLD.based_on_set_id THEN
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

-- 5. No live PARTIAL set rests on a set that was made again (checked at commit) --------------------------------------------

CREATE FUNCTION ordering.check_plate_set_partial_follows_remake() RETURNS trigger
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
         WHERE p.based_on_set_id = NEW.based_on_set_id AND p.cause = 'PARTIAL' AND p.status <> 'RETIRED'
         ORDER BY p.id LIMIT 1;
        IF FOUND THEN
            RAISE EXCEPTION 'plate set %: PARTIAL set % still rests on %, which % makes again', NEW.id, left_behind,
                NEW.based_on_set_id, NEW.id
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_partial_follows_remake';
        END IF;
    ELSIF now_row.status <> 'RETIRED' THEN
        SELECT r.id INTO left_behind FROM ordering.plate_set r
         WHERE r.based_on_set_id = now_row.based_on_set_id
           AND r.cause IN ('REMAKE_EXPIRED', 'REMAKE_WORN', 'REMAKE_WORKSHOP')
         LIMIT 1;
        IF FOUND THEN
            RAISE EXCEPTION 'plate set %: it rests on %, which % made again', NEW.id, now_row.based_on_set_id,
                left_behind
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_partial_follows_remake';
        END IF;
    END IF;
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER tg_plate_set_partial_follows_remake AFTER INSERT OR UPDATE OF based_on_set_id
    ON ordering.plate_set DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
    WHEN (NEW.cause IN ('PARTIAL', 'REMAKE_EXPIRED', 'REMAKE_WORN', 'REMAKE_WORKSHOP'))
    EXECUTE FUNCTION ordering.check_plate_set_partial_follows_remake();

-- 6. A remake builds on a set in the state its cause names: the full set too (V20270420001500's function, extended) -------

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
    IF (NEW.cause = 'REMAKE_EXPIRED' AND base_kind = 'REPLACED')
       OR (NEW.cause = 'REMAKE_WORN' AND base_kind IN ('WORN', 'OTHER'))
       OR (NEW.cause = 'REMAKE_WORKSHOP' AND base_kind IN ('DAMAGED_OR_LOST_BY_WORKSHOP', 'OTHER')) THEN
        RETURN NEW;
    END IF;
    -- D3 "làm đủ bộ": a full set of a revision replaces its PARTIAL set (retired REPLACED by it) whose base is retired
    -- for a reason that lets this cause pay, and was not made again (else the PARTIAL set would have adopted it).
    IF NEW.cause IN ('REMAKE_WORN', 'REMAKE_WORKSHOP') AND base.cause = 'PARTIAL' AND base_kind = 'REPLACED' THEN
        SELECT * INTO beneath FROM ordering.plate_set s WHERE s.id = base.based_on_set_id;
        IF beneath.status = 'RETIRED'
           AND ((NEW.cause = 'REMAKE_WORN' AND beneath.retired_kind IN ('WORN', 'OTHER', 'SKU_RETIRED'))
                OR (NEW.cause = 'REMAKE_WORKSHOP'
                    AND beneath.retired_kind IN ('DAMAGED_OR_LOST_BY_WORKSHOP', 'OTHER', 'SKU_RETIRED')))
           AND NOT EXISTS (SELECT 1 FROM ordering.plate_set r WHERE r.based_on_set_id = beneath.id
                              AND r.cause IN ('REMAKE_EXPIRED', 'REMAKE_WORN', 'REMAKE_WORKSHOP')) THEN
            RETURN NEW;
        END IF;
        RAISE EXCEPTION 'plate set %: a % full set replaces a PARTIAL set whose base is retired for that payer and '
            'not made again, not one on base % (retired %)', NEW.id, NEW.cause, beneath.id,
            coalesce(beneath.retired_kind, '(not retired)')
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_remake_base';
    END IF;
    RAISE EXCEPTION 'plate set %: a % remake builds on a set retired for that reason, not on one retired %',
        NEW.id, NEW.cause, coalesce(nullif(base_kind, ''), '(not retired)')
        USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_remake_base';
END
$$;

-- 7. A SKU is never on a PARTIAL set and on its base ------------------------------------------------------------------------

CREATE FUNCTION ordering.check_plate_set_sku_not_on_base() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM ordering.plate_set s JOIN ordering.plate_set_sku b ON b.plate_set_id = s.based_on_set_id
                WHERE s.id = NEW.plate_set_id AND s.cause = 'PARTIAL' AND b.sku = NEW.sku)
       OR EXISTS (SELECT 1 FROM ordering.plate_set p JOIN ordering.plate_set_sku q ON q.plate_set_id = p.id
                   WHERE p.based_on_set_id = NEW.plate_set_id AND p.cause = 'PARTIAL' AND q.sku = NEW.sku) THEN
        RAISE EXCEPTION 'plate set %: SKU % is on a PARTIAL set and on its base', NEW.plate_set_id, NEW.sku
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_sku_not_on_base';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_plate_set_sku_not_on_base BEFORE INSERT ON ordering.plate_set_sku
    FOR EACH ROW EXECUTE FUNCTION ordering.check_plate_set_sku_not_on_base();

-- 8. Into production only with a PARTIAL set's base made too (V20270420001500's function, extended) -----------------------

CREATE OR REPLACE FUNCTION ordering.check_production_order_plates_made() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    unmade  RECORD;
    retired TEXT;
BEGIN
    SELECT l.sku, s.id INTO unmade
      FROM ordering.production_order_line l JOIN ordering.plate_set s ON s.id = l.plate_set_id
     WHERE l.production_order_id = NEW.id AND s.status = 'NOT_MADE'
     LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'production order %: in production while plate set % of SKU % is not made', NEW.code,
            unmade.id, unmade.sku USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_production_order_plates_made';
    END IF;
    -- D3: a PARTIAL set prints with its base's other plates; a remade base is made by the start that needs it.
    SELECT l.sku, b.id INTO unmade
      FROM ordering.production_order_line l
      JOIN ordering.plate_set s ON s.id = l.plate_set_id AND s.cause = 'PARTIAL'
      JOIN ordering.plate_set b ON b.id = s.based_on_set_id
     WHERE l.production_order_id = NEW.id AND b.status = 'NOT_MADE'
     LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'production order %: in production while plate set %, the base of SKU %''s plates, is not '
            'made', NEW.code, unmade.id, unmade.sku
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

-- 9. Existing rows: a live PARTIAL set on a base made again takes the end of the remake chain ------------------------------

CREATE TEMP TABLE plate_base_adopted ON COMMIT DROP AS
WITH RECURSIVE chain AS (
    SELECT p.id AS partial_id, p.based_on_set_id AS old_base, r.id AS base, 1 AS depth
      FROM ordering.plate_set p
      JOIN ordering.plate_set b ON b.id = p.based_on_set_id AND b.status = 'RETIRED'
      JOIN ordering.plate_set r ON r.based_on_set_id = b.id
                               AND r.cause IN ('REMAKE_EXPIRED', 'REMAKE_WORN', 'REMAKE_WORKSHOP')
     WHERE p.cause = 'PARTIAL' AND p.status <> 'RETIRED'
    UNION ALL
    SELECT c.partial_id, c.old_base, r.id, c.depth + 1
      FROM chain c
      JOIN ordering.plate_set b ON b.id = c.base AND b.status = 'RETIRED'
      JOIN ordering.plate_set r ON r.based_on_set_id = b.id
                               AND r.cause IN ('REMAKE_EXPIRED', 'REMAKE_WORN', 'REMAKE_WORKSHOP')
     WHERE c.depth < 50
)
SELECT DISTINCT ON (partial_id) partial_id, old_base, base FROM chain ORDER BY partial_id, depth DESC;

-- One step per row: tg_plate_set_base_adopted asks for the remake of the CURRENT base, so a chain is walked link by link.
DO $$
DECLARE
    step RECORD;
    current_base UUID;
    next_base UUID;
BEGIN
    FOR step IN SELECT partial_id, base FROM plate_base_adopted ORDER BY partial_id LOOP
        SELECT based_on_set_id INTO current_base FROM ordering.plate_set WHERE id = step.partial_id;
        WHILE current_base IS DISTINCT FROM step.base LOOP
            SELECT r.id INTO next_base FROM ordering.plate_set r
             WHERE r.based_on_set_id = current_base AND r.cause IN ('REMAKE_EXPIRED', 'REMAKE_WORN', 'REMAKE_WORKSHOP');
            INSERT INTO ordering.plate_set_change (id, plate_set_id, action, note, changed_at)
            VALUES (md5('plate-set-base-adopted:' || step.partial_id || ':' || next_base)::uuid, step.partial_id,
                    'BASE_ADOPTED', 'Base ' || current_base || ' made again as ' || next_base
                        || ' (V20270420002600)', NOW());
            UPDATE ordering.plate_set SET based_on_set_id = next_base WHERE id = step.partial_id;
            current_base := next_base;
        END LOOP;
    END LOOP;
END $$;
