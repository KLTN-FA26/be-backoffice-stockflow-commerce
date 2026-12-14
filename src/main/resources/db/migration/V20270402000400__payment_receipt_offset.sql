-- P8 (kltn-docs 15 §4.2 step 6c, §4.4 step 13a, BR-05, BR-36; TT-16): an offset receipt ("phiếu thu đối trừ") pays one
-- installment of another order of the same customer out of a customer credit. No bank money: no statement reference
-- (BR-03 does not apply), no bank transaction. Voiding it gives the credit back.
--
-- Only adds: every existing receipt is a BANK one, with its reference, as before.

ALTER TABLE payment.payment_receipt
    ADD COLUMN kind               VARCHAR(8) NOT NULL DEFAULT 'BANK',
    ADD COLUMN customer_credit_id UUID;

ALTER TABLE payment.payment_receipt
    ADD CONSTRAINT fk_payment_receipt_customer_credit FOREIGN KEY (customer_credit_id)
        REFERENCES payment.customer_credit (id);

ALTER TABLE payment.payment_receipt ALTER COLUMN reference DROP NOT NULL;
ALTER TABLE payment.payment_receipt DROP CONSTRAINT ck_payment_receipt_reference;
ALTER TABLE payment.payment_receipt
    ADD CONSTRAINT ck_payment_receipt_reference CHECK (
        kind IN ('BANK', 'OFFSET')
        AND (kind = 'BANK') = (reference IS NOT NULL)
        AND (kind = 'OFFSET') = (customer_credit_id IS NOT NULL)
        AND (reference IS NULL OR (reference = btrim(reference) AND reference <> '')));

CREATE INDEX ix_payment_receipt_customer_credit ON payment.payment_receipt (customer_credit_id)
    WHERE customer_credit_id IS NOT NULL;

-- A receipt is not edited (BR-04): its kind and credit neither.
CREATE OR REPLACE FUNCTION payment.check_payment_receipt_immutable() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'payment receipt %: receipts are kept (15 BR-04)', COALESCE(OLD.reference, OLD.id::text)
            USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.customer_id IS DISTINCT FROM OLD.customer_id OR NEW.reference IS DISTINCT FROM OLD.reference
        OR NEW.received_on IS DISTINCT FROM OLD.received_on OR NEW.amount IS DISTINCT FROM OLD.amount
        OR NEW.currency IS DISTINCT FROM OLD.currency OR NEW.note IS DISTINCT FROM OLD.note
        OR NEW.recorded_by IS DISTINCT FROM OLD.recorded_by OR NEW.recorded_at IS DISTINCT FROM OLD.recorded_at
        OR NEW.kind IS DISTINCT FROM OLD.kind OR NEW.customer_credit_id IS DISTINCT FROM OLD.customer_credit_id THEN
        RAISE EXCEPTION 'payment receipt %: a receipt is not edited; void it and record the right one (15 BR-04)',
            COALESCE(OLD.reference, OLD.id::text) USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.status = 'VOIDED' AND (NEW.status IS DISTINCT FROM OLD.status OR NEW.voided_by IS DISTINCT FROM OLD.voided_by
                                  OR NEW.voided_at IS DISTINCT FROM OLD.voided_at
                                  OR NEW.void_reason IS DISTINCT FROM OLD.void_reason) THEN
        RAISE EXCEPTION 'payment receipt %: a voided receipt stays as it was voided', COALESCE(OLD.reference, OLD.id::text)
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;

-- What the credit has used is what its live offset receipts paid.
CREATE OR REPLACE FUNCTION payment.assert_customer_credit_used(credit UUID) RETURNS VOID
    LANGUAGE plpgsql AS
$$
DECLARE
    held NUMERIC;
    paid NUMERIC;
    code VARCHAR;
BEGIN
    SELECT c.used_amount, c.code INTO held, code FROM payment.customer_credit c WHERE c.id = credit;
    IF NOT FOUND THEN
        RETURN;
    END IF;
    SELECT COALESCE(SUM(r.amount), 0) INTO paid FROM payment.payment_receipt r
     WHERE r.customer_credit_id = credit AND r.kind = 'OFFSET' AND r.status = 'RECORDED';
    IF paid <> held THEN
        RAISE EXCEPTION 'customer credit %: % used on record, its offset receipts pay % (15 BR-36)', code, held, paid
            USING ERRCODE = 'check_violation';
    END IF;
END;
$$;

-- An offset receipt: one line, an installment (never a fee item) of another order than the credit's own, of the
-- credit's customer, who is the receipt's; the credit open when it is recorded.
CREATE OR REPLACE FUNCTION payment.assert_offset_receipt(receipt UUID) RETURNS VOID
    LANGUAGE plpgsql AS
$$
DECLARE
    r      RECORD;
    c      RECORD;
    lines  INTEGER;
    selfed BOOLEAN;
BEGIN
    SELECT * INTO r FROM payment.payment_receipt WHERE id = receipt;
    IF NOT FOUND OR r.kind <> 'OFFSET' THEN
        RETURN;
    END IF;
    SELECT * INTO c FROM payment.customer_credit WHERE id = r.customer_credit_id;
    SELECT count(*) INTO lines FROM payment.payment_receipt_line l WHERE l.receipt_id = receipt;
    SELECT bool_or(i.order_id = c.source_order_id OR i.customer_id <> c.customer_id
                   OR i.milestone IN ('CANCELLATION_FEE', 'FAILED_TRIP_FEE', 'ADDRESS_CHANGE_FEE'))
      INTO selfed
      FROM payment.payment_receipt_line l JOIN payment.installment i ON i.id = l.installment_id
     WHERE l.receipt_id = receipt;
    IF lines <> 1 OR selfed OR c.customer_id <> r.customer_id OR c.currency <> r.currency THEN
        RAISE EXCEPTION 'offset receipt %: one installment, never a fee item, of another order of the credit''s customer '
            'than the credit''s own (15 §4.2 step 6c)', receipt USING ERRCODE = 'check_violation';
    END IF;
END;
$$;

CREATE OR REPLACE FUNCTION payment.check_offset_receipt() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
BEGIN
    IF NEW.kind = 'OFFSET' THEN
        PERFORM payment.assert_offset_receipt(NEW.id);
        PERFORM payment.assert_customer_credit_used(NEW.customer_credit_id);
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER tg_payment_receipt_offset
    AFTER INSERT OR UPDATE OF status ON payment.payment_receipt
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION payment.check_offset_receipt();

CREATE OR REPLACE FUNCTION payment.check_customer_credit_used() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
BEGIN
    PERFORM payment.assert_customer_credit_used(NEW.id);
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER tg_customer_credit_used
    AFTER INSERT OR UPDATE OF used_amount ON payment.customer_credit
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION payment.check_customer_credit_used();
