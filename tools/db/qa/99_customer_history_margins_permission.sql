-- =============================================================================
-- Who reads a customer's sales history (V20270420002410; review SOAT-LUONG-A, A1; owner decision 16/12/2026): the
-- short card Sales, the Sales Manager, the Accountant; the margins card the Sales Manager and the Accountant; the
-- coordinator and the customer neither. Rolled back.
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

SELECT pg_temp.expect_true('CH1 the short card is Sales'', the Sales Manager''s, the Accountant''s and the admin''s',
    pg_temp.holders('sales-customer-history:READ')
        = ARRAY['ACCOUNTANT', 'SALES_MANAGER', 'SALES_STAFF', 'SYSTEM_ADMIN']);
SELECT pg_temp.expect_true('CH2 the margins card is the Sales Manager''s, the Accountant''s and the admin''s',
    pg_temp.holders('sales-customer-history-margins:READ') = ARRAY['ACCOUNTANT', 'SALES_MANAGER', 'SYSTEM_ADMIN']);
SELECT pg_temp.expect_true('CH3 neither the coordinator nor the customer holds any customer history',
    NOT EXISTS (SELECT 1 FROM identity.role_permission rp
                  JOIN identity.app_role r ON r.id = rp.role_id
                  JOIN identity.permission p ON p.id = rp.permission_id
                 WHERE r.code IN ('PRODUCTION_COORDINATOR', 'CUSTOMER')
                   AND p.resource IN ('sales-customer-history', 'sales-customer-history-margins')));
SELECT pg_temp.expect_true('CH4 the roles that gained a grant moved their version',
    (SELECT count(*) FROM identity.app_role
      WHERE code IN ('SALES_STAFF', 'SALES_MANAGER', 'ACCOUNTANT', 'SYSTEM_ADMIN') AND is_system AND version > 0
        AND last_modified_by = 'flyway' AND last_modified_at IS NOT NULL) = 4);

ROLLBACK;
