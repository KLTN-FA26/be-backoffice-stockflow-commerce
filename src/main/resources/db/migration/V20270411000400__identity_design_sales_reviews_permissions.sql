-- =============================================================================
-- design-sales-reviews: the Sales pre-review step of a customer's design (design-3d-print plan §11; data design
-- THIET-KE-DU-LIEU.md i4; migration 2-D).
--
--   VIEW_PAGE  open the Sales review queue;
--   READ       read the designs waiting for Sales and their history;
--   APPROVE    forward a design to the Production Coordinator, or return it to the customer.
--
-- Sales Staff (their customers' designs) and the Sales Manager (every customer, those with no salesperson included)
-- hold all three; the System Admin holds every permission row (00 §2.5.3). The coordinator's own review permissions do
-- not change. The endpoints come with task 2.14.
--
-- Every role that gained a grant advances app_role.version in the same file (ADR-0008).
-- =============================================================================

INSERT INTO identity.permission (id, code, resource, action, description, version, created_at, created_by)
VALUES (gen_random_uuid(), 'design-sales-reviews:VIEW_PAGE', 'design-sales-reviews', 'VIEW_PAGE',
        'Open the Sales review queue of customers'' designs (design-3d-print plan §11)', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'design-sales-reviews:READ', 'design-sales-reviews', 'READ',
        'Read the customers'' designs waiting for Sales and their history', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'design-sales-reviews:APPROVE', 'design-sales-reviews', 'APPROVE',
        'Forward a customer''s design to the Production Coordinator or return it to the customer', 0, NOW(), 'flyway')
ON CONFLICT (code) DO NOTHING;

WITH grantee (role_code, permission_code) AS (
    VALUES ('SALES_STAFF', 'design-sales-reviews:VIEW_PAGE'),
           ('SALES_STAFF', 'design-sales-reviews:READ'),
           ('SALES_STAFF', 'design-sales-reviews:APPROVE'),
           ('SALES_MANAGER', 'design-sales-reviews:VIEW_PAGE'),
           ('SALES_MANAGER', 'design-sales-reviews:READ'),
           ('SALES_MANAGER', 'design-sales-reviews:APPROVE'),
           ('SYSTEM_ADMIN', 'design-sales-reviews:VIEW_PAGE'),
           ('SYSTEM_ADMIN', 'design-sales-reviews:READ'),
           ('SYSTEM_ADMIN', 'design-sales-reviews:APPROVE')
),
granted AS (
    INSERT INTO identity.role_permission (id, role_id, permission_id, version, created_at, created_by)
    SELECT gen_random_uuid(), r.id, p.id, 0, NOW(), 'flyway'
      FROM grantee g
      JOIN identity.app_role r ON r.code = g.role_code
      JOIN identity.permission p ON p.code = g.permission_code
    ON CONFLICT (role_id, permission_id) DO NOTHING
    RETURNING role_id
)
UPDATE identity.app_role
   SET version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE id IN (SELECT DISTINCT role_id FROM granted);
