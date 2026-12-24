-- =============================================================================
-- A plate set costs the listed price of one plate times its plates (owner decision 2026-12-23). Module: order.
--
--   plate_set.unit_price     the price of one plate that made cost: cost = unit_price x plate_count
--                            (ck_plate_set_unit_price). NULL: the cost did not come from the list - none yet, entered
--                            before the list existed, or corrected by hand.
--   ck_plate_set_cost        cost above 0, or NULL whatever the cause: the list may have no price for the method, and
--                            the plates are decided all the same. Before, only a backfilled set could have none.
--   tg_plate_set_transition  unit_price changes only when cost may: while NOT_MADE, for a set made for every run, or
--                            the first cost of a set that has none - never once RETIRED.
--   tg_plate_set_change_recorded  either change needs its COST_CORRECTED row in the same transaction.
--
-- Both functions are written again whole, as V20270422000400 left them but for those lines. The rows there are keep
-- their cost and get no unit price: nobody knows what one plate was priced at.
-- =============================================================================

ALTER TABLE ordering.plate_set ADD COLUMN unit_price NUMERIC(19,0);
ALTER TABLE ordering.plate_set DROP CONSTRAINT ck_plate_set_cost;
ALTER TABLE ordering.plate_set ADD CONSTRAINT ck_plate_set_cost CHECK (cost IS NULL OR cost > 0);
-- Spelled with IS NOT NULL: a comparison with a NULL cost is NULL, which a CHECK lets through.
ALTER TABLE ordering.plate_set ADD CONSTRAINT ck_plate_set_unit_price
    CHECK (unit_price IS NULL OR (unit_price > 0 AND cost IS NOT NULL AND cost = unit_price * plate_count));

COMMENT ON COLUMN ordering.plate_set.cost IS 'Whole dong, above 0: what making the set cost, or what every run''s plates cost for a PER_RUN set. The Sales Manager''s price of one plate times plate_count, or a figure they corrected by hand. NULL while the price list has no price for it, and for a backfilled set nobody entered a cost for: "no cost", never 0 - a quote needing it is not sent.';
COMMENT ON COLUMN ordering.plate_set.unit_price IS 'The listed price of one plate that made cost (cost = unit_price x plate_count). NULL when the cost did not come from the list: none yet, entered before the list existed, or corrected by hand - such a set is no longer moved by a changed price.';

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
    -- SOAT-CODE-8 #3, owner decision 2026-12-23: a set with no cost yet gets its first one in any state but retired. The
    -- price of one plate that made the cost moves under the same rule: a set taken off the list by a correction loses it.
    IF (NEW.cost IS DISTINCT FROM OLD.cost OR NEW.unit_price IS DISTINCT FROM OLD.unit_price)
       AND (OLD.status = 'RETIRED' OR NEW.cost IS NULL
            OR NOT (OLD.status = 'NOT_MADE' OR OLD.plate_reuse = 'PER_RUN' OR OLD.cost IS NULL)) THEN
        RAISE EXCEPTION 'plate set %: the cost is corrected only while NOT_MADE or made for every run, or entered for '
            'the first time', NEW.id USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_plate_set_transition';
    END IF;
    IF NEW.holder_workshop_id IS DISTINCT FROM OLD.holder_workshop_id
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
    IF OLD.status = 'IN_USE' AND NEW.holder_workshop_id IS DISTINCT FROM OLD.holder_workshop_id THEN
        wanted := wanted || 'TRANSFERRED'::TEXT;
    END IF;
    IF NEW.cost IS DISTINCT FROM OLD.cost OR NEW.unit_price IS DISTINCT FROM OLD.unit_price THEN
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
