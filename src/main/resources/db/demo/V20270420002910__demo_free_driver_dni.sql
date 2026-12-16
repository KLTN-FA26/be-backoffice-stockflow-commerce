-- =============================================================================
-- Demo (B2.7): a free driver at Kho Đồng Nai for the demo's happy path. Local and test databases only (db/demo).
--
-- The two demo drivers of Kho Đồng Nai (V20270328000400) are on trips the delivery seed left live (V20270330000400:
-- one DISPATCHED, one ASSIGNED), and a driver is on one live trip at a time (kltn-docs 09 BR-49), so a truck planned
-- during the demo had nobody to drive it. demo.taixe.dni.3 is a third, as V20270328000400 makes them: the role DRIVER,
-- assigned to the warehouse, an ACTIVE profile with a truck licence (class C) and its CREATED log entry; sign-in
-- password the published demo one (Stockflow@2026). Ids are md5('demo:driver:...')::uuid, as there.
-- =============================================================================

INSERT INTO identity.app_user (id, username, email, password_hash, full_name, status, version, created_at, created_by)
SELECT md5('demo:driver:user:demo.taixe.dni.3')::uuid, 'demo.taixe.dni.3', 'demo.taixe.dni.3@stockflow.local',
       '{bcrypt}$2a$10$pJyMk7pxJnqmYnhXEyDxMO37YZy2oSDSBtAY40vsZuDmfN6kLvg6y', 'Lê Văn Chở - DNI (demo)', 'ACTIVE', 0,
       NOW(), 'flyway'
 WHERE EXISTS (SELECT 1 FROM warehouse.warehouse WHERE prefix = 'DNI' AND status = 'ACTIVE')
   AND NOT EXISTS (SELECT 1 FROM identity.app_user u WHERE lower(u.username) = 'demo.taixe.dni.3'
                                                      OR lower(u.email) = 'demo.taixe.dni.3@stockflow.local');

INSERT INTO identity.user_role (id, user_id, role_id, version, created_at, created_by)
SELECT md5('demo:driver:user-role:demo.taixe.dni.3')::uuid, u.id, r.id, 0, NOW(), 'flyway'
  FROM identity.app_user u
  JOIN identity.app_role r ON r.code = 'DRIVER'
 WHERE u.id = md5('demo:driver:user:demo.taixe.dni.3')::uuid
ON CONFLICT DO NOTHING;

INSERT INTO identity.user_warehouse (id, user_id, warehouse_id, version, created_at, created_by)
SELECT md5('demo:driver:user-warehouse:demo.taixe.dni.3')::uuid, u.id, w.id, 0, NOW(), 'flyway'
  FROM identity.app_user u
  JOIN warehouse.warehouse w ON w.prefix = 'DNI'
 WHERE u.id = md5('demo:driver:user:demo.taixe.dni.3')::uuid
ON CONFLICT DO NOTHING;

INSERT INTO fulfillment.driver_profile (id, user_id, warehouse_id, license_class, phone, status, note, version,
                                        created_at, created_by)
SELECT md5('demo:driver:profile:demo.taixe.dni.3')::uuid, u.id, w.id, 'C', '0912000019', 'ACTIVE',
       'Tài xế demo, rảnh cho luồng demo chính', 0, NOW(), 'flyway'
  FROM identity.app_user u
  JOIN warehouse.warehouse w ON w.prefix = 'DNI'
 WHERE u.id = md5('demo:driver:user:demo.taixe.dni.3')::uuid
ON CONFLICT DO NOTHING;

INSERT INTO fulfillment.driver_profile_change (id, driver_profile_id, kind, warehouse_id, license_class, phone, status,
                                               note, version, created_at, created_by)
SELECT md5('demo:driver:profile-change:' || p.id)::uuid, p.id, 'CREATED', p.warehouse_id, p.license_class, p.phone,
       p.status, p.note, 0, p.created_at, 'flyway'
  FROM fulfillment.driver_profile p
 WHERE p.id = md5('demo:driver:profile:demo.taixe.dni.3')::uuid
ON CONFLICT DO NOTHING;
