-- =============================================================================
-- Role screens, wave 1 (HOP-DONG-API-1 §B2; QUYET-DINH F1-F5): the grants that give each role's screens exactly
-- what the role does, in one file so that declarations, guards and grants land together.
--
-- Seven new permissions, each splitting a job out of a code that let too much through:
--   product-taxonomy:CREATE, :UPDATE  brands and categories, until now product-products:CREATE/UPDATE - which Sales
--                                     keep for their customers' own products, but the shared reference data every
--                                     product is filed under is the Sales Manager's (KE-HOACH §2.5, §6.2);
--   catalog-listings:UPDATE           a product's storefront slug and SEO, until now product-products:UPDATE, for the
--                                     same reason (publishing stays product-products:APPROVE);
--   einvoice-mails:UPDATE             send an issued e-invoice's e-mail again, until now customer-legal-profiles:UPDATE
--                                     (F1): who resends and who corrects a customer's legal profile are two jobs, and
--                                     the Accountant keeps the first while losing the second (below);
--   einvoices-all-customers:READ      every customer's e-invoices and the register; without it a reader of einvoices
--                                     sees only the customers they act for (§C-I);
--   einvoice-provider-calls:READ      what was sent to and answered by the e-invoice provider: accounting's;
--   production-dispatch:READ          a production order's slip, its dispatch log and its producer: the producer is
--                                     not Sales' business (B6), the warehouse manager keeps reading it (F4).
--
-- Each new code is copied from the holders of the code it splits, so no role loses a job by surprise - roles created
-- at run time on the VPS included (F3) - except where the split is the point: Sales and the customer never get the
-- copy. All CTEs of one statement read the same snapshot, so "holders of X" are today's holders even where the same
-- statement revokes X (the Accountant's customer-legal-profiles:UPDATE gives it einvoice-mails:UPDATE first).
-- SELECT DISTINCT: the System Admin holds every source code and is also named on its own.
--
-- Sales gain einvoices:READ and :VIEW_PAGE (F5) in the same PR as the read scope of §C-I that limits them to the
-- customers they act for.
--
-- Revoked (system roles only, by role code):
--   ACCOUNTANT     customer-legal-profiles:UPDATE              kltn-docs 18 §2, 21: the Accountant reads the profile
--                                                              and asks Sales to complete it (KE-HOACH §4.5)
--   SALES_MANAGER  customer-credit-requests:CREATE, :UPDATE    Sales ask for credit and give their opinion (§3.5)
--   SALES_MANAGER  design-designs:CREATE, :UPDATE,             Sales work the designs and close the requests; the
--                  design-quote-requests:UPDATE                manager reads them (§3.5)
--   SALES_MANAGER  customer-payment-schedules:UPDATE           Sales propose a schedule, the Accountant approves (Q4)
--   SALES_STAFF    fulfillment-load-estimates:CREATE, :READ    the warehouse estimates its trucks (§5)
--   SALES_STAFF    warehouse-capacity:VIEW_PAGE, :READ         the capacity board is the warehouse's and the
--                                                              coordinator's; the chooser keeps its one warning (B3)
--   SALES_STAFF    sales-producers:READ                        the producer directory would tell Sales what B6 hides
--
-- Retired: customer-customers:APPROVE guarded nothing (F2). Every grant is deleted first - custom roles too - and only
-- then the row, because the row's ON DELETE CASCADE would drop the grants without moving any role's version.
--
-- Every role that gained or lost a grant advances app_role.version once, in the same statement (ADR-0008).
-- =============================================================================

INSERT INTO identity.permission (id, code, resource, action, description, version, created_at, created_by)
VALUES (gen_random_uuid(), 'product-taxonomy:CREATE', 'product-taxonomy', 'CREATE', 'Brands and categories', 0, NOW(),
        'flyway'),
       (gen_random_uuid(), 'product-taxonomy:UPDATE', 'product-taxonomy', 'UPDATE', 'Brands and categories', 0, NOW(),
        'flyway'),
       (gen_random_uuid(), 'catalog-listings:UPDATE', 'catalog-listings', 'UPDATE', 'Storefront listing (slug and SEO)',
        0, NOW(), 'flyway'),
       (gen_random_uuid(), 'einvoice-mails:UPDATE', 'einvoice-mails', 'UPDATE', 'Resend an e-invoice e-mail', 0, NOW(),
        'flyway'),
       (gen_random_uuid(), 'einvoices-all-customers:READ', 'einvoices-all-customers', 'READ',
        'E-invoices of every customer', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'einvoice-provider-calls:READ', 'einvoice-provider-calls', 'READ',
        'E-invoice provider calls', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'production-dispatch:READ', 'production-dispatch', 'READ',
        'Production order slip, dispatch log and producer details', 0, NOW(), 'flyway')
ON CONFLICT (code) DO NOTHING;

WITH copied (source_code, new_code, excluded) AS (
    VALUES ('product-products:CREATE', 'product-taxonomy:CREATE', ARRAY['SALES_STAFF', 'CUSTOMER']),
           ('product-products:UPDATE', 'product-taxonomy:UPDATE', ARRAY['SALES_STAFF', 'CUSTOMER']),
           ('product-products:UPDATE', 'catalog-listings:UPDATE', ARRAY['SALES_STAFF', 'CUSTOMER']),
           ('customer-legal-profiles:UPDATE', 'einvoice-mails:UPDATE', ARRAY['CUSTOMER']),
           ('einvoices:READ', 'einvoices-all-customers:READ', ARRAY['SALES_STAFF', 'CUSTOMER']),
           ('einvoices:UPDATE', 'einvoice-provider-calls:READ', ARRAY['SALES_STAFF', 'CUSTOMER']),
           ('production-orders:READ', 'production-dispatch:READ', ARRAY['SALES_STAFF', 'CUSTOMER'])
),
wanted (role_id, permission_id) AS (
    -- every role holding the source code, system or created at run time (F3)
    SELECT rp.role_id, target.id
      FROM copied c
      JOIN identity.permission source ON source.code = c.source_code
      JOIN identity.role_permission rp ON rp.permission_id = source.id
      JOIN identity.app_role r ON r.id = rp.role_id
      JOIN identity.permission target ON target.code = c.new_code
     WHERE r.code <> ALL (c.excluded)
    UNION
    -- the System Admin holds every permission (00 §2.5.3)
    SELECT r.id, target.id
      FROM copied c
      JOIN identity.permission target ON target.code = c.new_code
      JOIN identity.app_role r ON r.code = 'SYSTEM_ADMIN'
    UNION
    -- F5: Sales read their customers' e-invoices (scoped by §C-I in the same PR)
    SELECT r.id, p.id
      FROM identity.app_role r
      JOIN identity.permission p ON p.code IN ('einvoices:READ', 'einvoices:VIEW_PAGE')
     WHERE r.code = 'SALES_STAFF'
),
granted AS (
    INSERT INTO identity.role_permission (id, role_id, permission_id, version, created_at, created_by)
    SELECT gen_random_uuid(), w.role_id, w.permission_id, 0, NOW(), 'flyway'
      FROM (SELECT DISTINCT role_id, permission_id FROM wanted) w
    ON CONFLICT (role_id, permission_id) DO NOTHING
    RETURNING role_id
),
revoked AS (
    DELETE FROM identity.role_permission rp
     USING identity.app_role r, identity.permission p
     WHERE rp.role_id = r.id AND rp.permission_id = p.id
       AND (r.code, p.code) IN (VALUES ('ACCOUNTANT', 'customer-legal-profiles:UPDATE'),
                                       ('SALES_MANAGER', 'customer-credit-requests:CREATE'),
                                       ('SALES_MANAGER', 'customer-credit-requests:UPDATE'),
                                       ('SALES_MANAGER', 'design-designs:CREATE'),
                                       ('SALES_MANAGER', 'design-designs:UPDATE'),
                                       ('SALES_MANAGER', 'design-quote-requests:UPDATE'),
                                       ('SALES_MANAGER', 'customer-payment-schedules:UPDATE'),
                                       ('SALES_STAFF', 'fulfillment-load-estimates:CREATE'),
                                       ('SALES_STAFF', 'fulfillment-load-estimates:READ'),
                                       ('SALES_STAFF', 'warehouse-capacity:VIEW_PAGE'),
                                       ('SALES_STAFF', 'warehouse-capacity:READ'),
                                       ('SALES_STAFF', 'sales-producers:READ'))
    RETURNING rp.role_id
),
retired AS (
    DELETE FROM identity.role_permission rp
     USING identity.permission p
     WHERE rp.permission_id = p.id AND p.code = 'customer-customers:APPROVE'
    RETURNING rp.role_id
)
UPDATE identity.app_role
   SET version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE id IN (SELECT role_id FROM granted
              UNION SELECT role_id FROM revoked
              UNION SELECT role_id FROM retired);

DELETE FROM identity.permission WHERE code = 'customer-customers:APPROVE';
