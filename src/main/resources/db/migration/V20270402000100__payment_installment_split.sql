-- P8 (kltn-docs 15 §4.1 step 2a, BR-34, BR-38; TT-6, TT-9, TT-10, TT-20): an installment paid after delivery tied to a
-- delivery batch is split in two when that batch is delivered with exceptions - the ORIGINAL keeps the share of the
-- cartons received (its amount lowered to it) and is due from the delivery day; the REMAINDER ("phần còn lại") is a new
-- row of the same batch and milestone, not due until the make-up delivery (or the reduction) settles the batch. The two
-- always add up to the plan row's amount. And an installment tied to a batch whose failed delivery Sales decided to keep
-- for the customer is due from the decision day (due_basis HOLD_FOR_CUSTOMER), which no later delivery moves.
--
-- Only adds: three nullable columns, rewritten checks and the transition trigger. Rows written before keep NULL in each
-- (not split, due as before); nothing existing changes.

ALTER TABLE payment.installment
    ADD COLUMN parent_installment_id UUID,
    ADD COLUMN split_role            VARCHAR(16),
    ADD COLUMN due_basis             VARCHAR(24);

ALTER TABLE payment.installment
    ADD CONSTRAINT fk_installment_parent FOREIGN KEY (parent_installment_id) REFERENCES payment.installment (id);

-- One remainder per original.
CREATE UNIQUE INDEX uk_installment_remainder ON payment.installment (parent_installment_id)
    WHERE parent_installment_id IS NOT NULL;

ALTER TABLE payment.installment
    ADD CONSTRAINT ck_installment_split CHECK (
        (split_role IS NULL AND parent_installment_id IS NULL)
        OR (split_role = 'ORIGINAL' AND parent_installment_id IS NULL AND milestone = 'AFTER_DELIVERY'
            AND contract_installment_id IS NOT NULL AND delivery_batch_id IS NOT NULL)
        OR (split_role = 'REMAINDER' AND parent_installment_id IS NOT NULL AND milestone = 'AFTER_DELIVERY'
            AND contract_installment_id IS NULL AND delivery_batch_id IS NOT NULL AND seq BETWEEN 41 AND 60));

ALTER TABLE payment.installment
    ADD CONSTRAINT ck_installment_due_basis CHECK (
        due_basis IS NULL OR (due_basis = 'HOLD_FOR_CUSTOMER' AND milestone = 'AFTER_DELIVERY'));

-- A remainder is numbered 40 + its original's number (41..60): after the plan rows (1..20) and the fee items (21..40).
ALTER TABLE payment.installment DROP CONSTRAINT ck_installment_seq;
ALTER TABLE payment.installment
    ADD CONSTRAINT ck_installment_seq CHECK (
        (milestone IN ('CANCELLATION_FEE', 'FAILED_TRIP_FEE', 'ADDRESS_CHANGE_FEE') AND seq BETWEEN 21 AND 40)
        OR (milestone NOT IN ('CANCELLATION_FEE', 'FAILED_TRIP_FEE', 'ADDRESS_CHANGE_FEE')
            AND split_role IS DISTINCT FROM 'REMAINDER' AND seq BETWEEN 1 AND 20)
        OR (split_role = 'REMAINDER' AND seq BETWEEN 41 AND 60));

-- A remainder names no plan row (its original does), as a fee item names none.
ALTER TABLE payment.installment DROP CONSTRAINT ck_installment_fee_item;
ALTER TABLE payment.installment
    ADD CONSTRAINT ck_installment_fee_item CHECK (
        ((milestone IN ('CANCELLATION_FEE', 'FAILED_TRIP_FEE', 'ADDRESS_CHANGE_FEE')
          OR split_role IS NOT DISTINCT FROM 'REMAINDER') = (contract_installment_id IS NULL))
        AND (milestone NOT IN ('CANCELLATION_FEE', 'FAILED_TRIP_FEE', 'ADDRESS_CHANGE_FEE')
             OR (due_days IN (0, 3) AND reached_at IS NOT NULL AND delivery_batch_id IS NULL
                 AND reduced_amount = 0
                 AND (status <> 'CANCELLED' OR milestone IN ('ADDRESS_CHANGE_FEE', 'FAILED_TRIP_FEE')))));

-- The pair adds up to the plan row, at commit: the original lowered to its share and the remainder written in the same
-- transaction, or the share moved between them by a correction (TT-20).
CREATE OR REPLACE FUNCTION payment.assert_installment_split(original UUID) RETURNS VOID
    LANGUAGE plpgsql AS
$$
DECLARE
    o        RECORD;
    r        RECORD;
    planned  NUMERIC;
    children INTEGER;
BEGIN
    SELECT * INTO o FROM payment.installment WHERE id = original;
    IF NOT FOUND OR o.split_role IS DISTINCT FROM 'ORIGINAL' THEN
        RETURN;
    END IF;
    SELECT count(*) INTO children FROM payment.installment WHERE parent_installment_id = original;
    IF children <> 1 THEN
        RAISE EXCEPTION 'installment % of contract %: an installment split has exactly one remainder, not % (15 BR-38)',
            o.seq, o.contract_number, children USING ERRCODE = 'check_violation';
    END IF;
    SELECT * INTO r FROM payment.installment WHERE parent_installment_id = original;
    SELECT p.amount INTO planned FROM ordering.contract_payment_installment p WHERE p.id = o.contract_installment_id;
    IF r.contract_id <> o.contract_id OR r.order_id <> o.order_id OR r.customer_id <> o.customer_id
        OR r.delivery_batch_id IS DISTINCT FROM o.delivery_batch_id OR r.milestone <> o.milestone
        OR r.due_days IS DISTINCT FROM o.due_days OR r.currency <> o.currency OR r.seq <> o.seq + 40
        OR r.split_role <> 'REMAINDER' THEN
        RAISE EXCEPTION 'installment % of contract %: its remainder is of the same contract, order, batch, milestone and '
            'days to pay, numbered 40 after it (15 BR-38)', o.seq, o.contract_number USING ERRCODE = 'check_violation';
    END IF;
    IF o.amount + r.amount <> planned THEN
        RAISE EXCEPTION 'installment % of contract %: the original (%) and its remainder (%) add up to the plan row (%) '
            '(15 BR-38)', o.seq, o.contract_number, o.amount, r.amount, planned USING ERRCODE = 'check_violation';
    END IF;
END;
$$;

CREATE OR REPLACE FUNCTION payment.check_installment_split() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
BEGIN
    IF NEW.split_role = 'ORIGINAL' THEN
        PERFORM payment.assert_installment_split(NEW.id);
    ELSIF NEW.split_role = 'REMAINDER' THEN
        PERFORM payment.assert_installment_split(NEW.parent_installment_id);
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER tg_installment_split
    AFTER INSERT OR UPDATE OF amount, split_role ON payment.installment
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION payment.check_installment_split();

-- The transition rule, as V20261121000100 and later wrote it, and what P8 adds:
--   * the amount moves only between an original and its remainder (split, TT-20), and only that way;
--   * split_role / parent are written once: NULL -> ORIGINAL on the row split, never changed after;
--   * what a REDUCTION took off comes back when the reduction is reversed (TT-9): reduced_amount falls, and an
--     installment the reduction CANCELLED owes again (NOT_DUE or DUE, cancelled_at cleared);
--   * due_basis is written once.
CREATE OR REPLACE FUNCTION payment.check_installment_transition() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'installment % of contract %: installments are kept', OLD.seq, OLD.contract_number
            USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.contract_id IS DISTINCT FROM OLD.contract_id
        OR NEW.contract_installment_id IS DISTINCT FROM OLD.contract_installment_id
        OR NEW.order_id IS DISTINCT FROM OLD.order_id OR NEW.customer_id IS DISTINCT FROM OLD.customer_id
        OR NEW.contract_number IS DISTINCT FROM OLD.contract_number
        OR NEW.order_number IS DISTINCT FROM OLD.order_number OR NEW.seq IS DISTINCT FROM OLD.seq
        OR NEW.name IS DISTINCT FROM OLD.name OR NEW.milestone IS DISTINCT FROM OLD.milestone
        OR NEW.delivery_batch_id IS DISTINCT FROM OLD.delivery_batch_id
        OR NEW.delivery_batch_seq IS DISTINCT FROM OLD.delivery_batch_seq
        OR NEW.currency IS DISTINCT FROM OLD.currency OR NEW.due_days IS DISTINCT FROM OLD.due_days
        OR NEW.parent_installment_id IS DISTINCT FROM OLD.parent_installment_id THEN
        RAISE EXCEPTION 'installment % of contract %: what it is does not change (14 BR-14)', OLD.seq,
            OLD.contract_number USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.split_role IS DISTINCT FROM OLD.split_role
       AND NOT (OLD.split_role IS NULL AND NEW.split_role = 'ORIGINAL') THEN
        RAISE EXCEPTION 'installment % of contract %: an installment is split once, as the original (15 BR-38)',
            OLD.seq, OLD.contract_number USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.amount IS DISTINCT FROM OLD.amount AND NEW.split_role IS NULL THEN
        RAISE EXCEPTION 'installment % of contract %: its amount is the signed plan''s; only a split moves it '
            '(14 BR-14, 15 BR-38)', OLD.seq, OLD.contract_number USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.due_basis IS DISTINCT FROM OLD.due_basis AND OLD.due_basis IS NOT NULL THEN
        RAISE EXCEPTION 'installment % of contract %: due from Sales'' decision to keep the goods, it stays so (TT-6)',
            OLD.seq, OLD.contract_number USING ERRCODE = 'check_violation';
    END IF;
    -- WF-05 GH-3 (09 §4.3 step 5, E17): the milestone of an installment paid after delivery, not paid in full, follows
    -- a delivery corrected to a failure - taken back, or moved to the day of the delivery made again.
    IF OLD.reached_at IS NOT NULL AND (NEW.reached_at IS DISTINCT FROM OLD.reached_at
                                       OR NEW.due_date IS DISTINCT FROM OLD.due_date)
       AND NOT (OLD.milestone = 'AFTER_DELIVERY' AND OLD.status NOT IN ('PAID', 'CANCELLED')) THEN
        RAISE EXCEPTION 'installment % of contract %: its milestone came on %; that does not change', OLD.seq,
            OLD.contract_number, OLD.reached_at USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.reduced_amount < OLD.reduced_amount THEN
        -- P8 (TT-9): only a reduction reversed gives back what it took off; the reduction rows say so at commit
        -- (payment.assert_installment_reduced counts the rows not reverted).
        IF NOT EXISTS (SELECT 1 FROM payment.installment_reduction r
                        WHERE r.installment_id = OLD.id AND r.reduction_id IS NOT NULL AND r.reverted_at IS NOT NULL) THEN
            RAISE EXCEPTION 'installment % of contract %: what a closure took off is not given back (15 §4.6 step 19)',
                OLD.seq, OLD.contract_number USING ERRCODE = 'check_violation';
        END IF;
    END IF;
    IF OLD.status = 'CANCELLED' THEN
        -- P8 (TT-9): an installment a reduction cancelled owes again when the reduction is reversed.
        IF NOT (NEW.reduced_amount < OLD.reduced_amount AND NEW.status IN ('NOT_DUE', 'DUE')
                AND NEW.cancelled_at IS NULL) THEN
            RAISE EXCEPTION 'installment % of contract %: a CANCELLED installment does not change', OLD.seq,
                OLD.contract_number USING ERRCODE = 'check_violation';
        END IF;
        RETURN NEW;
    END IF;
    IF NEW.status <> OLD.status AND NOT (
           (OLD.status = 'NOT_DUE' AND NEW.status IN ('DUE', 'PARTIALLY_PAID', 'PAID', 'CANCELLED'))
        OR (OLD.status = 'DUE' AND NEW.status IN ('PARTIALLY_PAID', 'PAID', 'CANCELLED'))
        -- Back to NOT_DUE when its delivery was corrected to a failure (WF-05 GH-3): the milestone is taken back.
        OR (OLD.status = 'DUE' AND NEW.status = 'NOT_DUE' AND OLD.milestone = 'AFTER_DELIVERY'
            AND NEW.reached_at IS NULL)
        -- Back to DUE / NOT_DUE only by a receipt voided (15 §4.4 step 12).
        OR (OLD.status = 'PARTIALLY_PAID' AND NEW.status IN ('PAID', 'CANCELLED', 'DUE', 'NOT_DUE'))
        OR (OLD.status = 'PAID' AND NEW.status IN ('PARTIALLY_PAID', 'DUE', 'NOT_DUE'))
        -- Round 4 R4-2: a redelivery fee item paid in full is cancelled too (the case owes the money back).
        OR (OLD.milestone = 'FAILED_TRIP_FEE' AND OLD.status = 'PAID' AND NEW.status = 'CANCELLED')) THEN
        RAISE EXCEPTION 'installment % of contract %: % -> % is not a transition (15 §5.1)', OLD.seq,
            OLD.contract_number, OLD.status, NEW.status USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;
