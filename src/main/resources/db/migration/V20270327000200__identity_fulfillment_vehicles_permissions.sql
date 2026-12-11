-- =============================================================================
-- fulfillment-vehicles: the company's vehicles by warehouse (kltn-docs 09 BR-48; open-questions XR-1).
--
-- Granted exactly as the vehicle-type catalogue is: every role that reads vehicle types (warehouse staff, dispatch,
-- the warehouse manager, the System Admin) may open the page and read the vehicles - of its own warehouses only when
-- the role is warehouse-bound (the service filters by the caller's warehouses); every role that keeps vehicle types
-- (the warehouse manager, the System Admin) declares, changes and moves vehicles. Mirrored from the grants of
-- fulfillment-vehicle-types rather than named role by role, so the two catalogues cannot drift apart.
--
-- Every role that gained a grant advances app_role.version in the same file (ADR-0008).
-- =============================================================================

INSERT INTO identity.permission (id, code, resource, action, description, version, created_at, created_by)
VALUES (gen_random_uuid(), 'fulfillment-vehicles:VIEW_PAGE', 'fulfillment-vehicles', 'VIEW_PAGE',
        'Open the vehicles page (kltn-docs 09 BR-48)', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'fulfillment-vehicles:READ', 'fulfillment-vehicles', 'READ',
        'Read the company''s vehicles and how many of each type every warehouse has (kltn-docs 09 BR-48)',
        0, NOW(), 'flyway'),
       (gen_random_uuid(), 'fulfillment-vehicles:UPDATE', 'fulfillment-vehicles', 'UPDATE',
        'Declare, change and move to another warehouse the vehicles of one''s warehouses (kltn-docs 09 BR-48)',
        0, NOW(), 'flyway')
ON CONFLICT (code) DO NOTHING;

WITH mirrored (from_code, to_code) AS (
    VALUES ('fulfillment-vehicle-types:VIEW_PAGE', 'fulfillment-vehicles:VIEW_PAGE'),
           ('fulfillment-vehicle-types:READ', 'fulfillment-vehicles:VIEW_PAGE'),
           ('fulfillment-vehicle-types:READ', 'fulfillment-vehicles:READ'),
           ('fulfillment-vehicle-types:UPDATE', 'fulfillment-vehicles:UPDATE')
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
