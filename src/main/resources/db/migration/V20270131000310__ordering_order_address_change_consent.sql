-- =============================================================================
-- Role screens, wave 2, AC (HOP-DONG-API-2 §C3; QUYET-DINH C3 as revised 29/11; kltn-docs 17 BR-16, BR-28): a delivery
-- address changed after the contract was signed changes with the customer's consent on record and the shipping
-- surcharge agreed with them - as a delivery window is moved (17 BR-28): the address changes when the consent is
-- recorded, no pending state.
--
--   contract_signed       the order's contract was signed when the address changed: the change is an amendment of
--                         the contract (Điều 12.2, BLDS Điều 403) and goes on its appendix. False for a DRAFT order's
--                         change, which changes nothing signed - and for every row written before this file.
--   note                  Sales' account of what was agreed; required once signed, optional before. A NULL
--                         note is no note: btrim(NULL) <> '' is NULL, which a CHECK lets through, hence coalesce.
--   evidence_file_key     the customer's consent: a file (key and its name together) or a chat message of theirs,
--   evidence_file_name    exactly one of them once signed, neither before.
--   evidence_message_id   a message of chat's (FK, as the window move's); the service checks it is the order's
--                         customer's own, in their conversation about the order or about none.
--   surcharge             what the change costs the customer, before VAT, whole VND, 0 for nothing; required once
--                         signed, absent before.
--   surcharge_tax_rate    its VAT, as the order taxes its shipping fee line: the STANDARD class (D31) at the rate of the
--   surcharge_tax_amount  change's day, round(surcharge x rate / 100) to the dong - ck_order_fee_line_tax's rule. Both
--                         only for a surcharge above 0.
--   fee_installment_id    the ADDRESS_CHANGE_FEE item of the contract that collects surcharge + VAT; exactly for a
--                         surcharge above 0.
--
-- And payment.check_address_change_fee_item(): an ADDRESS_CHANGE_FEE installment is the fee item of one change of its
-- order, for that change's surcharge with its VAT - checked at commit, as check_delivery_failure_fee_item does for the
-- failed-trip fee: the installment is written before the change row that names it (the FK points that way).
--
-- Old rows stay as they were: contract_signed = false, every new column NULL - nothing signed was ever changed before.
-- =============================================================================

ALTER TABLE ordering.order_address_change
    ADD COLUMN contract_signed      boolean       NOT NULL DEFAULT false,
    ADD COLUMN note                 varchar(1000) NULL,
    ADD COLUMN evidence_file_key    varchar(512)  NULL,
    ADD COLUMN evidence_file_name   varchar(255)  NULL,
    ADD COLUMN evidence_message_id  uuid          NULL,
    ADD COLUMN surcharge            numeric(19,4) NULL,
    ADD COLUMN surcharge_tax_rate   numeric(5,2)  NULL,
    ADD COLUMN surcharge_tax_amount numeric(19,4) NULL,
    ADD COLUMN fee_installment_id   uuid          NULL,
    ADD CONSTRAINT ck_order_address_change_consent
        CHECK (NOT contract_signed OR (coalesce(btrim(note), '') <> ''
                                       AND num_nonnulls(evidence_file_key, evidence_message_id) = 1
                                       AND surcharge IS NOT NULL)),
    ADD CONSTRAINT ck_order_address_change_unsigned
        CHECK (contract_signed OR (evidence_file_key IS NULL AND evidence_message_id IS NULL AND surcharge IS NULL)),
    ADD CONSTRAINT ck_order_address_change_evidence_name
        CHECK ((evidence_file_key IS NULL) = (evidence_file_name IS NULL)),
    ADD CONSTRAINT ck_order_address_change_surcharge
        CHECK (surcharge IS NULL OR (surcharge >= 0 AND surcharge = trunc(surcharge))),
    ADD CONSTRAINT ck_order_address_change_surcharge_tax
        CHECK ((coalesce(surcharge, 0) > 0) = (surcharge_tax_rate IS NOT NULL)
               AND (surcharge_tax_rate IS NULL) = (surcharge_tax_amount IS NULL)
               AND (surcharge_tax_rate IS NULL
                    OR (surcharge_tax_rate >= 0 AND surcharge_tax_rate < 100
                        AND surcharge_tax_amount = round(surcharge * surcharge_tax_rate / 100, 0)))),
    ADD CONSTRAINT ck_order_address_change_fee
        CHECK ((fee_installment_id IS NOT NULL) = (coalesce(surcharge, 0) > 0)),
    ADD CONSTRAINT fk_order_address_change_fee_installment
        FOREIGN KEY (fee_installment_id) REFERENCES payment.installment (id),
    -- Cross-schema references are real FKs (ADR-0007), as fk_delivery_batch_window_change_message is.
    ADD CONSTRAINT fk_order_address_change_message
        FOREIGN KEY (evidence_message_id) REFERENCES chat.message (id) ON DELETE RESTRICT;

CREATE FUNCTION payment.check_address_change_fee_item() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
BEGIN
    IF NEW.milestone = 'ADDRESS_CHANGE_FEE' AND NOT EXISTS (
            SELECT 1 FROM ordering.order_address_change c
             WHERE c.fee_installment_id = NEW.id AND c.order_id = NEW.order_id
               AND c.surcharge + c.surcharge_tax_amount = NEW.amount) THEN
        RAISE EXCEPTION 'fee item % of contract %: no address change of its order owes it, surcharge and VAT', NEW.seq,
            NEW.contract_number USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER tg_installment_address_change_fee AFTER INSERT ON payment.installment
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION payment.check_address_change_fee_item();

COMMENT ON COLUMN ordering.order_address_change.contract_signed IS 'HOP-DONG-API-2 AC: the order''s contract was signed when the address changed - the change has the customer''s consent (one evidence), a note and the agreed surcharge, and goes on the contract''s appendix. False for rows before V20270131000310.';
COMMENT ON COLUMN ordering.order_address_change.surcharge IS 'HOP-DONG-API-2 AC: the shipping surcharge agreed for the change, before VAT, whole VND (0 = none); taxed as the order''s SHIPPING_FEE line (surcharge_tax_rate, surcharge_tax_amount) and collected by fee_installment_id for surcharge + VAT.';
COMMENT ON COLUMN ordering.order_address_change.fee_installment_id IS 'HOP-DONG-API-2 AC: the ADDRESS_CHANGE_FEE installment collecting surcharge + surcharge_tax_amount; exactly when surcharge > 0 (payment.check_address_change_fee_item checks the other side).';
