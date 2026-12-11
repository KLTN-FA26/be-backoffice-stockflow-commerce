-- =============================================================================
-- fulfillment-drivers: the driver profiles by warehouse (kltn-docs 09 BR-48; open-questions XR-1; owner decisions
-- 11/12/2026, impl-giao-p1-q3/q5).
--
-- Granted exactly as the vehicles are (V20270327000200): every role that may open the vehicles page and read the
-- vehicles (warehouse staff, the warehouse manager, the System Admin) may open the drivers page and read the profiles -
-- of its own warehouses only when the role is warehouse-bound (the service filters by the caller's warehouses); every
-- role that declares and moves vehicles (the warehouse manager, the System Admin) gives, changes, stops and moves
-- driver profiles. Mirrored from the grants of fulfillment-vehicles rather than named role by role, so the two lists
-- cannot drift apart. The DRIVER role itself gets nothing here.
--
-- Every role that gained a grant advances app_role.version in the same file (ADR-0008).
-- =============================================================================

INSERT INTO identity.permission (id, code, resource, action, description, version, created_at, created_by)
VALUES (gen_random_uuid(), 'fulfillment-drivers:VIEW_PAGE', 'fulfillment-drivers', 'VIEW_PAGE',
        'Open the drivers page (kltn-docs 09 BR-48)', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'fulfillment-drivers:READ', 'fulfillment-drivers', 'READ',
        'Read the driver profiles of one''s warehouses and their log (kltn-docs 09 BR-48)', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'fulfillment-drivers:UPDATE', 'fulfillment-drivers', 'UPDATE',
        'Give a DRIVER account a profile at one''s warehouse, change, stop and move it (kltn-docs 09 BR-48)',
        0, NOW(), 'flyway')
ON CONFLICT (code) DO NOTHING;

WITH mirrored (from_code, to_code) AS (
    VALUES ('fulfillment-vehicles:VIEW_PAGE', 'fulfillment-drivers:VIEW_PAGE'),
           ('fulfillment-vehicles:READ', 'fulfillment-drivers:READ'),
           ('fulfillment-vehicles:UPDATE', 'fulfillment-drivers:UPDATE')
),
granted AS (
    INSERT INTO identity.role_permission (id, role_id, permission_id, version, created_at, created_by)
    SELECT gen_random_uuid(), pairs.role_id, pairs.permission_id, 0, NOW(), 'flyway'
      FROM (SELECT DISTINCT held.role_id, target.id AS permission_id
              FROM mirrored
              JOIN identity.permission source ON source.code = mirrored.from_code
              JOIN identity.role_permission held ON held.permission_id = source.id
              JOIN identity.permission target ON target.code = mirrored.to_code) pairs
    ON CONFLICT (role_id, permission_id) DO NOTHING
    RETURNING role_id
)
UPDATE identity.app_role
   SET version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE id IN (SELECT DISTINCT role_id FROM granted);
