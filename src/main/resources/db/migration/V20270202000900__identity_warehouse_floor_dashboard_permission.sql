-- =============================================================================
-- The warehouse floor dashboard: GET /api/v1/reports/warehouse-floor (reporting-warehouse-floor).
--
-- The first screen of the Warehouse Staff (kltn-docs 00 §2): their own pick tasks, putaway trip, carton check and
-- counts, the warehouse's shared queues (putaway, check station, put-backs, draft receipts, loads), the production
-- orders about to arrive, and what they did today. Each section is shown only to who holds its screen's permissions,
-- so the grant opens the page, not the data behind it.
--
-- Granted VIEW_PAGE and READ to WAREHOUSE_STAFF and WAREHOUSE_MANAGER (scope WAREHOUSE: their own warehouses only)
-- and SYSTEM_ADMIN. The roles that gained a grant advance app_role.version in the same transaction (ADR-0008).
-- =============================================================================
INSERT INTO identity.permission (id, code, resource, action, description, version, created_at, created_by)
VALUES (gen_random_uuid(), 'reporting-warehouse-floor:VIEW_PAGE', 'reporting-warehouse-floor', 'VIEW_PAGE',
        'Open the warehouse floor dashboard', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'reporting-warehouse-floor:READ', 'reporting-warehouse-floor', 'READ',
        'Read one''s work in a warehouse: own tasks, the warehouse''s queues, arrivals, today''s shift', 0, NOW(),
        'flyway')
ON CONFLICT (code) DO NOTHING;

WITH granted AS (
    INSERT INTO identity.role_permission (id, role_id, permission_id, version, created_at, created_by)
    SELECT gen_random_uuid(), r.id, p.id, 0, NOW(), 'flyway'
      FROM identity.app_role r
      JOIN identity.permission p ON p.resource = 'reporting-warehouse-floor'
     WHERE r.code IN ('WAREHOUSE_STAFF', 'WAREHOUSE_MANAGER', 'SYSTEM_ADMIN')
    ON CONFLICT (role_id, permission_id) DO NOTHING
    RETURNING role_id
)
UPDATE identity.app_role
   SET version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE id IN (SELECT DISTINCT role_id FROM granted);
