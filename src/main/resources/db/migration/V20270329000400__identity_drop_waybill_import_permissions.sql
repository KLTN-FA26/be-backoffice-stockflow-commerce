-- =============================================================================
-- The bulk import of vehicle bookings goes (kltn-docs 09 §4.4, BR-25; XR-2, 10/12/2026: "Không còn ... nhập thông tin xe
-- từ file"). Its endpoints are removed with V20270329000100's change; its permission goes here, and every role that
-- held it moves its version so cached grants are dropped at once (ADR-0008). The past imports and their files stay as
-- history in fulfillment.waybill_import / waybill_import_row (no endpoint reads them any more).
-- =============================================================================

WITH lost AS (
    DELETE FROM identity.role_permission rp
    USING identity.permission p
    WHERE rp.permission_id = p.id
      AND p.code LIKE 'fulfillment-waybill-imports:%'
    RETURNING rp.role_id
)
UPDATE identity.app_role r SET version = version + 1
WHERE r.id IN (SELECT DISTINCT role_id FROM lost);

DELETE FROM identity.permission WHERE code LIKE 'fulfillment-waybill-imports:%';
