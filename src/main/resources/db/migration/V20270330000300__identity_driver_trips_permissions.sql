-- =============================================================================
-- driver-trips: the driver's own trips on the app (kltn-docs 09 §2 actor "Tài xế", §4.5, BR-51, BR-55; delivery round
-- P4, owner decision q1 of P4, 11/12/2026: the "Chuyến của tôi" area of the existing mobile app).
--
-- VIEW_PAGE opens the area, READ lists and reads the caller's own trips (never another driver's: 404), UPDATE taps the
-- journey milestones - DEPARTED, ARRIVED, RETURNED ("Về kho"). Granted to the role DRIVER (V20270328000100, which held
-- nothing until now) and to SYSTEM_ADMIN (owner decision 11/12/2026, impl-giao-p4-admin-quyen): PrivilegeGuard lets
-- only someone holding every permission of a role hand that role out or manage its accounts, so without these the
-- administrator could no longer create or lock a driver's account. The endpoints answer about the caller's own trips
-- alone, so the administrator sees an empty list. The warehouse manager taps milestones on a driver's behalf from
-- the load's page with fulfillment-tracking-milestones. Every role that gained a grant advances app_role.version
-- (ADR-0008).
-- =============================================================================

INSERT INTO identity.permission (id, code, resource, action, description, version, created_at, created_by)
VALUES (gen_random_uuid(), 'driver-trips:VIEW_PAGE', 'driver-trips', 'VIEW_PAGE',
        'Open "Chuyến của tôi" on the app: the driver''s own trips (kltn-docs 09 §2)', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'driver-trips:READ', 'driver-trips', 'READ',
        'Read one''s own trips as their driver: stops, receivers, cartons - no prices, no stock (kltn-docs 09 §2)',
        0, NOW(), 'flyway'),
       (gen_random_uuid(), 'driver-trips:UPDATE', 'driver-trips', 'UPDATE',
        'Tap the journey milestones of one''s own trip: left, arrived, back at the warehouse (kltn-docs 09 BR-51, BR-55)',
        0, NOW(), 'flyway')
ON CONFLICT (code) DO NOTHING;

WITH granted AS (
    INSERT INTO identity.role_permission (id, role_id, permission_id, version, created_at, created_by)
    SELECT gen_random_uuid(), r.id, p.id, 0, NOW(), 'flyway'
      FROM identity.app_role r
      JOIN identity.permission p ON p.code IN ('driver-trips:VIEW_PAGE', 'driver-trips:READ', 'driver-trips:UPDATE')
     WHERE r.code IN ('DRIVER', 'SYSTEM_ADMIN')
    ON CONFLICT (role_id, permission_id) DO NOTHING
    RETURNING role_id
)
UPDATE identity.app_role
   SET version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE id IN (SELECT DISTINCT role_id FROM granted);
