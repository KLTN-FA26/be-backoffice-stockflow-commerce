-- =============================================================================
-- Who reads a customer's sales history (V20270420002410; review SOAT-LUONG-A, A1): the margins card only the Sales
-- Manager and the admin; the short card (sales-quotes:READ) neither the Accountant nor the coordinator. Rolled back.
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

SELECT pg_temp.expect_true('CH1 the margins card is the Sales Manager''s and the admin''s only',
    pg_temp.holders('sales-customer-history-margins:READ') = ARRAY['SALES_MANAGER', 'SYSTEM_ADMIN']);
SELECT pg_temp.expect_true('CH2 neither the Accountant nor the coordinator reads the short card',
    NOT (pg_temp.holders('sales-quotes:READ') && ARRAY['ACCOUNTANT', 'PRODUCTION_COORDINATOR']));
SELECT pg_temp.expect_true('CH3 the roles that gained the margins card moved their version',
    (SELECT count(*) FROM identity.app_role
      WHERE code IN ('SALES_MANAGER', 'SYSTEM_ADMIN') AND is_system AND version > 0
        AND last_modified_by = 'flyway' AND last_modified_at IS NOT NULL) = 2);

ROLLBACK;
