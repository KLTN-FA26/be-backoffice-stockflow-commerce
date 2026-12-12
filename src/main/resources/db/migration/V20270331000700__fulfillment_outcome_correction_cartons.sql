-- =============================================================================
-- The warehouse manager corrects a delivery result - the whole shipment and carton by carton (kltn-docs 09 §4.3 step
-- 10, §5.1, BR-28, BR-50, BR-53; delivery round P6, data design P1a C6; owner decisions impl-giao-p6-q1, q2 of
-- 11/12/2026: corrections until the order completes, every direction; a carton already received back on a confirmed
-- return receipt is never corrected to RECEIVED). Module: fulfillment.
--
-- The driver's delivery record (V20270331000100) never changes: a correction is a row of delivery_outcome_correction,
-- and the result in force is the shipment's status with the carton rows not superseded.
--
--   1. delivery_outcome_correction: from / to any of DELIVERED, DELIVERED_WITH_EXCEPTIONS, DELIVERY_FAILED (the status
--      widens to 32 characters); DELIVERED_WITH_EXCEPTIONS to itself when the cartons change (carton_outcomes_changed);
--      received_before / received_after - the cartons the customer took before and after it (what the invoice follows,
--      21 §4.4). Rows of before are backfilled: a delivery took every carton of the shipment, a failure none. A new
--      failure is never for a reason of before (LOST, DAMAGED). A correction of a delivery to a failure keeps the time
--      of the delivery it undid, whether the delivery was whole or with exceptions.
--   2. tg_delivery_outcome_correction_check (on insert): the shipment is the status the correction starts from, has a
--      result (not RETURNED: its goods are back), and its order is not completed nor closed (E17, q2).
--   3. shipment_carton_outcome: a row written by a correction is of the correction's shipment.
--   4. tg_delivery_outcome_correction_complete (deferred to commit): the shipment ends the status the correction says;
--      the carton rows in force are exactly the correction's own set when it says DELIVERED_WITH_EXCEPTIONS or a refusal
--      of the whole (every carton on the vehicle once; at least one RECEIVED and one REFUSED or MISSING; all REFUSED),
--      and there are none otherwise; a refused carton has its photo (its own, or its earlier row's for the same
--      criterion); a missing or damaged carton is in a standing
--      transport incident of the shipment's trip (BR-53); no carton received back on a confirmed return receipt of the
--      shipment is RECEIVED (q2); received_after is what the rows say. tg_delivery_outcome_correction_proof is
--      rewritten: 1-5 files - proofs of delivery naming it when the new result has cartons received, its own files
--      otherwise.
--   5. Transport incidents: a cancelled incident's cartons stay as they were; a standing one's are added or removed
--      (the list replaced, P6) - never edited. tg_transport_incident_coverage (deferred to commit): after an incident is
--      cancelled or loses a carton, every missing or damaged carton in force on its trip is still in a standing incident
--      (BR-53), and a standing incident keeps at least one carton.
-- DeliveryRecording / OutcomeCorrection state each rule first, with its own error code.
-- =============================================================================

-- 1. --------------------------------------------------------------------------------------------------------------------
ALTER TABLE fulfillment.delivery_outcome_correction
    ALTER COLUMN from_status TYPE varchar(32),
    ALTER COLUMN to_status TYPE varchar(32),
    ADD COLUMN carton_outcomes_changed boolean NOT NULL DEFAULT false,
    ADD COLUMN received_before integer,
    ADD COLUMN received_after integer;

-- The rows of before: DELIVERED <-> DELIVERY_FAILED, whole. The table is append-only
-- (trg_delivery_outcome_correction_append_only): the guard stands aside for this one statement, which only fills the
-- new columns, as V20261224000200 did.
ALTER TABLE fulfillment.delivery_outcome_correction DISABLE TRIGGER trg_delivery_outcome_correction_append_only;
UPDATE fulfillment.delivery_outcome_correction c
   SET received_before = CASE WHEN c.from_status = 'DELIVERED' THEN s.package_count ELSE 0 END,
       received_after = CASE WHEN c.to_status = 'DELIVERED' THEN s.package_count ELSE 0 END
  FROM fulfillment.shipment s
 WHERE s.id = c.shipment_id;
ALTER TABLE fulfillment.delivery_outcome_correction ENABLE TRIGGER trg_delivery_outcome_correction_append_only;

ALTER TABLE fulfillment.delivery_outcome_correction
    ALTER COLUMN received_before SET NOT NULL,
    ALTER COLUMN received_after SET NOT NULL,
    DROP CONSTRAINT ck_delivery_outcome_correction_statuses,
    DROP CONSTRAINT ck_delivery_outcome_correction_undone,
    DROP CONSTRAINT ck_delivery_outcome_correction_undone_kept;

ALTER TABLE fulfillment.delivery_outcome_correction
    -- 09 §5.1: every direction between the three results; a delivery with exceptions to itself is a correction of its
    -- cartons.
    ADD CONSTRAINT ck_delivery_outcome_correction_statuses CHECK (
        from_status IN ('DELIVERED', 'DELIVERED_WITH_EXCEPTIONS', 'DELIVERY_FAILED')
        AND to_status IN ('DELIVERED', 'DELIVERED_WITH_EXCEPTIONS', 'DELIVERY_FAILED')
        AND (from_status <> to_status OR (to_status = 'DELIVERED_WITH_EXCEPTIONS' AND carton_outcomes_changed))),
    -- A result with exceptions has carton rows on one side at least: its cartons change with it.
    ADD CONSTRAINT ck_delivery_outcome_correction_cartons CHECK (carton_outcomes_changed
        OR (from_status <> 'DELIVERED_WITH_EXCEPTIONS' AND to_status <> 'DELIVERED_WITH_EXCEPTIONS')),
    -- The cartons received: none on a failure, some on a delivery with exceptions.
    ADD CONSTRAINT ck_delivery_outcome_correction_received CHECK (received_before >= 0 AND received_after >= 0
        AND (from_status <> 'DELIVERY_FAILED' OR received_before = 0)
        AND (to_status <> 'DELIVERY_FAILED' OR received_after = 0)
        AND (from_status <> 'DELIVERED_WITH_EXCEPTIONS' OR received_before > 0)
        AND (to_status <> 'DELIVERED_WITH_EXCEPTIONS' OR received_after > 0)),
    ADD CONSTRAINT ck_delivery_outcome_correction_undone CHECK (undone_delivered_at IS NULL
        OR (from_status IN ('DELIVERED', 'DELIVERED_WITH_EXCEPTIONS') AND to_status = 'DELIVERY_FAILED'
            AND undone_delivered_at <= corrected_at));

-- From here on (rows of before may lack them): a delivery corrected to a failure names the time it undid, and a new
-- failure has a reason of today (09 §4.3 step 5, GT-1, GT-2).
ALTER TABLE fulfillment.delivery_outcome_correction
    ADD CONSTRAINT ck_delivery_outcome_correction_undone_kept CHECK (undone_delivered_at IS NOT NULL
        OR NOT (from_status IN ('DELIVERED', 'DELIVERED_WITH_EXCEPTIONS') AND to_status = 'DELIVERY_FAILED')) NOT VALID,
    ADD CONSTRAINT ck_delivery_outcome_correction_reason_current CHECK (failure_reason IS NULL
        OR failure_reason NOT IN ('LOST', 'DAMAGED')) NOT VALID;

COMMENT ON COLUMN fulfillment.delivery_outcome_correction.carton_outcomes_changed IS 'P6 (09 §4.3 step 10): the carton rows in force changed with it - a new set naming it (shipment_carton_outcome.correction_id), the old one superseded. Always so when either side is DELIVERED_WITH_EXCEPTIONS.';
COMMENT ON COLUMN fulfillment.delivery_outcome_correction.received_before IS 'P6: the cartons the customer took before the correction (a delivery: every carton of the shipment on the vehicle; with exceptions: those RECEIVED; a failure: 0). Backfilled for the corrections of before from the shipment''s package count.';
COMMENT ON COLUMN fulfillment.delivery_outcome_correction.received_after IS 'P6: the cartons the customer took after the correction - what the invoice follows (21 §4.4, BR-19, TT-9).';

-- 2. --------------------------------------------------------------------------------------------------------------------
CREATE FUNCTION fulfillment.check_delivery_outcome_correction() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    s           fulfillment.shipment%ROWTYPE;
    order_state varchar;
    completed   timestamptz;
BEGIN
    IF coalesce(current_setting('fulfillment.replay_history', true), '') = 'on' THEN
        RETURN NEW; -- a seed or a test fixture writing history on purpose (V20270329000100)
    END IF;
    SELECT * INTO s FROM fulfillment.shipment WHERE id = NEW.shipment_id FOR SHARE;
    IF s.id IS NULL THEN
        RETURN NEW; -- fk_delivery_outcome_correction_shipment
    END IF;
    IF s.status <> NEW.from_status THEN
        RAISE EXCEPTION 'tg_delivery_outcome_correction_check: shipment % is %, not % as the correction says', s.code,
            s.status, NEW.from_status USING ERRCODE = 'check_violation';
    END IF;
    SELECT o.status, o.completed_at INTO order_state, completed FROM ordering.customer_order o WHERE o.id = s.order_id;
    IF order_state IN ('COMPLETED', 'CLOSED') OR completed IS NOT NULL THEN
        RAISE EXCEPTION 'tg_delivery_outcome_correction_check: the order of shipment % is % - its deliveries are no '
            'longer corrected (E17, q2 of P6)', s.code, order_state USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_delivery_outcome_correction_check BEFORE INSERT ON fulfillment.delivery_outcome_correction
    FOR EACH ROW EXECUTE FUNCTION fulfillment.check_delivery_outcome_correction();

-- 3. --------------------------------------------------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION fulfillment.check_shipment_carton_outcome() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'shipment_carton_outcome % is what was recorded at the delivery point and is never deleted',
            OLD.id USING ERRCODE = 'check_violation';
    END IF;
    IF TG_OP = 'UPDATE' THEN
        IF OLD.superseded_at IS NOT NULL OR NEW.superseded_at IS NULL
           OR (to_jsonb(NEW) - 'superseded_at' - 'version' - 'last_modified_at' - 'last_modified_by')
              IS DISTINCT FROM (to_jsonb(OLD) - 'superseded_at' - 'version' - 'last_modified_at' - 'last_modified_by')
        THEN
            RAISE EXCEPTION 'shipment_carton_outcome % changes only once, to be superseded by a correction', OLD.id
                USING ERRCODE = 'check_violation';
        END IF;
        RETURN NEW;
    END IF;
    IF coalesce(current_setting('fulfillment.replay_history', true), '') = 'on' THEN
        RETURN NEW; -- a seed or a test fixture writing history on purpose (V20270329000100)
    END IF;
    IF NOT EXISTS (SELECT 1 FROM fulfillment.package p WHERE p.id = NEW.package_id AND p.shipment_id = NEW.shipment_id)
    THEN
        RAISE EXCEPTION 'shipment_carton_outcome: carton % is not of shipment %', NEW.package_id, NEW.shipment_id
            USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.delivery_record_id IS NOT NULL
       AND NOT EXISTS (SELECT 1 FROM fulfillment.delivery_record r
                        WHERE r.id = NEW.delivery_record_id AND r.shipment_id = NEW.shipment_id) THEN
        RAISE EXCEPTION 'shipment_carton_outcome: delivery record % is not of shipment %', NEW.delivery_record_id,
            NEW.shipment_id USING ERRCODE = 'check_violation';
    END IF;
    -- P6: a row a correction writes is of the correction's shipment.
    IF NEW.correction_id IS NOT NULL
       AND NOT EXISTS (SELECT 1 FROM fulfillment.delivery_outcome_correction c
                        WHERE c.id = NEW.correction_id AND c.shipment_id = NEW.shipment_id) THEN
        RAISE EXCEPTION 'shipment_carton_outcome: correction % is not of shipment %', NEW.correction_id,
            NEW.shipment_id USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;

-- 4. --------------------------------------------------------------------------------------------------------------------
CREATE FUNCTION fulfillment.check_delivery_outcome_correction_complete() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    c          fulfillment.delivery_outcome_correction%ROWTYPE;
    s          fulfillment.shipment%ROWTYPE;
    l          fulfillment.dispatch_load%ROWTYPE;
    on_vehicle int;
    rows_count int;
    own        int;
    received   int;
    short      int;
    outside    int;
    refused    int;
    bad        text;
BEGIN
    IF coalesce(current_setting('fulfillment.replay_history', true), '') = 'on' THEN
        RETURN NULL;
    END IF;
    SELECT * INTO c FROM fulfillment.delivery_outcome_correction WHERE id = NEW.id;
    -- Judged on the latest correction of the shipment: an earlier one of the same transaction was undone by it.
    IF EXISTS (SELECT 1 FROM fulfillment.delivery_outcome_correction o
                WHERE o.shipment_id = c.shipment_id AND (o.corrected_at, o.id) > (c.corrected_at, c.id)) THEN
        RETURN NULL;
    END IF;
    SELECT * INTO s FROM fulfillment.shipment WHERE id = c.shipment_id;
    IF s.status <> c.to_status THEN
        RAISE EXCEPTION 'tg_delivery_outcome_correction_complete: shipment % is % but its correction % says %', s.code,
            s.status, c.id, c.to_status USING ERRCODE = 'check_violation';
    END IF;
    SELECT * INTO l FROM fulfillment.dispatch_load WHERE id = s.load_id;

    -- The shipment's cartons on its trip's vehicle, as tg_delivery_record_complete reads them, against the rows in force.
    WITH on_board AS (
        SELECT p.id FROM fulfillment.package p
         WHERE p.shipment_id = s.id AND p.status IN ('SEALED', 'LABELED')
           AND (l.load_plan_vehicle_id IS NULL
                OR EXISTS (SELECT 1 FROM fulfillment.load_placement lp
                            WHERE lp.package_id = p.id AND lp.load_plan_vehicle_id = l.load_plan_vehicle_id)))
    SELECT (SELECT count(*) FROM on_board),
           count(o.id),
           count(o.id) FILTER (WHERE o.correction_id = c.id),
           count(o.id) FILTER (WHERE o.outcome = 'RECEIVED'),
           count(o.id) FILTER (WHERE o.outcome IN ('REFUSED', 'MISSING')),
           count(o.id) FILTER (WHERE o.package_id NOT IN (SELECT b.id FROM on_board b)),
           count(o.id) FILTER (WHERE o.outcome = 'REFUSED')
      INTO on_vehicle, rows_count, own, received, short, outside, refused
      FROM fulfillment.shipment_carton_outcome o
     WHERE o.shipment_id = s.id AND o.superseded_at IS NULL;

    IF c.to_status = 'DELIVERED_WITH_EXCEPTIONS' OR (c.to_status = 'DELIVERY_FAILED' AND s.failure_reason = 'REFUSED')
    THEN
        IF own <> rows_count OR outside > 0 OR rows_count <> on_vehicle OR on_vehicle = 0 THEN
            RAISE EXCEPTION 'tg_delivery_outcome_correction_complete: correction % leaves % carton row(s) in force, % '
                'of them its own and % not on the vehicle, of the % the vehicle carried: its own set, every carton '
                'once', c.id, rows_count, own, outside, on_vehicle USING ERRCODE = 'check_violation';
        END IF;
        IF c.to_status = 'DELIVERED_WITH_EXCEPTIONS' AND (received = 0 OR short = 0) THEN
            RAISE EXCEPTION 'tg_delivery_outcome_correction_complete: correction % to a delivery with exceptions has % '
                'received and % refused or missing: at least one of each (BR-46)', c.id, received, short
                USING ERRCODE = 'check_violation';
        END IF;
        IF c.to_status = 'DELIVERY_FAILED' AND refused <> rows_count THEN
            RAISE EXCEPTION 'tg_delivery_outcome_correction_complete: correction % to a refusal of the whole: every '
                'carton REFUSED', c.id USING ERRCODE = 'check_violation';
        END IF;
        IF c.to_status = 'DELIVERED_WITH_EXCEPTIONS' AND c.received_after <> received THEN
            RAISE EXCEPTION 'tg_delivery_outcome_correction_complete: correction % says % carton(s) received, its rows %',
                c.id, c.received_after, received USING ERRCODE = 'check_violation';
        END IF;
    ELSIF rows_count > 0 THEN
        RAISE EXCEPTION 'tg_delivery_outcome_correction_complete: correction % to % leaves % carton row(s) in force: '
            'none', c.id, c.to_status, rows_count USING ERRCODE = 'check_violation';
    END IF;

    -- A carton refused before for the same criterion keeps the photos of its earlier row.
    SELECT string_agg(o.package_id::text, ', ') INTO bad
      FROM fulfillment.shipment_carton_outcome o
     WHERE o.correction_id = c.id AND o.outcome = 'REFUSED'
       AND NOT EXISTS (SELECT 1 FROM fulfillment.shipment_carton_outcome e
                         JOIN fulfillment.delivery_photo p ON p.carton_outcome_id = e.id AND p.kind = 'REFUSAL'
                        WHERE e.shipment_id = o.shipment_id AND e.package_id = o.package_id
                          AND e.refusal_reason = o.refusal_reason);
    IF bad IS NOT NULL THEN
        RAISE EXCEPTION 'tg_delivery_outcome_correction_complete: refused carton(s) % without a photo (BR-52)', bad
            USING ERRCODE = 'check_violation';
    END IF;

    SELECT string_agg(o.package_id::text, ', ') INTO bad
      FROM fulfillment.shipment_carton_outcome o
     WHERE o.correction_id = c.id
       AND (o.outcome = 'MISSING' OR o.refusal_reason IN ('WET', 'TORN', 'CRUSHED'))
       AND NOT EXISTS (SELECT 1 FROM fulfillment.transport_incident_package ip
                         JOIN fulfillment.transport_incident i ON i.id = ip.incident_id
                        WHERE ip.package_id = o.package_id AND i.load_id = s.load_id AND i.cancelled_at IS NULL);
    IF bad IS NOT NULL THEN
        RAISE EXCEPTION 'tg_delivery_outcome_correction_complete: missing or damaged carton(s) % in no transport '
            'incident (BR-53)', bad USING ERRCODE = 'check_violation';
    END IF;

    -- q2 of P6: a carton received back on a confirmed return receipt of the shipment is in the warehouse.
    -- The cartons the new result says received: every carton of the shipment on its vehicle for a delivery of every
    -- carton, the RECEIVED rows of the correction otherwise.
    SELECT string_agg(p.id::text, ', ') INTO bad
      FROM fulfillment.package p
     WHERE p.shipment_id = s.id AND p.lpn IS NOT NULL
       AND ((c.to_status = 'DELIVERED' AND p.status IN ('SEALED', 'LABELED')
             AND (l.load_plan_vehicle_id IS NULL
                  OR EXISTS (SELECT 1 FROM fulfillment.load_placement lp
                              WHERE lp.package_id = p.id AND lp.load_plan_vehicle_id = l.load_plan_vehicle_id)))
            OR EXISTS (SELECT 1 FROM fulfillment.shipment_carton_outcome o
                        WHERE o.correction_id = c.id AND o.package_id = p.id AND o.outcome = 'RECEIVED'))
       AND EXISTS (SELECT 1 FROM procurement.goods_receipt_return_cartons rc
                     JOIN procurement.goods_receipts g ON g.id = rc.receipt_id
                    WHERE rc.lpn = p.lpn AND g.return_shipment_id = s.id
                      AND g.status NOT IN ('DRAFT', 'CANCELLED'));
    IF bad IS NOT NULL THEN
        RAISE EXCEPTION 'tg_delivery_outcome_correction_complete: carton(s) % came back on a confirmed return receipt: '
            'never RECEIVED (q2 of P6)', bad USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER tg_delivery_outcome_correction_complete
    AFTER INSERT ON fulfillment.delivery_outcome_correction DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION fulfillment.check_delivery_outcome_correction_complete();

-- The evidence: 1-5 files, proofs of delivery naming it when the new result has cartons received, else its own.
CREATE OR REPLACE FUNCTION fulfillment.check_delivery_outcome_correction_proof() RETURNS trigger
    LANGUAGE plpgsql AS $$
DECLARE
    files int;
BEGIN
    IF NEW.to_status IN ('DELIVERED', 'DELIVERED_WITH_EXCEPTIONS') THEN
        SELECT count(*) INTO files FROM fulfillment.shipment_pod_file f
         WHERE f.correction_id = NEW.id AND f.shipment_id = NEW.shipment_id;
        IF files = 0 THEN
            RAISE EXCEPTION 'correction % to % has no proof of delivery (09 §4.3 step 10, BR-28)', NEW.id,
                NEW.to_status USING ERRCODE = '23514';
        ELSIF files > 5 THEN
            RAISE EXCEPTION 'correction % to % has % proofs of delivery: 1-5 (09 §4.3 step 10, BR-28)', NEW.id,
                NEW.to_status, files USING ERRCODE = '23514';
        END IF;
        IF EXISTS (SELECT 1 FROM fulfillment.delivery_outcome_correction_file f WHERE f.correction_id = NEW.id) THEN
            RAISE EXCEPTION 'correction % to % keeps its files as proofs of delivery', NEW.id, NEW.to_status
                USING ERRCODE = '23514';
        END IF;
    ELSE
        SELECT count(*) INTO files FROM fulfillment.delivery_outcome_correction_file f WHERE f.correction_id = NEW.id;
        IF files = 0 THEN
            RAISE EXCEPTION 'correction % to % has no evidence (09 §4.3 step 10, BR-28)', NEW.id, NEW.to_status
                USING ERRCODE = '23514';
        ELSIF files > 5 THEN
            RAISE EXCEPTION 'correction % to % has % evidence files: 1-5 (09 §4.3 step 10, BR-28)', NEW.id,
                NEW.to_status, files USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NULL;
END $$;

-- 5. --------------------------------------------------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION fulfillment.check_transport_incident_package() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    i fulfillment.transport_incident%ROWTYPE;
BEGIN
    IF TG_OP = 'UPDATE' THEN
        RAISE EXCEPTION 'transport_incident_package: a carton is added to an incident or removed, never changed'
            USING ERRCODE = 'check_violation';
    END IF;
    SELECT * INTO i FROM fulfillment.transport_incident
     WHERE id = CASE WHEN TG_OP = 'DELETE' THEN OLD.incident_id ELSE NEW.incident_id END;
    IF i.id IS NOT NULL AND i.cancelled_at IS NOT NULL THEN
        RAISE EXCEPTION 'transport_incident_package: incident % is cancelled - its cartons stay as they were', i.id
            USING ERRCODE = 'check_violation';
    END IF;
    IF TG_OP = 'DELETE' THEN
        RETURN OLD; -- the list of a standing incident replaced (P6); tg_transport_incident_coverage checks BR-53
    END IF;
    IF coalesce(current_setting('fulfillment.replay_history', true), '') = 'on' THEN
        RETURN NEW;
    END IF;
    IF i.id IS NULL THEN
        RETURN NEW; -- fk_transport_incident_package_incident
    END IF;
    IF NOT EXISTS (SELECT 1 FROM fulfillment.package p
                     JOIN fulfillment.dispatch_load_shipment ls ON ls.shipment_id = p.shipment_id
                                                                AND ls.load_id = i.load_id AND ls.active
                    WHERE p.id = NEW.package_id
                      AND (i.shipment_id IS NULL OR p.shipment_id = i.shipment_id)) THEN
        RAISE EXCEPTION 'transport_incident_package: carton % is not on load % (of shipment %)', NEW.package_id,
            i.load_id, i.shipment_id USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;

CREATE FUNCTION fulfillment.check_transport_incident_coverage() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    incident uuid;
    trip     uuid;
    bad      text;
BEGIN
    IF coalesce(current_setting('fulfillment.replay_history', true), '') = 'on' THEN
        RETURN NULL;
    END IF;
    IF TG_TABLE_NAME = 'transport_incident' THEN
        incident := NEW.id;
    ELSE
        incident := OLD.incident_id;
    END IF;
    SELECT i.load_id INTO trip FROM fulfillment.transport_incident i WHERE i.id = incident;
    IF EXISTS (SELECT 1 FROM fulfillment.transport_incident i
                WHERE i.id = incident AND i.cancelled_at IS NULL
                  AND NOT EXISTS (SELECT 1 FROM fulfillment.transport_incident_package ip
                                   WHERE ip.incident_id = i.id)) THEN
        RAISE EXCEPTION 'tg_transport_incident_coverage: incident % keeps at least one carton - cancel it instead',
            incident USING ERRCODE = 'check_violation';
    END IF;
    SELECT string_agg(o.package_id::text, ', ') INTO bad
      FROM fulfillment.shipment_carton_outcome o
      JOIN fulfillment.shipment s ON s.id = o.shipment_id
     WHERE s.load_id = trip AND o.superseded_at IS NULL
       AND s.status IN ('DELIVERED_WITH_EXCEPTIONS', 'DELIVERY_FAILED')
       AND (o.outcome = 'MISSING' OR o.refusal_reason IN ('WET', 'TORN', 'CRUSHED'))
       AND NOT EXISTS (SELECT 1 FROM fulfillment.transport_incident_package ip
                         JOIN fulfillment.transport_incident i ON i.id = ip.incident_id
                        WHERE ip.package_id = o.package_id AND i.load_id = trip AND i.cancelled_at IS NULL);
    IF bad IS NOT NULL THEN
        RAISE EXCEPTION 'tg_transport_incident_coverage: missing or damaged carton(s) % would be in no transport '
            'incident (BR-53)', bad USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER tg_transport_incident_coverage
    AFTER UPDATE OF cancelled_at ON fulfillment.transport_incident DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (OLD.cancelled_at IS NULL AND NEW.cancelled_at IS NOT NULL)
    EXECUTE FUNCTION fulfillment.check_transport_incident_coverage();

CREATE CONSTRAINT TRIGGER tg_transport_incident_package_coverage
    AFTER DELETE ON fulfillment.transport_incident_package DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION fulfillment.check_transport_incident_coverage();

COMMENT ON TABLE fulfillment.transport_incident_package IS 'The cartons of a transport incident (09 BR-53). Added with it; while it stands, its list may be replaced by the warehouse manager (P6) - rows added or removed, never changed - as long as every missing or damaged carton in force on the trip stays in a standing incident (tg_transport_incident_coverage). A cancelled incident''s cartons stay as they were.';
