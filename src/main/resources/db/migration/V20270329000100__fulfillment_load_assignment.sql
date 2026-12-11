-- =============================================================================
-- A trip is given one of the company's own vehicles and drivers (kltn-docs 09 §4.2 step 6, §5.2, BR-42, BR-49, XR-2;
-- owner decisions 10/12/2026 and 11/12/2026, delivery round P2: q1 the handover of an assigned trip is part of it,
-- q2 the plate and the driver's name and phone are copied onto the trip when it is assigned, q3 a vehicle or a driver
-- is held by an ASSIGNED and by a DISPATCHED trip). Module: fulfillment.
--
-- Nothing is booked outside the system any more: the dispatcher picks a vehicle of the trip's warehouse, of the type
-- the load plan put the trip on and AVAILABLE, and a driver whose profile is at that warehouse and ACTIVE. The trip is
-- then ASSIGNED; unassigning it (a reason required) puts it back to PLANNED. Every assignment and unassignment is kept,
-- append-only, in load_assignment. A trip that came back to its warehouse will be COMPLETED (delivery round P4: the
-- value is allowed here, nothing writes it yet).
--
-- What changes, in order:
--   1. A live booked trip (VEHICLE_BOOKED) goes back to PLANNED, to be given a vehicle and a driver of the company
--      (09 §5.2, assumption of the XR-2 data migration). Its booking stays on the row, read-only - waybill number,
--      plate, driver, price, note, files - and is also written into its booking history (load_booking_cancellation),
--      because the assignment copies the vehicle's plate and the driver's name and phone over the row's.
--   2. dispatch_load: the statuses ASSIGNED and COMPLETED; vehicle_id, driver_user_id, assigned_at, assigned_by,
--      assignment_note; the CHECKs of an assignment; the CHECKs that tied a planned trip to no booking go (a trip
--      brought back by step 1 keeps it) and the trigger below freezes the booking columns instead; DISPATCHED needs
--      the assignment or, on a trip of before, the plate (ck_dispatch_load_dispatched, ck_dispatch_load_vehicle_booked,
--      ck_dispatch_load_dispatched_waybill).
--   3. BR-49: one vehicle, one driver per trip not back yet - partial unique indexes over ASSIGNED and DISPATCHED. A
--      trip that left before this change names no vehicle and holds nothing.
--   4. tg_dispatch_load_assignment: nothing moves into VEHICLE_BOOKED or LOADING (history: a LOADING trip of before is
--      still handed over); the booking columns are never written again; a trip becoming ASSIGNED, or given another
--      vehicle or driver while ASSIGNED, has a vehicle of its warehouse, AVAILABLE, of its plan vehicle's type, and a
--      driver profile of its warehouse, ACTIVE - reading both under a share lock, so a vehicle or a profile changed
--      at the same moment waits for this trip, and tg_vehicle_on_trip / tg_driver_profile_on_trip then see it.
--      The one way past the first two rules is a session that says it writes history on purpose -
--      SET fulfillment.replay_history = 'on' - as the test-data seeds (tools/db/seed) and the test fixtures of trips
--      booked before XR-2 do. The application never sets it.
--   5. A vehicle or a driver profile on an ASSIGNED or DISPATCHED trip is not stopped, sent to maintenance or moved
--      to another warehouse (tg_vehicle_on_trip, tg_driver_profile_on_trip; VEHICLE_ON_TRIP / DRIVER_ON_TRIP first in
--      the services).
--   6. load_assignment, append-only.
--   7. check_load_shipment (a shipment put on a manifest) knows ASSIGNED as an open trip.
-- Account checks (the driver's account ACTIVE, still assigned to the warehouse) span identity and stay in the service.
-- =============================================================================

-- 1. Booked trips back to PLANNED ------------------------------------------------------------------------------------
INSERT INTO fulfillment.load_booking_cancellation (id, load_id, waybill_no, vehicle_plate, driver_name, driver_phone,
                                                   booked_at, booked_by, cancelled_at, cancelled_by, reason,
                                                   booked_price, booking_note, version, created_at, created_by)
SELECT gen_random_uuid(), l.id, l.waybill_no, l.vehicle_plate, l.driver_name, l.driver_phone, l.booked_at,
       l.booked_by, NOW(), NULL,
       'Vehicles are no longer booked outside the system (XR-2, 10/12/2026): the trip is planned again, to be given '
           || 'a vehicle and a driver of the company',
       l.booked_price, l.booking_note, 0, NOW(), 'flyway'
  FROM fulfillment.dispatch_load l
 WHERE l.status = 'VEHICLE_BOOKED';

-- The CHECKs that kept a planned trip free of a booking go first: the trips brought back keep theirs, read-only.
ALTER TABLE fulfillment.dispatch_load
    DROP CONSTRAINT ck_dispatch_load_price_planned,
    DROP CONSTRAINT ck_dispatch_load_booking_note;

UPDATE fulfillment.dispatch_load
   SET status = 'PLANNED', version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE status = 'VEHICLE_BOOKED';

-- 2. The assignment on the trip ---------------------------------------------------------------------------------------
ALTER TABLE fulfillment.dispatch_load
    ADD COLUMN vehicle_id       uuid,
    ADD COLUMN driver_user_id   uuid,
    ADD COLUMN assigned_at      timestamp with time zone,
    ADD COLUMN assigned_by      uuid,
    ADD COLUMN assignment_note  character varying(500);

ALTER TABLE fulfillment.dispatch_load
    DROP CONSTRAINT ck_dispatch_load_status,
    ADD CONSTRAINT ck_dispatch_load_status CHECK (status IN ('PLANNED', 'ASSIGNED', 'VEHICLE_BOOKED', 'LOADING',
                                                             'DISPATCHED', 'COMPLETED', 'CANCELLED')),
    ADD CONSTRAINT fk_dispatch_load_vehicle FOREIGN KEY (vehicle_id) REFERENCES fulfillment.vehicle (id),
    ADD CONSTRAINT fk_dispatch_load_driver FOREIGN KEY (driver_user_id)
        REFERENCES fulfillment.driver_profile (user_id),
    ADD CONSTRAINT fk_dispatch_load_assigned_by FOREIGN KEY (assigned_by) REFERENCES identity.app_user (id),
    -- The assignment comes whole: a vehicle, a driver, when and by whom; a note only with it.
    ADD CONSTRAINT ck_dispatch_load_assignment_whole CHECK (
        (vehicle_id IS NULL) = (driver_user_id IS NULL)
        AND (vehicle_id IS NULL) = (assigned_at IS NULL)
        AND (assigned_at IS NULL) = (assigned_by IS NULL)
        AND (assignment_note IS NULL OR vehicle_id IS NOT NULL)),
    -- ASSIGNED is a vehicle and a driver, their plate and name copied onto the trip (q2); a trip not yet assigned, or
    -- of the legacy statuses, names none (unassigning clears it).
    ADD CONSTRAINT ck_dispatch_load_assigned CHECK (
        (status <> 'ASSIGNED' OR (vehicle_id IS NOT NULL AND vehicle_plate IS NOT NULL AND driver_name IS NOT NULL))
        AND (status NOT IN ('PLANNED', 'VEHICLE_BOOKED', 'LOADING') OR vehicle_id IS NULL));

-- DISPATCHED: who, something on it, and the vehicle and driver - or, on a trip of before, its plate. COMPLETED comes
-- after DISPATCHED (round P4) and keeps what it left with.
ALTER TABLE fulfillment.dispatch_load DROP CONSTRAINT ck_dispatch_load_dispatched;
ALTER TABLE fulfillment.dispatch_load ADD CONSTRAINT ck_dispatch_load_dispatched CHECK (
    ((status IN ('DISPATCHED', 'COMPLETED')) = (dispatched_at IS NOT NULL))
    AND (status NOT IN ('DISPATCHED', 'COMPLETED')
         OR (dispatched_by IS NOT NULL AND shipment_count > 0 AND package_count > 0
             AND ((vehicle_id IS NOT NULL AND driver_user_id IS NOT NULL) OR vehicle_plate IS NOT NULL))));

-- A plan's trip that left was booked (before) or assigned (now).
ALTER TABLE fulfillment.dispatch_load DROP CONSTRAINT ck_dispatch_load_vehicle_booked;
ALTER TABLE fulfillment.dispatch_load ADD CONSTRAINT ck_dispatch_load_vehicle_booked CHECK (
    load_plan_vehicle_id IS NULL
    OR status NOT IN ('VEHICLE_BOOKED', 'LOADING', 'DISPATCHED', 'COMPLETED')
    OR booked_at IS NOT NULL
    OR (status IN ('DISPATCHED', 'COMPLETED') AND assigned_at IS NOT NULL));

-- The waybill number was required of a trip that left; an assigned trip has its trip code instead (BR-23, BR-24).
-- NOT VALID as it was: trips of the parcel shipping removed (V20261108000400) left with none.
ALTER TABLE fulfillment.dispatch_load DROP CONSTRAINT ck_dispatch_load_dispatched_waybill;
ALTER TABLE fulfillment.dispatch_load ADD CONSTRAINT ck_dispatch_load_dispatched_waybill CHECK (
    status NOT IN ('DISPATCHED', 'COMPLETED') OR waybill_no IS NOT NULL OR vehicle_id IS NOT NULL) NOT VALID;

-- 3. BR-49: a vehicle, a driver on one trip not back yet ---------------------------------------------------------------
CREATE UNIQUE INDEX uk_dispatch_load_vehicle_on_trip ON fulfillment.dispatch_load (vehicle_id)
    WHERE status IN ('ASSIGNED', 'DISPATCHED');
CREATE UNIQUE INDEX uk_dispatch_load_driver_on_trip ON fulfillment.dispatch_load (driver_user_id)
    WHERE status IN ('ASSIGNED', 'DISPATCHED');
CREATE INDEX ix_dispatch_load_vehicle ON fulfillment.dispatch_load (vehicle_id) WHERE vehicle_id IS NOT NULL;
CREATE INDEX ix_dispatch_load_driver ON fulfillment.dispatch_load (driver_user_id) WHERE driver_user_id IS NOT NULL;
CREATE INDEX ix_dispatch_load_assigned_by ON fulfillment.dispatch_load (assigned_by) WHERE assigned_by IS NOT NULL;

-- 4. The trip's own trigger ---------------------------------------------------------------------------------------------
CREATE FUNCTION fulfillment.check_load_assignment() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    v         fulfillment.vehicle%ROWTYPE;
    d         fulfillment.driver_profile%ROWTYPE;
    plan_type uuid;
    replaying boolean := coalesce(current_setting('fulfillment.replay_history', true), '') = 'on';
BEGIN
    IF replaying THEN
        -- A seed or a test fixture writing the history of trips booked before XR-2, on purpose (see the header).
        NULL;
    ELSIF NEW.status IN ('VEHICLE_BOOKED', 'LOADING')
       AND (TG_OP = 'INSERT' OR OLD.status IS DISTINCT FROM NEW.status) THEN
        RAISE EXCEPTION 'tg_dispatch_load_assignment: load % cannot become % - vehicles are assigned, not booked (XR-2)',
            NEW.code, NEW.status USING ERRCODE = 'check_violation';
    END IF;
    IF replaying THEN
        NULL;
    ELSIF TG_OP = 'INSERT' THEN
        IF NEW.booked_at IS NOT NULL OR NEW.booked_by IS NOT NULL OR NEW.booked_price IS NOT NULL
           OR NEW.booked_price_at IS NOT NULL OR NEW.booking_note IS NOT NULL OR NEW.waybill_no IS NOT NULL
           OR NEW.booking_cancelled_at IS NOT NULL OR NEW.booking_cancelled_by IS NOT NULL
           OR NEW.booking_cancel_reason IS NOT NULL THEN
            RAISE EXCEPTION 'tg_dispatch_load_assignment: load % is born with a booking - bookings are history (XR-2)',
                NEW.code USING ERRCODE = 'check_violation';
        END IF;
    ELSIF (NEW.booked_at, NEW.booked_by, NEW.booked_price, NEW.booked_price_at, NEW.booking_note, NEW.waybill_no,
           NEW.booking_cancelled_at, NEW.booking_cancelled_by, NEW.booking_cancel_reason)
          IS DISTINCT FROM
          (OLD.booked_at, OLD.booked_by, OLD.booked_price, OLD.booked_price_at, OLD.booking_note, OLD.waybill_no,
           OLD.booking_cancelled_at, OLD.booking_cancelled_by, OLD.booking_cancel_reason) THEN
        RAISE EXCEPTION 'tg_dispatch_load_assignment: the booking of load % is read-only history (XR-2)', NEW.code
            USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.status = 'ASSIGNED'
       AND (TG_OP = 'INSERT' OR OLD.status IS DISTINCT FROM 'ASSIGNED'
            OR NEW.vehicle_id IS DISTINCT FROM OLD.vehicle_id
            OR NEW.driver_user_id IS DISTINCT FROM OLD.driver_user_id) THEN
        SELECT * INTO v FROM fulfillment.vehicle WHERE id = NEW.vehicle_id FOR SHARE;
        SELECT * INTO d FROM fulfillment.driver_profile WHERE user_id = NEW.driver_user_id FOR SHARE;
        SELECT pv.vehicle_type_id INTO plan_type
          FROM fulfillment.load_plan_vehicle pv WHERE pv.id = NEW.load_plan_vehicle_id;
        IF v.id IS NULL OR v.warehouse_id <> NEW.warehouse_id OR v.status <> 'AVAILABLE'
           OR v.vehicle_type_id IS DISTINCT FROM plan_type THEN
            RAISE EXCEPTION 'tg_dispatch_load_assignment: vehicle % is not an AVAILABLE vehicle of load %''s warehouse '
                'and plan vehicle type', v.plate, NEW.code USING ERRCODE = 'check_violation';
        END IF;
        IF d.id IS NULL OR d.warehouse_id <> NEW.warehouse_id OR d.status <> 'ACTIVE' THEN
            RAISE EXCEPTION 'tg_dispatch_load_assignment: driver % has no ACTIVE profile at load %''s warehouse',
                NEW.driver_user_id, NEW.code USING ERRCODE = 'check_violation';
        END IF;
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_dispatch_load_assignment BEFORE INSERT OR UPDATE ON fulfillment.dispatch_load
    FOR EACH ROW EXECUTE FUNCTION fulfillment.check_load_assignment();

-- 5. A vehicle or a driver on a trip stays as the trip needs it -----------------------------------------------------------
CREATE FUNCTION fulfillment.check_vehicle_on_trip() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    trip text;
BEGIN
    IF NEW.status IS DISTINCT FROM OLD.status OR NEW.warehouse_id IS DISTINCT FROM OLD.warehouse_id
       OR NEW.vehicle_type_id IS DISTINCT FROM OLD.vehicle_type_id THEN
        SELECT l.code INTO trip FROM fulfillment.dispatch_load l
         WHERE l.vehicle_id = NEW.id AND l.status IN ('ASSIGNED', 'DISPATCHED') LIMIT 1;
        IF trip IS NOT NULL AND (NEW.status <> 'AVAILABLE' OR NEW.warehouse_id IS DISTINCT FROM OLD.warehouse_id
                                 OR NEW.vehicle_type_id IS DISTINCT FROM OLD.vehicle_type_id) THEN
            RAISE EXCEPTION 'tg_vehicle_on_trip: vehicle % is on trip %', NEW.plate, trip
                USING ERRCODE = 'check_violation';
        END IF;
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_vehicle_on_trip BEFORE UPDATE ON fulfillment.vehicle
    FOR EACH ROW EXECUTE FUNCTION fulfillment.check_vehicle_on_trip();

CREATE FUNCTION fulfillment.check_driver_profile_on_trip() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    trip text;
BEGIN
    IF NEW.status IS DISTINCT FROM OLD.status OR NEW.warehouse_id IS DISTINCT FROM OLD.warehouse_id
       OR NEW.user_id IS DISTINCT FROM OLD.user_id THEN
        SELECT l.code INTO trip FROM fulfillment.dispatch_load l
         WHERE l.driver_user_id = OLD.user_id AND l.status IN ('ASSIGNED', 'DISPATCHED') LIMIT 1;
        IF trip IS NOT NULL AND (NEW.status <> 'ACTIVE' OR NEW.warehouse_id IS DISTINCT FROM OLD.warehouse_id
                                 OR NEW.user_id IS DISTINCT FROM OLD.user_id) THEN
            RAISE EXCEPTION 'tg_driver_profile_on_trip: driver % is on trip %', OLD.user_id, trip
                USING ERRCODE = 'check_violation';
        END IF;
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_driver_profile_on_trip BEFORE UPDATE ON fulfillment.driver_profile
    FOR EACH ROW EXECUTE FUNCTION fulfillment.check_driver_profile_on_trip();

-- 6. The history of assignments ----------------------------------------------------------------------------------------
CREATE TABLE fulfillment.load_assignment (
    id               uuid                     NOT NULL,
    load_id          uuid                     NOT NULL,
    action           character varying(16)    NOT NULL,
    vehicle_id       uuid,
    driver_user_id   uuid,
    vehicle_plate    character varying(20),
    driver_name      character varying(120),
    driver_phone     character varying(32),
    note             character varying(500),
    reason           character varying(500),
    acted_by         uuid                     NOT NULL,
    acted_at         timestamp with time zone NOT NULL,
    version          bigint                   DEFAULT 0 NOT NULL,
    created_at       timestamp with time zone DEFAULT now() NOT NULL,
    created_by       character varying(100),
    last_modified_at timestamp with time zone,
    last_modified_by character varying(100),
    CONSTRAINT pk_load_assignment PRIMARY KEY (id),
    CONSTRAINT ck_load_assignment_action CHECK (action IN ('ASSIGN', 'UNASSIGN')),
    -- An assignment names its vehicle and driver as they were copied onto the trip; no reason.
    CONSTRAINT ck_load_assignment_assign CHECK (action <> 'ASSIGN'
        OR (vehicle_id IS NOT NULL AND driver_user_id IS NOT NULL AND vehicle_plate IS NOT NULL
            AND driver_name IS NOT NULL AND reason IS NULL)),
    -- An unassignment says why (BR-49), and names the vehicle and driver it let go; no note.
    CONSTRAINT ck_load_assignment_unassign CHECK (action <> 'UNASSIGN'
        OR (reason IS NOT NULL AND btrim(reason) <> '' AND note IS NULL)),
    CONSTRAINT fk_load_assignment_load FOREIGN KEY (load_id) REFERENCES fulfillment.dispatch_load (id),
    CONSTRAINT fk_load_assignment_vehicle FOREIGN KEY (vehicle_id) REFERENCES fulfillment.vehicle (id),
    CONSTRAINT fk_load_assignment_driver FOREIGN KEY (driver_user_id) REFERENCES fulfillment.driver_profile (user_id),
    CONSTRAINT fk_load_assignment_acted_by FOREIGN KEY (acted_by) REFERENCES identity.app_user (id)
);

CREATE INDEX ix_load_assignment_load ON fulfillment.load_assignment (load_id, acted_at DESC, id DESC);
CREATE INDEX ix_load_assignment_vehicle ON fulfillment.load_assignment (vehicle_id) WHERE vehicle_id IS NOT NULL;
CREATE INDEX ix_load_assignment_driver ON fulfillment.load_assignment (driver_user_id)
    WHERE driver_user_id IS NOT NULL;
CREATE INDEX ix_load_assignment_acted_by ON fulfillment.load_assignment (acted_by);

CREATE TRIGGER trg_load_assignment_append_only BEFORE UPDATE OR DELETE ON fulfillment.load_assignment
    FOR EACH ROW EXECUTE FUNCTION platform.append_only();

COMMENT ON TABLE fulfillment.load_assignment IS 'Every assignment of a vehicle and a driver of the company to a trip and every unassignment (kltn-docs 09 BR-49, XR-2): who, when, the vehicle and driver as copied onto the trip, the note or the reason (required to unassign). Append-only.';
COMMENT ON COLUMN fulfillment.dispatch_load.vehicle_id IS 'XR-2: the company''s vehicle assigned to the trip; its plate is copied into vehicle_plate at the assignment (q2). NULL while PLANNED and on trips of before.';
COMMENT ON COLUMN fulfillment.dispatch_load.driver_user_id IS 'XR-2: the driver (account with a driver profile) assigned; name and phone copied into driver_name / driver_phone at the assignment (q2).';
COMMENT ON COLUMN fulfillment.dispatch_load.waybill_no IS 'History (XR-2, 10/12/2026): the waybill number of a vehicle booked before vehicles were assigned; read-only, never written again. A trip''s one code is dispatch_load.code (BR-24).';

-- 7. An assigned trip is open: a shipment may go on its manifest -------------------------------------------------------
CREATE OR REPLACE FUNCTION fulfillment.check_load_shipment() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    s fulfillment.shipment%ROWTYPE;
    l fulfillment.dispatch_load%ROWTYPE;
    plan_id UUID;
BEGIN
    IF NOT NEW.active OR (TG_OP = 'UPDATE' AND OLD.active) THEN
        RETURN NEW;
    END IF;
    SELECT * INTO l FROM fulfillment.dispatch_load WHERE id = NEW.load_id;
    IF l.status NOT IN ('PLANNED', 'ASSIGNED', 'VEHICLE_BOOKED', 'LOADING') THEN
        RAISE EXCEPTION 'load % is %', l.code, l.status USING ERRCODE = 'check_violation';
    END IF;
    SELECT * INTO s FROM fulfillment.shipment WHERE id = NEW.shipment_id;
    IF s.status <> 'READY_TO_DISPATCH' THEN
        RAISE EXCEPTION 'shipment % is %, not waiting for dispatch', s.code, s.status USING ERRCODE = 'check_violation';
    END IF;
    IF s.warehouse_id <> l.warehouse_id THEN
        RAISE EXCEPTION 'shipment % does not belong on load %', s.code, l.code USING ERRCODE = 'check_violation';
    END IF;
    SELECT v.load_plan_id INTO plan_id FROM fulfillment.load_plan_vehicle v WHERE v.id = l.load_plan_vehicle_id;
    IF EXISTS (SELECT 1 FROM fulfillment.dispatch_load_shipment o
                 JOIN fulfillment.dispatch_load ol ON ol.id = o.load_id
                 LEFT JOIN fulfillment.load_plan_vehicle ov ON ov.id = ol.load_plan_vehicle_id
                WHERE o.shipment_id = NEW.shipment_id AND o.active AND o.load_id <> NEW.load_id
                  AND ov.load_plan_id IS DISTINCT FROM plan_id) THEN
        RAISE EXCEPTION 'shipment % is on a load of another plan than load %', s.code, l.code
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;
