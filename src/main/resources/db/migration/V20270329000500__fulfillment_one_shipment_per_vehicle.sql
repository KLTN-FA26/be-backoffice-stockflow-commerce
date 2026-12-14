-- =============================================================================
-- One shipment per vehicle (kltn-docs 09 §4.2 step 5 and 8, BR-15, BR-56; owner decision XR-7, 11/12/2026).
-- Module: fulfillment.
--
-- When a load plan is confirmed, a shipment whose cartons the plan placed on several vehicles is split: it keeps the
-- cartons of its first vehicle (lowest seq), and the cartons of each other vehicle become a new shipment of the same
-- order, check session (so the same delivery batch) and warehouse, READY_TO_DISPATCH, with a new code. Each trip then
-- lists only its own shipments and a shipment is handed over with its vehicle. The "LP-3" model - one shipment on
-- several vehicles, handed over at the last of them - stays only for the plans that already had a vehicle loading or
-- gone when this ran. The application splits (ShipmentsPerVehicle, at LoadPlanService.confirm); this file states the
-- rule in the database and converts the plans waiting to leave.
--
-- What changes, in order:
--   1. load_plan.shipments_span_vehicles: true for a plan kept on the LP-3 model (set in step 6, never changed again
--      - tg_load_plan_shipments_span); false for every other plan, and for every plan made from now on.
--   2. tg_package_in_load_plan: a carton held by a plan may change shipment only to the shipment its plan member
--      already names (the split moves the member first, then the carton). Status and sizes stay frozen as before.
--   3. tg_load_plan_package_check: a held member may move to another shipment only of the same order, waiting for
--      dispatch at the plan's warehouse (before, an active member's update was not checked at all); and, deferred to
--      commit, a held member and its carton name the same shipment (tg_load_plan_package_shipment_agrees).
--   4. tg_dispatch_load_shipment_check (the BR-56 guarantee): a shipment is an active member of at most one trip that
--      is not cancelled - unless both trips are of the same plan kept on the LP-3 model (step 1), or the session
--      replays history on purpose (SET fulfillment.replay_history = 'on', as V20270329000100 allows). It also checks a
--      member whose shipment changes, not only one becoming active.
--   5. Conversion: every CONFIRMED plan none of whose trips is LOADING, DISPATCHED or COMPLETED has its shipments on
--      several vehicles split as the application would: the new shipment (code <order number>-S<next free n>, a
--      READY_TO_DISPATCH timeline row, partial with a note naming the shipment it came from), the plan members and
--      the cartons moved to it, the original's package_count lowered, and the vehicle's live trip listing the new
--      shipment instead of the old one (its version moved: a document pack printed before is out of date and is
--      printed again). Left-behind cartons stay with the original shipment, split at the plan's first handover.
--   6. Every CONFIRMED plan with a trip LOADING, DISPATCHED or COMPLETED that still spreads a shipment over vehicles
--      keeps the LP-3 model: shipments_span_vehicles = true.
-- Nothing is announced to the other modules for the shipments made here (a migration publishes no event): the order
-- learns of a shipment at its handover, as for every shipment.
-- =============================================================================

-- 1. The plans kept on the LP-3 model -----------------------------------------------------------------------------
ALTER TABLE fulfillment.load_plan ADD COLUMN shipments_span_vehicles boolean NOT NULL DEFAULT false;

COMMENT ON COLUMN fulfillment.load_plan.shipments_span_vehicles IS 'True only for a plan confirmed before BR-56 (11/12/2026) that already had a vehicle loading or gone: it keeps the "LP-3" model, one shipment on several of its trips, handed over at the last of them. Every other plan has one shipment per vehicle (tg_dispatch_load_shipment_check). Set by V20270330000100, never changed.';

CREATE FUNCTION fulfillment.check_load_plan_shipments_span() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF coalesce(current_setting('fulfillment.replay_history', true), '') = 'on' THEN
        RETURN NEW;
    END IF;
    IF (TG_OP = 'INSERT' AND NEW.shipments_span_vehicles)
       OR (TG_OP = 'UPDATE' AND NEW.shipments_span_vehicles IS DISTINCT FROM OLD.shipments_span_vehicles) THEN
        RAISE EXCEPTION 'tg_load_plan_shipments_span: load plan % - one shipment per vehicle (BR-56); only the plans '
            'kept on the old model when it came in may spread a shipment over vehicles', NEW.code
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_load_plan_shipments_span';
    END IF;
    RETURN NEW;
END
$$;

-- 2. A held carton changes shipment only with its plan member ----------------------------------------------------
CREATE OR REPLACE FUNCTION fulfillment.guard_package_in_load_plan() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF NEW.status IS DISTINCT FROM OLD.status
        OR NEW.length_cm IS DISTINCT FROM OLD.length_cm OR NEW.width_cm IS DISTINCT FROM OLD.width_cm
        OR NEW.height_cm IS DISTINCT FROM OLD.height_cm OR NEW.weight_kg IS DISTINCT FROM OLD.weight_kg
        OR NEW.rotatable IS DISTINCT FROM OLD.rotatable THEN
        IF EXISTS (SELECT 1 FROM fulfillment.load_plan_package lp WHERE lp.package_id = OLD.id AND lp.active) THEN
            RAISE EXCEPTION 'tg_package_in_load_plan: package % is in a load plan', OLD.label_code
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_package_in_load_plan';
        END IF;
    END IF;
    -- BR-56: the split per vehicle moves the plan member first; any other change of shipment is refused.
    IF NEW.shipment_id IS DISTINCT FROM OLD.shipment_id
       AND EXISTS (SELECT 1 FROM fulfillment.load_plan_package lp
                    WHERE lp.package_id = OLD.id AND lp.active AND lp.shipment_id IS DISTINCT FROM NEW.shipment_id) THEN
        RAISE EXCEPTION 'tg_package_in_load_plan: package % is in a load plan', OLD.label_code
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_package_in_load_plan';
    END IF;
    RETURN NEW;
END
$$;

-- 3. A held member moves only to a waiting shipment of the same order; at commit it agrees with its carton --------
CREATE OR REPLACE FUNCTION fulfillment.check_load_plan_package() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    p    fulfillment.package%ROWTYPE;
    s    fulfillment.shipment%ROWTYPE;
    was  fulfillment.shipment%ROWTYPE;
    plan fulfillment.load_plan%ROWTYPE;
BEGIN
    IF TG_OP = 'UPDATE' AND OLD.active AND NEW.active AND NEW.shipment_id IS DISTINCT FROM OLD.shipment_id THEN
        SELECT * INTO s FROM fulfillment.shipment WHERE id = NEW.shipment_id;
        SELECT * INTO was FROM fulfillment.shipment WHERE id = OLD.shipment_id;
        SELECT * INTO plan FROM fulfillment.load_plan WHERE id = NEW.load_plan_id;
        IF s.status <> 'READY_TO_DISPATCH' OR s.order_id <> was.order_id OR s.warehouse_id <> plan.warehouse_id THEN
            RAISE EXCEPTION 'tg_load_plan_package_check: a held package moves only to a shipment of the same order '
                'waiting for dispatch at the plan''s warehouse, not to %', s.code
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_load_plan_package_check';
        END IF;
        RETURN NEW;
    END IF;
    IF NOT NEW.active OR (TG_OP = 'UPDATE' AND OLD.active) THEN
        RETURN NEW;
    END IF;
    SELECT * INTO p FROM fulfillment.package WHERE id = NEW.package_id;
    SELECT * INTO plan FROM fulfillment.load_plan WHERE id = NEW.load_plan_id;
    IF p.status NOT IN ('SEALED', 'LABELED') OR p.weight_kg IS NULL OR p.weight_kg <= 0 OR p.length_cm IS NULL
        OR p.length_cm <= 0 OR p.width_cm IS NULL OR p.width_cm <= 0 OR p.height_cm IS NULL OR p.height_cm <= 0
        OR p.shipment_id IS DISTINCT FROM NEW.shipment_id THEN
        RAISE EXCEPTION 'tg_load_plan_package_check: package % is not a sealed or labelled, measured parcel of its '
            'shipment', p.label_code USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_load_plan_package_check';
    END IF;
    SELECT * INTO s FROM fulfillment.shipment WHERE id = NEW.shipment_id;
    IF s.status <> 'READY_TO_DISPATCH' OR s.warehouse_id <> plan.warehouse_id THEN
        RAISE EXCEPTION 'tg_load_plan_package_check: shipment % is not waiting for dispatch at the plan''s warehouse',
            s.code USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_load_plan_package_check';
    END IF;
    RETURN NEW;
END
$$;

CREATE FUNCTION fulfillment.check_load_plan_package_shipment_agrees() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    label text;
BEGIN
    SELECT p.label_code INTO label FROM fulfillment.load_plan_package lp
      JOIN fulfillment.package p ON p.id = lp.package_id
     WHERE lp.id = NEW.id AND lp.active AND p.shipment_id IS DISTINCT FROM lp.shipment_id;
    IF FOUND THEN
        RAISE EXCEPTION 'tg_load_plan_package_shipment_agrees: package % is held by a plan for another shipment than '
            'its own', label USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_load_plan_package_shipment_agrees';
    END IF;
    RETURN NULL;
END
$$;

-- 4. One shipment per vehicle on the trips --------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION fulfillment.check_load_shipment() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    s fulfillment.shipment%ROWTYPE;
    l fulfillment.dispatch_load%ROWTYPE;
    plan_id UUID;
    spans boolean;
    other text;
BEGIN
    IF NOT NEW.active OR (TG_OP = 'UPDATE' AND OLD.active AND NEW.shipment_id = OLD.shipment_id) THEN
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
    IF coalesce(current_setting('fulfillment.replay_history', true), '') = 'on' THEN
        RETURN NEW;
    END IF;
    SELECT p.shipments_span_vehicles INTO spans FROM fulfillment.load_plan p WHERE p.id = plan_id;
    SELECT ol.code INTO other FROM fulfillment.dispatch_load_shipment o
      JOIN fulfillment.dispatch_load ol ON ol.id = o.load_id
      LEFT JOIN fulfillment.load_plan_vehicle ov ON ov.id = ol.load_plan_vehicle_id
     WHERE o.shipment_id = NEW.shipment_id AND o.active AND o.load_id <> NEW.load_id AND ol.status <> 'CANCELLED'
       AND NOT (coalesce(spans, false) AND ov.load_plan_id IS NOT DISTINCT FROM plan_id)
     LIMIT 1;
    IF other IS NOT NULL THEN
        RAISE EXCEPTION 'tg_dispatch_load_shipment_check: shipment % is on trip % already - one shipment per vehicle '
            '(BR-56)', s.code, other USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_dispatch_load_shipment_check';
    END IF;
    RETURN NEW;
END
$$;

DROP TRIGGER tg_dispatch_load_shipment_check ON fulfillment.dispatch_load_shipment;
CREATE TRIGGER tg_dispatch_load_shipment_check BEFORE INSERT OR UPDATE OF active, shipment_id
    ON fulfillment.dispatch_load_shipment FOR EACH ROW EXECUTE FUNCTION fulfillment.check_load_shipment();

-- 5. The confirmed plans waiting to leave: split per vehicle --------------------------------------------------------
DO $$
DECLARE
    r        record;
    sh       fulfillment.shipment%ROWTYPE;
    plan     fulfillment.load_plan%ROWTYPE;
    order_no text;
    n        bigint;
    new_code text;
    new_id   uuid;
    trip     uuid;
BEGIN
    FOR r IN
        WITH waiting AS (
            SELECT p.id FROM fulfillment.load_plan p
             WHERE p.status = 'CONFIRMED'
               AND NOT EXISTS (SELECT 1 FROM fulfillment.dispatch_load l
                                 JOIN fulfillment.load_plan_vehicle pv ON pv.id = l.load_plan_vehicle_id
                                WHERE pv.load_plan_id = p.id
                                  AND l.status IN ('LOADING', 'DISPATCHED', 'COMPLETED'))
        ), placed AS (
            SELECT lp.load_plan_id, lp.shipment_id, pv.id AS vehicle_id, pv.seq, lp.package_id
              FROM fulfillment.load_plan_package lp
              JOIN fulfillment.load_placement pl ON pl.load_plan_id = lp.load_plan_id AND pl.package_id = lp.package_id
              JOIN fulfillment.load_plan_vehicle pv ON pv.id = pl.load_plan_vehicle_id AND pv.active
             WHERE lp.active AND lp.load_plan_id IN (SELECT id FROM waiting)
        ), spanning AS (
            SELECT load_plan_id, shipment_id, min(seq) AS kept_seq
              FROM placed GROUP BY load_plan_id, shipment_id HAVING count(DISTINCT seq) > 1
        )
        SELECT x.load_plan_id, x.shipment_id, x.vehicle_id, x.seq, array_agg(x.package_id ORDER BY x.package_id) AS cartons
          FROM placed x JOIN spanning s ON s.load_plan_id = x.load_plan_id AND s.shipment_id = x.shipment_id
         WHERE x.seq > s.kept_seq
         GROUP BY x.load_plan_id, x.shipment_id, x.vehicle_id, x.seq
         ORDER BY x.shipment_id, x.seq
    LOOP
        SELECT * INTO sh FROM fulfillment.shipment WHERE id = r.shipment_id FOR UPDATE;
        SELECT * INTO plan FROM fulfillment.load_plan WHERE id = r.load_plan_id;
        IF sh.status <> 'READY_TO_DISPATCH' THEN
            RAISE NOTICE 'Shipment % of confirmed plan % is %: not split', sh.code, plan.code, sh.status;
            CONTINUE;
        END IF;
        SELECT o.order_number INTO order_no FROM ordering.customer_order o WHERE o.id = sh.order_id;
        order_no := coalesce(order_no, regexp_replace(sh.code, '-S\d+$', ''));
        SELECT count(*) + 1 INTO n FROM fulfillment.shipment WHERE order_id = sh.order_id;
        LOOP
            new_code := order_no || '-S' || n;
            EXIT WHEN NOT EXISTS (SELECT 1 FROM fulfillment.shipment WHERE code = new_code);
            n := n + 1;
        END LOOP;
        new_id := gen_random_uuid();
        INSERT INTO fulfillment.shipment (id, pack_id, order_id, status, version, created_at, created_by, code,
                                          request_id, warehouse_id, package_count, partial, partial_note, ready_at,
                                          ready_by, whole_order_handover)
        VALUES (new_id, sh.pack_id, sh.order_id, 'READY_TO_DISPATCH', 0, NOW(), 'flyway', new_code, gen_random_uuid(),
                sh.warehouse_id, cardinality(r.cartons), true,
                format('Split off shipment %s at the confirmation of load plan %s: its cartons on vehicle %s (one '
                       || 'shipment per vehicle)', sh.code, plan.code, r.seq),
                NOW(), plan.confirmed_by, false);
        INSERT INTO fulfillment.shipment_event (id, shipment_id, status, occurred_at, source, note, recorded_by,
                                                version, created_at, created_by)
        VALUES (gen_random_uuid(), new_id, 'READY_TO_DISPATCH', NOW(), 'MANUAL',
                format('Split off shipment %s at the confirmation of load plan %s: its cartons on vehicle %s (one '
                       || 'shipment per vehicle)', sh.code, plan.code, r.seq),
                plan.confirmed_by, 0, NOW(), 'flyway');
        -- The plan member first, then the carton (tg_package_in_load_plan), then the counts.
        UPDATE fulfillment.load_plan_package
           SET shipment_id = new_id, version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
         WHERE load_plan_id = r.load_plan_id AND package_id = ANY (r.cartons) AND active;
        UPDATE fulfillment.package
           SET shipment_id = new_id, version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
         WHERE id = ANY (r.cartons);
        UPDATE fulfillment.shipment
           SET package_count = package_count - cardinality(r.cartons), version = version + 1,
               last_modified_at = NOW(), last_modified_by = 'flyway'
         WHERE id = sh.id;
        -- The vehicle's live trip lists the new shipment instead of the old one.
        SELECT l.id INTO trip FROM fulfillment.dispatch_load l
         WHERE l.load_plan_vehicle_id = r.vehicle_id AND l.status <> 'CANCELLED';
        IF trip IS NOT NULL THEN
            UPDATE fulfillment.dispatch_load_shipment
               SET shipment_id = new_id, version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
             WHERE load_id = trip AND shipment_id = sh.id AND active;
            UPDATE fulfillment.dispatch_load
               SET version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
             WHERE id = trip;
        END IF;
        UPDATE fulfillment.load_plan
           SET version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
         WHERE id = r.load_plan_id;
    END LOOP;
END
$$;

-- 6. The plans already on their way keep the LP-3 model --------------------------------------------------------------
UPDATE fulfillment.load_plan p
   SET shipments_span_vehicles = true
 WHERE p.status = 'CONFIRMED'
   AND EXISTS (SELECT 1 FROM fulfillment.dispatch_load l
                 JOIN fulfillment.load_plan_vehicle pv ON pv.id = l.load_plan_vehicle_id
                WHERE pv.load_plan_id = p.id AND l.status IN ('LOADING', 'DISPATCHED', 'COMPLETED'))
   AND EXISTS (SELECT 1 FROM fulfillment.load_plan_package lp
                 JOIN fulfillment.load_placement pl ON pl.load_plan_id = lp.load_plan_id AND pl.package_id = lp.package_id
                 JOIN fulfillment.load_plan_vehicle pv ON pv.id = pl.load_plan_vehicle_id AND pv.active
                WHERE lp.load_plan_id = p.id AND lp.active
                GROUP BY lp.shipment_id HAVING count(DISTINCT pv.seq) > 1);

-- The rules after the data: from here every new plan has one shipment per vehicle.
CREATE TRIGGER tg_load_plan_shipments_span BEFORE INSERT OR UPDATE OF shipments_span_vehicles ON fulfillment.load_plan
    FOR EACH ROW EXECUTE FUNCTION fulfillment.check_load_plan_shipments_span();

CREATE CONSTRAINT TRIGGER tg_load_plan_package_shipment_agrees AFTER UPDATE OF shipment_id ON fulfillment.load_plan_package
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION fulfillment.check_load_plan_package_shipment_agrees();
