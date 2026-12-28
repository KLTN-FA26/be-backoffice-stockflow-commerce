-- =============================================================================
-- design-snapshots:READ for the Sales Manager and the Production Coordinator (kltn-docs 01 §4.8, chốt lại 2026-12-28).
--
-- A customer SKU has a page of its own in the back office, which shows the approved design the SKU is made to. Everybody
-- who reads the SKUs (product-variants:READ) opens it, and until now only Sales Staff and the System Admin could read
-- that picture. READ only: a confirmed design never changes, and choosing one for a customer stays with Sales.
--
-- Every role that gained a grant advances app_role.version in the same file (ADR-0008).
-- =============================================================================

WITH granted AS (
    INSERT INTO identity.role_permission (id, role_id, permission_id, version, created_at, created_by)
    SELECT gen_random_uuid(), r.id, p.id, 0, NOW(), 'flyway'
      FROM identity.app_role r
      JOIN identity.permission p ON p.code = 'design-snapshots:READ'
     WHERE r.code IN ('SALES_MANAGER', 'PRODUCTION_COORDINATOR')
    ON CONFLICT (role_id, permission_id) DO NOTHING
    RETURNING role_id
)
UPDATE identity.app_role
   SET version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE id IN (SELECT DISTINCT role_id FROM granted);
