-- =============================================================================
-- ordering: after a cancellation, the company bears what the cancellation fee did not cover of plates already made
-- (QUYET-DINH-16-12 C8 P1, P2, P3; SOAT-CODE-15). Module: order. Java says it first
-- (PlateSet.uncoveredByCancellationFee, PlateSet.borneAfterCancellation, PlateSetService.settleMadeForCancelled).
--
--   plate_set.borne_amount / borne_at (new)
--       with borne_reason CARRIER_CANCELLED_AFTER_MADE: the part of the making the company bears - the set's cost less
--       what the cancellation fee covered of it (the fee spread over the order's made sets largest cost first) - and
--       the moment of the cancellation it is dated by (the borne report and the margin report). Written once: a later
--       change of the settlement does not rewrite it.
--   ck_plate_set_borne_reason (V20270420002850, redefined)
--       reason, order, amount and moment together or none; with them: company_borne, made, amount above 0 and at most
--       the set's cost.
--   tg_plate_set_transition (V20270420002850's function)
--       the amount and moment written once; and, when the set becomes borne, what the fee covered of the order's sets
--       borne so far never exceeds the fee the customer was charged (payment.order_settlement ORDER_CANCELLED
--       fee_amount, 0 without one).
-- Rows borne before this file: the whole cost, dated by their FEE_RELEASED row.
-- =============================================================================

ALTER TABLE ordering.plate_set
    ADD COLUMN borne_amount NUMERIC(19, 0),
    ADD COLUMN borne_at TIMESTAMPTZ;

UPDATE ordering.plate_set s
   SET borne_amount = s.cost,
       borne_at = coalesce((SELECT max(c.changed_at) FROM ordering.plate_set_change c
                             WHERE c.plate_set_id = s.id AND c.action = 'FEE_RELEASED'), s.last_modified_at, now())
 WHERE s.borne_reason IS NOT NULL;

ALTER TABLE ordering.plate_set DROP CONSTRAINT ck_plate_set_borne_reason;

ALTER TABLE ordering.plate_set
    ADD CONSTRAINT ck_plate_set_borne_reason
        CHECK (num_nonnulls(borne_reason, borne_after_order_id, borne_amount, borne_at) IN (0, 4)
               AND (borne_reason IS NULL
                    OR (borne_reason = 'CARRIER_CANCELLED_AFTER_MADE' AND company_borne AND made_on IS NOT NULL
                        AND borne_amount > 0 AND borne_amount <= cost)));

COMMENT ON COLUMN ordering.plate_set.borne_reason IS 'SOAT-CODE-14 M3, SOAT-CODE-15 P1: CARRIER_CANCELLED_AFTER_MADE - the order carrying this made set''s making was cancelled and its cancellation fee did not cover the set: the company bears borne_amount of it. Written once; NULL otherwise.';
COMMENT ON COLUMN ordering.plate_set.borne_amount IS 'SOAT-CODE-15 P1: with borne_reason, whole dong the company bears of the making - cost less what the cancellation fee covered of it (the fee spread over the order''s made sets largest cost first); above 0, at most cost. Written once.';
COMMENT ON COLUMN ordering.plate_set.borne_at IS 'SOAT-CODE-15 P3: with borne_reason, the moment of the cancellation the borne amount is dated by. Written once.';
COMMENT ON CONSTRAINT ck_plate_set_borne_reason ON ordering.plate_set IS 'SOAT-CODE-14 M3, SOAT-CODE-15 P2: reason, order, amount and moment together, only on a made set the company bears, the amount above 0 and at most the cost.';

CREATE OR REPLACE FUNCTION ordering.check_plate_set_transition() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    order_status VARCHAR(32);
    covered NUMERIC;
    kept NUMERIC;
    -- SOAT-CODE-14 M3: the company takes over a made set's making from the order cancelled after it, keeping nothing.
    borne_after BOOLEAN := OLD.borne_reason IS NULL AND NEW.borne_reason IS NOT NULL;
BEGIN
    IF borne_after THEN
        SELECT o.status INTO order_status FROM ordering.customer_order o WHERE o.id = OLD.fee_order_id;
        IF OLD.company_borne OR NOT NEW.company_borne OR OLD.fee_state <> 'CARRIED' OR NEW.fee_state <> 'BORNE'
           OR NEW.fee_order_id IS NOT NULL OR NEW.borne_after_order_id IS DISTINCT FROM OLD.fee_order_id
           OR OLD.made_on IS NULL OR order_status IS DISTINCT FROM 'CANCELLED' THEN
            RAISE EXCEPTION 'plate set %: the company bears a making after its order only when that order, carrying '
                'it, was cancelled after the plates were made', NEW.id
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_borne_after';
        END IF;
        -- SOAT-CODE-15 P1/P2: the company bears what the cancellation fee did not cover. What the fee covered of the
        -- order's sets borne so far, this one included, never exceeds the fee the customer was charged (0 with no
        -- settlement); read once, here - a later change of the settlement does not rewrite the amount.
        SELECT coalesce(sum(x.cost - x.borne_amount), 0) INTO covered FROM ordering.plate_set x
         WHERE x.borne_after_order_id = OLD.fee_order_id AND x.id <> NEW.id;
        SELECT coalesce(sum(st.fee_amount), 0) INTO kept FROM payment.order_settlement st
         WHERE st.order_id = OLD.fee_order_id AND st.kind = 'ORDER_CANCELLED';
        IF covered + (OLD.cost - NEW.borne_amount) > kept THEN
            RAISE EXCEPTION 'plate set %: the company bears % of it, but the cancellation fee kept (%) covers only % '
                'of the order''s plates', NEW.id, NEW.borne_amount, kept, kept - covered
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_borne_after';
        END IF;
    END IF;
    IF NEW.status IS DISTINCT FROM OLD.status
       AND NOT ((OLD.status = 'NOT_MADE' AND NEW.status IN ('IN_USE', 'RETIRED'))
                OR (OLD.status = 'IN_USE' AND NEW.status = 'RETIRED')) THEN
        RAISE EXCEPTION 'plate set %: % -> % is not a move of a plate set', NEW.id, OLD.status, NEW.status
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_transition';
    END IF;
    IF NEW.method_code IS DISTINCT FROM OLD.method_code OR NEW.plate_reuse IS DISTINCT FROM OLD.plate_reuse
       OR NEW.plate_count IS DISTINCT FROM OLD.plate_count OR NEW.cause IS DISTINCT FROM OLD.cause
       OR (NEW.company_borne IS DISTINCT FROM OLD.company_borne AND NOT borne_after)
       -- SOAT-CODE-14 M3, SOAT-CODE-15 P1: why the company bears it after an order, which order, how much and when,
       -- written once.
       OR (OLD.borne_reason IS NOT NULL AND (NEW.borne_reason IS DISTINCT FROM OLD.borne_reason
           OR NEW.borne_after_order_id IS DISTINCT FROM OLD.borne_after_order_id
           OR NEW.borne_amount IS DISTINCT FROM OLD.borne_amount OR NEW.borne_at IS DISTINCT FROM OLD.borne_at))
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
    IF NEW.fee_state IS DISTINCT FROM OLD.fee_state AND NOT borne_after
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
        IF NEW.fee_order_id IS NULL AND NOT borne_after THEN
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
