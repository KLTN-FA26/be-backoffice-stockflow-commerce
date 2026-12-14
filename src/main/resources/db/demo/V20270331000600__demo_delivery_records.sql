-- =============================================================================
-- Demo: the drivers' delivery records (kltn-docs 09 §4.3 steps 1-5, 9; BR-28, BR-46, BR-50, BR-52, BR-53, BR-55;
-- delivery round P5). Demo only (db/demo). Ids are md5('demo:delivery:...')::uuid.
--
-- Built on the trips of V20270330000400 (warehouse DNI):
--   * trip K (COMPLETED, driver demo.taixe.dni.2): its shipment was DELIVERED the way of before; V20270331000100 gave
--     it its delivery record (DELIVERED, entered on behalf) and V20270331000400 tied its proof of delivery to it.
--     Nothing more here.
--   * trip H (DISPATCHED, DEPARTED, driver demo.taixe.dni.1) is finished the way of P5: the driver taps "Đã tới nơi",
--     records WF5-H's 5 cartons DELIVERED_WITH_EXCEPTIONS - 3 received, 1 refused CRUSHED (with its photo), 1 missing -
--     with the signed delivery note (a proof of delivery), the customer's reservation and two transport incidents
--     (DAMAGED for the crushed carton, with a photo; LOST for the missing one); the order's shipment keeps the 3
--     cartons received (per order line, through the cartons' pick lines); the order stays SHIPPED (17 §5.1: a delivery
--     with exceptions does not move the order; nothing comes due, no invoice - P6, P8). "Về kho" is NOT pressed: H
--     stays DISPATCHED with every shipment recorded, for the driver to tap it on the app. Trip L (ASSIGNED) and K
--     (COMPLETED) are left as they are.
--
-- Each step as DeliveryRecords and TripJourneys write it, no fulfillment.replay_history: the ARRIVED milestone
-- (tg_tracking_milestone_journey: a trip that is out, DEPARTED, the shipment HANDED_OVER on its manifest), the record
-- while the shipment is still HANDED_OVER (tg_delivery_record_check), its carton rows (tg_shipment_carton_outcome_check:
-- the shipment's own cartons, ck_shipment_carton_outcome_refusal), the incidents of the trip's own vehicle and driver
-- with cartons on its manifest (tg_transport_incident_check, tg_transport_incident_package_check), the files
-- (ck_delivery_photo_owner, ck_shipment_pod_file_source), then the shipment (ck_shipment_exceptions_delivered_on) and the
-- order's shipment and lines (ck_order_shipment_received, tg_order_shipment_line_received); at the step's end, as at a
-- commit, tg_delivery_record_complete (1 proof, every carton on the vehicle once, one received and one not, a photo of
-- the refused one, both damaged and missing in an incident) and tg_shipment_outcome_recorded.
-- Times count from H's DEPARTED milestone (yesterday evening), so every step is in the past. Left out, as the seeds
-- before: the events and their listeners, and the files behind the keys. A database where trip H is not as
-- V20270330000400 left it changes nothing.
-- =============================================================================

CREATE TEMP TABLE t_h ON COMMIT DROP AS
SELECT l.id AS load_id, l.vehicle_id, l.driver_user_id AS driver_id, s.id AS shipment_id, s.code AS shipment_code,
       s.order_id, m.recorded_at AS departed_at,
       m.recorded_at + INTERVAL '40 minutes' AS arrived_at,
       m.recorded_at + INTERVAL '55 minutes' AS recorded_at
  FROM fulfillment.dispatch_load l
  JOIN fulfillment.tracking_milestone m ON m.load_id = l.id AND m.milestone = 'DEPARTED'
  JOIN fulfillment.dispatch_load_shipment ls ON ls.load_id = l.id AND ls.active
  JOIN fulfillment.shipment s ON s.id = ls.shipment_id AND s.status = 'HANDED_OVER'
  JOIN ordering.order_shipment os ON os.id = s.id AND os.status = 'HANDED_OVER'
  JOIN ordering.customer_order o ON o.id = s.order_id AND o.status = 'SHIPPED'
 WHERE l.id = md5('demo:trip:load:H')::uuid AND l.status = 'DISPATCHED' AND l.driver_user_id IS NOT NULL
   AND NOT EXISTS (SELECT 1 FROM fulfillment.tracking_milestone a WHERE a.shipment_id = s.id)
   AND NOT EXISTS (SELECT 1 FROM fulfillment.delivery_record r WHERE r.shipment_id = s.id);

-- One shipment, its five cartons on the vehicle, the last step in the past.
DELETE FROM t_h
 WHERE (SELECT count(*) FROM t_h) <> 1
    OR (SELECT recorded_at FROM t_h) > now() - INTERVAL '1 minute';

-- The cartons in label order: the first three received, the fourth refused crushed, the fifth missing.
CREATE TEMP TABLE t_h_carton ON COMMIT DROP AS
SELECT p.id AS package_id, pl.order_line_id, row_number() OVER (ORDER BY p.package_no, p.id) AS n
  FROM t_h h
  JOIN fulfillment.dispatch_load l ON l.id = h.load_id
  JOIN fulfillment.package p ON p.shipment_id = h.shipment_id AND p.status IN ('SEALED', 'LABELED')
  JOIN fulfillment.pick_line pl ON pl.id = p.pick_line_id
 WHERE EXISTS (SELECT 1 FROM fulfillment.load_placement lp
                WHERE lp.package_id = p.id AND lp.load_plan_vehicle_id = l.load_plan_vehicle_id);

DELETE FROM t_h WHERE (SELECT count(*) FROM t_h_carton) <> 5
    OR (SELECT count(*) FROM fulfillment.package p WHERE p.shipment_id = (SELECT shipment_id FROM t_h)
          AND p.status IN ('SEALED', 'LABELED')) <> 5;
DELETE FROM t_h_carton WHERE NOT EXISTS (SELECT 1 FROM t_h);

ALTER TABLE t_h_carton ADD COLUMN outcome varchar(16), ADD COLUMN refusal_reason varchar(16);
UPDATE t_h_carton SET outcome = CASE WHEN n <= 3 THEN 'RECEIVED' WHEN n = 4 THEN 'REFUSED' ELSE 'MISSING' END,
                      refusal_reason = CASE WHEN n = 4 THEN 'CRUSHED' END;

-- ---------------------------------------------------------------------------------------------
-- 1. "Đã tới nơi" (ARRIVED, BR-51).
-- ---------------------------------------------------------------------------------------------
INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, shipment_id, recorded_at, recorded_by,
                                            entered_on_behalf, version, created_at, created_by)
SELECT md5('demo:delivery:milestone:H:ARRIVED')::uuid, h.load_id, 'ARRIVED', h.shipment_id, h.arrived_at, h.driver_id,
       false, 0, h.arrived_at, h.driver_id::text
  FROM t_h h;

UPDATE fulfillment.dispatch_load l
   SET version = l.version + 1, last_modified_at = h.arrived_at, last_modified_by = h.driver_id::text
  FROM t_h h WHERE l.id = h.load_id;

SET CONSTRAINTS ALL IMMEDIATE;
SET CONSTRAINTS ALL DEFERRED;

-- ---------------------------------------------------------------------------------------------
-- 2. The record (DELIVERED_WITH_EXCEPTIONS), its cartons, its incidents, its files.
-- ---------------------------------------------------------------------------------------------
INSERT INTO fulfillment.delivery_record (id, shipment_id, load_id, arrived_milestone_id, result, receipt_reservation,
                                         delivered_on, recorded_by, recorded_at, entered_on_behalf, version,
                                         created_at, created_by)
SELECT md5('demo:delivery:record:H')::uuid, h.shipment_id, h.load_id, md5('demo:delivery:milestone:H:ARRIVED')::uuid,
       'DELIVERED_WITH_EXCEPTIONS', 'Khách ghi trên biên bản: 1 thùng bị móp nát, không nhận; thiếu 1 thùng so với biên bản.',
       (h.recorded_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date, h.driver_id, h.recorded_at, false, 0, h.recorded_at,
       h.driver_id::text
  FROM t_h h;

INSERT INTO fulfillment.shipment_carton_outcome (id, shipment_id, package_id, delivery_record_id, outcome,
                                                 refusal_reason, note, recorded_by, recorded_at, version, created_at,
                                                 created_by)
SELECT md5('demo:delivery:carton:H:' || c.n)::uuid, h.shipment_id, c.package_id,
       md5('demo:delivery:record:H')::uuid, c.outcome, c.refusal_reason,
       CASE c.outcome WHEN 'REFUSED' THEN 'Thùng bị đè bẹp, ly bên trong vỡ' WHEN 'MISSING' THEN 'Không có trên xe khi giao' END,
       h.driver_id, h.recorded_at, 0, h.recorded_at, h.driver_id::text
  FROM t_h h CROSS JOIN t_h_carton c;

INSERT INTO fulfillment.transport_incident (id, load_id, vehicle_id, driver_user_id, shipment_id, delivery_record_id,
                                            type, cause, recorded_by, recorded_at, entered_by_manager, version,
                                            created_at, created_by)
SELECT md5('demo:delivery:incident:H:' || k.type)::uuid, h.load_id, h.vehicle_id, h.driver_id, h.shipment_id,
       md5('demo:delivery:record:H')::uuid, k.type, k.cause, h.driver_id, h.recorded_at, false, 0, h.recorded_at,
       h.driver_id::text
  FROM t_h h
 CROSS JOIN (VALUES ('DAMAGED', 'Phanh gấp trên QL51, thùng hàng phía trên đổ đè bẹp một thùng'),
                    ('LOST', 'Một thùng không còn trên xe khi tới nơi giao, chưa rõ thất lạc ở đâu')) AS k(type, cause);

INSERT INTO fulfillment.transport_incident_package (incident_id, package_id)
SELECT md5('demo:delivery:incident:H:' || CASE c.outcome WHEN 'REFUSED' THEN 'DAMAGED' ELSE 'LOST' END)::uuid,
       c.package_id
  FROM t_h_carton c
 WHERE c.outcome IN ('REFUSED', 'MISSING');

INSERT INTO fulfillment.delivery_photo (id, kind, delivery_record_id, carton_outcome_id, incident_id, storage_key,
                                        file_name, content_type, size_bytes, uploaded_by, uploaded_at, version,
                                        created_at, created_by)
SELECT md5('demo:delivery:photo:H:' || f.kind)::uuid, f.kind, NULL,
       CASE f.kind WHEN 'REFUSAL' THEN md5('demo:delivery:carton:H:4')::uuid END,
       CASE f.kind WHEN 'INCIDENT' THEN md5('demo:delivery:incident:H:DAMAGED')::uuid END,
       'documents/demo/delivery/' || lower(h.shipment_code) || '-' || lower(f.kind) || '.jpg',
       f.name, 'image/jpeg', 198400, h.driver_id, h.recorded_at - INTERVAL '3 minutes', 0,
       h.recorded_at - INTERVAL '3 minutes', h.driver_id::text
  FROM t_h h
 CROSS JOIN (VALUES ('REFUSAL', 'thung-bi-dap.jpg'), ('INCIDENT', 'su-co-phanh-gap.jpg')) AS f(kind, name);

INSERT INTO fulfillment.shipment_pod_file (id, shipment_id, storage_key, file_name, content_type, size_bytes,
                                           uploaded_by, uploaded_at, delivery_record_id, version, created_at,
                                           created_by)
SELECT md5('demo:delivery:pod:H:1')::uuid, h.shipment_id,
       'documents/demo/delivery/' || lower(h.shipment_code) || '-bien-ban-giao-nhan.jpg',
       'bien-ban-giao-nhan-' || h.shipment_code || '.jpg', 'image/jpeg', 245760, h.driver_id,
       h.recorded_at - INTERVAL '2 minutes', md5('demo:delivery:record:H')::uuid, 0, h.recorded_at - INTERVAL '2 minutes',
       h.driver_id::text
  FROM t_h h;

-- ---------------------------------------------------------------------------------------------
-- 3. The shipment, the order's shipment and lines; the order stays SHIPPED (17 §5.1).
-- ---------------------------------------------------------------------------------------------
UPDATE fulfillment.shipment s
   SET status = 'DELIVERED_WITH_EXCEPTIONS', outcome_at = h.recorded_at, outcome_by = h.driver_id,
       delivered_on = (h.recorded_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date, version = s.version + 1,
       last_modified_at = h.recorded_at, last_modified_by = h.driver_id::text
  FROM t_h h WHERE s.id = h.shipment_id;

INSERT INTO fulfillment.shipment_event (id, shipment_id, status, occurred_at, source, version, created_at, created_by,
                                        recorded_by)
SELECT md5('demo:delivery:shipment-event:H')::uuid, h.shipment_id, 'DELIVERED_WITH_EXCEPTIONS', h.recorded_at,
       'MANUAL', 0, h.recorded_at, h.driver_id::text, h.driver_id
  FROM t_h h;

UPDATE ordering.order_shipment os
   SET status = 'DELIVERED_WITH_EXCEPTIONS', outcome_at = h.recorded_at, outcome_by = h.driver_id,
       received_package_count = 3, delivered_on = (h.recorded_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date,
       version = os.version + 1, last_modified_at = h.recorded_at, last_modified_by = h.driver_id::text
  FROM t_h h WHERE os.id = h.shipment_id;

UPDATE ordering.order_shipment_line sl
   SET received_cartons = (SELECT count(*) FROM t_h_carton c
                            WHERE c.order_line_id = sl.order_line_id AND c.outcome = 'RECEIVED')
  FROM t_h h
 WHERE sl.shipment_id = h.shipment_id
   AND EXISTS (SELECT 1 FROM t_h_carton c WHERE c.order_line_id = sl.order_line_id);

UPDATE fulfillment.dispatch_load l
   SET version = l.version + 1, last_modified_at = h.recorded_at, last_modified_by = h.driver_id::text
  FROM t_h h WHERE l.id = h.load_id;

SET CONSTRAINTS ALL IMMEDIATE;
SET CONSTRAINTS ALL DEFERRED;

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM t_h) THEN
        RAISE NOTICE 'demo delivery records: trip H is not as V20270330000400 left it - nothing seeded';
    END IF;
END $$;
