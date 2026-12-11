-- =============================================================================
-- Demo drivers (kltn-docs 09 BR-48; open-questions XR-1; owner decisions 11/12/2026). Local and test databases only
-- (db/demo).
--
-- Every ACTIVE warehouse gets two accounts of the role DRIVER (V20270328000100), assigned to that warehouse as the
-- System Admin would on the users screen, and a driver profile there, ACTIVE, with a truck licence and a made-up phone
-- number: demo.taixe.<warehouse prefix>.1 (class C) and .2 (class C1), e.g. demo.taixe.hcm.1. Sign-in password: the
-- published demo one (Stockflow@2026), the hash V20261124000600 and V20261128000200 use. Ids are
-- md5('demo:driver:...')::uuid. Each profile has its CREATED log entry, written by nobody (the seed).
-- =============================================================================

CREATE TEMP TABLE d_driver ON COMMIT DROP AS
SELECT w.id AS warehouse_id, n,
       'demo.taixe.' || lower(w.prefix) || '.' || n AS username,
       CASE n WHEN 1 THEN 'Nguyễn Văn Tài' ELSE 'Trần Văn Lái' END || ' - ' || w.prefix || ' (demo)' AS full_name,
       CASE n WHEN 1 THEN 'C' ELSE 'C1' END AS license_class,
       '0912' || lpad((w.rank * 10 + n)::text, 6, '0') AS phone
  FROM (SELECT id, prefix, row_number() OVER (ORDER BY prefix) AS rank
          FROM warehouse.warehouse
         WHERE status = 'ACTIVE' AND prefix ~ '^[A-Za-z0-9]{1,20}$') w
 CROSS JOIN generate_series(1, 2) AS n;

INSERT INTO identity.app_user (id, username, email, password_hash, full_name, status, version, created_at, created_by)
SELECT md5('demo:driver:user:' || d.username)::uuid, d.username, d.username || '@stockflow.local',
       '{bcrypt}$2a$10$pJyMk7pxJnqmYnhXEyDxMO37YZy2oSDSBtAY40vsZuDmfN6kLvg6y', d.full_name, 'ACTIVE', 0, NOW(),
       'flyway'
  FROM d_driver d
 WHERE NOT EXISTS (SELECT 1 FROM identity.app_user u WHERE lower(u.username) = lower(d.username)
                                                        OR lower(u.email) = lower(d.username || '@stockflow.local'));

INSERT INTO identity.user_role (id, user_id, role_id, version, created_at, created_by)
SELECT md5('demo:driver:user-role:' || d.username)::uuid, u.id, r.id, 0, NOW(), 'flyway'
  FROM d_driver d
  JOIN identity.app_user u ON u.id = md5('demo:driver:user:' || d.username)::uuid
  JOIN identity.app_role r ON r.code = 'DRIVER'
ON CONFLICT DO NOTHING;

INSERT INTO identity.user_warehouse (id, user_id, warehouse_id, version, created_at, created_by)
SELECT md5('demo:driver:user-warehouse:' || d.username)::uuid, u.id, d.warehouse_id, 0, NOW(), 'flyway'
  FROM d_driver d
  JOIN identity.app_user u ON u.id = md5('demo:driver:user:' || d.username)::uuid
ON CONFLICT DO NOTHING;

INSERT INTO fulfillment.driver_profile (id, user_id, warehouse_id, license_class, phone, status, note, version,
                                        created_at, created_by)
SELECT md5('demo:driver:profile:' || d.username)::uuid, u.id, d.warehouse_id, d.license_class, d.phone, 'ACTIVE',
       'Tài xế demo', 0, NOW(), 'flyway'
  FROM d_driver d
  JOIN identity.app_user u ON u.id = md5('demo:driver:user:' || d.username)::uuid
ON CONFLICT DO NOTHING;

INSERT INTO fulfillment.driver_profile_change (id, driver_profile_id, kind, warehouse_id, license_class, phone, status,
                                               note, version, created_at, created_by)
SELECT md5('demo:driver:profile-change:' || p.id)::uuid, p.id, 'CREATED', p.warehouse_id, p.license_class, p.phone,
       p.status, p.note, 0, p.created_at, 'flyway'
  FROM fulfillment.driver_profile p
 WHERE p.created_by = 'flyway'
ON CONFLICT DO NOTHING;
