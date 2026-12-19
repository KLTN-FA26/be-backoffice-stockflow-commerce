-- =============================================================================
-- The address-change surcharge is entered by the Accountant, not typed by Sales with the change (owner decision
-- 18/12/2026, "bỏ hẳn phí vận chuyển": the unit price carries freight; the two fees of the customer's fault that remain
-- - a redelivery and an address change after signing - are priced by the Accountant). Sales change the address with
-- the customer's consent and a note as before, and it takes effect at once; the surcharge is pending until the
-- Accountant enters it once, 0 allowed, through POST /orders/{id}/address-changes/{changeId}/surcharge. A surcharge
-- above 0 opens its ADDRESS_CHANGE_FEE item at the entry, as it opened at the change before.
--
--   surcharge_entered_at  when the Accountant entered the surcharge (0 included) and who; NULL while pending, and
--   surcharge_entered_by  always on a change made before signing (it has none).
--
-- ck_order_address_change_consent no longer asks a signed change for its surcharge at the insert; instead
-- ck_order_address_change_surcharge_entry: a surcharge exactly once entered, only on a signed change. The table stays
-- append-only except for that one entry: tg_order_address_change_surcharge_entry lets an UPDATE through only when it
-- takes the surcharge columns (surcharge, its VAT, the fee item, who and when) from not entered to entered, on a signed
-- change, with every other column as it was (version and the audit columns aside). A DELETE is refused as before.
-- payment.check_address_change_fee_item and invoicing.einvoice_address_change_fee_once need no change: the item is
-- still charged before the row names it, checked at commit; a pending change has no surcharge, so no invoice carries it.
--
-- Rows written before: a signed change's surcharge was typed with it - entered then, by whoever changed the address.
--
-- And the permission sales-address-change-fees READ / CREATE: ACCOUNTANT and SYSTEM_ADMIN; each role gaining it
-- advances app_role.version in this file (ADR-0008).
-- =============================================================================

ALTER TABLE ordering.order_address_change
    ADD COLUMN surcharge_entered_at TIMESTAMPTZ NULL,
    ADD COLUMN surcharge_entered_by UUID        NULL,
    ADD CONSTRAINT fk_order_address_change_surcharge_entered_by FOREIGN KEY (surcharge_entered_by)
        REFERENCES identity.app_user (id);

-- The append-only trigger refuses every UPDATE: it is replaced below, so the backfill runs with it off for this file.
ALTER TABLE ordering.order_address_change DISABLE TRIGGER tg_order_address_change_append_only;
UPDATE ordering.order_address_change
   SET surcharge_entered_at = changed_at, surcharge_entered_by = changed_by
 WHERE contract_signed AND surcharge IS NOT NULL;
ALTER TABLE ordering.order_address_change ENABLE TRIGGER tg_order_address_change_append_only;

ALTER TABLE ordering.order_address_change
    DROP CONSTRAINT ck_order_address_change_consent,
    ADD CONSTRAINT ck_order_address_change_consent
        CHECK (NOT contract_signed OR (coalesce(btrim(note), '') <> ''
                                       AND num_nonnulls(evidence_file_key, evidence_message_id) = 1)),
    ADD CONSTRAINT ck_order_address_change_surcharge_entry
        CHECK ((surcharge_entered_at IS NULL) = (surcharge_entered_by IS NULL)
               AND (surcharge IS NULL) = (surcharge_entered_at IS NULL)
               AND (surcharge_entered_at IS NULL OR contract_signed));

CREATE FUNCTION ordering.check_order_address_change_surcharge_entry() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    entry CONSTANT TEXT[] := ARRAY['surcharge', 'surcharge_tax_rate', 'surcharge_tax_amount', 'fee_installment_id',
                                   'surcharge_entered_at', 'surcharge_entered_by', 'version', 'last_modified_at',
                                   'last_modified_by'];
BEGIN
    IF OLD.contract_signed AND OLD.surcharge_entered_at IS NULL AND NEW.surcharge_entered_at IS NOT NULL
        AND to_jsonb(NEW) - entry = to_jsonb(OLD) - entry THEN
        RETURN NEW;
    END IF;
    RAISE EXCEPTION 'address change % of order %: append-only, but for its surcharge entered once after signing',
        OLD.id, OLD.order_id USING ERRCODE = 'check_violation';
END;
$$;

DROP TRIGGER tg_order_address_change_append_only ON ordering.order_address_change;
CREATE TRIGGER tg_order_address_change_append_only BEFORE DELETE ON ordering.order_address_change
    FOR EACH ROW EXECUTE FUNCTION platform.append_only('ordering.customer_order', 'order_id');
CREATE TRIGGER tg_order_address_change_surcharge_entry BEFORE UPDATE ON ordering.order_address_change
    FOR EACH ROW EXECUTE FUNCTION ordering.check_order_address_change_surcharge_entry();

-- Accounting's worklist (GET /orders/address-changes/surcharges-pending): exactly the changes waiting for a surcharge.
CREATE INDEX ix_order_address_change_surcharge_pending ON ordering.order_address_change (changed_at)
    WHERE contract_signed AND surcharge_entered_at IS NULL;
CREATE INDEX ix_order_address_change_surcharge_entered_by ON ordering.order_address_change (surcharge_entered_by)
    WHERE surcharge_entered_by IS NOT NULL;

INSERT INTO identity.permission (id, code, resource, action, description, version, created_at, created_by)
VALUES (gen_random_uuid(), 'sales-address-change-fees:READ', 'sales-address-change-fees', 'READ',
        'Read the address changes after signing whose surcharge is still to enter', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'sales-address-change-fees:CREATE', 'sales-address-change-fees', 'CREATE',
        'Enter the surcharge of an address change after signing, once (0 allowed)', 0, NOW(), 'flyway')
ON CONFLICT (code) DO NOTHING;

WITH grantee (role_code, permission_code) AS (
    VALUES ('ACCOUNTANT', 'sales-address-change-fees:READ'),
           ('ACCOUNTANT', 'sales-address-change-fees:CREATE'),
           ('SYSTEM_ADMIN', 'sales-address-change-fees:READ'),
           ('SYSTEM_ADMIN', 'sales-address-change-fees:CREATE')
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

COMMENT ON COLUMN ordering.order_address_change.surcharge_entered_at IS 'Owner decision 18/12/2026: when the Accountant entered the surcharge of a change after signing (0 included); with surcharge_entered_by. NULL while pending; the surcharge columns move once, from NULL to set.';
COMMENT ON TABLE ordering.order_address_change IS 'Every change of an order''s delivery address by Sales before its first carton was labelled (kltn-docs 17 BR-16): who, when, from what to what. Append-only but for the surcharge of a change after signing, entered once by the Accountant (owner decision 18/12/2026); shown to staff in the order''s history.';
