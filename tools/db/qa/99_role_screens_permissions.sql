-- =============================================================================
-- Checks of the role screens grants, wave 1 (V20270130000100; HOP-DONG-API-1 §B2, QUYET-DINH F1-F5): who holds each
-- new permission and each permission whose holders it moved, that the dead customer-customers:APPROVE is gone, and
-- that the System Admin still holds every permission row. Rolled back at the end.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;
CREATE FUNCTION pg_temp.expect_true(label TEXT, condition BOOLEAN) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF condition IS NOT TRUE THEN
        RAISE EXCEPTION 'FAIL  %', label;
    END IF;
    RAISE NOTICE 'ok    %', label;
END $$;

CREATE FUNCTION pg_temp.holders(code TEXT) RETURNS TEXT[] LANGUAGE sql AS $$
    SELECT coalesce(array_agg(r.code::text ORDER BY r.code), ARRAY[]::TEXT[])
      FROM identity.role_permission rp
      JOIN identity.app_role r ON r.id = rp.role_id
      JOIN identity.permission p ON p.id = rp.permission_id
     WHERE p.code = $1 AND r.is_system
$$;

\echo '--- new permissions, copied from the code each splits (F3)'
SELECT pg_temp.expect_true('RS1 brands are written by the Sales Manager (and the admin), not Sales',
    pg_temp.holders('product-taxonomy:CREATE') = ARRAY['SALES_MANAGER', 'SYSTEM_ADMIN']
    AND pg_temp.holders('product-taxonomy:UPDATE') = ARRAY['SALES_MANAGER', 'SYSTEM_ADMIN']);
SELECT pg_temp.expect_true('RS2 the storefront slug and SEO are the Sales Manager''s (and the admin''s)',
    pg_temp.holders('catalog-listings:UPDATE') = ARRAY['SALES_MANAGER', 'SYSTEM_ADMIN']);
SELECT pg_temp.expect_true('RS3 F1 everyone who resent an invoice e-mail still does, the accountant included',
    pg_temp.holders('einvoice-mails:UPDATE') = ARRAY['ACCOUNTANT', 'SALES_MANAGER', 'SALES_STAFF', 'SYSTEM_ADMIN']);
SELECT pg_temp.expect_true('RS4 every customer''s e-invoices: the accountant, the Sales Manager, the admin - not Sales',
    pg_temp.holders('einvoices-all-customers:READ') = ARRAY['ACCOUNTANT', 'SALES_MANAGER', 'SYSTEM_ADMIN']);
SELECT pg_temp.expect_true('RS5 the provider''s calls are accounting''s',
    pg_temp.holders('einvoice-provider-calls:READ') = ARRAY['ACCOUNTANT', 'SYSTEM_ADMIN']);
SELECT pg_temp.expect_true('RS6 B6/F4 the slip and the acceptance note: every reader of production orders but Sales',
    pg_temp.holders('production-dispatch:READ')
        = ARRAY['PRODUCTION_COORDINATOR', 'SALES_MANAGER', 'SYSTEM_ADMIN', 'WAREHOUSE_MANAGER']);
SELECT pg_temp.expect_true('RS7 F5 Sales read e-invoices (scoped to their customers by the application)',
    pg_temp.holders('einvoices:READ')
        = ARRAY['ACCOUNTANT', 'CUSTOMER', 'SALES_MANAGER', 'SALES_STAFF', 'SYSTEM_ADMIN']
    AND pg_temp.holders('einvoices:VIEW_PAGE') = ARRAY['ACCOUNTANT', 'SALES_MANAGER', 'SALES_STAFF', 'SYSTEM_ADMIN']);

\echo '--- revoked'
SELECT pg_temp.expect_true('RS8 the accountant reads the legal profile and no longer corrects it',
    pg_temp.holders('customer-legal-profiles:UPDATE') = ARRAY['SALES_MANAGER', 'SALES_STAFF', 'SYSTEM_ADMIN']
    AND 'ACCOUNTANT' = ANY (pg_temp.holders('customer-legal-profiles:READ')));
SELECT pg_temp.expect_true('RS9 credit requests are asked for and recommended by Sales, not the Sales Manager',
    pg_temp.holders('customer-credit-requests:CREATE') = ARRAY['CUSTOMER', 'SALES_STAFF', 'SYSTEM_ADMIN']
    AND pg_temp.holders('customer-credit-requests:UPDATE') = ARRAY['SALES_STAFF', 'SYSTEM_ADMIN']
    AND 'SALES_MANAGER' = ANY (pg_temp.holders('customer-credit-requests:READ')));
SELECT pg_temp.expect_true('RS10 Sales read designs and quote requests; only the customer (and the admin) writes designs',
    pg_temp.holders('design-designs:CREATE') = ARRAY['CUSTOMER', 'SYSTEM_ADMIN']
    AND pg_temp.holders('design-designs:UPDATE') = ARRAY['CUSTOMER', 'SYSTEM_ADMIN']
    AND pg_temp.holders('design-quote-requests:UPDATE') = ARRAY['SALES_STAFF', 'SYSTEM_ADMIN']
    AND 'SALES_MANAGER' = ANY (pg_temp.holders('design-designs:READ'))
    AND 'SALES_MANAGER' = ANY (pg_temp.holders('design-quote-requests:READ')));
SELECT pg_temp.expect_true('RS11 Q4 Sales propose the default payment schedule, the accountant approves',
    pg_temp.holders('customer-payment-schedules:UPDATE') = ARRAY['ACCOUNTANT', 'SALES_STAFF', 'SYSTEM_ADMIN']
    AND pg_temp.holders('customer-payment-schedules:APPROVE') = ARRAY['ACCOUNTANT', 'SYSTEM_ADMIN']);
SELECT pg_temp.expect_true('RS12 the warehouse estimates its trucks; Sales do not',
    pg_temp.holders('fulfillment-load-estimates:CREATE') = ARRAY['SYSTEM_ADMIN', 'WAREHOUSE_MANAGER']
    AND pg_temp.holders('fulfillment-load-estimates:READ') = ARRAY['SYSTEM_ADMIN', 'WAREHOUSE_MANAGER']);
SELECT pg_temp.expect_true('RS13 the capacity board is no longer Sales''',
    pg_temp.holders('warehouse-capacity:READ')
        = ARRAY['PRODUCTION_COORDINATOR', 'SALES_MANAGER', 'SYSTEM_ADMIN', 'WAREHOUSE_MANAGER']
    AND pg_temp.holders('warehouse-capacity:VIEW_PAGE')
        = ARRAY['PRODUCTION_COORDINATOR', 'SALES_MANAGER', 'SYSTEM_ADMIN', 'WAREHOUSE_MANAGER']);
SELECT pg_temp.expect_true('RS14 Sales do not read the workshops',
    pg_temp.holders('workshops:READ')
        = ARRAY['PRODUCTION_COORDINATOR', 'SALES_MANAGER', 'SYSTEM_ADMIN', 'WAREHOUSE_MANAGER']
    AND pg_temp.holders('workshops:CREATE') = ARRAY['PRODUCTION_COORDINATOR', 'SYSTEM_ADMIN']
    AND pg_temp.holders('workshops:UPDATE') = ARRAY['PRODUCTION_COORDINATOR', 'SYSTEM_ADMIN']);
-- Sales' product writes went with V20270316000100 (kltn-docs 01 §5, chốt lại 2026-12-04): they read products only.
SELECT pg_temp.expect_true('RS15 kept on purpose: Sales'' product reads, production progress and lot traces',
    'SALES_STAFF' = ANY (pg_temp.holders('product-products:READ'))
    AND NOT 'SALES_STAFF' = ANY (pg_temp.holders('product-products:UPDATE'))
    AND 'SALES_STAFF' = ANY (pg_temp.holders('production-orders:READ'))
    AND 'SALES_STAFF' = ANY (pg_temp.holders('customer-payment-schedules:UPDATE'))
    AND 'SALES_MANAGER' = ANY (pg_temp.holders('warehouse-capacity:READ')));

\echo '--- retired (F2)'
SELECT pg_temp.expect_true('RS16 customer-customers:APPROVE is gone, row and grants',
    NOT EXISTS (SELECT 1 FROM identity.permission WHERE code = 'customer-customers:APPROVE'));

\echo '--- the administrator'
SELECT pg_temp.expect_true('RS17 the System Admin still holds every permission row (00 §2.5.3)',
    NOT EXISTS (SELECT 1 FROM identity.permission p
                 WHERE NOT EXISTS (SELECT 1 FROM identity.role_permission rp
                                     JOIN identity.app_role r ON r.id = rp.role_id
                                    WHERE r.code = 'SYSTEM_ADMIN' AND rp.permission_id = p.id)));

ROLLBACK;
