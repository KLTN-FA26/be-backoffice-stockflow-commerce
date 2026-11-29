-- =============================================================================
-- Role screens, wave 2 (HOP-DONG-API-2 §B1.1): the grants of the Sales shipping estimate on a quote, and the design
-- writes Sales never use, in one file so that the declaration, the guards and the grants land together.
--
-- New permission (declared by QuoteShippingEstimateResourceDeclaration):
--   sales-quote-shipping-estimates:CREATE, :READ   Sales estimate how many trucks a quote's cartons take, before the
--                                                  order exists, and read the estimates kept for each quote sent. Its
--                                                  own resource, not fulfillment-load-estimates, which wave 1 gave to
--                                                  the warehouse manager alone (V20270130000100): Sales get a figure
--                                                  for their price, never the warehouse's planning screen.
--   Granted to SALES_STAFF, SALES_MANAGER and SYSTEM_ADMIN (the System Admin holds every permission, 00 §2.5.3);
--   system roles only. The customer never sees an estimate, and nobody else quotes.
--
-- Revoked (system role only, by role code):
--   SALES_STAFF  design-designs:CREATE, :UPDATE   only the customer designs (KE-HOACH §0 Q11: design on behalf is
--                                                 dropped). Both were dead grants for staff: every handler they guard
--                                                 writes only as the design's or the project's owner, and no other
--                                                 module checks them, so no staff screen loses anything. Sales keep
--                                                 design-designs:READ and :VIEW_PAGE (the quote-request inbox). The
--                                                 Sales Manager lost both in wave 1; the customer and the System
--                                                 Admin keep them.
--
-- Every role that gained or lost a grant advances app_role.version once, in the same statement (ADR-0008).
-- =============================================================================

INSERT INTO identity.permission (id, code, resource, action, description, version, created_at, created_by)
VALUES (gen_random_uuid(), 'sales-quote-shipping-estimates:CREATE', 'sales-quote-shipping-estimates', 'CREATE',
        'Estimate the trucks a quote''s cartons take', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'sales-quote-shipping-estimates:READ', 'sales-quote-shipping-estimates', 'READ',
        'Read the shipping estimates of a quote', 0, NOW(), 'flyway')
ON CONFLICT (code) DO NOTHING;

WITH granted AS (
    INSERT INTO identity.role_permission (id, role_id, permission_id, version, created_at, created_by)
    SELECT gen_random_uuid(), r.id, p.id, 0, NOW(), 'flyway'
      FROM identity.app_role r
     CROSS JOIN identity.permission p
     WHERE r.code IN ('SALES_STAFF', 'SALES_MANAGER', 'SYSTEM_ADMIN') AND r.is_system
       AND p.code IN ('sales-quote-shipping-estimates:CREATE', 'sales-quote-shipping-estimates:READ')
    ON CONFLICT (role_id, permission_id) DO NOTHING
    RETURNING role_id
),
revoked AS (
    DELETE FROM identity.role_permission rp
     USING identity.app_role r, identity.permission p
     WHERE rp.role_id = r.id AND rp.permission_id = p.id AND r.is_system
       AND (r.code, p.code) IN (VALUES ('SALES_STAFF', 'design-designs:CREATE'),
                                       ('SALES_STAFF', 'design-designs:UPDATE'))
    RETURNING rp.role_id
)
UPDATE identity.app_role
   SET version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE id IN (SELECT role_id FROM granted
              UNION SELECT role_id FROM revoked);
