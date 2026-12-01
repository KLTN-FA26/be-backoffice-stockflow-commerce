-- =============================================================================
-- address-suggestions:READ - Goong address suggestions through our server (kltn-docs 18 BR-13, decided 2026-12-01):
-- GET /api/v1/geo/address-suggestions?q= and GET /api/v1/geo/address-suggestions/place?placeId=. The Goong key stays on
-- the server; the endpoints answer suggestions only, about the text the caller typed, and no data of anyone.
--
-- Granted to exactly the roles that can already enter an address somewhere a suggestion is offered, whatever their
-- name - so the matrix needs no list kept by hand:
--   customer-addresses:CREATE / UPDATE  the address book (staff screens and the customer portal);
--   sales-order-addresses:UPDATE        the delivery address change of an order (17 §4.7);
--   fulfillment-carriers:UPDATE         an API carrier's pickup points (09 §4.1).
-- Every role that gained the grant advances app_role.version in the same transaction (ADR-0008, CLAUDE.md §5).
-- =============================================================================

INSERT INTO identity.permission (id, code, resource, action, description, version, created_at, created_by)
VALUES (gen_random_uuid(), 'address-suggestions:READ', 'address-suggestions', 'READ',
        'Address suggestions and their coordinates from Goong, while entering an address (18 BR-13)', 0, NOW(),
        'flyway')
ON CONFLICT (code) DO NOTHING;

WITH grantee AS (
    SELECT DISTINCT rp.role_id
      FROM identity.role_permission rp
      JOIN identity.permission p ON p.id = rp.permission_id
     WHERE p.code IN ('customer-addresses:CREATE', 'customer-addresses:UPDATE', 'sales-order-addresses:UPDATE',
                      'fulfillment-carriers:UPDATE')
),
granted AS (
    INSERT INTO identity.role_permission (id, role_id, permission_id, version, created_at, created_by)
    SELECT gen_random_uuid(), g.role_id, p.id, 0, NOW(), 'flyway'
      FROM grantee g
      JOIN identity.permission p ON p.code = 'address-suggestions:READ'
    ON CONFLICT (role_id, permission_id) DO NOTHING
    RETURNING role_id
)
UPDATE identity.app_role
   SET version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE id IN (SELECT DISTINCT role_id FROM granted);
