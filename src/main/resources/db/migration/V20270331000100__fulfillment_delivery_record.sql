-- =============================================================================
-- The driver records each shipment's delivery once, on the app (kltn-docs 09 §4.3 steps 1-5, §5.1, BR-28, BR-50,
-- BR-55; XR-3; delivery round P5, data design P1a C1, C2; owner decisions q1-q3 of P5, 11/12/2026). Module: fulfillment.
--
-- One delivery record per shipment (q2: no redelivery on the spot, so no attempt number): what the driver - or the
-- warehouse manager entering it from the paper on the driver's behalf (GT-16) - recorded at the delivery point, written
-- once, append-only. A wrong record is corrected by the warehouse manager later (P6, delivery_outcome_correction); the
-- record itself never changes. The carton outcomes, the photos and the transport incidents of a record are
-- V20270331000200 ... V20270331000400; the last of them checks a record is complete when its transaction commits.
--
-- What changes:
--   1. shipment: the status DELIVERED_WITH_EXCEPTIONS ("Đã giao, có ngoại lệ", 09 §5.1) wherever the outcomes are
--      listed; delivered_on (the Vietnam day the driver recorded the delivery - the delivery date and the invoice date,
--      21 §4.1); the failure reason VEHICLE_ISSUE. The reasons LOST, DAMAGED (and LATE, which this schema never had)
--      are retired as reasons a delivery is recorded failed with (09 §4.3 step 5, GT-1, GT-2): a missing or damaged
--      carton is a carton outcome plus a transport incident now. Rows that carry them stay, read-only; the warehouse
--      manager's failure-reason correction of an old failure still takes them until P6/P7 rework it
--      (tg_shipment_failure_reason_retired refuses them only on an outcome recorded from HANDED_OVER).
--      The same reason set is widened on every table that copies a shipment's failure reason in this schema
--      (failure_reason_correction, delivery_outcome_correction); ordering follows in V20270331000500.
--   2. delivery_record, unique per shipment, append-only. Its rules at insert (tg_delivery_record_check): the shipment
--      is still HANDED_OVER (one record per shipment) and on the manifest of the trip named, which is out
--      (DISPATCHED - not back, BR-55); the ARRIVED milestone named is the shipment's; a new record never carries a
--      retired reason; OTHER says what it was; a record entered on behalf says why (GT-16).
--   3. tg_shipment_outcome_recorded (deferred to commit): a shipment moved from HANDED_OVER to an outcome has its
--      delivery record, of that result - the two are written in one transaction (record first: the record checks the
--      shipment is still HANDED_OVER). The test-data escape hatch of V20270329000100 (fulfillment.replay_history)
--      lets a seed or a fixture write history.
--   4. Backfill: every shipment that already has an outcome (DELIVERED, DELIVERY_FAILED, RETURNED - a RETURNED one
--      failed first) gets the record of it, entered_on_behalf (the warehouse manager typed it from what the carrier
--      said), recorded by and at the shipment's outcome, delivered_on the Vietnam day of a delivery; a failure with no
--      reason on record (a return the carrier reported before reasons existed) is OTHER. Its proofs of delivery
--      (shipment_pod_file without a correction) are tied to it in V20270331000400. The status a correction left is the
--      one recorded: the record says what the shipment came to, not what was typed first.
-- =============================================================================

-- 1. shipment -----------------------------------------------------------------------------------------------------------
ALTER TABLE fulfillment.shipment ADD COLUMN delivered_on date;

ALTER TABLE fulfillment.shipment
    DROP CONSTRAINT ck_shipment_status,
    DROP CONSTRAINT ck_shipment_failure,
    DROP CONSTRAINT ck_shipment_handed_over,
    DROP CONSTRAINT ck_shipment_handed_over_load,
    DROP CONSTRAINT ck_shipment_outcome;

ALTER TABLE fulfillment.shipment
    ADD CONSTRAINT ck_shipment_status CHECK (status IN ('READY_TO_DISPATCH', 'HANDED_OVER', 'DELIVERED',
        'DELIVERED_WITH_EXCEPTIONS', 'DELIVERY_FAILED', 'RETURNED', 'CANCELLED')),
    ADD CONSTRAINT ck_shipment_failure CHECK ((status <> 'DELIVERY_FAILED' OR failure_reason IS NOT NULL)
        AND (failure_reason IS NULL OR failure_reason IN ('CUSTOMER_ABSENT', 'REFUSED', 'WRONG_ADDRESS',
            'VEHICLE_ISSUE', 'LOST', 'DAMAGED', 'OTHER'))),
    ADD CONSTRAINT ck_shipment_handed_over CHECK (status NOT IN ('HANDED_OVER', 'DELIVERED',
        'DELIVERED_WITH_EXCEPTIONS', 'DELIVERY_FAILED', 'RETURNED') OR handed_over_at IS NOT NULL),
    ADD CONSTRAINT ck_shipment_handed_over_load CHECK (status NOT IN ('HANDED_OVER', 'DELIVERED',
        'DELIVERED_WITH_EXCEPTIONS', 'DELIVERY_FAILED', 'RETURNED')
        OR whole_order_handover
        OR (load_id IS NOT NULL AND handed_over_by IS NOT NULL)),
    ADD CONSTRAINT ck_shipment_outcome CHECK (status NOT IN ('DELIVERED', 'DELIVERED_WITH_EXCEPTIONS',
        'DELIVERY_FAILED', 'RETURNED') OR outcome_at IS NOT NULL),
    -- The delivery day goes with a delivery only (a row written with a delivery before this column has none).
    ADD CONSTRAINT ck_shipment_delivered_on CHECK (delivered_on IS NULL
        OR status IN ('DELIVERED', 'DELIVERED_WITH_EXCEPTIONS')),
    -- The partly delivered shipment has a day, always (no row had the status before).
    ADD CONSTRAINT ck_shipment_exceptions_delivered_on CHECK (status <> 'DELIVERED_WITH_EXCEPTIONS'
        OR delivered_on IS NOT NULL);

UPDATE fulfillment.shipment
   SET delivered_on = (outcome_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date
 WHERE status = 'DELIVERED' AND outcome_at IS NOT NULL;

COMMENT ON COLUMN fulfillment.shipment.delivered_on IS 'The Vietnam day the delivery was recorded (09 §4.3 step 1: the delivery date, which is the invoice date - 21 §4.1); DELIVERED and DELIVERED_WITH_EXCEPTIONS only. Backfilled from outcome_at for the deliveries of before.';

-- The timeline keeps the new status too.
ALTER TABLE fulfillment.shipment_event ALTER COLUMN status TYPE varchar(32);
ALTER TABLE fulfillment.shipment_event DROP CONSTRAINT ck_shipment_event_status;
ALTER TABLE fulfillment.shipment_event ADD CONSTRAINT ck_shipment_event_status CHECK (status IN ('LABEL_CREATED',
    'READY_TO_DISPATCH', 'HANDED_OVER', 'IN_TRANSIT', 'OUT_FOR_DELIVERY', 'DELIVERY_FAILED', 'RETURNING', 'DELIVERED',
    'DELIVERED_WITH_EXCEPTIONS', 'RETURNED', 'EXCEPTION', 'CANCELLED'));

-- The tables copying a shipment's failure reason take VEHICLE_ISSUE too.
ALTER TABLE fulfillment.failure_reason_correction DROP CONSTRAINT ck_failure_reason_correction_reasons;
ALTER TABLE fulfillment.failure_reason_correction ADD CONSTRAINT ck_failure_reason_correction_reasons CHECK (
    from_reason IN ('CUSTOMER_ABSENT', 'REFUSED', 'WRONG_ADDRESS', 'VEHICLE_ISSUE', 'LOST', 'DAMAGED', 'OTHER')
    AND to_reason IN ('CUSTOMER_ABSENT', 'REFUSED', 'WRONG_ADDRESS', 'VEHICLE_ISSUE', 'LOST', 'DAMAGED', 'OTHER')
    AND (to_reason <> 'OTHER' OR btrim(coalesce(to_note, '')) <> ''));

ALTER TABLE fulfillment.delivery_outcome_correction DROP CONSTRAINT ck_delivery_outcome_correction_failure;
ALTER TABLE fulfillment.delivery_outcome_correction ADD CONSTRAINT ck_delivery_outcome_correction_failure CHECK (
    (to_status = 'DELIVERY_FAILED') = (failure_reason IS NOT NULL)
    AND (failure_reason IS NULL OR failure_reason IN ('CUSTOMER_ABSENT', 'REFUSED', 'WRONG_ADDRESS', 'VEHICLE_ISSUE',
        'LOST', 'DAMAGED', 'OTHER'))
    AND (failure_reason IS DISTINCT FROM 'OTHER' OR btrim(coalesce(failure_note, '')) <> ''));

-- LOST / DAMAGED (/ LATE) are no longer what a delivery is recorded failed with (09 §4.3 step 5, GT-1, GT-2).
CREATE FUNCTION fulfillment.check_shipment_failure_reason_retired() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF coalesce(current_setting('fulfillment.replay_history', true), '') = 'on' THEN
        RETURN NEW; -- a seed or a test fixture writing history on purpose (V20270329000100)
    END IF;
    RAISE EXCEPTION 'tg_shipment_failure_reason_retired: shipment % is recorded DELIVERY_FAILED with %, a reason of '
        'before (09 §4.3 step 5): a missing or damaged carton is a carton outcome and a transport incident',
        NEW.code, NEW.failure_reason USING ERRCODE = 'check_violation';
END
$$;

CREATE TRIGGER tg_shipment_failure_reason_retired BEFORE UPDATE OF status ON fulfillment.shipment
    FOR EACH ROW WHEN (OLD.status = 'HANDED_OVER' AND NEW.status = 'DELIVERY_FAILED'
        AND NEW.failure_reason IN ('LOST', 'DAMAGED', 'LATE'))
    EXECUTE FUNCTION fulfillment.check_shipment_failure_reason_retired();

-- 2. delivery_record ----------------------------------------------------------------------------------------------------
CREATE TABLE fulfillment.delivery_record (
    id                   uuid                     NOT NULL,
    shipment_id          uuid                     NOT NULL,
    load_id              uuid,
    arrived_milestone_id uuid,
    result               varchar(32)              NOT NULL,
    failure_reason       varchar(24),
    failure_note         varchar(500),
    receipt_reservation  varchar(1000),
    delivered_on         date,
    recorded_by          uuid,
    recorded_at          timestamp with time zone NOT NULL,
    entered_on_behalf    boolean                  NOT NULL DEFAULT false,
    on_behalf_note       varchar(500),
    version              bigint                   NOT NULL DEFAULT 0,
    created_at           timestamp with time zone NOT NULL DEFAULT now(),
    created_by           varchar(100),
    last_modified_at     timestamp with time zone,
    last_modified_by     varchar(100),
    CONSTRAINT pk_delivery_record PRIMARY KEY (id),
    -- One record per shipment (q2 of P5: no redelivery on the spot).
    CONSTRAINT uk_delivery_record_shipment UNIQUE (shipment_id),
    CONSTRAINT fk_delivery_record_shipment FOREIGN KEY (shipment_id) REFERENCES fulfillment.shipment (id),
    CONSTRAINT fk_delivery_record_load FOREIGN KEY (load_id) REFERENCES fulfillment.dispatch_load (id),
    CONSTRAINT fk_delivery_record_arrived FOREIGN KEY (arrived_milestone_id)
        REFERENCES fulfillment.tracking_milestone (id),
    CONSTRAINT fk_delivery_record_recorded_by FOREIGN KEY (recorded_by) REFERENCES identity.app_user (id),
    CONSTRAINT ck_delivery_record_result CHECK (result IN ('DELIVERED', 'DELIVERED_WITH_EXCEPTIONS', 'FAILED')),
    -- A failure says why; a delivery does not. LOST / DAMAGED only on the records backfilled from before.
    CONSTRAINT ck_delivery_record_failure CHECK ((result = 'FAILED') = (failure_reason IS NOT NULL)
        AND (failure_reason IS NULL OR failure_reason IN ('CUSTOMER_ABSENT', 'REFUSED', 'WRONG_ADDRESS',
            'VEHICLE_ISSUE', 'OTHER', 'LOST', 'DAMAGED'))
        AND (failure_note IS NULL OR result = 'FAILED')),
    -- The delivery day goes with a delivery (21 §4.1); the customer's reservation with goods handed to them.
    CONSTRAINT ck_delivery_record_delivered_on CHECK ((result <> 'FAILED') = (delivered_on IS NOT NULL)),
    CONSTRAINT ck_delivery_record_reservation CHECK (receipt_reservation IS NULL
        OR (result <> 'FAILED' AND btrim(receipt_reservation) <> '')),
    CONSTRAINT ck_delivery_record_on_behalf_note CHECK (on_behalf_note IS NULL OR entered_on_behalf)
);

CREATE INDEX ix_delivery_record_load ON fulfillment.delivery_record (load_id) WHERE load_id IS NOT NULL;
CREATE INDEX ix_delivery_record_arrived ON fulfillment.delivery_record (arrived_milestone_id)
    WHERE arrived_milestone_id IS NOT NULL;
CREATE INDEX ix_delivery_record_recorded_by ON fulfillment.delivery_record (recorded_by) WHERE recorded_by IS NOT NULL;

COMMENT ON TABLE fulfillment.delivery_record IS 'What the driver recorded at the delivery point (kltn-docs 09 §4.3, BR-50; XR-3): once per shipment, append-only - DELIVERED (proofs of delivery), DELIVERED_WITH_EXCEPTIONS (every carton RECEIVED / REFUSED / MISSING, proofs of delivery, incidents), FAILED (reason, 1-5 photos; REFUSED with every carton refused). entered_on_behalf: the warehouse manager typed it from the paper (GT-16). A wrong record is corrected later (P6), never rewritten. Rows backfilled by V20270331000100 are the outcomes recorded before, entered_on_behalf.';
COMMENT ON COLUMN fulfillment.delivery_record.load_id IS 'The trip that carried the shipment; NULL only on a backfilled record of a shipment handed over before loads.';
COMMENT ON COLUMN fulfillment.delivery_record.arrived_milestone_id IS 'The shipment''s ARRIVED milestone (09 §4.5) the record follows; NULL on a backfilled record.';
COMMENT ON COLUMN fulfillment.delivery_record.receipt_reservation IS 'What the customer wrote on the delivery note as a reservation (09 §4.3 step 3, BR-45): the basis of a later claim.';
COMMENT ON COLUMN fulfillment.delivery_record.delivered_on IS 'The Vietnam day of the delivery: the shipment''s delivered_on (21 §4.1). NULL for a failure.';
COMMENT ON COLUMN fulfillment.delivery_record.recorded_by IS 'The driver, or the warehouse manager on the driver''s behalf; NULL only on a backfilled record of an outcome the carrier''s webhook wrote.';

-- 4. Backfill (before the triggers: these are the outcomes of before, as they were recorded) ---------------------------
INSERT INTO fulfillment.delivery_record (id, shipment_id, load_id, arrived_milestone_id, result, failure_reason,
                                         failure_note, delivered_on, recorded_by, recorded_at, entered_on_behalf,
                                         version, created_at, created_by)
SELECT gen_random_uuid(), s.id, s.load_id,
       (SELECT m.id FROM fulfillment.tracking_milestone m WHERE m.shipment_id = s.id AND m.milestone = 'ARRIVED'),
       CASE s.status WHEN 'DELIVERED' THEN 'DELIVERED' ELSE 'FAILED' END,
       CASE WHEN s.status = 'DELIVERED' THEN NULL ELSE coalesce(s.failure_reason, 'OTHER') END,
       CASE WHEN s.status = 'DELIVERED' THEN NULL ELSE s.failure_note END,
       CASE WHEN s.status = 'DELIVERED' THEN (s.outcome_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date END,
       s.outcome_by, s.outcome_at, true, 0, now(), 'flyway'
  FROM fulfillment.shipment s
 WHERE s.status IN ('DELIVERED', 'DELIVERY_FAILED', 'RETURNED')
   AND s.outcome_at IS NOT NULL;

-- From here on, what a new record must say (the backfilled ones are what was recorded before).
ALTER TABLE fulfillment.delivery_record
    ADD CONSTRAINT ck_delivery_record_other_note CHECK (failure_reason IS DISTINCT FROM 'OTHER'
        OR btrim(coalesce(failure_note, '')) <> '') NOT VALID,
    ADD CONSTRAINT ck_delivery_record_on_behalf CHECK (NOT entered_on_behalf
        OR btrim(coalesce(on_behalf_note, '')) <> '') NOT VALID;

-- 2. (continued) Append-only, and the rules of a new record ------------------------------------------------------------
CREATE FUNCTION fulfillment.refuse_delivery_record_change() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    RAISE EXCEPTION 'delivery_record % is what was recorded at the delivery point and is never changed (09 BR-50): '
        'the warehouse manager corrects an outcome instead', OLD.id USING ERRCODE = 'check_violation';
END
$$;

CREATE TRIGGER tg_delivery_record_append_only BEFORE UPDATE OR DELETE ON fulfillment.delivery_record
    FOR EACH ROW EXECUTE FUNCTION fulfillment.refuse_delivery_record_change();

CREATE FUNCTION fulfillment.check_delivery_record() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    s fulfillment.shipment%ROWTYPE;
    l fulfillment.dispatch_load%ROWTYPE;
    m fulfillment.tracking_milestone%ROWTYPE;
BEGIN
    IF coalesce(current_setting('fulfillment.replay_history', true), '') = 'on' THEN
        RETURN NEW; -- a seed or a test fixture writing history on purpose (V20270329000100)
    END IF;
    IF NEW.failure_reason IN ('LOST', 'DAMAGED', 'LATE') THEN
        RAISE EXCEPTION 'tg_delivery_record_check: % is a reason of before (09 §4.3 step 5): read-only',
            NEW.failure_reason USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.load_id IS NULL OR NEW.recorded_by IS NULL THEN
        RAISE EXCEPTION 'tg_delivery_record_check: a delivery is recorded on its trip, by someone (09 BR-50)'
            USING ERRCODE = 'check_violation';
    END IF;
    SELECT * INTO s FROM fulfillment.shipment WHERE id = NEW.shipment_id FOR SHARE;
    IF s.id IS NULL THEN
        RETURN NEW; -- fk_delivery_record_shipment
    END IF;
    IF s.status <> 'HANDED_OVER' THEN
        RAISE EXCEPTION 'tg_delivery_record_check: shipment % is %: its delivery is recorded once, while it is with '
            'the driver (HANDED_OVER)', s.code, s.status USING ERRCODE = 'check_violation';
    END IF;
    SELECT * INTO l FROM fulfillment.dispatch_load WHERE id = NEW.load_id;
    IF l.id IS NULL THEN
        RETURN NEW; -- fk_delivery_record_load
    END IF;
    IF l.status <> 'DISPATCHED' THEN
        RAISE EXCEPTION 'tg_delivery_record_check: load % is %: a delivery is recorded while the vehicle is out '
            '(DISPATCHED, BR-55)', l.code, l.status USING ERRCODE = 'check_violation';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM fulfillment.dispatch_load_shipment ls
                    WHERE ls.load_id = NEW.load_id AND ls.shipment_id = NEW.shipment_id AND ls.active) THEN
        RAISE EXCEPTION 'tg_delivery_record_check: shipment % is not on load %', s.code, l.code
            USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.arrived_milestone_id IS NULL THEN
        RAISE EXCEPTION 'tg_delivery_record_check: shipment % is recorded after its ARRIVED milestone (09 §4.3 step 1)',
            s.code USING ERRCODE = 'check_violation';
    END IF;
    SELECT * INTO m FROM fulfillment.tracking_milestone WHERE id = NEW.arrived_milestone_id;
    IF m.id IS NOT NULL AND (m.milestone <> 'ARRIVED' OR m.shipment_id IS DISTINCT FROM NEW.shipment_id) THEN
        RAISE EXCEPTION 'tg_delivery_record_check: milestone % is not the ARRIVED milestone of shipment %',
            NEW.arrived_milestone_id, s.code USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_delivery_record_check BEFORE INSERT ON fulfillment.delivery_record
    FOR EACH ROW EXECUTE FUNCTION fulfillment.check_delivery_record();

-- 3. A shipment's outcome from HANDED_OVER stands beside its record --------------------------------------------------
CREATE FUNCTION fulfillment.check_shipment_outcome_recorded() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    s fulfillment.shipment%ROWTYPE;
    r fulfillment.delivery_record%ROWTYPE;
BEGIN
    IF coalesce(current_setting('fulfillment.replay_history', true), '') = 'on' THEN
        RETURN NULL;
    END IF;
    SELECT * INTO s FROM fulfillment.shipment WHERE id = NEW.id;
    SELECT * INTO r FROM fulfillment.delivery_record WHERE shipment_id = NEW.id;
    IF r.id IS NULL THEN
        RAISE EXCEPTION 'tg_shipment_outcome_recorded: shipment % left HANDED_OVER for % without its delivery record '
            '(09 BR-50)', s.code, NEW.status USING ERRCODE = 'check_violation';
    END IF;
    -- Judged on where the transaction leaves it: the outcome the record says. The CASE is in parentheses: PL/pgSQL
    -- reads an IF's condition up to the first THEN, the CASE's own included.
    IF s.status IN ('DELIVERED', 'DELIVERED_WITH_EXCEPTIONS', 'DELIVERY_FAILED')
       AND s.status <> (CASE r.result WHEN 'FAILED' THEN 'DELIVERY_FAILED' ELSE r.result END) THEN
        RAISE EXCEPTION 'tg_shipment_outcome_recorded: shipment % is % but its delivery record says %', s.code,
            s.status, r.result USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER tg_shipment_outcome_recorded
    AFTER UPDATE OF status ON fulfillment.shipment DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (OLD.status = 'HANDED_OVER'
        AND NEW.status IN ('DELIVERED', 'DELIVERED_WITH_EXCEPTIONS', 'DELIVERY_FAILED'))
    EXECUTE FUNCTION fulfillment.check_shipment_outcome_recorded();
