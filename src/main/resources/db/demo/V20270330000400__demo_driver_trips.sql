-- =============================================================================
-- Demo: trips of the company's own vehicles and drivers, for the driver app (kltn-docs 09 §4.2 steps 6-8, §4.3, §4.5,
-- BR-49, BR-51, BR-55; delivery rounds P2 and P4). Demo only (db/demo). Ids are md5('demo:trip:...')::uuid.
--
-- What it holds, at warehouse DNI ("Kho Đồng Nai", V20261128000200), with its demo drivers (V20270328000400) and its
-- demo TRUCK-2T5 vehicles (V20270327000300):
--   * trip K - COMPLETED, driver demo.taixe.dni.2: WF5-K's 5 cartons (V20261222000500) handed over, DEPARTED, ARRIVED,
--     the shipment DELIVERED with its proof of delivery (recorded by the warehouse manager on the web, the way of
--     before the driver records outcomes), RETURNED; the order DELIVERED, its installment after delivery DUE.
--   * trip H - DISPATCHED, driver demo.taixe.dni.1: WF5-H's 5 cartons handed over and DEPARTED; the driver taps
--     "Đã tới nơi" next. The order SHIPPED.
--   * trip L - ASSIGNED, driver demo.taixe.dni.2 and trip K's vehicle (free again once K came back, BR-49): WF5-L's 5
--     cartons on its manifest; the warehouse prints the pack and hands it over next. The order stays PACKED.
-- The drivers of HCM (demo.taixe.hcm.1 / .2) and HCM's vehicles are left free: tools/db/qa/99_load_assignment.sql and
-- 99_journey_milestones.sql assign them.
--
-- How the trips came to be, each step as the application writes it (no step needs fulfillment.replay_history): WF5-H,
-- K and L were on carriers' trucks being loaded since yesterday afternoon (LOADING, scanned on, V20261222000500), a
-- trip of before XR-2. Half an hour after the last scan each truck is called off under control
-- (DispatchService.cancelControlled, reason XE_HONG): its parcels come off the manifest and wait to be scanned off
-- (dispatch_load_unload), the load is CANCELLED and the plan vehicle gets a PLANNED replacement trip with a trip code
-- (TripCode, the trip_code_counter upsert) carrying the same shipment. The parcels are scanned off; their labels of the
-- old kind are printed again (legacy_label, LC-CU-b - the handover refuses them otherwise); then the trips are given a
-- vehicle and a driver (LoadAssignments: ASSIGNED, load_assignment), K and H get their document pack printed and are
-- handed over (DispatchService.handOverVehicle: shipment HANDED_OVER and its timeline row, the order's shipment, units
-- and SHIPPED, the trip DISPATCHED, the ticks, the plan DISPATCHED once its one vehicle left), the drivers tap their
-- milestones (TripJourneys), K's delivery is recorded with its proof (ShipmentService, OrderServiceImpl.
-- recordShipmentDelivered, the payment listener reaching the installment) and K comes back (COMPLETED). L is assigned
-- after K came back. The rules each step meets: tg_dispatch_load_shipment_check (the old membership off before the new
-- one, one live trip per shipment), uk_dispatch_load_plan_vehicle (the old trip CANCELLED before its replacement),
-- tg_dispatch_load_assignment (an AVAILABLE vehicle of DNI of the plan vehicle's type, an ACTIVE driver profile at
-- DNI), uk_dispatch_load_*_on_trip (BR-49), tg_dispatch_load_unload_pending (nothing of the new trip to scan off),
-- ck_dispatch_load_dispatched / _loading / _vehicle_booked, tg_package_carton (label version forward only),
-- tg_package_in_load_plan (no status, size or shipment change), tg_order_shipment_delivery_batch (the batch released),
-- tg_order_status_transition (PACKED -> SHIPPED -> DELIVERED), tg_tracking_milestone_journey (DEPARTED on a DISPATCHED
-- trip, ARRIVED after it for a HANDED_OVER shipment on the manifest, RETURNED once nothing waits), tg_shipment_delivered_
-- proof (a proof of delivery at commit), tg_dispatch_load_completed / tg_tracking_milestone_returned (RETURNED and
-- COMPLETED together), check_installment_transition (NOT_DUE -> DUE, reached once). The deferred checks run between
-- steps (SET CONSTRAINTS ALL IMMEDIATE), where the application commits.
--
-- Times count from the last scan onto those trucks (yesterday about 16:00, Vietnam time), so every step is in the past
-- whenever the database is built: K back about 21:00 yesterday, L assigned after it.
-- What it leaves out, as V20261128000200 and V20261222000500 do: the events and what listens to them (the draft
-- e-invoice of K's delivery, notifications, chat cards) and the files (the proof of delivery names a key with no object
-- behind it). A database without those WF-05 loads LOADING, or without the drivers and two free vehicles, changes
-- nothing.
-- =============================================================================

CREATE TEMP TABLE t_trip ON COMMIT DROP AS
SELECT w.key, w.seq, w.goal, l.id AS old_load, l.warehouse_id, l.load_plan_vehicle_id AS plan_vehicle,
       pv.load_plan_id AS plan_id, pv.vehicle_type_id AS plan_type, pv.seq AS vehicle_seq, lp.code AS plan_code,
       ls.shipment_id, s.code AS shipment_code, s.order_id, o.order_number, pk.delivery_batch_id AS batch_id,
       u.id AS driver_id, u.full_name AS driver_name, dp.phone AS driver_phone,
       md5('demo:trip:load:' || w.key)::uuid AS load_id
  FROM (VALUES ('K', 'WF5-K-1', 1, 'demo.taixe.dni.2', 'COMPLETED'),
               ('H', 'WF5-H-1', 2, 'demo.taixe.dni.1', 'DISPATCHED'),
               ('L', 'WF5-L-1', 3, 'demo.taixe.dni.2', 'ASSIGNED')) AS w(key, wf05, seq, driver, goal)
  JOIN fulfillment.dispatch_load l ON l.id = md5('demo:wf05:load:' || w.wf05)::uuid AND l.status = 'LOADING'
  JOIN fulfillment.load_plan_vehicle pv ON pv.id = l.load_plan_vehicle_id AND pv.active
  JOIN fulfillment.load_plan lp ON lp.id = pv.load_plan_id AND lp.status = 'CONFIRMED'
                               AND NOT lp.shipments_span_vehicles
  JOIN fulfillment.dispatch_load_shipment ls ON ls.load_id = l.id AND ls.active
  JOIN fulfillment.shipment s ON s.id = ls.shipment_id AND s.status = 'READY_TO_DISPATCH'
  JOIN fulfillment.pack pa ON pa.id = s.pack_id
  JOIN fulfillment.pick pk ON pk.id = pa.pick_id AND pk.delivery_batch_id IS NOT NULL
  JOIN ordering.customer_order o ON o.id = s.order_id AND o.status = 'PACKED'
  JOIN identity.app_user u ON u.username = w.driver AND u.status = 'ACTIVE'
  JOIN fulfillment.driver_profile dp ON dp.user_id = u.id AND dp.warehouse_id = l.warehouse_id
                                    AND dp.status = 'ACTIVE';

-- All three or none: each trip is what the steps below expect - one shipment, the whole of its order, every carton
-- labelled and placed on the plan's one vehicle, nothing to scan off, the order's batch released, no shipment of the
-- order recorded yet, the driver on no live trip.
DELETE FROM t_trip
 WHERE (SELECT count(*) FROM t_trip) <> 3
    OR (SELECT count(DISTINCT key) FROM t_trip) <> 3
    OR (SELECT count(DISTINCT warehouse_id) FROM t_trip) <> 1
    OR (SELECT count(DISTINCT plan_type) FROM t_trip) <> 1
    OR (SELECT id FROM identity.app_user WHERE username = 'demo.quanly.dn') IS NULL
    OR (SELECT id FROM identity.app_user WHERE username = 'demo.kho.dn') IS NULL
    OR EXISTS (SELECT 1 FROM t_trip t
                WHERE (SELECT count(*) FROM fulfillment.load_plan_vehicle v WHERE v.load_plan_id = t.plan_id AND v.active) <> 1
                   OR (SELECT count(*) FROM fulfillment.dispatch_load_shipment m WHERE m.load_id = t.old_load AND m.active) <> 1
                   OR EXISTS (SELECT 1 FROM fulfillment.dispatch_load_unload u WHERE u.load_id = t.old_load AND u.unloaded_at IS NULL)
                   OR EXISTS (SELECT 1 FROM ordering.order_shipment os WHERE os.order_id = t.order_id)
                   OR NOT EXISTS (SELECT 1 FROM ordering.delivery_batch_release r WHERE r.delivery_batch_id = t.batch_id)
                   OR EXISTS (SELECT 1 FROM fulfillment.package p WHERE p.shipment_id = t.shipment_id
                                 AND (p.status <> 'LABELED' OR p.pick_line_id IS NULL
                                      OR NOT EXISTS (SELECT 1 FROM fulfillment.load_placement lc
                                                      WHERE lc.load_plan_vehicle_id = t.plan_vehicle
                                                        AND lc.package_id = p.id)))
                   OR NOT EXISTS (SELECT 1 FROM fulfillment.package p WHERE p.shipment_id = t.shipment_id)
                   OR (SELECT coalesce(sum(pl.picked_qty), 0) FROM fulfillment.package p
                         JOIN fulfillment.pick_line pl ON pl.id = p.pick_line_id WHERE p.shipment_id = t.shipment_id)
                      <> (SELECT coalesce(sum(ol.quantity - ol.cancelled_quantity), 0) FROM ordering.order_line ol
                           WHERE ol.order_id = t.order_id)
                   OR EXISTS (SELECT 1 FROM fulfillment.dispatch_load d
                               WHERE d.driver_user_id = t.driver_id AND d.status IN ('ASSIGNED', 'DISPATCHED')));

-- Two AVAILABLE vehicles of the plans' type at the warehouse, on no live trip: the first for K (then L), the second
-- for H.
CREATE TEMP TABLE t_vehicle ON COMMIT DROP AS
SELECT v.id, v.plate, row_number() OVER (ORDER BY v.plate, v.id) AS n
  FROM fulfillment.vehicle v
 WHERE v.warehouse_id = (SELECT max(warehouse_id::text)::uuid FROM t_trip)
   AND v.vehicle_type_id = (SELECT max(plan_type::text)::uuid FROM t_trip)
   AND v.status = 'AVAILABLE'
   AND NOT EXISTS (SELECT 1 FROM fulfillment.dispatch_load d
                    WHERE d.vehicle_id = v.id AND d.status IN ('ASSIGNED', 'DISPATCHED'));

DELETE FROM t_trip WHERE (SELECT count(*) FROM t_vehicle) < 2;

-- Who does what, and when: minutes after the last scan onto the three trucks.
CREATE TEMP TABLE t_time ON COMMIT DROP AS
SELECT greatest((SELECT max(p.loaded_at) FROM fulfillment.dispatch_load_package p
                  WHERE p.load_id IN (SELECT old_load FROM t_trip)),
                (SELECT max(l.loading_started_at) FROM fulfillment.dispatch_load l
                  WHERE l.id IN (SELECT old_load FROM t_trip))) AS base,
       (SELECT id FROM identity.app_user WHERE username = 'demo.quanly.dn') AS mgr,
       (SELECT id FROM identity.app_user WHERE username = 'demo.kho.dn') AS kho,
       'Xe thuê ngoài hỏng tại kho, không chở được; hàng chuyển sang xe và tài xế của công ty (XR-2).'::text AS cancel_note;

ALTER TABLE t_time ADD COLUMN cancel_at timestamptz, ADD COLUMN unload_at timestamptz, ADD COLUMN reprint_at timestamptz;
UPDATE t_time SET cancel_at = base + INTERVAL '30 minutes', unload_at = base + INTERVAL '40 minutes',
                  reprint_at = base + INTERVAL '50 minutes';

ALTER TABLE t_trip
    ADD COLUMN vehicle_id uuid, ADD COLUMN plate text, ADD COLUMN code text, ADD COLUMN assign_at timestamptz,
    ADD COLUMN print_at timestamptz, ADD COLUMN handover_at timestamptz, ADD COLUMN departed_at timestamptz,
    ADD COLUMN arrived_at timestamptz, ADD COLUMN delivered_at timestamptz, ADD COLUMN returned_at timestamptz;

UPDATE t_trip t
   SET vehicle_id = v.id, plate = v.plate,
       assign_at = x.base + CASE t.key WHEN 'L' THEN INTERVAL '320 minutes' ELSE INTERVAL '60 minutes' END,
       print_at = x.base + CASE t.key WHEN 'K' THEN INTERVAL '65 minutes' WHEN 'H' THEN INTERVAL '66 minutes' END,
       handover_at = x.base + CASE t.key WHEN 'K' THEN INTERVAL '75 minutes' WHEN 'H' THEN INTERVAL '80 minutes' END,
       departed_at = x.base + CASE t.key WHEN 'K' THEN INTERVAL '80 minutes' WHEN 'H' THEN INTERVAL '85 minutes' END,
       arrived_at = x.base + CASE t.key WHEN 'K' THEN INTERVAL '180 minutes' END,
       delivered_at = x.base + CASE t.key WHEN 'K' THEN INTERVAL '190 minutes' END,
       returned_at = x.base + CASE t.key WHEN 'K' THEN INTERVAL '300 minutes' END
  FROM t_vehicle v, t_time x
 WHERE v.n = CASE t.key WHEN 'H' THEN 2 ELSE 1 END;

-- The trip codes (BR-24, TripCode): <company>-<warehouse prefix>-<YYMMDD>-<sequence of the warehouse that day>-<Luhn
-- digit of the date and the sequence>, from the counter the application upserts, in the order the trucks were called
-- off.
DO $$
DECLARE
    t       record;
    made_on date;
    seq     integer;
    digits  text;
    total   integer;
    d       integer;
    doubled boolean;
    i       integer;
BEGIN
    FOR t IN SELECT tr.key, tr.warehouse_id, w.prefix, x.cancel_at
               FROM t_trip tr JOIN warehouse.warehouse w ON w.id = tr.warehouse_id CROSS JOIN t_time x
              ORDER BY tr.seq
    LOOP
        made_on := (t.cancel_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date;
        INSERT INTO fulfillment.trip_code_counter (warehouse_id, day, last_seq)
        VALUES (t.warehouse_id, made_on, 1)
        ON CONFLICT (warehouse_id, day) DO UPDATE SET last_seq = fulfillment.trip_code_counter.last_seq + 1
        RETURNING last_seq INTO seq;
        digits := to_char(made_on, 'YYMMDD') || CASE WHEN seq < 1000 THEN lpad(seq::text, 3, '0') ELSE seq::text END;
        total := 0;
        doubled := true;
        FOR i IN REVERSE length(digits)..1 LOOP
            d := substr(digits, i, 1)::integer;
            IF doubled THEN
                d := d * 2;
                IF d > 9 THEN d := d - 9; END IF;
            END IF;
            total := total + d;
            doubled := NOT doubled;
        END LOOP;
        UPDATE t_trip
           SET code = 'SFC-' || upper(t.prefix) || '-' || substr(digits, 1, 6) || '-' || substr(digits, 7) || '-'
                      || ((10 - total % 10) % 10)::text
         WHERE key = t.key;
    END LOOP;
END $$;

-- ---------------------------------------------------------------------------------------------
-- 1. The carriers' trucks called off under control (09 §4.2 step 9, BR-14): the parcels come off the manifest, to be
--    scanned off; the plan vehicle gets a PLANNED trip with the same shipment (DispatchService.openReplacement).
-- ---------------------------------------------------------------------------------------------
INSERT INTO fulfillment.dispatch_load_unload (id, load_id, package_id, shipment_id, reason, requested_at, reason_code,
                                              overridden, version, created_at, created_by)
SELECT md5('demo:trip:unload:' || t.key || ':' || p.package_id)::uuid, t.old_load, p.package_id, p.shipment_id,
       x.cancel_note, x.cancel_at, 'XE_HONG', false, 0, x.cancel_at, x.mgr::text
  FROM t_trip t
  JOIN fulfillment.dispatch_load_package p ON p.load_id = t.old_load AND p.active
 CROSS JOIN t_time x;

UPDATE fulfillment.dispatch_load_package p
   SET active = false, removed_at = x.cancel_at, removed_by = x.mgr, version = p.version + 1,
       last_modified_at = x.cancel_at, last_modified_by = x.mgr::text
  FROM t_trip t, t_time x
 WHERE p.load_id = t.old_load AND p.active;

UPDATE fulfillment.dispatch_load_shipment m
   SET active = false, removed_at = x.cancel_at, removed_by = x.mgr, version = m.version + 1,
       last_modified_at = x.cancel_at, last_modified_by = x.mgr::text
  FROM t_trip t, t_time x
 WHERE m.load_id = t.old_load AND m.active;

UPDATE fulfillment.dispatch_load l
   SET status = 'CANCELLED', cancelled_at = x.cancel_at, cancelled_by = x.mgr, cancel_reason = x.cancel_note,
       cancel_reason_code = 'XE_HONG', shipment_count = 0, package_count = 0, version = l.version + 1,
       last_modified_at = x.cancel_at, last_modified_by = x.mgr::text
  FROM t_trip t, t_time x
 WHERE l.id = t.old_load;

INSERT INTO fulfillment.dispatch_load (id, code, request_id, warehouse_id, load_plan_vehicle_id, status, shipment_count,
                                       package_count, version, created_at, created_by)
SELECT t.load_id, t.code, md5('demo:trip:load-request:' || t.key)::uuid, t.warehouse_id, t.plan_vehicle, 'PLANNED', 1,
       0, 0, x.cancel_at, x.mgr::text
  FROM t_trip t CROSS JOIN t_time x;

INSERT INTO fulfillment.dispatch_load_shipment (id, load_id, shipment_id, active, added_at, added_by, version,
                                                created_at, created_by)
SELECT md5('demo:trip:load-shipment:' || t.key)::uuid, t.load_id, t.shipment_id, true, x.cancel_at, x.mgr, 0,
       x.cancel_at, x.mgr::text
  FROM t_trip t CROSS JOIN t_time x;

-- (the application commits here: the deferred checks run on what this step leaves)
SET CONSTRAINTS ALL IMMEDIATE;
SET CONSTRAINTS ALL DEFERRED;

-- ---------------------------------------------------------------------------------------------
-- 2. The parcels scanned off the carriers' trucks, back at the dispatch area.
-- ---------------------------------------------------------------------------------------------
UPDATE fulfillment.dispatch_load_unload u
   SET unloaded_at = x.unload_at, unloaded_by = x.kho, version = u.version + 1, last_modified_at = x.unload_at,
       last_modified_by = x.kho::text
  FROM t_trip t, t_time x
 WHERE u.load_id = t.old_load AND u.unloaded_at IS NULL;

SET CONSTRAINTS ALL IMMEDIATE;
SET CONSTRAINTS ALL DEFERRED;

-- ---------------------------------------------------------------------------------------------
-- 3. Their labels of the old kind printed again at the check station (LC-CU-b, CartonCheck.reprint): a new version,
--    a code-carrying label, printed at once; the history row of the reprint. Sizes stay: the plan holds the cartons.
-- ---------------------------------------------------------------------------------------------
UPDATE fulfillment.package p
   SET label_version = p.label_version + 1, legacy_label = false, label_printed_version = p.label_version + 1,
       label_printed_at = x.reprint_at, label_printed_by = x.kho, version = p.version + 1,
       last_modified_at = x.reprint_at, last_modified_by = x.kho::text
  FROM t_trip t, t_time x
 WHERE p.shipment_id = t.shipment_id AND p.status = 'LABELED' AND p.legacy_label;

INSERT INTO fulfillment.package_label_print (id, package_id, label_code, label_version, printed_at, printed_by, kind,
                                             reason, version, created_at, created_by)
SELECT md5('demo:trip:label-print:' || p.id || ':' || p.label_version)::uuid, p.id, p.label_code, p.label_version,
       x.reprint_at, x.kho, 'REPRINT', NULL, 0, x.reprint_at, x.kho::text
  FROM t_trip t
  JOIN fulfillment.package p ON p.shipment_id = t.shipment_id
 CROSS JOIN t_time x
 WHERE p.label_printed_at = x.reprint_at AND p.label_printed_by = x.kho;

SET CONSTRAINTS ALL IMMEDIATE;
SET CONSTRAINTS ALL DEFERRED;

-- ---------------------------------------------------------------------------------------------
-- 4. Trips K and H given a vehicle and a driver of DNI (09 §4.2 step 6, LoadAssignments): plate, name and phone
--    copied onto the trip, the assignment kept.
-- ---------------------------------------------------------------------------------------------
UPDATE fulfillment.dispatch_load l
   SET status = 'ASSIGNED', vehicle_id = t.vehicle_id, driver_user_id = t.driver_id, assigned_at = t.assign_at,
       assigned_by = x.mgr, vehicle_plate = t.plate, driver_name = t.driver_name, driver_phone = t.driver_phone,
       version = l.version + 1, last_modified_at = t.assign_at, last_modified_by = x.mgr::text
  FROM t_trip t, t_time x
 WHERE l.id = t.load_id AND t.key IN ('K', 'H');

INSERT INTO fulfillment.load_assignment (id, load_id, action, vehicle_id, driver_user_id, vehicle_plate, driver_name,
                                         driver_phone, note, reason, acted_by, acted_at, version, created_at,
                                         created_by)
SELECT md5('demo:trip:assignment:' || t.key)::uuid, t.load_id, 'ASSIGN', t.vehicle_id, t.driver_id, t.plate,
       t.driver_name, t.driver_phone, NULL, NULL, x.mgr, t.assign_at, 0, t.assign_at, x.mgr::text
  FROM t_trip t CROSS JOIN t_time x
 WHERE t.key IN ('K', 'H');

SET CONSTRAINTS ALL IMMEDIATE;
SET CONSTRAINTS ALL DEFERRED;

-- ---------------------------------------------------------------------------------------------
-- 5. Their document packs printed (09 §4.2 step 8, HandoverDocuments): the 02-VT of the order, the manifest, the
--    delivery note of the shipment, the loading sheet - in that page order.
-- ---------------------------------------------------------------------------------------------
INSERT INTO fulfillment.dispatch_load_document_print (id, load_id, printed_at, printed_by, load_status, content_hash,
                                                      version, created_at, created_by)
SELECT md5('demo:trip:print:' || t.key)::uuid, t.load_id, t.print_at, x.mgr, 'ASSIGNED',
       encode(sha256(convert_to('demo:trip:print:' || t.key || ':' || t.code, 'UTF8')), 'hex'), 0, t.print_at,
       x.mgr::text
  FROM t_trip t CROSS JOIN t_time x
 WHERE t.key IN ('K', 'H');

INSERT INTO fulfillment.dispatch_load_document_print_item (id, print_id, seq, doc_key, kind, ref_code, version,
                                                           created_at, created_by)
SELECT md5('demo:trip:print-item:' || t.key || ':' || d.seq)::uuid, md5('demo:trip:print:' || t.key)::uuid, d.seq,
       d.doc_key, d.kind, d.ref_code, 0, t.print_at, x.mgr::text
  FROM t_trip t
 CROSS JOIN t_time x
 CROSS JOIN LATERAL (VALUES (1, 'ISSUE_VOUCHER:' || t.order_id, 'ISSUE_VOUCHER', t.code || '/' || t.order_number),
                            (2, 'MANIFEST', 'MANIFEST', t.code),
                            (3, 'DELIVERY_NOTE:' || t.shipment_id, 'DELIVERY_NOTE', t.shipment_code),
                            (4, 'LOADING_SHEET', 'LOADING_SHEET', t.plan_code || ' #' || t.vehicle_seq))
       AS d(seq, doc_key, kind, ref_code)
 WHERE t.key IN ('K', 'H');

SET CONSTRAINTS ALL IMMEDIATE;
SET CONSTRAINTS ALL DEFERRED;

-- ---------------------------------------------------------------------------------------------
-- 6. K and H handed over (DispatchService.handOverVehicle): every document ticked, the shipment HANDED_OVER on its
--    trip, the order told (its shipment and units, goods left, SHIPPED), the trip DISPATCHED with the parcels the plan
--    placed on it, and the plan DISPATCHED once its one vehicle left (BR-15).
-- ---------------------------------------------------------------------------------------------
UPDATE fulfillment.shipment s
   SET status = 'HANDED_OVER', handed_over_at = t.handover_at, handed_over_by = x.mgr, load_id = t.load_id,
       version = s.version + 1, last_modified_at = t.handover_at, last_modified_by = x.mgr::text
  FROM t_trip t, t_time x
 WHERE s.id = t.shipment_id AND t.handover_at IS NOT NULL;

INSERT INTO fulfillment.shipment_event (id, shipment_id, status, occurred_at, source, version, created_at, created_by,
                                        recorded_by)
SELECT md5('demo:trip:shipment-event:' || t.key || ':HANDED_OVER')::uuid, t.shipment_id, 'HANDED_OVER', t.handover_at,
       'MANUAL', 0, t.handover_at, x.mgr::text, x.mgr
  FROM t_trip t CROSS JOIN t_time x
 WHERE t.handover_at IS NOT NULL;

-- The order's shipment: worth the whole order (every unit leaves on it, with the fees - Order.worthWith).
INSERT INTO ordering.order_shipment (id, order_id, status, amount, handed_over_at, handed_over_by, version, created_at,
                                     created_by, shipment_code, package_count, delivery_batch_id)
SELECT t.shipment_id, t.order_id, 'HANDED_OVER', o.total_amount, t.handover_at, x.mgr, 0, t.handover_at, x.mgr::text,
       t.shipment_code, (SELECT count(*) FROM fulfillment.package p WHERE p.shipment_id = t.shipment_id)::integer,
       t.batch_id
  FROM t_trip t
  JOIN ordering.customer_order o ON o.id = t.order_id
 CROSS JOIN t_time x
 WHERE t.handover_at IS NOT NULL;

-- Its units by order line, as the parcels' contents say (ParcelContents: the pick line of each carton).
INSERT INTO ordering.order_shipment_line (shipment_id, order_line_id, quantity)
SELECT t.shipment_id, pl.order_line_id, sum(pl.picked_qty)
  FROM t_trip t
  JOIN fulfillment.package p ON p.shipment_id = t.shipment_id
  JOIN fulfillment.pick_line pl ON pl.id = p.pick_line_id
 WHERE t.handover_at IS NOT NULL
 GROUP BY t.shipment_id, pl.order_line_id;

INSERT INTO ordering.order_status_history (id, order_id, from_status, to_status, reason, actor_id, occurred_at,
                                           created_at, created_by)
SELECT md5('demo:trip:order-history:' || t.key || ':SHIPPED')::uuid, t.order_id, 'PACKED', 'SHIPPED', NULL, x.mgr,
       t.handover_at, t.handover_at, x.mgr::text
  FROM t_trip t CROSS JOIN t_time x
 WHERE t.handover_at IS NOT NULL;

UPDATE ordering.customer_order o
   SET status = 'SHIPPED', shipped_at = t.handover_at, goods_left_at = coalesce(o.goods_left_at, t.handover_at),
       loading_started_at = coalesce(o.loading_started_at, t.handover_at), version = o.version + 1,
       last_modified_at = t.handover_at, last_modified_by = x.mgr::text
  FROM t_trip t, t_time x
 WHERE o.id = t.order_id AND t.handover_at IS NOT NULL;

UPDATE fulfillment.dispatch_load l
   SET status = 'DISPATCHED', loading_started_at = coalesce(l.loading_started_at, t.handover_at),
       loading_started_by = coalesce(l.loading_started_by, x.mgr), dispatched_at = t.handover_at,
       dispatched_by = x.mgr, shipment_count = 1,
       package_count = (SELECT count(*) FROM fulfillment.package p
                          JOIN fulfillment.load_placement lc ON lc.package_id = p.id
                                                            AND lc.load_plan_vehicle_id = t.plan_vehicle
                         WHERE p.shipment_id = t.shipment_id)::integer,
       version = l.version + 1, last_modified_at = t.handover_at, last_modified_by = x.mgr::text
  FROM t_trip t, t_time x
 WHERE l.id = t.load_id AND t.handover_at IS NOT NULL;

INSERT INTO fulfillment.dispatch_load_document_confirmation (id, print_id, doc_key, confirmed_by, confirmed_at, version,
                                                             created_at, created_by)
SELECT md5('demo:trip:print-confirmation:' || i.id)::uuid, i.print_id, i.doc_key, x.mgr, t.handover_at, 0,
       t.handover_at, x.mgr::text
  FROM t_trip t
  JOIN fulfillment.dispatch_load_document_print_item i ON i.print_id = md5('demo:trip:print:' || t.key)::uuid
 CROSS JOIN t_time x
 WHERE t.handover_at IS NOT NULL;

UPDATE fulfillment.load_plan p
   SET status = 'DISPATCHED', dispatched_at = t.handover_at, revised_at = greatest(p.revised_at + INTERVAL '1 microsecond', t.handover_at),
       version = p.version + 1, last_modified_at = t.handover_at, last_modified_by = x.mgr::text
  FROM t_trip t, t_time x
 WHERE p.id = t.plan_id AND t.handover_at IS NOT NULL AND p.status = 'CONFIRMED'
   AND NOT EXISTS (SELECT 1 FROM fulfillment.load_plan_vehicle v
                     JOIN fulfillment.dispatch_load d ON d.load_plan_vehicle_id = v.id AND d.status <> 'CANCELLED'
                    WHERE v.load_plan_id = p.id AND v.active AND d.status NOT IN ('DISPATCHED', 'COMPLETED'));

SET CONSTRAINTS ALL IMMEDIATE;
SET CONSTRAINTS ALL DEFERRED;

-- ---------------------------------------------------------------------------------------------
-- 7. The drivers tap "Rời kho" (DEPARTED, BR-51).
-- ---------------------------------------------------------------------------------------------
INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, recorded_at, recorded_by, entered_on_behalf,
                                            version, created_at, created_by)
SELECT md5('demo:trip:milestone:' || t.key || ':DEPARTED')::uuid, t.load_id, 'DEPARTED', t.departed_at, t.driver_id,
       false, 0, t.departed_at, t.driver_id::text
  FROM t_trip t
 WHERE t.departed_at IS NOT NULL;

SET CONSTRAINTS ALL IMMEDIATE;
SET CONSTRAINTS ALL DEFERRED;

-- ---------------------------------------------------------------------------------------------
-- 8. K at its delivery point: "Đã tới nơi" (ARRIVED, once for the shipment).
-- ---------------------------------------------------------------------------------------------
INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, shipment_id, recorded_at, recorded_by,
                                            entered_on_behalf, version, created_at, created_by)
SELECT md5('demo:trip:milestone:' || t.key || ':ARRIVED')::uuid, t.load_id, 'ARRIVED', t.shipment_id, t.arrived_at,
       t.driver_id, false, 0, t.arrived_at, t.driver_id::text
  FROM t_trip t
 WHERE t.arrived_at IS NOT NULL;

SET CONSTRAINTS ALL IMMEDIATE;
SET CONSTRAINTS ALL DEFERRED;

-- ---------------------------------------------------------------------------------------------
-- 9. K delivered, recorded by the warehouse manager on the web with the signed delivery record (09 §4.3 step 3, BR-28;
--    the way before the driver records it): its proof of delivery, the shipment and the order's shipment DELIVERED,
--    the order DELIVERED in full, and what it pays after delivery due from that day (Installment.reach).
-- ---------------------------------------------------------------------------------------------
INSERT INTO fulfillment.shipment_pod_file (id, shipment_id, storage_key, file_name, content_type, size_bytes,
                                           uploaded_by, uploaded_at, version, created_at, created_by)
SELECT md5('demo:trip:pod:' || t.key || ':1')::uuid, t.shipment_id,
       'documents/demo/trips/' || lower(t.shipment_code) || '-bien-ban-giao-nhan.jpg',
       'bien-ban-giao-nhan-' || t.shipment_code || '.jpg', 'image/jpeg', 245760, x.mgr,
       t.delivered_at - INTERVAL '2 minutes', 0, t.delivered_at - INTERVAL '2 minutes', x.mgr::text
  FROM t_trip t CROSS JOIN t_time x
 WHERE t.delivered_at IS NOT NULL;

UPDATE fulfillment.shipment s
   SET status = 'DELIVERED', outcome_at = t.delivered_at, outcome_by = x.mgr, version = s.version + 1,
       last_modified_at = t.delivered_at, last_modified_by = x.mgr::text
  FROM t_trip t, t_time x
 WHERE s.id = t.shipment_id AND t.delivered_at IS NOT NULL;

INSERT INTO fulfillment.shipment_event (id, shipment_id, status, occurred_at, source, version, created_at, created_by,
                                        recorded_by)
SELECT md5('demo:trip:shipment-event:' || t.key || ':DELIVERED')::uuid, t.shipment_id, 'DELIVERED', t.delivered_at,
       'MANUAL', 0, t.delivered_at, x.mgr::text, x.mgr
  FROM t_trip t CROSS JOIN t_time x
 WHERE t.delivered_at IS NOT NULL;

UPDATE ordering.order_shipment os
   SET status = 'DELIVERED', outcome_at = t.delivered_at, outcome_by = x.mgr, version = os.version + 1,
       last_modified_at = t.delivered_at, last_modified_by = x.mgr::text
  FROM t_trip t, t_time x
 WHERE os.id = t.shipment_id AND t.delivered_at IS NOT NULL;

INSERT INTO ordering.order_status_history (id, order_id, from_status, to_status, reason, actor_id, occurred_at,
                                           created_at, created_by)
SELECT md5('demo:trip:order-history:' || t.key || ':DELIVERED')::uuid, t.order_id, 'SHIPPED', 'DELIVERED', NULL, x.mgr,
       t.delivered_at, t.delivered_at, x.mgr::text
  FROM t_trip t CROSS JOIN t_time x
 WHERE t.delivered_at IS NOT NULL;

UPDATE ordering.customer_order o
   SET status = 'DELIVERED', delivered_at = t.delivered_at, version = o.version + 1,
       last_modified_at = t.delivered_at, last_modified_by = x.mgr::text
  FROM t_trip t, t_time x
 WHERE o.id = t.order_id AND t.delivered_at IS NOT NULL;

UPDATE payment.installment i
   SET reached_at = t.delivered_at,
       due_date = (t.delivered_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date + i.due_days, status = 'DUE',
       version = i.version + 1, last_modified_at = t.delivered_at, last_modified_by = 'system'
  FROM t_trip t
 WHERE i.delivery_batch_id = t.batch_id AND i.milestone = 'AFTER_DELIVERY' AND i.status = 'NOT_DUE'
   AND i.reached_at IS NULL AND t.delivered_at IS NOT NULL;

SET CONSTRAINTS ALL IMMEDIATE;
SET CONSTRAINTS ALL DEFERRED;

-- ---------------------------------------------------------------------------------------------
-- 10. K back at DNI: "Về kho" (RETURNED, BR-55) and the trip COMPLETED in the same step; its vehicle and driver free.
-- ---------------------------------------------------------------------------------------------
INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, recorded_at, recorded_by, entered_on_behalf,
                                            version, created_at, created_by)
SELECT md5('demo:trip:milestone:' || t.key || ':RETURNED')::uuid, t.load_id, 'RETURNED', t.returned_at, t.driver_id,
       false, 0, t.returned_at, t.driver_id::text
  FROM t_trip t
 WHERE t.returned_at IS NOT NULL;

UPDATE fulfillment.dispatch_load l
   SET status = 'COMPLETED', completed_at = t.returned_at, completed_by = t.driver_id, completed_on_behalf = false,
       version = l.version + 1, last_modified_at = t.returned_at, last_modified_by = t.driver_id::text
  FROM t_trip t
 WHERE l.id = t.load_id AND t.returned_at IS NOT NULL;

SET CONSTRAINTS ALL IMMEDIATE;
SET CONSTRAINTS ALL DEFERRED;

-- ---------------------------------------------------------------------------------------------
-- 11. L given K's vehicle and driver once they are back (BR-49).
-- ---------------------------------------------------------------------------------------------
UPDATE fulfillment.dispatch_load l
   SET status = 'ASSIGNED', vehicle_id = t.vehicle_id, driver_user_id = t.driver_id, assigned_at = t.assign_at,
       assigned_by = x.mgr, vehicle_plate = t.plate, driver_name = t.driver_name, driver_phone = t.driver_phone,
       version = l.version + 1, last_modified_at = t.assign_at, last_modified_by = x.mgr::text
  FROM t_trip t, t_time x
 WHERE l.id = t.load_id AND t.key = 'L';

INSERT INTO fulfillment.load_assignment (id, load_id, action, vehicle_id, driver_user_id, vehicle_plate, driver_name,
                                         driver_phone, note, reason, acted_by, acted_at, version, created_at,
                                         created_by)
SELECT md5('demo:trip:assignment:' || t.key)::uuid, t.load_id, 'ASSIGN', t.vehicle_id, t.driver_id, t.plate,
       t.driver_name, t.driver_phone, NULL, NULL, x.mgr, t.assign_at, 0, t.assign_at, x.mgr::text
  FROM t_trip t CROSS JOIN t_time x
 WHERE t.key = 'L';

SET CONSTRAINTS ALL IMMEDIATE;
SET CONSTRAINTS ALL DEFERRED;

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM t_trip) THEN
        RAISE NOTICE 'demo driver trips: the WF-05 trucks, the DNI drivers or two free vehicles are not there - nothing seeded';
    END IF;
END $$;
