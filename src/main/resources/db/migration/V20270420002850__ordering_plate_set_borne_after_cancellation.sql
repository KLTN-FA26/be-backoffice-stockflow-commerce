-- =============================================================================
-- ordering: a making ends paid by an order that kept the plate fee, or borne by the company and reported
-- (SOAT-CODE-14 M3; QUYET-DINH-16-12 C5, C6). Module: order. Java says it first (PlateSet.borneAfterCancellation,
-- PlateSetService.settleMadeForCancelled, called by OrderServiceImpl.cancelLoaded after the cancellation is settled).
--
--   plate_set.borne_reason / borne_after_order_id (new)
--       CARRIER_CANCELLED_AFTER_MADE and the order: the set's carrier was cancelled after the plates were made, and the
--       cancellation kept none of its money (no settlement, or a fee of 0 to the customer) - the plate fee went back
--       with the rest, so the company bears the making. Written once (tg_plate_set_transition).
--   ck_plate_set_borne_reason (new)
--       both or neither; with them the set is the company's (company_borne, so fee_state BORNE by ck_plate_set_fee_state)
--       and made.
--   ck_plate_set_company_borne (V20270420000800, widened)
--       a set of any cause may be the company's once its order's cancellation left it so (borne_reason); otherwise as
--       before: the workshop's and another producer's remakes always, an expired set's remake when agreed, no other.
--   ck_plate_set_expired_borne, ck_plate_set_expiry_standing (V20270420002820, narrowed)
--       a REMAKE_EXPIRED set the company bears after its order's cancellation is not a remake agreed for a quote or
--       order: it names none and needs no note.
--   tg_plate_set_transition (V20270420002830's function, one more move)
--       company_borne FALSE -> TRUE and fee_state CARRIED -> BORNE, the fee order cleared, only together with
--       borne_reason set, borne_after_order_id = the old fee order, that order CANCELLED and the set made
--       (tg_plate_set_borne_after); the FEE_RELEASED history row is required as for any release
--       (tg_plate_set_change_recorded).
-- No rows change: no set is borne after a cancellation before this file.
-- =============================================================================

ALTER TABLE ordering.plate_set
    ADD COLUMN borne_reason VARCHAR(32),
    ADD COLUMN borne_after_order_id UUID,
    ADD CONSTRAINT fk_plate_set_borne_after_order FOREIGN KEY (borne_after_order_id)
        REFERENCES ordering.customer_order (id) ON DELETE RESTRICT,
    ADD CONSTRAINT ck_plate_set_borne_reason
        CHECK ((borne_reason IS NULL) = (borne_after_order_id IS NULL)
               AND (borne_reason IS NULL
                    OR (borne_reason = 'CARRIER_CANCELLED_AFTER_MADE' AND company_borne AND made_on IS NOT NULL)));

CREATE INDEX ix_plate_set_borne_after_order ON ordering.plate_set (borne_after_order_id)
    WHERE borne_after_order_id IS NOT NULL;

ALTER TABLE ordering.plate_set
    DROP CONSTRAINT ck_plate_set_company_borne,
    DROP CONSTRAINT ck_plate_set_expired_borne,
    DROP CONSTRAINT ck_plate_set_expiry_standing;

ALTER TABLE ordering.plate_set
    ADD CONSTRAINT ck_plate_set_company_borne CHECK (
        (cause IN ('REMAKE_WORKSHOP', 'REMAKE_PRODUCER') AND company_borne)
        OR cause = 'REMAKE_EXPIRED'
        OR (cause NOT IN ('REMAKE_WORKSHOP', 'REMAKE_PRODUCER', 'REMAKE_EXPIRED')
            AND (NOT company_borne OR borne_reason IS NOT NULL))),
    ADD CONSTRAINT ck_plate_set_expired_borne
        CHECK (NOT (company_borne AND cause = 'REMAKE_EXPIRED' AND borne_reason IS NULL) OR note IS NOT NULL),
    ADD CONSTRAINT ck_plate_set_expiry_standing
        CHECK (num_nonnulls(borne_for_quote_id, borne_for_order_id)
               = CASE WHEN company_borne AND cause = 'REMAKE_EXPIRED' AND borne_reason IS NULL THEN 1 ELSE 0 END);

COMMENT ON COLUMN ordering.plate_set.borne_reason IS 'SOAT-CODE-14 M3: CARRIER_CANCELLED_AFTER_MADE - the company bears this made set''s making because the order carrying it was cancelled keeping none of its money. Written once; NULL otherwise.';
COMMENT ON COLUMN ordering.plate_set.borne_after_order_id IS 'SOAT-CODE-14 M3: with borne_reason, the cancelled order that carried the making. Written once.';
COMMENT ON CONSTRAINT ck_plate_set_borne_reason ON ordering.plate_set IS 'SOAT-CODE-14 M3: a reason and its order together, only on a made set the company bears.';
COMMENT ON CONSTRAINT ck_plate_set_company_borne ON ordering.plate_set IS 'The company bears the workshop''s and another producer''s remakes, may bear an expired set''s remake, and bears any other set only after the order carrying its making was cancelled keeping nothing (borne_reason, SOAT-CODE-14 M3).';
COMMENT ON CONSTRAINT ck_plate_set_expired_borne ON ordering.plate_set IS 'SOAT-LUONG-A A2: the company bears expired plates made again only with a reason recorded (not one it bears after its order''s cancellation, SOAT-CODE-14 M3).';
COMMENT ON CONSTRAINT ck_plate_set_expiry_standing ON ordering.plate_set IS 'SOAT-CODE-12 F3: a company-borne remake of expired plates names exactly one quote or order it is borne for (tg_plate_set_expired_borne checks it stands on the plates); no other set names one - one borne after its order''s cancellation neither (SOAT-CODE-14 M3).';

CREATE OR REPLACE FUNCTION ordering.check_plate_set_transition() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    order_status VARCHAR(32);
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
       -- SOAT-CODE-14 M3: why the company bears it after an order, and which order, is written once.
       OR (OLD.borne_reason IS NOT NULL AND (NEW.borne_reason IS DISTINCT FROM OLD.borne_reason
           OR NEW.borne_after_order_id IS DISTINCT FROM OLD.borne_after_order_id))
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
