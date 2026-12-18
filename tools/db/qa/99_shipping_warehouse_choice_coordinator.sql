-- =============================================================================
-- Checks of V20270421003000 (quote rework 18/12; HOP-DONG-API §8.2, §11): the manual choice of an order's shipping
-- warehouse moved from Sales to the Production Coordinator. UPDATE is held by exactly the coordinator and the admin -
-- no Sales Staff, no Sales Manager, no customer; READ is unchanged. Rolled back at the end.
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

\echo '--- who chooses the shipping warehouse by hand'
SELECT pg_temp.expect_true('W1 UPDATE: the Production Coordinator and the admin only',
    pg_temp.holders('sales-order-shipping-warehouses:UPDATE') = ARRAY['PRODUCTION_COORDINATOR', 'SYSTEM_ADMIN']);
SELECT pg_temp.expect_true('W2 neither Sales Staff nor the Sales Manager keeps UPDATE',
    NOT ('SALES_STAFF' = ANY (pg_temp.holders('sales-order-shipping-warehouses:UPDATE')))
    AND NOT ('SALES_MANAGER' = ANY (pg_temp.holders('sales-order-shipping-warehouses:UPDATE'))));
SELECT pg_temp.expect_true('W3 Sales still read the warehouse and its coverage (READ unchanged)',
    'SALES_STAFF' = ANY (pg_temp.holders('sales-order-shipping-warehouses:READ')));
SELECT pg_temp.expect_true('W4 no customer role holds UPDATE',
    NOT EXISTS (SELECT 1 FROM identity.role_permission rp
                  JOIN identity.app_role r ON r.id = rp.role_id
                  JOIN identity.permission p ON p.id = rp.permission_id
                 WHERE p.code = 'sales-order-shipping-warehouses:UPDATE' AND r.code = 'CUSTOMER'));
SELECT pg_temp.expect_true('W5 the roles whose grant changed advanced their authorisation version',
    (SELECT bool_and(r.version > 0) FROM identity.app_role r
      WHERE r.code IN ('SALES_STAFF', 'SALES_MANAGER', 'PRODUCTION_COORDINATOR')));

ROLLBACK;
