-- =============================================================================
-- The journey milestones the driver taps on the app (kltn-docs 09 §4.5, BR-51, XR-4; delivery round P4, data design
-- P1a B; owner decision q2 of P5, 11/12/2026: no redelivery on the spot, so ARRIVED is once per shipment, no
-- attempt number). Module: fulfillment.
--
-- The warehouse manager no longer types what a carrier said (PICKED_UP / IN_TRANSIT, 02/12/2026, BR-36): the driver of
-- the trip taps DEPARTED (left the warehouse, per trip, after the handover), ARRIVED (at the delivery point, per
-- shipment, once) and RETURNED (back at the warehouse, per trip, which makes the trip COMPLETED - V20270330000200).
-- The warehouse manager may tap them instead, with a note (GT-16): entered_on_behalf. The time is when it was tapped
-- (recorded_at); carrier_reported_at stays on the rows of before only. Append-only, as before.
--
-- What changes:
--   1. shipment_id (ARRIVED only, FK to the shipment), entered_on_behalf, note; carrier_reported_at nullable.
--   2. The kinds: DEPARTED, ARRIVED, RETURNED, and PICKED_UP / IN_TRANSIT of before (read-only: the trigger refuses a
--      new one). ARRIVED <=> a shipment; carrier_reported_at <=> a milestone of before; a new milestone names who
--      tapped it; one entered on behalf says why.
--   3. uk_tracking_milestone (load_id, milestone) becomes partial - once per trip for DEPARTED, RETURNED and the kinds
--      of before - and ARRIVED is once per shipment (uk_tracking_milestone_arrived).
--   4. tg_tracking_milestone_journey (BEFORE INSERT): nothing of before written again (the escape hatch of
--      V20270329000100, SET fulfillment.replay_history = 'on', lets the test-data seeds and fixtures write history);
--      a new milestone only on a trip that is out (DISPATCHED); ARRIVED and RETURNED only after DEPARTED; ARRIVED for a
--      shipment on the trip's manifest that has no outcome yet; RETURNED only once no shipment on the trip waits for
--      its outcome (BR-55). The service checks each first with its own error code (Journey).
--   5. tg_tracking_milestone_returned (deferred to commit): a RETURNED milestone stands only beside its trip
--      COMPLETED - the other half is V20270330000200's tg_dispatch_load_completed.
-- No existing row changes: every milestone of before is PICKED_UP or IN_TRANSIT with its carrier time.
-- =============================================================================

-- 1. -------------------------------------------------------------------------------------------------------------------
ALTER TABLE fulfillment.tracking_milestone
    ADD COLUMN shipment_id       uuid,
    ADD COLUMN entered_on_behalf boolean DEFAULT false NOT NULL,
    ADD COLUMN note              character varying(500),
    ALTER COLUMN carrier_reported_at DROP NOT NULL;

-- 2. and 3. ------------------------------------------------------------------------------------------------------------
ALTER TABLE fulfillment.tracking_milestone
    DROP CONSTRAINT ck_tracking_milestone_kind,
    DROP CONSTRAINT uk_tracking_milestone;

ALTER TABLE fulfillment.tracking_milestone
    ADD CONSTRAINT ck_tracking_milestone_kind
        CHECK (milestone IN ('DEPARTED', 'ARRIVED', 'RETURNED', 'PICKED_UP', 'IN_TRANSIT')),
    -- ARRIVED is a shipment's (BR-51); DEPARTED and RETURNED, and the milestones of before, are the trip's.
    ADD CONSTRAINT ck_tracking_milestone_shipment CHECK ((milestone = 'ARRIVED') = (shipment_id IS NOT NULL)),
    -- A carrier's time is a milestone of before; the driver's milestone is the moment it was tapped (recorded_at).
    ADD CONSTRAINT ck_tracking_milestone_reported
        CHECK ((milestone IN ('PICKED_UP', 'IN_TRANSIT')) = (carrier_reported_at IS NOT NULL)),
    -- Someone tapped it: the driver, or the warehouse manager on the driver's behalf (only the rows the carrier's
    -- webhook wrote before 2026-12-02 have nobody).
    ADD CONSTRAINT ck_tracking_milestone_recorder
        CHECK (milestone IN ('PICKED_UP', 'IN_TRANSIT') OR recorded_by IS NOT NULL),
    -- GT-16: entered on behalf of the driver says why; never a milestone of before.
    ADD CONSTRAINT ck_tracking_milestone_on_behalf CHECK (NOT entered_on_behalf
        OR (note IS NOT NULL AND btrim(note) <> '' AND milestone NOT IN ('PICKED_UP', 'IN_TRANSIT'))),
    ADD CONSTRAINT fk_tracking_milestone_shipment FOREIGN KEY (shipment_id) REFERENCES fulfillment.shipment (id);

-- Once per trip: DEPARTED, RETURNED and the milestones of before (the name of the constraint it replaces, so the
-- refusals read as before).
CREATE UNIQUE INDEX uk_tracking_milestone ON fulfillment.tracking_milestone (load_id, milestone)
    WHERE milestone IN ('DEPARTED', 'RETURNED', 'PICKED_UP', 'IN_TRANSIT');
-- Once per shipment: ARRIVED (no redelivery on the spot - q2 of P5). Also the index of fk_tracking_milestone_shipment.
CREATE UNIQUE INDEX uk_tracking_milestone_arrived ON fulfillment.tracking_milestone (shipment_id)
    WHERE milestone = 'ARRIVED';
-- The journey of a trip, read in order.
CREATE INDEX ix_tracking_milestone_load ON fulfillment.tracking_milestone (load_id, recorded_at, id);

-- 4. -------------------------------------------------------------------------------------------------------------------
CREATE FUNCTION fulfillment.check_tracking_milestone() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    l         fulfillment.dispatch_load%ROWTYPE;
    s         fulfillment.shipment%ROWTYPE;
    waiting   text;
    replaying boolean := coalesce(current_setting('fulfillment.replay_history', true), '') = 'on';
BEGIN
    IF NEW.milestone IN ('PICKED_UP', 'IN_TRANSIT') THEN
        IF replaying THEN
            -- A seed or a test fixture writing the journey of a trip of before, on purpose (V20270329000100).
            RETURN NEW;
        END IF;
        RAISE EXCEPTION 'tg_tracking_milestone_journey: % is a milestone of before (BR-36): read-only - the driver taps '
            'DEPARTED, ARRIVED and RETURNED (BR-51)', NEW.milestone USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.milestone NOT IN ('DEPARTED', 'ARRIVED', 'RETURNED') THEN
        RETURN NEW; -- ck_tracking_milestone_kind says what it is not
    END IF;
    SELECT * INTO l FROM fulfillment.dispatch_load WHERE id = NEW.load_id;
    IF l.id IS NULL THEN
        RETURN NEW; -- fk_tracking_milestone_load
    END IF;
    IF l.status <> 'DISPATCHED' THEN
        RAISE EXCEPTION 'tg_tracking_milestone_journey: load % is %: a milestone of the journey is recorded while the '
            'vehicle is out (DISPATCHED)', l.code, l.status USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.milestone IN ('ARRIVED', 'RETURNED')
       AND NOT EXISTS (SELECT 1 FROM fulfillment.tracking_milestone m
                        WHERE m.load_id = NEW.load_id AND m.milestone = 'DEPARTED') THEN
        RAISE EXCEPTION 'tg_tracking_milestone_journey: load % has not departed: % comes after DEPARTED', l.code,
            NEW.milestone USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.milestone = 'ARRIVED' THEN
        IF NOT EXISTS (SELECT 1 FROM fulfillment.dispatch_load_shipment m
                        WHERE m.load_id = NEW.load_id AND m.shipment_id = NEW.shipment_id AND m.active) THEN
            RAISE EXCEPTION 'tg_tracking_milestone_journey: shipment % is not on load %', NEW.shipment_id, l.code
                USING ERRCODE = 'check_violation';
        END IF;
        SELECT * INTO s FROM fulfillment.shipment WHERE id = NEW.shipment_id;
        IF s.status NOT IN ('READY_TO_DISPATCH', 'HANDED_OVER') THEN
            RAISE EXCEPTION 'tg_tracking_milestone_journey: shipment % is % already: it arrived before its outcome',
                s.code, s.status USING ERRCODE = 'check_violation';
        END IF;
    END IF;
    IF NEW.milestone = 'RETURNED' THEN
        SELECT string_agg(s2.code, ', ' ORDER BY s2.code) INTO waiting
          FROM fulfillment.dispatch_load_shipment m
          JOIN fulfillment.shipment s2 ON s2.id = m.shipment_id
         WHERE m.load_id = NEW.load_id AND m.active AND s2.status IN ('READY_TO_DISPATCH', 'HANDED_OVER');
        IF waiting IS NOT NULL THEN
            RAISE EXCEPTION 'tg_tracking_milestone_journey: load % is back while shipment(s) % wait for an outcome '
                '(BR-55)', l.code, waiting USING ERRCODE = 'check_violation';
        END IF;
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_tracking_milestone_journey BEFORE INSERT ON fulfillment.tracking_milestone
    FOR EACH ROW EXECUTE FUNCTION fulfillment.check_tracking_milestone();

-- 5. -------------------------------------------------------------------------------------------------------------------
CREATE FUNCTION fulfillment.check_tracking_milestone_returned() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    l fulfillment.dispatch_load%ROWTYPE;
BEGIN
    SELECT * INTO l FROM fulfillment.dispatch_load WHERE id = NEW.load_id;
    IF l.status IS DISTINCT FROM 'COMPLETED' THEN
        RAISE EXCEPTION 'tg_tracking_milestone_returned: load % is back (RETURNED) but %, not COMPLETED (BR-55)',
            l.code, l.status USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER tg_tracking_milestone_returned AFTER INSERT ON fulfillment.tracking_milestone
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (NEW.milestone = 'RETURNED') EXECUTE FUNCTION fulfillment.check_tracking_milestone_returned();

COMMENT ON TABLE fulfillment.tracking_milestone IS 'The journey of a trip (kltn-docs 09 §4.5, BR-51, XR-4): DEPARTED (left the warehouse) and RETURNED (back, the trip COMPLETED, BR-55) once per trip, ARRIVED (at the delivery point) once per shipment - tapped by the trip''s driver on the app, or by the warehouse manager on the driver''s behalf with a note (GT-16). PICKED_UP / IN_TRANSIT are the milestones a warehouse manager typed from what a carrier said before (BR-36), read-only. Append-only; a milestone moves no shipment or order.';
COMMENT ON COLUMN fulfillment.tracking_milestone.recorded_at IS 'When it was tapped - the time of a DEPARTED, ARRIVED or RETURNED milestone (BR-51: "thời điểm là lúc bấm"); on a milestone of before, when the warehouse manager typed it.';
COMMENT ON COLUMN fulfillment.tracking_milestone.carrier_reported_at IS 'History: when the carrier said a milestone of before happened, as typed; NULL on the driver''s milestones.';
COMMENT ON COLUMN fulfillment.tracking_milestone.shipment_id IS 'ARRIVED only: the shipment whose delivery point the vehicle reached (once per shipment).';
COMMENT ON COLUMN fulfillment.tracking_milestone.entered_on_behalf IS 'GT-16: the warehouse manager tapped it for the driver (recorded_by is the manager), with note saying why.';
