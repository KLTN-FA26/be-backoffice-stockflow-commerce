-- =============================================================================
-- The files of a delivery record, and the record complete at commit (kltn-docs 09 §4.3 steps 2-5, 9, BR-28, BR-50,
-- BR-52, BR-53; delivery round P5, data design P1a C4). Module: fulfillment.
--
--   1. shipment_pod_file.delivery_record_id: a proof of delivery kept with the record it proves. A new proof names
--      at most one of its record and a correction (P6); one added afterwards to a delivered shipment
--      (ShipmentPodFiles.attach) names its record too. The proofs of before that no correction brought are tied to the
--      records V20270331000100 backfilled.
--   2. delivery_photo: the photos a record takes besides its proofs of delivery - FAILURE_EVIDENCE (1-5 for a failed
--      delivery), REFUSAL (at least one per refused carton), INCIDENT (a transport incident's) - each naming exactly
--      the row its kind is about. Append-only.
--   3. tg_delivery_record_complete (deferred to commit, on a new record): what the record says is all there -
--        DELIVERED                  1-5 proofs of delivery, no carton row, no failure photo;
--        DELIVERED_WITH_EXCEPTIONS  1-5 proofs of delivery; a carton row for every carton of the shipment on the trip's
--                                   vehicle and for nothing else; at least one RECEIVED and one REFUSED or MISSING;
--        FAILED                     1-5 failure photos, no proof of delivery; REFUSED: every carton on the vehicle
--                                   refused, other reasons no carton row;
--      every REFUSED carton has a photo, and every MISSING carton or one refused WET / TORN / CRUSHED is in a transport
--      incident of the trip that is not cancelled (BR-53). "The cartons on the vehicle": the shipment's shipping cartons
--      (SEALED, LABELED) its plan placed on the trip's vehicle - every one of them on a trip with no plan vehicle
--      (DriverTrips.parcelsOnThisVehicle reads them the same way). DeliveryRecording states each rule first, with its
--      own error code.
-- =============================================================================

-- 1. --------------------------------------------------------------------------------------------------------------------
ALTER TABLE fulfillment.shipment_pod_file ADD COLUMN delivery_record_id uuid;
ALTER TABLE fulfillment.shipment_pod_file
    ADD CONSTRAINT fk_shipment_pod_file_record FOREIGN KEY (delivery_record_id)
        REFERENCES fulfillment.delivery_record (id),
    ADD CONSTRAINT ck_shipment_pod_file_source CHECK (delivery_record_id IS NULL OR correction_id IS NULL);
CREATE INDEX ix_shipment_pod_file_record ON fulfillment.shipment_pod_file (delivery_record_id)
    WHERE delivery_record_id IS NOT NULL;

UPDATE fulfillment.shipment_pod_file f
   SET delivery_record_id = r.id
  FROM fulfillment.delivery_record r
 WHERE r.shipment_id = f.shipment_id AND r.result = 'DELIVERED' AND f.correction_id IS NULL;

COMMENT ON COLUMN fulfillment.shipment_pod_file.delivery_record_id IS 'The delivery record this file proves (09 §4.3 step 3, BR-28); NULL on a proof of a correction (correction_id) or one kept before records existed with a shipment that is no longer DELIVERED.';

-- 2. --------------------------------------------------------------------------------------------------------------------
CREATE TABLE fulfillment.delivery_photo (
    id                 uuid                     NOT NULL,
    kind               varchar(24)              NOT NULL,
    delivery_record_id uuid,
    carton_outcome_id  uuid,
    incident_id        uuid,
    storage_key        varchar(512)             NOT NULL,
    file_name          varchar(255)             NOT NULL,
    content_type       varchar(100)             NOT NULL,
    size_bytes         bigint                   NOT NULL,
    uploaded_by        uuid                     NOT NULL,
    uploaded_at        timestamp with time zone NOT NULL,
    version            bigint                   NOT NULL DEFAULT 0,
    created_at         timestamp with time zone NOT NULL DEFAULT now(),
    created_by         varchar(100),
    last_modified_at   timestamp with time zone,
    last_modified_by   varchar(100),
    CONSTRAINT pk_delivery_photo PRIMARY KEY (id),
    CONSTRAINT fk_delivery_photo_record FOREIGN KEY (delivery_record_id) REFERENCES fulfillment.delivery_record (id),
    CONSTRAINT fk_delivery_photo_carton FOREIGN KEY (carton_outcome_id)
        REFERENCES fulfillment.shipment_carton_outcome (id),
    CONSTRAINT fk_delivery_photo_incident FOREIGN KEY (incident_id) REFERENCES fulfillment.transport_incident (id),
    CONSTRAINT fk_delivery_photo_uploaded_by FOREIGN KEY (uploaded_by) REFERENCES identity.app_user (id),
    CONSTRAINT ck_delivery_photo_kind CHECK (kind IN ('FAILURE_EVIDENCE', 'REFUSAL', 'INCIDENT')),
    -- Exactly the row its kind is about.
    CONSTRAINT ck_delivery_photo_owner CHECK (
        (kind = 'FAILURE_EVIDENCE' AND delivery_record_id IS NOT NULL AND carton_outcome_id IS NULL
            AND incident_id IS NULL)
        OR (kind = 'REFUSAL' AND carton_outcome_id IS NOT NULL AND delivery_record_id IS NULL AND incident_id IS NULL)
        OR (kind = 'INCIDENT' AND incident_id IS NOT NULL AND delivery_record_id IS NULL
            AND carton_outcome_id IS NULL)),
    CONSTRAINT ck_delivery_photo_key CHECK (storage_key LIKE 'documents/%'),
    CONSTRAINT ck_delivery_photo_type CHECK (content_type = 'application/pdf' OR content_type LIKE 'image/%'),
    CONSTRAINT ck_delivery_photo_size CHECK (size_bytes > 0),
    CONSTRAINT ck_delivery_photo_name CHECK (btrim(file_name) <> ''),
    CONSTRAINT uk_delivery_photo_key UNIQUE (storage_key)
);

CREATE INDEX ix_delivery_photo_record ON fulfillment.delivery_photo (delivery_record_id)
    WHERE delivery_record_id IS NOT NULL;
CREATE INDEX ix_delivery_photo_carton ON fulfillment.delivery_photo (carton_outcome_id)
    WHERE carton_outcome_id IS NOT NULL;
CREATE INDEX ix_delivery_photo_incident ON fulfillment.delivery_photo (incident_id) WHERE incident_id IS NOT NULL;
CREATE INDEX ix_delivery_photo_uploaded_by ON fulfillment.delivery_photo (uploaded_by);

COMMENT ON TABLE fulfillment.delivery_photo IS 'Photos of a delivery record besides its proofs of delivery (09 §4.3, BR-28, BR-52, BR-53): FAILURE_EVIDENCE of a failed delivery (1-5), REFUSAL of a refused carton (at least one), INCIDENT of a transport incident. Staff only, never the customer. Append-only.';

CREATE FUNCTION fulfillment.refuse_delivery_photo_change() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    RAISE EXCEPTION 'delivery_photo % is evidence of a delivery and is never changed', OLD.id
        USING ERRCODE = 'check_violation';
END
$$;

CREATE TRIGGER tg_delivery_photo_append_only BEFORE UPDATE OR DELETE ON fulfillment.delivery_photo
    FOR EACH ROW EXECUTE FUNCTION fulfillment.refuse_delivery_photo_change();

-- 3. --------------------------------------------------------------------------------------------------------------------
CREATE FUNCTION fulfillment.check_delivery_record_complete() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    r          fulfillment.delivery_record%ROWTYPE;
    l          fulfillment.dispatch_load%ROWTYPE;
    proofs     int;
    evidence   int;
    on_vehicle int;
    rows_count int;
    received   int;
    short      int;
    outside    int;
    refused    int;
    bad        text;
BEGIN
    IF coalesce(current_setting('fulfillment.replay_history', true), '') = 'on' THEN
        RETURN NULL; -- a seed or a test fixture writing history on purpose (V20270329000100)
    END IF;
    SELECT * INTO r FROM fulfillment.delivery_record WHERE id = NEW.id;
    SELECT * INTO l FROM fulfillment.dispatch_load WHERE id = r.load_id;
    SELECT count(*) INTO proofs FROM fulfillment.shipment_pod_file f WHERE f.delivery_record_id = r.id;
    SELECT count(*) INTO evidence FROM fulfillment.delivery_photo p
     WHERE p.delivery_record_id = r.id AND p.kind = 'FAILURE_EVIDENCE';

    -- The shipment's cartons on the trip's vehicle (on_board), and the carton rows of the record against them.
    WITH on_board AS (
        SELECT p.id FROM fulfillment.package p
         WHERE p.shipment_id = r.shipment_id AND p.status IN ('SEALED', 'LABELED')
           AND (l.load_plan_vehicle_id IS NULL
                OR EXISTS (SELECT 1 FROM fulfillment.load_placement lp
                            WHERE lp.package_id = p.id AND lp.load_plan_vehicle_id = l.load_plan_vehicle_id)))
    SELECT (SELECT count(*) FROM on_board),
           count(o.id),
           count(o.id) FILTER (WHERE o.outcome = 'RECEIVED'),
           count(o.id) FILTER (WHERE o.outcome IN ('REFUSED', 'MISSING')),
           count(o.id) FILTER (WHERE o.package_id NOT IN (SELECT b.id FROM on_board b)),
           count(o.id) FILTER (WHERE o.outcome = 'REFUSED')
      INTO on_vehicle, rows_count, received, short, outside, refused
      FROM fulfillment.shipment_carton_outcome o
     WHERE o.delivery_record_id = r.id;

    IF r.result IN ('DELIVERED', 'DELIVERED_WITH_EXCEPTIONS') THEN
        IF proofs NOT BETWEEN 1 AND 5 OR evidence > 0 THEN
            RAISE EXCEPTION 'tg_delivery_record_complete: delivery record % (%) has % proofs of delivery and % failure '
                'photos: 1-5 proofs, no failure photo (BR-28)', r.id, r.result, proofs, evidence
                USING ERRCODE = 'check_violation';
        END IF;
    ELSIF evidence NOT BETWEEN 1 AND 5 OR proofs > 0 THEN
        RAISE EXCEPTION 'tg_delivery_record_complete: failed delivery record % has % photos and % proofs of delivery: '
            '1-5 photos, no proof (BR-28)', r.id, evidence, proofs USING ERRCODE = 'check_violation';
    END IF;

    IF r.result = 'DELIVERED_WITH_EXCEPTIONS' OR (r.result = 'FAILED' AND r.failure_reason = 'REFUSED') THEN
        IF outside > 0 OR rows_count <> on_vehicle OR on_vehicle = 0 THEN
            RAISE EXCEPTION 'tg_delivery_record_complete: delivery record % says % carton(s), % of them not on the '
                'vehicle, of the % the vehicle carried for the shipment: every carton, once', r.id, rows_count,
                outside, on_vehicle USING ERRCODE = 'check_violation';
        END IF;
        IF r.result = 'DELIVERED_WITH_EXCEPTIONS' AND (received = 0 OR short = 0) THEN
            RAISE EXCEPTION 'tg_delivery_record_complete: delivery record % is a delivery with exceptions with % '
                'received and % refused or missing: at least one of each (BR-46)', r.id, received, short
                USING ERRCODE = 'check_violation';
        END IF;
        IF r.result = 'FAILED' AND refused <> rows_count THEN
            RAISE EXCEPTION 'tg_delivery_record_complete: delivery record % is refused whole: every carton REFUSED',
                r.id USING ERRCODE = 'check_violation';
        END IF;
    ELSIF rows_count > 0 THEN
        RAISE EXCEPTION 'tg_delivery_record_complete: delivery record % (% %) takes no carton row', r.id, r.result,
            coalesce(r.failure_reason, '') USING ERRCODE = 'check_violation';
    END IF;

    SELECT string_agg(o.package_id::text, ', ') INTO bad
      FROM fulfillment.shipment_carton_outcome o
     WHERE o.delivery_record_id = r.id AND o.outcome = 'REFUSED'
       AND NOT EXISTS (SELECT 1 FROM fulfillment.delivery_photo p
                        WHERE p.carton_outcome_id = o.id AND p.kind = 'REFUSAL');
    IF bad IS NOT NULL THEN
        RAISE EXCEPTION 'tg_delivery_record_complete: refused carton(s) % without a photo (BR-52)', bad
            USING ERRCODE = 'check_violation';
    END IF;

    SELECT string_agg(o.package_id::text, ', ') INTO bad
      FROM fulfillment.shipment_carton_outcome o
     WHERE o.delivery_record_id = r.id
       AND (o.outcome = 'MISSING' OR o.refusal_reason IN ('WET', 'TORN', 'CRUSHED'))
       AND NOT EXISTS (SELECT 1 FROM fulfillment.transport_incident_package ip
                         JOIN fulfillment.transport_incident i ON i.id = ip.incident_id
                        WHERE ip.package_id = o.package_id AND i.load_id = r.load_id AND i.cancelled_at IS NULL);
    IF bad IS NOT NULL THEN
        RAISE EXCEPTION 'tg_delivery_record_complete: missing or damaged carton(s) % in no transport incident (BR-53)',
            bad USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER tg_delivery_record_complete AFTER INSERT ON fulfillment.delivery_record
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION fulfillment.check_delivery_record_complete();
