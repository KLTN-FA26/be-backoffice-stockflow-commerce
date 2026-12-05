-- =============================================================================
-- The stock-issue voucher 02 - VT prints the contract selling price (kltn-docs 09 BR-38; owner decision 05/12/2026: the
-- warehouse manager may see the price on this paper).
--
-- Seeing the price on this one paper is a permission of its own, fulfillment-issue-voucher-prices:READ, not
-- sales-contracts:READ (which opens every contract) and not reporting-finance:READ (which opens the finance reports):
-- the voucher is read with fulfillment-shipments:READ, a warehouse paper, and whoever lacks the new code still gets the
-- voucher with its unit price, amount, total and total in words left blank, as before.
--
-- Granted to the Warehouse Manager and to the System Admin, who holds every permission. Not to the Dispatch Staff, the
-- Warehouse Staff, the Sales roles or the Accountant. Every role that gained a grant advances app_role.version once in
-- the same statement (ADR-0008).
-- =============================================================================

INSERT INTO identity.permission (id, code, resource, action, description, version, created_at, created_by)
VALUES (gen_random_uuid(), 'fulfillment-issue-voucher-prices:READ', 'fulfillment-issue-voucher-prices', 'READ',
        'See the contract unit price, the amount and the total in words on the stock-issue voucher 02 - VT '
            || '(kltn-docs 09 BR-38)',
        0, NOW(), 'flyway')
ON CONFLICT (code) DO NOTHING;

WITH granted AS (
    INSERT INTO identity.role_permission (id, role_id, permission_id, version, created_at, created_by)
    SELECT gen_random_uuid(), r.id, p.id, 0, NOW(), 'flyway'
      FROM identity.app_role r
      JOIN identity.permission p ON p.code = 'fulfillment-issue-voucher-prices:READ'
     WHERE r.code IN ('WAREHOUSE_MANAGER', 'SYSTEM_ADMIN') AND r.is_system
    ON CONFLICT (role_id, permission_id) DO NOTHING
    RETURNING role_id
)
UPDATE identity.app_role
   SET version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE id IN (SELECT DISTINCT role_id FROM granted);
