-- GT-44 (owner decision 14/12/2026; kltn-docs 15 §4.10, BR-35; 17 §4.15, §5.7): Sales withdrawing a redelivery decision
-- before its release cancels the FAILED_TRIP_FEE item the decision charged (P7a charges it at the decision). Unpaid, it
-- simply stops being owed. Paid in part or in full, what was paid is owed back to the customer as a payable of its own
-- (source FEE_CANCELLED), so the customer takes it as a refund or keeps it as a credit like every other payable
-- (15 §4.5 steps 15-16b, TT-1, TT-11) - not the D58 "redelivery_fee_refund_owed" on the case, which stays for the D58
-- cases only. The fee never reaches an e-invoice afterwards (tg_einvoice_redelivery_fee_once already refuses a fee
-- line of a CANCELLED item).
--
-- Only adds: a column, a source kind, the insert rule of the new kind. Existing payables are untouched.

ALTER TABLE payment.customer_payable ADD COLUMN fee_installment_id UUID;

ALTER TABLE payment.customer_payable
    ADD CONSTRAINT fk_customer_payable_fee_installment FOREIGN KEY (fee_installment_id)
        REFERENCES payment.installment (id) ON DELETE RESTRICT;

ALTER TABLE payment.customer_payable DROP CONSTRAINT ck_customer_payable_source;
ALTER TABLE payment.customer_payable
    ADD CONSTRAINT ck_customer_payable_source CHECK (
        (source_kind = 'SETTLEMENT' AND settlement_id IS NOT NULL AND reduction_id IS NULL AND failure_case_id IS NULL
            AND fee_installment_id IS NULL)
        OR (source_kind = 'FAILURE_TERMINATION' AND settlement_id IS NOT NULL AND reduction_id IS NULL
            AND failure_case_id IS NOT NULL AND fee_installment_id IS NULL)
        OR (source_kind = 'REDUCTION' AND reduction_id IS NOT NULL AND settlement_id IS NULL
            AND failure_case_id IS NULL AND fee_installment_id IS NULL)
        -- GT-44: what was paid on a redelivery fee item cancelled with its decision's withdrawal.
        OR (source_kind = 'FEE_CANCELLED' AND fee_installment_id IS NOT NULL AND failure_case_id IS NOT NULL
            AND settlement_id IS NULL AND reduction_id IS NULL));

CREATE UNIQUE INDEX uk_customer_payable_fee_installment ON payment.customer_payable (fee_installment_id)
    WHERE fee_installment_id IS NOT NULL;

COMMENT ON COLUMN payment.customer_payable.fee_installment_id IS
    'GT-44: the FAILED_TRIP_FEE item cancelled when Sales withdrew the decision that charged it; the payable is what was '
    'paid on it (source_kind FEE_CANCELLED).';

-- As V20270402000300, plus GT-44: a FEE_CANCELLED payable is what was paid on a cancelled redelivery fee item of its
-- order, named by a decision of its failure case that Sales withdrew.
CREATE OR REPLACE FUNCTION payment.check_customer_payable() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
DECLARE
    o RECORD;
    s RECORD;
    f RECORD;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'customer payable %: kept (15 §4.5)', OLD.id USING ERRCODE = 'check_violation';
    END IF;
    IF TG_OP = 'INSERT' THEN
        SELECT co.customer_id, co.order_number, co.currency INTO o FROM ordering.customer_order co
         WHERE co.id = NEW.order_id;
        IF NEW.customer_id IS DISTINCT FROM o.customer_id OR NEW.order_number IS DISTINCT FROM o.order_number
            OR NEW.currency IS DISTINCT FROM o.currency OR NEW.choice IS NOT NULL OR NEW.cancelled_at IS NOT NULL THEN
            RAISE EXCEPTION 'customer payable of order %: written for the order, its customer, in its currency, with '
                'no choice yet', o.order_number USING ERRCODE = 'check_violation';
        END IF;
        IF NEW.settlement_id IS NOT NULL THEN
            SELECT st.order_id, st.refundable_amount INTO s FROM payment.order_settlement st WHERE st.id = NEW.settlement_id;
            IF s.order_id IS DISTINCT FROM NEW.order_id OR s.refundable_amount IS DISTINCT FROM NEW.amount THEN
                RAISE EXCEPTION 'customer payable of order %: a settlement''s payable is what it made refundable',
                    o.order_number USING ERRCODE = 'check_violation';
            END IF;
        END IF;
        IF NEW.reduction_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM ordering.order_reduction r
                                                         WHERE r.id = NEW.reduction_id AND r.order_id = NEW.order_id
                                                           AND r.reverted_at IS NULL) THEN
            RAISE EXCEPTION 'customer payable of order %: a reduction''s payable is of a reduction of the order in force',
                o.order_number USING ERRCODE = 'check_violation';
        END IF;
        IF NEW.fee_installment_id IS NOT NULL THEN
            SELECT i.order_id, i.milestone, i.status, i.paid_amount INTO f FROM payment.installment i
             WHERE i.id = NEW.fee_installment_id;
            IF f.order_id IS DISTINCT FROM NEW.order_id OR f.milestone IS DISTINCT FROM 'FAILED_TRIP_FEE'
                OR f.status IS DISTINCT FROM 'CANCELLED' OR f.paid_amount IS DISTINCT FROM NEW.amount
                OR NOT EXISTS (SELECT 1 FROM ordering.delivery_failure_decision d
                                 JOIN ordering.delivery_failure_case c ON c.id = d.case_id
                                WHERE d.fee_installment_id = NEW.fee_installment_id AND c.id = NEW.failure_case_id
                                  AND c.order_id = NEW.order_id AND d.withdrawn_at IS NOT NULL
                                  AND d.withdrawn_by IS NOT NULL) THEN
                RAISE EXCEPTION 'customer payable of order %: a cancelled fee''s payable is what was paid on a '
                    'redelivery fee item of the order, cancelled with the withdrawal of the decision that charged it '
                    '(GT-44)', o.order_number USING ERRCODE = 'check_violation';
            END IF;
        END IF;
        RETURN NEW;
    END IF;
    IF NEW.order_id IS DISTINCT FROM OLD.order_id OR NEW.customer_id IS DISTINCT FROM OLD.customer_id
        OR NEW.order_number IS DISTINCT FROM OLD.order_number OR NEW.currency IS DISTINCT FROM OLD.currency
        OR NEW.settlement_id IS DISTINCT FROM OLD.settlement_id OR NEW.reduction_id IS DISTINCT FROM OLD.reduction_id
        OR NEW.fee_installment_id IS DISTINCT FROM OLD.fee_installment_id
        OR NEW.amount IS DISTINCT FROM OLD.amount
        OR (NEW.source_kind IS DISTINCT FROM OLD.source_kind
            AND NOT (OLD.source_kind = 'SETTLEMENT' AND NEW.source_kind = 'FAILURE_TERMINATION'))
        OR (NEW.failure_case_id IS DISTINCT FROM OLD.failure_case_id AND OLD.failure_case_id IS NOT NULL) THEN
        RAISE EXCEPTION 'customer payable %: what it is owed for does not change', OLD.id
            USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.choice IS DISTINCT FROM OLD.choice
       AND NOT ((OLD.choice IS NULL AND NEW.choice IN ('REFUND', 'CREDIT'))
                OR (OLD.choice = 'REFUND' AND NEW.choice = 'CREDIT')) THEN
        RAISE EXCEPTION 'customer payable %: % -> % is not a choice (15 §4.5 step 15a)', OLD.id, OLD.choice, NEW.choice
            USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.choice = 'CREDIT' AND (NEW.credit_id IS DISTINCT FROM OLD.credit_id
                                  OR NEW.chosen_at IS DISTINCT FROM OLD.chosen_at) THEN
        RAISE EXCEPTION 'customer payable %: kept as a credit, it stays so', OLD.id USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.cancelled_at IS NOT NULL AND (NEW.cancelled_at IS DISTINCT FROM OLD.cancelled_at
                                         OR NEW.choice IS DISTINCT FROM OLD.choice) THEN
        RAISE EXCEPTION 'customer payable %: cancelled with its reduction, it stays so', OLD.id
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;
