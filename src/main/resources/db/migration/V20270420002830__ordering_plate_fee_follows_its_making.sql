-- =============================================================================
-- ordering: a making follows the order that pays for it until the plates exist; once the plates were made for an
-- order, that order owes the making for good (QUYET-DINH-16-12 C6; SOAT-CODE-13). Module: order. Java says it first
-- (PlateSet.feeReleased / feeHandedOver, PlateSetService.giveBackRemoved / remake / fullSet).
--
--   tg_plate_set_transition (V20270420002800's function, two changes)
--       N4  borne_for_quote_id / borne_for_order_id never change: the quote or order a company-borne remake of expired
--           plates is borne for is its reason (SOAT-CODE-12 F3), written once at birth.
--       the fee order is released only while the set was never made, in one of three cases:
--           - that order is CANCELLED and the set NOT_MADE (as before);
--           - N1: that order is a DRAFT and the set NOT_MADE: a supplement took off every SKU of the order printing
--             with the set - tg_plate_set_fee_given_back checks at the commit that the order prints nothing with it
--             any more (no line, no plate fee line of a SKU printing with it);
--           - N2: the set is RETIRED, never made, and the set made again in its place (based_on_set_id) carries the same
--             order now: the customer pays once for one making.
--   ordering.plate_set_printed_by_order(set, order)
--       whether the order prints with the set: a line, or a plate fee line, of a SKU of a set whose plates
--       (ordering.plate_set_printing, down the chain of bases) include it. The one statement of it, read by the
--       trigger below and by PlateUsageQuery.printedBy (the same join for a list of SKUs).
--   tg_plate_set_fee_given_back (deferred)
--       N1: a making given back from an order not cancelled is one that order no longer prints with, at the commit.
--   tg_plate_set_fee_taken_over (deferred)
--       N2: a customer's set made again in place of a set never made, retired by a person (not REPLACED), leaves the
--       retired set carrying no live order at the commit: the new set took it over (and, by the release rule above,
--       carries that order). A company-borne remake leaves it; so does a full set replacing a live PARTIAL set
--       (REPLACED, SOAT-CODE-9 #3: the order keeps its fee there, which the borne report prices the excess on).
--   tg_plate_set_remake_keeps_base (V20270420002800's function)
--       N5: full_set is FALSE, never NULL, for a replaced set that is not retired.
-- No rows change: the rules hold of every row the application wrote (it never released a fee any other way).
-- =============================================================================

-- 1. How a set moves (V20270420002800's function: N4, and when a making is given back) ---------------------------------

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
       -- SOAT-CODE-13 N4: the quote or order a company-borne remake of expired plates names is its reason (F3).
       OR NEW.borne_for_quote_id IS DISTINCT FROM OLD.borne_for_quote_id
       OR NEW.borne_for_order_id IS DISTINCT FROM OLD.borne_for_order_id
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
        -- A making follows the order that pays for it until the plates exist (QUYET-DINH-16-12 C6): it is given back
        -- only while never made - its order cancelled; or, that order still a DRAFT, a supplement took off every SKU
        -- of it printing with the set (SOAT-CODE-13 N1; tg_plate_set_fee_given_back checks the order at the commit);
        -- or, retired never made, the set made again in its place carries the same order now (N2).
        IF NEW.fee_order_id IS NULL THEN
            SELECT o.status INTO order_status FROM ordering.customer_order o WHERE o.id = OLD.fee_order_id;
            IF OLD.made_on IS NOT NULL OR NEW.made_on IS NOT NULL
               OR NOT ((NEW.status = 'NOT_MADE' AND order_status IN ('CANCELLED', 'DRAFT'))
                       OR (NEW.status = 'RETIRED' AND EXISTS (SELECT 1 FROM ordering.plate_set r
                                                               WHERE r.based_on_set_id = NEW.id
                                                                 AND r.fee_order_id = OLD.fee_order_id))) THEN
                RAISE EXCEPTION 'plate set %: its fee order is released only before the set was made - that order '
                    'cancelled, or a supplement took the set off it, or the set made again in its place carries it',
                    NEW.id USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_fee_order';
            END IF;
        END IF;
    END IF;
    RETURN NEW;
END
$$;

-- 2. A remake keeps its base (V20270420002800's function: N5) -----------------------------------------------------------

CREATE OR REPLACE FUNCTION ordering.check_plate_set_base_kept() RETURNS trigger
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
    -- SOAT-CODE-13 N5: FALSE, never NULL, for a replaced set not retired (retired_kind NULL), so that neither branch
    -- below is skipped by a NULL.
    full_set := coalesce(NEW.cause IN ('REMAKE_WORN', 'REMAKE_WORKSHOP') AND replaced.base_set_id IS NOT NULL
        AND (replaced.retired_kind = 'REPLACED'
             OR (replaced.retired_kind IN ('WORN', 'DAMAGED_OR_LOST_BY_WORKSHOP', 'OTHER') AND NEW.base_set_id IS NULL)),
        FALSE);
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

-- 3. Whether an order prints with a set -------------------------------------------------------------------------------

CREATE FUNCTION ordering.plate_set_printed_by_order(set_id UUID, order_id UUID) RETURNS BOOLEAN
    LANGUAGE sql STABLE
    AS $$
    SELECT EXISTS (
        SELECT 1 FROM ordering.plate_set_sku p
         CROSS JOIN LATERAL ordering.plate_set_printing(p.plate_set_id) c
         WHERE c.id = plate_set_printed_by_order.set_id
           AND p.sku IN (SELECT l.sku FROM ordering.order_line l WHERE l.order_id = plate_set_printed_by_order.order_id
                         UNION
                         SELECT f.sku FROM ordering.order_fee_line f
                          WHERE f.order_id = plate_set_printed_by_order.order_id AND f.kind = 'PLATE_FEE'))
$$;

COMMENT ON FUNCTION ordering.plate_set_printed_by_order(UUID, UUID) IS 'SOAT-CODE-13 N1: the order prints with the set - a line, or a plate fee line, of a SKU of a set whose plates include it (down the chain of bases). PlateUsageQuery.printedBy is the same join.';

-- 4. A making given back from an order not cancelled: the order prints nothing with it (N1) ---------------------------

CREATE FUNCTION ordering.check_plate_set_fee_given_back() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    order_status VARCHAR(32);
BEGIN
    SELECT o.status INTO order_status FROM ordering.customer_order o WHERE o.id = OLD.fee_order_id;
    IF order_status IS DISTINCT FROM 'CANCELLED'
       AND EXISTS (SELECT 1 FROM ordering.plate_set s WHERE s.id = NEW.id AND s.status <> 'RETIRED')
       AND ordering.plate_set_printed_by_order(NEW.id, OLD.fee_order_id) THEN
        RAISE EXCEPTION 'plate set %: order % still prints with it, so it still carries its making', NEW.id,
            OLD.fee_order_id USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_fee_given_back';
    END IF;
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER tg_plate_set_fee_given_back AFTER UPDATE OF fee_order_id ON ordering.plate_set
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
    WHEN (OLD.fee_order_id IS NOT NULL AND NEW.fee_order_id IS NULL)
    EXECUTE FUNCTION ordering.check_plate_set_fee_given_back();

-- 5. A customer's set made again in place of one never made takes over its live carrier (N2) --------------------------

CREATE FUNCTION ordering.check_plate_set_fee_taken_over() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    replaced ordering.plate_set;
    carrier_status VARCHAR(32);
BEGIN
    SELECT * INTO replaced FROM ordering.plate_set WHERE id = NEW.based_on_set_id;
    IF NOT FOUND OR replaced.made_on IS NOT NULL OR replaced.status <> 'RETIRED'
       OR replaced.retired_kind = 'REPLACED' OR replaced.fee_order_id IS NULL
       OR EXISTS (SELECT 1 FROM ordering.plate_set s WHERE s.id = NEW.id AND s.company_borne) THEN
        RETURN NULL;
    END IF;
    SELECT o.status INTO carrier_status FROM ordering.customer_order o WHERE o.id = replaced.fee_order_id;
    IF carrier_status IS DISTINCT FROM 'CANCELLED' THEN
        RAISE EXCEPTION 'plate set %: made again in place of set %, never made, whose making order % pays for - it '
            'carries that order, and the retired set nothing (SOAT-CODE-13 N2)', NEW.id, replaced.id,
            replaced.fee_order_id USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_fee_taken_over';
    END IF;
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER tg_plate_set_fee_taken_over AFTER INSERT ON ordering.plate_set
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
    WHEN (NEW.based_on_set_id IS NOT NULL AND NEW.plate_reuse = 'REUSABLE')
    EXECUTE FUNCTION ordering.check_plate_set_fee_taken_over();
