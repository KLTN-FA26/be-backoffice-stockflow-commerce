-- TT-22 (owner decision 14/12/2026; kltn-docs 15 §4.2 step 6c, BR-36): an offset receipt may pay a fee item too - a
-- cancellation fee, a redelivery fee (FAILED_TRIP_FEE) or an address change surcharge - of another order of the
-- credit's customer, as a bank receipt may. Everything else stays: one line, another order than the credit's own, the
-- credit's customer, the credit's currency, the credit's "used" what its live offsets paid; still outside the bank
-- ledger and the finance overview's money in.
--
-- Only rewrites the rule (V20270402000400); no row changes.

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
    SELECT bool_or(i.order_id = c.source_order_id OR i.customer_id <> c.customer_id)
      INTO selfed
      FROM payment.payment_receipt_line l JOIN payment.installment i ON i.id = l.installment_id
     WHERE l.receipt_id = receipt;
    IF lines <> 1 OR selfed OR c.customer_id <> r.customer_id OR c.currency <> r.currency THEN
        RAISE EXCEPTION 'offset receipt %: one installment or fee item of another order of the credit''s customer '
            'than the credit''s own (15 §4.2 step 6c, TT-22)', receipt USING ERRCODE = 'check_violation';
    END IF;
END;
$$;
