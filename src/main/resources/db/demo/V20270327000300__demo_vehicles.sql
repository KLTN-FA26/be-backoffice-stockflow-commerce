-- =============================================================================
-- Demo vehicles (kltn-docs 09 BR-48, BR-12; open-questions XR-1). Local and test databases only (db/demo).
--
-- Since V20270327000100 a load plan may use as many vehicles of a type as its warehouse has AVAILABLE, no longer the
-- typed vehicle_type.available_count. So that the demo, and the integration tests that plan with the seeded types,
-- keep the fleet they planned with, every warehouse gets, for each ACTIVE type, as many AVAILABLE vehicles as that
-- type's old available_count. The plate is made up - the warehouse prefix, the type's rank by code and a number, e.g.
-- "HCM03-007" - and is not a real Vietnamese plate.
-- =============================================================================

INSERT INTO fulfillment.vehicle (id, plate, plate_key, vehicle_type_id, warehouse_id, status, note, version,
                                 created_at, created_by)
SELECT md5('demo:vehicle:' || w.id || ':' || t.id || ':' || n)::uuid,
       w.prefix || lpad(t.rank::text, 2, '0') || '-' || lpad(n::text, 3, '0'),
       w.prefix || lpad(t.rank::text, 2, '0') || lpad(n::text, 3, '0'),
       t.id, w.id, 'AVAILABLE', 'Xe demo', 0, NOW(), 'flyway'
  FROM warehouse.warehouse w
  JOIN (SELECT id, available_count, row_number() OVER (ORDER BY code) AS rank
          FROM fulfillment.vehicle_type
         WHERE status = 'ACTIVE') t ON t.available_count > 0
  CROSS JOIN LATERAL generate_series(1, LEAST(t.available_count, 999)) AS n
 WHERE length(w.prefix) <= 7
ON CONFLICT (plate_key) DO NOTHING;

INSERT INTO fulfillment.vehicle_change (id, vehicle_id, kind, plate, vehicle_type_id, warehouse_id, status, note,
                                        version, created_at, created_by)
SELECT md5('demo:vehicle-change:' || v.id)::uuid, v.id, 'CREATED', v.plate, v.vehicle_type_id, v.warehouse_id,
       v.status, v.note, 0, v.created_at, 'flyway'
  FROM fulfillment.vehicle v
 WHERE v.created_by = 'flyway'
ON CONFLICT (id) DO NOTHING;
