-- =============================================================================
-- address-suggestions:READ for whoever keeps the producer catalogue (owner decision 2026-12-19). Module: identity.
--
-- Why: a producer's address is now picked from Goong suggestions in the back-office and kept with its point
-- (V20270421009300), through GET /api/v1/geo/address-suggestions and .../place. V20270201000400 granted
-- address-suggestions:READ only to the roles that entered an address somewhere else (customer-addresses:CREATE /
-- UPDATE, sales-order-addresses:UPDATE, fulfillment-carriers:UPDATE), so the Production Coordinator, who registers and
-- edits producers, could not open the suggestions the producer form needs.
--
-- What changes: every role holding sales-producers:CREATE or sales-producers:UPDATE, whatever its name (the same rule as
-- V20270201000400, so the matrix needs no list kept by hand), gains address-suggestions:READ; each role that gained it
-- advances app_role.version in the same statement (ADR-0008, CLAUDE.md §5). A role that held it already is untouched.
-- =============================================================================

WITH grantee AS (
    SELECT DISTINCT rp.role_id
      FROM identity.role_permission rp
      JOIN identity.permission p ON p.id = rp.permission_id
     WHERE p.code IN ('sales-producers:CREATE', 'sales-producers:UPDATE')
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
