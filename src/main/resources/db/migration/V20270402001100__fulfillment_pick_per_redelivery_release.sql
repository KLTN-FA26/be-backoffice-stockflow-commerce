-- =============================================================================
-- GT-30 (kltn-docs 17 §4.15, P7a): a redelivery that fails again re-opens the SAME delivery failure case, which Sales
-- may decide to deliver again - released a second time, picked a second time. uk_fulfillment_pick_order_batch allowed
-- one pick per case, so the second trip's pick was refused (DUPLICATE_KEY) and the goods could never leave again.
--
-- A case's pick now names the release it picks: redelivery_released_at, the case's released_at when the pick is
-- written (filled here, by the trigger - nobody types it), and the key counts it. One pick per case per release, as the
-- application reads it (FulfillmentServiceImpl.redeliveryCasesOf: a pick opened before the case's latest release picked
-- an earlier trip). Picks written before this keep NULL: each case had one, and NULLS NOT DISTINCT still allows one.
-- First picks, batch picks and make-up picks are keyed as before (the column stays NULL on them).
-- =============================================================================

ALTER TABLE fulfillment.pick ADD COLUMN redelivery_released_at TIMESTAMPTZ;
COMMENT ON COLUMN fulfillment.pick.redelivery_released_at IS
    'GT-30: when the delivery failure case this pick picks again was released - its released_at at the pick''s insert. '
    'A case delivered again twice is picked once per release. Null on every other pick, and on picks before V20270402001100.';

ALTER TABLE fulfillment.pick
    ADD CONSTRAINT ck_pick_redelivery_released CHECK (redelivery_released_at IS NULL OR redelivery_case_id IS NOT NULL);

ALTER TABLE fulfillment.pick DROP CONSTRAINT uk_fulfillment_pick_order_batch;
ALTER TABLE fulfillment.pick ADD CONSTRAINT uk_fulfillment_pick_order_batch
    UNIQUE NULLS NOT DISTINCT (order_id, delivery_batch_id, redelivery_case_id, make_up_card_id, redelivery_released_at);

CREATE OR REPLACE FUNCTION fulfillment.check_pick_redelivery_case() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
DECLARE
    the_case RECORD;
BEGIN
    IF TG_OP = 'UPDATE' AND NEW.redelivery_released_at IS DISTINCT FROM OLD.redelivery_released_at THEN
        RAISE EXCEPTION 'pick %: the release it picks does not change', NEW.id USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.redelivery_case_id IS NULL THEN
        RETURN NEW;
    END IF;
    SELECT c.order_id, c.delivery_batch_id, c.status, c.released_at INTO the_case
      FROM ordering.delivery_failure_case c WHERE c.id = NEW.redelivery_case_id;
    IF NOT FOUND OR the_case.order_id <> NEW.order_id
        OR the_case.delivery_batch_id IS DISTINCT FROM NEW.delivery_batch_id THEN
        RAISE EXCEPTION 'pick % of order %: case % is not a delivery failure case of that order and batch', NEW.id,
            NEW.order_id, NEW.redelivery_case_id USING ERRCODE = 'check_violation';
    END IF;
    IF TG_OP = 'INSERT' THEN
        IF the_case.status <> 'REDELIVERY' OR the_case.released_at IS NULL THEN
            RAISE EXCEPTION 'pick % of order %: its delivery failure case is not released for redelivery', NEW.id,
                NEW.order_id USING ERRCODE = 'check_violation';
        END IF;
        NEW.redelivery_released_at := the_case.released_at;
    END IF;
    RETURN NEW;
END;
$$;

DROP TRIGGER tg_pick_redelivery_case ON fulfillment.pick;
CREATE TRIGGER tg_pick_redelivery_case
    BEFORE INSERT OR UPDATE OF redelivery_case_id, order_id, delivery_batch_id, redelivery_released_at
    ON fulfillment.pick
    FOR EACH ROW EXECUTE FUNCTION fulfillment.check_pick_redelivery_case();
