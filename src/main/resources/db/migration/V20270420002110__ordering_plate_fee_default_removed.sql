-- =============================================================================
-- B2.5 (KE-HOACH 3.11.5; owner decisions of 15/12/2026): a plate fee starts from what the plates cost, which the
-- Production Coordinator keeps on the plate set (ordering.plate_set.cost) - the floor of the fee and its prefill. The
-- default plate fees by product and colour count (V20270303000200), their log and the pricing settings permission that
-- guarded them (V20270303000400; the price-approval threshold it also guarded went with B2.3, V20270420001100) are
-- retired: the screen /pricing-settings/plate-fees and its controller go with this change.
--
-- No archive (QD-1: every database holds demo or test data, rebuilt on deploy); the log had no foreign key, so nothing
-- else names its rows. The roles that held sales-pricing-settings:* move their app_role.version in this file, so a
-- holder's cached grants are dropped at once (ADR-0008).
-- =============================================================================

DROP TABLE ordering.plate_fee_default_change;
DROP TABLE ordering.plate_fee_default;

WITH gone AS (
    DELETE FROM identity.role_permission rp
     USING identity.permission p
     WHERE rp.permission_id = p.id
       AND p.resource = 'sales-pricing-settings'
    RETURNING rp.role_id
)
UPDATE identity.app_role
   SET version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE id IN (SELECT DISTINCT role_id FROM gone);

DELETE FROM identity.permission WHERE resource = 'sales-pricing-settings';
