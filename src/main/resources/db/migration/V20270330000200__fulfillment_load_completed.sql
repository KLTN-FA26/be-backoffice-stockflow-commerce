-- =============================================================================
-- "Về kho": a trip back at its warehouse is COMPLETED (kltn-docs 09 §5.2, BR-55, XR-2, XR-4; delivery round P4, data
-- design P1a A2; owner decision q3 of P4, 11/12/2026). Module: fulfillment.
--
-- The driver taps "Về kho" once every shipment on the trip has its outcome: the RETURNED milestone
-- (V20270330000100) and the trip DISPATCHED → COMPLETED in one transaction; the vehicle and the driver are free again
-- (uk_dispatch_load_*_on_trip count ASSIGNED and DISPATCHED only, V20270329000100). The warehouse manager may do it on
-- the driver's behalf (GT-16) - also for a trip that left before vehicles were assigned and has no driver on the app
-- (q3: when the manager wants to, never by a migration; such a trip holds no vehicle or driver, so leaving it DISPATCHED
-- blocks nothing).
--
-- What changes:
--   1. dispatch_load: completed_at, completed_by, completed_on_behalf.
--   2. ck_dispatch_load_completed: COMPLETED <=> completed_at, with who; not before it left; on behalf only when
--      completed; a trip with no driver on the app (one of before) is completed only on behalf. Deviation from P1a A2
--      ("COMPLETED ⇒ a vehicle and a driver"): q3 lets the warehouse manager complete a trip of before, which has
--      neither - written down in docs/business-design/db-design/delivery-flow-redesign.md. ck_dispatch_load_vehicle
--      lets a load of the parcel shipping (no plan vehicle) be COMPLETED as it may be DISPATCHED.
--   3. tg_dispatch_load_completed: COMPLETED only from DISPATCHED, and only beside its RETURNED milestone (written
--      first, in the same transaction - tg_tracking_milestone_returned refuses the milestone at commit without the
--      trip COMPLETED, so the two stand or fall together); COMPLETED is final. The test-data escape hatch of
--      V20270329000100 (fulfillment.replay_history) lets a seed write a completed trip's history.
-- No existing row changes: nothing was COMPLETED before (V20270329000100 allowed the value, nothing wrote it).
-- =============================================================================

-- 1. -------------------------------------------------------------------------------------------------------------------
ALTER TABLE fulfillment.dispatch_load
    ADD COLUMN completed_at        timestamp with time zone,
    ADD COLUMN completed_by        uuid,
    ADD COLUMN completed_on_behalf boolean DEFAULT false NOT NULL;

-- 2. -------------------------------------------------------------------------------------------------------------------
ALTER TABLE fulfillment.dispatch_load
    ADD CONSTRAINT fk_dispatch_load_completed_by FOREIGN KEY (completed_by) REFERENCES identity.app_user (id),
    ADD CONSTRAINT ck_dispatch_load_completed CHECK (
        ((status = 'COMPLETED') = (completed_at IS NOT NULL))
        AND ((completed_at IS NULL) = (completed_by IS NULL))
        AND (completed_at IS NOT NULL OR NOT completed_on_behalf)
        AND (completed_at IS NULL OR completed_at >= dispatched_at)
        AND (status <> 'COMPLETED' OR driver_user_id IS NOT NULL OR completed_on_behalf));

-- A load with no plan vehicle is one of the parcel shipping removed by V20261108000400: DISPATCHED or CANCELLED - and,
-- completed on behalf (q3), COMPLETED.
ALTER TABLE fulfillment.dispatch_load DROP CONSTRAINT ck_dispatch_load_vehicle;
ALTER TABLE fulfillment.dispatch_load ADD CONSTRAINT ck_dispatch_load_vehicle CHECK (
    load_plan_vehicle_id IS NOT NULL OR status IN ('DISPATCHED', 'COMPLETED', 'CANCELLED'));

CREATE INDEX ix_dispatch_load_completed_by ON fulfillment.dispatch_load (completed_by) WHERE completed_by IS NOT NULL;
-- The driver's trips done (GET /driver/trips?scope=done): the last 30 days, newest first.
CREATE INDEX ix_dispatch_load_driver_completed ON fulfillment.dispatch_load (driver_user_id, completed_at DESC)
    WHERE status = 'COMPLETED';

-- 3. -------------------------------------------------------------------------------------------------------------------
CREATE FUNCTION fulfillment.check_load_completed() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    replaying boolean := coalesce(current_setting('fulfillment.replay_history', true), '') = 'on';
BEGIN
    IF replaying THEN
        RETURN NEW; -- a seed or a test fixture writing history on purpose (V20270329000100)
    END IF;
    IF TG_OP = 'UPDATE' AND OLD.status = 'COMPLETED' AND NEW.status IS DISTINCT FROM 'COMPLETED' THEN
        RAISE EXCEPTION 'tg_dispatch_load_completed: load % is back at its warehouse (COMPLETED): final', NEW.code
            USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.status = 'COMPLETED' AND (TG_OP = 'INSERT' OR OLD.status IS DISTINCT FROM 'COMPLETED') THEN
        IF TG_OP = 'INSERT' OR OLD.status <> 'DISPATCHED' THEN
            RAISE EXCEPTION 'tg_dispatch_load_completed: load % becomes COMPLETED only from DISPATCHED (BR-55)', NEW.code
                USING ERRCODE = 'check_violation';
        END IF;
        IF NOT EXISTS (SELECT 1 FROM fulfillment.tracking_milestone m
                        WHERE m.load_id = NEW.id AND m.milestone = 'RETURNED') THEN
            RAISE EXCEPTION 'tg_dispatch_load_completed: load % is COMPLETED by its RETURNED milestone ("Về kho", '
                'BR-55), recorded first in the same transaction', NEW.code USING ERRCODE = 'check_violation';
        END IF;
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_dispatch_load_completed BEFORE INSERT OR UPDATE OF status ON fulfillment.dispatch_load
    FOR EACH ROW EXECUTE FUNCTION fulfillment.check_load_completed();

COMMENT ON COLUMN fulfillment.dispatch_load.completed_at IS 'BR-55 "Về kho": when the trip was back at its warehouse with every shipment''s outcome - the time of its RETURNED milestone; by completed_by (the driver, or the warehouse manager when completed_on_behalf, GT-16).';
COMMENT ON COLUMN fulfillment.dispatch_load.completed_on_behalf IS 'GT-16: the warehouse manager tapped "Về kho" for the driver (also a trip of before, with no driver on the app - q3 of P4).';
