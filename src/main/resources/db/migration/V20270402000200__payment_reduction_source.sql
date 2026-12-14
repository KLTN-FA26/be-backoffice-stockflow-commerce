-- P8 (kltn-docs 15 §4.6 step 19b, BR-37; TT-2, TT-9): a reduction ("bớt", ordering.order_reduction, P7b) lowers what
-- the installments still owe - the remainder of the batch first, then the unpaid ones from the last - in the order's
-- transaction. Each lowering is an installment_reduction row naming the reduction instead of a settlement; reversing the
-- reduction marks its rows reverted (kept, never deleted) and gives the amounts back.
--
-- Only adds: settlement_id becomes nullable for those rows; every existing row names its settlement and stays as it is.

ALTER TABLE payment.installment_reduction
    ALTER COLUMN settlement_id DROP NOT NULL,
    ADD COLUMN reduction_id UUID,
    ADD COLUMN reverted_at  TIMESTAMPTZ;

-- ADR-0007: a real foreign key across schemas.
ALTER TABLE payment.installment_reduction
    ADD CONSTRAINT fk_installment_reduction_reduction FOREIGN KEY (reduction_id)
        REFERENCES ordering.order_reduction (id) ON DELETE RESTRICT;

ALTER TABLE payment.installment_reduction
    ADD CONSTRAINT ck_installment_reduction_source CHECK (
        (settlement_id IS NULL) <> (reduction_id IS NULL)
        AND (reverted_at IS NULL OR reduction_id IS NOT NULL));

CREATE UNIQUE INDEX uk_installment_reduction_reduction ON payment.installment_reduction (reduction_id, installment_id)
    WHERE reduction_id IS NOT NULL;
CREATE INDEX ix_installment_reduction_reduction ON payment.installment_reduction (reduction_id)
    WHERE reduction_id IS NOT NULL;

-- What is taken off an installment is what its rows in force take off.
CREATE OR REPLACE FUNCTION payment.assert_installment_reduced(installment UUID) RETURNS VOID
    LANGUAGE plpgsql AS
$$
DECLARE
    taken  NUMERIC;
    held   NUMERIC;
    seq    SMALLINT;
    number VARCHAR;
BEGIN
    SELECT i.reduced_amount, i.seq, i.contract_number INTO held, seq, number FROM payment.installment i
     WHERE i.id = installment;
    IF NOT FOUND THEN
        RETURN;
    END IF;
    SELECT COALESCE(SUM(r.amount), 0) INTO taken FROM payment.installment_reduction r
     WHERE r.installment_id = installment AND r.reverted_at IS NULL;
    IF taken <> held THEN
        RAISE EXCEPTION 'installment % of contract %: % taken off on record, its reductions take % (15 §4.6 step 19)',
            seq, number, held, taken USING ERRCODE = 'check_violation';
    END IF;
END;
$$;

-- A settlement's row as before; a reduction's row takes off its own order's installments, never a fee item, while the
-- reduction is in force; the one change a row takes is its reduction's reversal, once.
CREATE OR REPLACE FUNCTION payment.check_installment_reduction() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
DECLARE
    settlement  RECORD;
    reduction   RECORD;
    installment RECORD;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'installment reduction %: kept as written', OLD.id USING ERRCODE = 'check_violation';
    END IF;
    IF TG_OP = 'UPDATE' THEN
        IF OLD.reduction_id IS NULL OR OLD.reverted_at IS NOT NULL OR NEW.reverted_at IS NULL
            OR NEW.id IS DISTINCT FROM OLD.id OR NEW.settlement_id IS DISTINCT FROM OLD.settlement_id
            OR NEW.reduction_id IS DISTINCT FROM OLD.reduction_id
            OR NEW.installment_id IS DISTINCT FROM OLD.installment_id OR NEW.amount IS DISTINCT FROM OLD.amount
            OR NEW.created_at IS DISTINCT FROM OLD.created_at THEN
            RAISE EXCEPTION 'installment reduction %: kept as written; a reduction''s row is only reverted, once (TT-9)',
                OLD.id USING ERRCODE = 'check_violation';
        END IF;
        SELECT r.reverted_at INTO reduction FROM ordering.order_reduction r WHERE r.id = OLD.reduction_id;
        IF reduction.reverted_at IS NULL THEN
            RAISE EXCEPTION 'installment reduction %: its reduction is in force; only a reversed reduction gives back '
                'what it took off (TT-9)', OLD.id USING ERRCODE = 'check_violation';
        END IF;
        RETURN NEW;
    END IF;
    SELECT i.order_id, i.milestone, i.seq INTO installment FROM payment.installment i WHERE i.id = NEW.installment_id;
    IF NEW.reduction_id IS NOT NULL THEN
        SELECT r.order_id, r.reverted_at INTO reduction FROM ordering.order_reduction r WHERE r.id = NEW.reduction_id;
        IF NEW.reverted_at IS NOT NULL OR reduction.reverted_at IS NOT NULL
            OR installment.order_id <> reduction.order_id
            OR installment.milestone IN ('CANCELLATION_FEE', 'FAILED_TRIP_FEE', 'ADDRESS_CHANGE_FEE') THEN
            RAISE EXCEPTION 'installment reduction %: a reduction in force takes off its own order''s installments, never '
                'a fee item (15 BR-37)', NEW.id USING ERRCODE = 'check_violation';
        END IF;
        RETURN NEW;
    END IF;
    SELECT s.kind, s.order_id, s.order_number INTO settlement FROM payment.order_settlement s
     WHERE s.id = NEW.settlement_id;
    -- A closure of the rest, goods returned and refunded (4D-3), or a shipment brought back or lost (WF-05 Q-2) takes
    -- off its own order's installments.
    IF settlement.kind NOT IN ('REMAINDER_CLOSED', 'GOODS_RETURNED', 'SHIPMENT_RETURNED')
        OR installment.order_id <> settlement.order_id
        OR installment.milestone IN ('CANCELLATION_FEE', 'FAILED_TRIP_FEE', 'ADDRESS_CHANGE_FEE') THEN
        RAISE EXCEPTION 'order %: a closure takes off its own order''s installments, never a fee item (15 §4.6 step 19)',
            settlement.order_number USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION payment.check_installment_reduction_totals() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
BEGIN
    PERFORM payment.assert_installment_reduced(NEW.installment_id);
    IF NEW.settlement_id IS NOT NULL THEN
        PERFORM payment.assert_order_settlement(NEW.settlement_id);
    END IF;
    RETURN NULL;
END;
$$;

DROP TRIGGER tg_installment_reduction_totals ON payment.installment_reduction;
CREATE CONSTRAINT TRIGGER tg_installment_reduction_totals
    AFTER INSERT OR UPDATE OF reverted_at ON payment.installment_reduction
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION payment.check_installment_reduction_totals();
