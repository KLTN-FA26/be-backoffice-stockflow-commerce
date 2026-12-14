-- =============================================================================
-- Transport incidents (kltn-docs 09 §4.3 step 9, BR-53; XR-5; delivery round P5, data design P1a C5). Module:
-- fulfillment.
--
-- The record of cartons lost or damaged on the way: the trip, its vehicle and driver, the shipment when there is one,
-- the cartons, LOST / DAMAGED / OTHER, the cause, photos (delivery_photo, kind INCIDENT). The driver records it on the
-- app - with a delivery or on its own, on the road - or the warehouse manager does (entered_by_manager). It is only a
-- record: responsibility and insurance are settled outside the system; a write-down of the cartons (20 §4.3) names it
-- later (P7). Required when a delivery has a MISSING carton or one refused WET / TORN / CRUSHED
-- (tg_delivery_record_complete, V20270331000400). Never deleted; the warehouse manager may cancel one with a reason
-- (P6/P7), the one change it takes.
-- =============================================================================

CREATE TABLE fulfillment.transport_incident (
    id                 uuid                     NOT NULL,
    load_id            uuid                     NOT NULL,
    vehicle_id         uuid,
    driver_user_id     uuid,
    shipment_id        uuid,
    delivery_record_id uuid,
    type               varchar(16)              NOT NULL,
    cause              varchar(1000)            NOT NULL,
    recorded_by        uuid                     NOT NULL,
    recorded_at        timestamp with time zone NOT NULL,
    entered_by_manager boolean                  NOT NULL DEFAULT false,
    cancelled_at       timestamp with time zone,
    cancelled_by       uuid,
    cancel_reason      varchar(500),
    version            bigint                   NOT NULL DEFAULT 0,
    created_at         timestamp with time zone NOT NULL DEFAULT now(),
    created_by         varchar(100),
    last_modified_at   timestamp with time zone,
    last_modified_by   varchar(100),
    CONSTRAINT pk_transport_incident PRIMARY KEY (id),
    CONSTRAINT fk_transport_incident_load FOREIGN KEY (load_id) REFERENCES fulfillment.dispatch_load (id),
    CONSTRAINT fk_transport_incident_vehicle FOREIGN KEY (vehicle_id) REFERENCES fulfillment.vehicle (id),
    CONSTRAINT fk_transport_incident_driver FOREIGN KEY (driver_user_id)
        REFERENCES fulfillment.driver_profile (user_id),
    CONSTRAINT fk_transport_incident_shipment FOREIGN KEY (shipment_id) REFERENCES fulfillment.shipment (id),
    CONSTRAINT fk_transport_incident_record FOREIGN KEY (delivery_record_id)
        REFERENCES fulfillment.delivery_record (id),
    CONSTRAINT fk_transport_incident_recorded_by FOREIGN KEY (recorded_by) REFERENCES identity.app_user (id),
    CONSTRAINT fk_transport_incident_cancelled_by FOREIGN KEY (cancelled_by) REFERENCES identity.app_user (id),
    CONSTRAINT ck_transport_incident_type CHECK (type IN ('LOST', 'DAMAGED', 'OTHER')),
    CONSTRAINT ck_transport_incident_cause CHECK (btrim(cause) <> ''),
    -- An incident recorded with a delivery is of that delivery's shipment.
    CONSTRAINT ck_transport_incident_record CHECK (delivery_record_id IS NULL OR shipment_id IS NOT NULL),
    CONSTRAINT ck_transport_incident_cancelled CHECK ((cancelled_at IS NULL) = (cancelled_by IS NULL)
        AND (cancelled_at IS NULL) = (cancel_reason IS NULL)
        AND (cancel_reason IS NULL OR btrim(cancel_reason) <> ''))
);

CREATE INDEX ix_transport_incident_load ON fulfillment.transport_incident (load_id, recorded_at, id);
CREATE INDEX ix_transport_incident_vehicle ON fulfillment.transport_incident (vehicle_id) WHERE vehicle_id IS NOT NULL;
CREATE INDEX ix_transport_incident_driver ON fulfillment.transport_incident (driver_user_id)
    WHERE driver_user_id IS NOT NULL;
CREATE INDEX ix_transport_incident_shipment ON fulfillment.transport_incident (shipment_id)
    WHERE shipment_id IS NOT NULL;
CREATE INDEX ix_transport_incident_record ON fulfillment.transport_incident (delivery_record_id)
    WHERE delivery_record_id IS NOT NULL;
CREATE INDEX ix_transport_incident_recorded_by ON fulfillment.transport_incident (recorded_by);
CREATE INDEX ix_transport_incident_cancelled_by ON fulfillment.transport_incident (cancelled_by)
    WHERE cancelled_by IS NOT NULL;

CREATE TABLE fulfillment.transport_incident_package (
    incident_id uuid NOT NULL,
    package_id  uuid NOT NULL,
    CONSTRAINT pk_transport_incident_package PRIMARY KEY (incident_id, package_id),
    CONSTRAINT fk_transport_incident_package_incident FOREIGN KEY (incident_id)
        REFERENCES fulfillment.transport_incident (id),
    CONSTRAINT fk_transport_incident_package_package FOREIGN KEY (package_id) REFERENCES fulfillment.package (id)
);
CREATE INDEX ix_transport_incident_package_package ON fulfillment.transport_incident_package (package_id);

COMMENT ON TABLE fulfillment.transport_incident IS 'A carton lost or damaged on the way (09 §4.3 step 9, BR-53; XR-5): trip, vehicle, driver, shipment if any, the cartons (transport_incident_package), LOST / DAMAGED / OTHER, the cause, photos (delivery_photo INCIDENT). Recorded by the driver, or the warehouse manager (entered_by_manager). Only a record; required for a MISSING carton or one refused WET / TORN / CRUSHED. Never deleted; cancelled with a reason, once.';
COMMENT ON COLUMN fulfillment.transport_incident.delivery_record_id IS 'Set when it was recorded with that delivery (in the same request); NULL for one recorded on the road or by the warehouse manager.';
COMMENT ON COLUMN fulfillment.transport_incident.vehicle_id IS 'The trip''s vehicle at the time (NULL only on a trip of before, with no vehicle of the company).';

-- The incident is of the trip as it is: out or back (the warehouse manager may record one after it came back, before
-- a write-down), its own vehicle and driver, a shipment on its manifest. Never deleted; cancelled once, nothing else.
CREATE FUNCTION fulfillment.check_transport_incident() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    l fulfillment.dispatch_load%ROWTYPE;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'transport_incident % is a record and is never deleted: cancel it with a reason', OLD.id
            USING ERRCODE = 'check_violation';
    END IF;
    IF TG_OP = 'UPDATE' THEN
        IF OLD.cancelled_at IS NOT NULL
           OR (to_jsonb(NEW) - 'cancelled_at' - 'cancelled_by' - 'cancel_reason' - 'version' - 'last_modified_at'
                   - 'last_modified_by')
              IS DISTINCT FROM (to_jsonb(OLD) - 'cancelled_at' - 'cancelled_by' - 'cancel_reason' - 'version'
                   - 'last_modified_at' - 'last_modified_by') THEN
            RAISE EXCEPTION 'transport_incident % changes only once, to be cancelled with a reason', OLD.id
                USING ERRCODE = 'check_violation';
        END IF;
        RETURN NEW;
    END IF;
    IF coalesce(current_setting('fulfillment.replay_history', true), '') = 'on' THEN
        RETURN NEW;
    END IF;
    IF NEW.cancelled_at IS NOT NULL THEN
        RAISE EXCEPTION 'transport_incident: an incident is recorded standing, and cancelled later'
            USING ERRCODE = 'check_violation';
    END IF;
    SELECT * INTO l FROM fulfillment.dispatch_load WHERE id = NEW.load_id;
    IF l.id IS NULL THEN
        RETURN NEW; -- fk_transport_incident_load
    END IF;
    IF l.status NOT IN ('DISPATCHED', 'COMPLETED') THEN
        RAISE EXCEPTION 'transport_incident: load % is %: an incident happens on a trip that left (BR-53)', l.code,
            l.status USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.vehicle_id IS DISTINCT FROM l.vehicle_id OR NEW.driver_user_id IS DISTINCT FROM l.driver_user_id THEN
        RAISE EXCEPTION 'transport_incident: the vehicle and the driver are load %''s own', l.code
            USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.shipment_id IS NOT NULL
       AND NOT EXISTS (SELECT 1 FROM fulfillment.dispatch_load_shipment ls
                        WHERE ls.load_id = NEW.load_id AND ls.shipment_id = NEW.shipment_id AND ls.active) THEN
        RAISE EXCEPTION 'transport_incident: shipment % is not on load %', NEW.shipment_id, l.code
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_transport_incident_check BEFORE INSERT OR UPDATE OR DELETE ON fulfillment.transport_incident
    FOR EACH ROW EXECUTE FUNCTION fulfillment.check_transport_incident();

-- A carton of an incident is a carton the trip carried (of the incident's shipment, when it names one). Append-only.
CREATE FUNCTION fulfillment.check_transport_incident_package() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    i fulfillment.transport_incident%ROWTYPE;
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'transport_incident_package is append-only' USING ERRCODE = 'check_violation';
    END IF;
    IF coalesce(current_setting('fulfillment.replay_history', true), '') = 'on' THEN
        RETURN NEW;
    END IF;
    SELECT * INTO i FROM fulfillment.transport_incident WHERE id = NEW.incident_id;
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

CREATE TRIGGER tg_transport_incident_package_check BEFORE INSERT OR UPDATE OR DELETE
    ON fulfillment.transport_incident_package
    FOR EACH ROW EXECUTE FUNCTION fulfillment.check_transport_incident_package();
