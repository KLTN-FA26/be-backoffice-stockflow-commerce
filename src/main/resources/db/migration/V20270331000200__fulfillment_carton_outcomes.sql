-- =============================================================================
-- What became of each carton at the delivery point (kltn-docs 09 §4.3 steps 2, 4, 5, BR-46, BR-52; GT-10, GT-15;
-- delivery round P5, data design P1a C3; owner decision q1 of P7, 11/12/2026: no CUSTOMER_OTHER). Module: fulfillment.
--
-- A shipment DELIVERED_WITH_EXCEPTIONS says, for every carton on its vehicle, RECEIVED, REFUSED (with one of the
-- refusal criteria printed in the contract - WET, TORN, CRUSHED, WRONG_ITEM - and at least one photo) or MISSING (on
-- the delivery note, not on the vehicle). A shipment the customer refused whole (DELIVERY_FAILED, REFUSED) says
-- REFUSED for every carton, each with its reason and photo. A plain delivery or another failure has no carton rows.
-- The coverage, the photos and the transport incidents are checked when the record's transaction commits
-- (tg_delivery_record_complete, V20270331000400): here, each row on its own.
--
-- A row is written once; the warehouse manager's correction of the cartons (P6) writes a new set naming the
-- correction and marks the old one superseded - the one change a row takes (superseded_at, once).
-- =============================================================================

CREATE TABLE fulfillment.shipment_carton_outcome (
    id                 uuid                     NOT NULL,
    shipment_id        uuid                     NOT NULL,
    package_id         uuid                     NOT NULL,
    delivery_record_id uuid,
    correction_id      uuid,
    outcome            varchar(16)              NOT NULL,
    refusal_reason     varchar(16),
    note               varchar(500),
    recorded_by        uuid                     NOT NULL,
    recorded_at        timestamp with time zone NOT NULL,
    superseded_at      timestamp with time zone,
    version            bigint                   NOT NULL DEFAULT 0,
    created_at         timestamp with time zone NOT NULL DEFAULT now(),
    created_by         varchar(100),
    last_modified_at   timestamp with time zone,
    last_modified_by   varchar(100),
    CONSTRAINT pk_shipment_carton_outcome PRIMARY KEY (id),
    CONSTRAINT fk_shipment_carton_outcome_shipment FOREIGN KEY (shipment_id) REFERENCES fulfillment.shipment (id),
    CONSTRAINT fk_shipment_carton_outcome_package FOREIGN KEY (package_id) REFERENCES fulfillment.package (id),
    CONSTRAINT fk_shipment_carton_outcome_record FOREIGN KEY (delivery_record_id)
        REFERENCES fulfillment.delivery_record (id),
    CONSTRAINT fk_shipment_carton_outcome_correction FOREIGN KEY (correction_id)
        REFERENCES fulfillment.delivery_outcome_correction (id),
    CONSTRAINT fk_shipment_carton_outcome_recorded_by FOREIGN KEY (recorded_by) REFERENCES identity.app_user (id),
    CONSTRAINT ck_shipment_carton_outcome_outcome CHECK (outcome IN ('RECEIVED', 'REFUSED', 'MISSING')),
    -- BR-52: a refused carton names its criterion; nothing else does. No CUSTOMER_OTHER (GT-15).
    CONSTRAINT ck_shipment_carton_outcome_refusal CHECK ((outcome = 'REFUSED') = (refusal_reason IS NOT NULL)
        AND (refusal_reason IS NULL OR refusal_reason IN ('WET', 'TORN', 'CRUSHED', 'WRONG_ITEM'))),
    -- Written at the delivery point (the record) or by a correction (P6): one of the two.
    CONSTRAINT ck_shipment_carton_outcome_source CHECK (num_nonnulls(delivery_record_id, correction_id) = 1),
    CONSTRAINT ck_shipment_carton_outcome_note CHECK (note IS NULL OR btrim(note) <> '')
);

-- One current outcome per carton of a shipment.
CREATE UNIQUE INDEX uk_shipment_carton_outcome_current ON fulfillment.shipment_carton_outcome (shipment_id, package_id)
    WHERE superseded_at IS NULL;
CREATE INDEX ix_shipment_carton_outcome_package ON fulfillment.shipment_carton_outcome (package_id);
CREATE INDEX ix_shipment_carton_outcome_record ON fulfillment.shipment_carton_outcome (delivery_record_id)
    WHERE delivery_record_id IS NOT NULL;
CREATE INDEX ix_shipment_carton_outcome_correction ON fulfillment.shipment_carton_outcome (correction_id)
    WHERE correction_id IS NOT NULL;
CREATE INDEX ix_shipment_carton_outcome_recorded_by ON fulfillment.shipment_carton_outcome (recorded_by);

COMMENT ON TABLE fulfillment.shipment_carton_outcome IS 'What became of each carton of a shipment at the delivery point (09 §4.3 steps 2, 4, 5; BR-46, BR-52): RECEIVED, REFUSED (WET / TORN / CRUSHED / WRONG_ITEM, with photos in delivery_photo) or MISSING. Rows of a DELIVERED_WITH_EXCEPTIONS record cover every carton on the vehicle; a FAILED / REFUSED record refuses every one. Written once; a correction (P6) writes a new set and supersedes the old.';

-- A carton row is the shipment's own carton, of its record's shipment, and changes only to be superseded, once.
CREATE FUNCTION fulfillment.check_shipment_carton_outcome() RETURNS trigger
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
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_shipment_carton_outcome_check BEFORE INSERT OR UPDATE OR DELETE
    ON fulfillment.shipment_carton_outcome
    FOR EACH ROW EXECUTE FUNCTION fulfillment.check_shipment_carton_outcome();
