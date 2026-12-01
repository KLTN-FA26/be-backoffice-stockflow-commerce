-- =============================================================================
-- WF-05 redelivery spec, PR 1 (R1, R2c, R3, R4; r2 of 2026-12-01) and its reviews: goods of a shipment that came back
-- for a reason Sales decide - any reason but LOST and DAMAGED, or none - wait for Sales (17 §4.15, §5.7, BR-38; D58).
--
-- The representation (spec §1, option C): at such a receipt the shipment's units leave it (units_closed_at) but are NOT
-- closed on their lines - closed_goods_value stays NULL, nothing is settled - so they are owed again on the order until
-- Sales terminate (a closure of the rest closes them with its fee) or deliver them again on a new shipment. NULL value
-- with units_closed_at set meant only "backfilled by V20261217000400"; it now means "owed again" for both, and two
-- columns tell the rows this change writes from the old ones (D58 (9): rows settled or backfilled before keep their
-- rules exactly - their batch delivery facts, their AFTER_DELIVERY dates, their reason edits):
--
--   1. ordering.order_shipment.path_fixed_at (set with units_closed_at by everything written from now on - a receipt
--      on either path, a lost closure, a termination; NULL on every existing row) and owed_again_ended_at (when units
--      owed again stopped being owed: a termination closed them, a redelivery carried them). Comments on
--      units_closed_at / closed_goods_value with their meaning.
--   2. check_order_shipment_units_closed: units leave a shipment unsettled only on a RETURNED shipment whose reason is
--      not LOST / DAMAGED, with path_fixed_at (OrderShipment.releaseUnitsForDecision says it first); path_fixed_at and
--      owed_again_ended_at are written once. A trigger rule on the transition, not a CHECK ... NOT VALID: such a check
--      is evaluated on every later UPDATE of a backfilled row, and the order's save rewrites rows that did not change.
--   3. G2 - tg_order_shipment_reason_locked: once its path is fixed (path_fixed_at), a shipment's reason and note stay;
--      and a shipment reported back, its goods still on their way, cannot be corrected across LOST / DAMAGED (review
--      m6). Backfilled rows (path_fixed_at NULL, units gone) keep the edits they had.
--   4. check_order_closed_without_refund: no RETURNED / PARTIALLY_FULFILLED -> CLOSED while the order still owes a unit
--      (Order.deliveriesOver says it first) - units_closed_at alone no longer means settled.
--   5. R4 - ordering.sales_contract.failed_delivery_reply_days: the days the failed-delivery clause prints, written when
--      a contract is drawn up - or, for a draft without them (drawn up before, or reopened from a contract sent before),
--      when it is sent (review lifecycle m5: the application reads the configured days; SQL cannot) - and never changed
--      after. Contracts already sent keep their stored PDF and NULL (A6).
--   6. ordering.delivery_failure_case: opened at the carrier's report (17 §4.15 step 62) - receipt_id / receipt_number
--      NULL until the receipt, which fills them once with goods_back_at, the day the customer's answer period counts
--      from (step 66; existing rows, and a case inserted with its receipt but without it: their opened_at, when their
--      receipt was confirmed); decided_cause (r2: the cause Sales found, never on an OPEN case, written once) and
--      termination_basis (AGREED / NOTICE, review item 9). Required on a
--      Sales decision is the application's rule (DeliveryFailureCase.cancel): the database cannot tell Sales'
--      cancellation from the system's carrier-path closure.
--   7. Open decision A1 (DeliveryFailureService.waivesShippingFeeOnTermination): a closure of the rest may waive a share
--      of the shipping fee when it is the termination of returns owed again on this path - a case of the order decided
--      by Sales in the same moment (closed_at = the settlement's settled_at, review money m8). It stays neutral on A1
--      itself: which causes waive is the application's call; the bound (never above the fee) stays.
--      payment.order_settlement.returned_goods_amount keeps the goods such a closure waived the share of, for every
--      later share (review money m1).
--   8. ordering.order_hold.suspended_at (review lifecycle M2): a hold the failed delivery took over, or one raised while
--      the order waited, stays open but suspended; uk_order_active_hold counts only the hold not suspended.
--
-- Old rows: every SHIPMENT_RETURNED settlement and RECORDED_ON_RETURN case is untouched; no existing shipment row is
-- updated; delivery_failure_case rows get goods_back_at = opened_at (both are their receipt's moment) and nothing else.
-- Constraints that are new for a row as it stands: none on order_shipment rows (2 and 3 look at path_fixed_at, NULL on
-- them); on an existing OPEN legacy case, a decision now records its cause (application), as any decision does.
-- =============================================================================

-- 1. ---------------------------------------------------------------------------------------------------------------
ALTER TABLE ordering.order_shipment ADD COLUMN path_fixed_at TIMESTAMPTZ;
ALTER TABLE ordering.order_shipment ADD COLUMN owed_again_ended_at TIMESTAMPTZ;
ALTER TABLE ordering.order_shipment ADD CONSTRAINT ck_order_shipment_decision_facts CHECK (
    (path_fixed_at IS NULL OR path_fixed_at = units_closed_at)
    AND (owed_again_ended_at IS NULL OR (path_fixed_at IS NOT NULL AND closed_goods_value IS NULL
                                         AND owed_again_ended_at >= units_closed_at)));
COMMENT ON COLUMN ordering.order_shipment.path_fixed_at IS
    'Redelivery spec G2, D58 (9): when the shipment''s path was fixed - its units left it at a return receipt (either '
    'path), a lost closure or a termination; equal to units_closed_at. NULL on rows written before V20270202000100, '
    'which keep the rules they had (reason edits, batch delivery facts, no A1).';
COMMENT ON COLUMN ordering.order_shipment.owed_again_ended_at IS
    'Redelivery spec R1: when units owed again for Sales'' decision stopped being owed - a termination closed them with '
    'the rest, or a redelivery carried them. NULL while they wait, and on every other row. Set once.';
COMMENT ON COLUMN ordering.order_shipment.units_closed_at IS
    'WF-05 Q-7 / Q-12, redelivery spec R1: when the shipment''s units left it without being delivered - its return '
    'receipt confirmed, closed as lost, or terminated on their way back. Null while they are still the shipment''s. '
    'Set once; the shipment never carries them again. Whether they were also closed on their lines is '
    'closed_goods_value.';
COMMENT ON COLUMN ordering.order_shipment.closed_goods_value IS
    'WF-05 Q-2: what the units that left at units_closed_at were worth with VAT when they were closed on their lines and '
    'settled (a LOST / DAMAGED receipt, a lost shipment closed). NULL with units_closed_at set: the units are OWED AGAIN '
    'on the order - a row backfilled by V20261217000400, or (path_fixed_at set) a return waiting for Sales, until '
    'owed_again_ended_at. NULL while the units are the shipment''s.';

-- 2. ---------------------------------------------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION ordering.check_order_shipment_units_closed() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
BEGIN
    -- The waiver is written once, after payment answered: the closure is flushed before payment is asked (its
    -- triggers read the shipments), so it may go from 0 to its amount once, never change after.
    IF OLD.units_closed_at IS NOT NULL AND (NEW.units_closed_at IS DISTINCT FROM OLD.units_closed_at
            OR NEW.closed_goods_value IS DISTINCT FROM OLD.closed_goods_value
            OR (NEW.shipping_fee_waived IS DISTINCT FROM OLD.shipping_fee_waived AND OLD.shipping_fee_waived <> 0))
            THEN
        RAISE EXCEPTION 'shipment % of order %: its units were closed at % and stay closed', OLD.id, OLD.order_id,
            OLD.units_closed_at USING ERRCODE = 'check_violation';
    END IF;
    -- Redelivery spec G2: the path is fixed once, with the units leaving; the wait of units owed again ends once.
    IF (OLD.path_fixed_at IS NOT NULL AND NEW.path_fixed_at IS DISTINCT FROM OLD.path_fixed_at)
        OR (OLD.path_fixed_at IS NULL AND NEW.path_fixed_at IS NOT NULL AND OLD.units_closed_at IS NOT NULL)
        OR (OLD.owed_again_ended_at IS NOT NULL AND NEW.owed_again_ended_at IS DISTINCT FROM OLD.owed_again_ended_at)
            THEN
        RAISE EXCEPTION 'shipment % of order %: when its path was fixed and when its units stopped being owed are '
            'written once', OLD.id, OLD.order_id USING ERRCODE = 'check_violation';
    END IF;
    -- Redelivery spec R1 (G3): units leave a shipment unsettled - owed again for Sales' decision - only from a shipment
    -- brought back for a reason Sales decide. LOST and DAMAGED are the carrier's: their receipt settles them.
    IF OLD.units_closed_at IS NULL AND NEW.units_closed_at IS NOT NULL AND NEW.closed_goods_value IS NULL
            AND NOT (NEW.status = 'RETURNED' AND NEW.path_fixed_at IS NOT NULL
                     AND (NEW.failure_reason IS NULL OR NEW.failure_reason NOT IN ('LOST', 'DAMAGED'))) THEN
        RAISE EXCEPTION 'shipment % of order %: only a shipment brought back for a reason Sales decide has its units '
            'owed again unsettled; a % % shipment is settled when its units leave it', NEW.id, NEW.order_id,
            NEW.status, COALESCE(NEW.failure_reason, '') USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.shipping_fee_waived > 0 AND NEW.units_closed_at IS NULL THEN
        RAISE EXCEPTION 'shipment % of order %: only closed units waive the shipping fee', OLD.id, OLD.order_id
            USING ERRCODE = 'check_violation';
    END IF;
    -- Q-19: the order's closures together never waive more than its shipping fee with VAT.
    IF NEW.shipping_fee_waived > 0 AND NEW.shipping_fee_waived
            + (SELECT COALESCE(SUM(s.shipping_fee_waived), 0) FROM ordering.order_shipment s
                WHERE s.order_id = NEW.order_id AND s.id <> NEW.id)
            + (SELECT COALESCE(SUM(c.shipping_fee_waived), 0) FROM ordering.order_remainder_closure c
                WHERE c.order_id = NEW.order_id)
            > (SELECT COALESCE(SUM(f.amount + f.tax_amount), 0) FROM ordering.order_fee_line f
                WHERE f.order_id = NEW.order_id AND f.kind = 'SHIPPING_FEE') THEN
        RAISE EXCEPTION 'order %: its shipments would waive more than its shipping fee', NEW.order_id
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;

DROP TRIGGER tg_order_shipment_units_closed ON ordering.order_shipment;
CREATE TRIGGER tg_order_shipment_units_closed
    BEFORE UPDATE OF units_closed_at, closed_goods_value, shipping_fee_waived, path_fixed_at, owed_again_ended_at
    ON ordering.order_shipment
    FOR EACH ROW EXECUTE FUNCTION ordering.check_order_shipment_units_closed();

-- 3. ---------------------------------------------------------------------------------------------------------------
CREATE FUNCTION ordering.check_order_shipment_reason_locked() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
BEGIN
    IF OLD.path_fixed_at IS NOT NULL AND (NEW.failure_reason IS DISTINCT FROM OLD.failure_reason
            OR NEW.failure_note IS DISTINCT FROM OLD.failure_note) THEN
        RAISE EXCEPTION 'shipment % of order %: its path was fixed at %; its failure reason stays', OLD.id,
            OLD.order_id, OLD.path_fixed_at USING ERRCODE = 'check_violation';
    END IF;
    -- Review m6: reported back, its goods on their way, the path is chosen by the reason - a correction stays on the
    -- same side of LOST / DAMAGED.
    IF OLD.status = 'RETURNED' AND OLD.units_closed_at IS NULL
        AND (COALESCE(OLD.failure_reason, '') IN ('LOST', 'DAMAGED'))
            <> (COALESCE(NEW.failure_reason, '') IN ('LOST', 'DAMAGED')) THEN
        RAISE EXCEPTION 'shipment % of order % came back: its reason is corrected only on the same side of LOST / '
            'DAMAGED', OLD.id, OLD.order_id USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_order_shipment_reason_locked
    BEFORE UPDATE OF failure_reason, failure_note ON ordering.order_shipment
    FOR EACH ROW EXECUTE FUNCTION ordering.check_order_shipment_reason_locked();

-- 4. ---------------------------------------------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION ordering.check_order_closed_without_refund() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
BEGIN
    IF NEW.status = 'CLOSED' AND OLD.status IN ('RETURNED', 'PARTIALLY_FULFILLED') THEN
        IF NOT EXISTS (SELECT 1 FROM ordering.order_shipment s
                        WHERE s.order_id = NEW.id AND s.units_closed_at IS NOT NULL)
            OR EXISTS (SELECT 1 FROM ordering.order_shipment s
                        WHERE s.order_id = NEW.id AND s.status <> 'DELIVERED' AND s.units_closed_at IS NULL) THEN
            RAISE EXCEPTION 'order % is closed from % only once the carrier''s returns and losses ended it, nothing '
                'still on its way', NEW.order_number, OLD.status
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_order_closed_without_refund';
        END IF;
        -- Redelivery spec G4: units owed again (a return waiting for Sales) are units the order still owes - in no
        -- shipment holding its units and not closed on their lines.
        IF (SELECT COALESCE(SUM(l.quantity - l.cancelled_quantity), 0) FROM ordering.order_line l
             WHERE l.order_id = NEW.id)
           > (SELECT COALESCE(SUM(sl.quantity), 0) FROM ordering.order_shipment_line sl
                JOIN ordering.order_shipment s ON s.id = sl.shipment_id
               WHERE s.order_id = NEW.id AND s.units_closed_at IS NULL) THEN
            RAISE EXCEPTION 'order % still owes units (goods that came back wait for Sales); it is not closed',
                NEW.order_number USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_order_closed_without_refund';
        END IF;
        IF OLD.status = 'RETURNED' AND EXISTS (SELECT 1 FROM ordering.order_shipment s
                                                WHERE s.order_id = NEW.id AND s.status = 'DELIVERED') THEN
            RAISE EXCEPTION 'order % is RETURNED by a customer''s return; its claims decide where it goes',
                NEW.order_number USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_order_closed_without_refund';
        END IF;
        IF EXISTS (SELECT 1 FROM payment.order_settlement ps
                    WHERE ps.order_id = NEW.id AND ps.refundable_amount > 0) THEN
            RAISE EXCEPTION 'order %: a settlement made money refundable; it closes from the refund branch',
                NEW.order_number USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_order_closed_without_refund';
        END IF;
    END IF;
    RETURN NEW;
END
$$;


-- 5. ---------------------------------------------------------------------------------------------------------------
ALTER TABLE ordering.sales_contract ADD COLUMN failed_delivery_reply_days INTEGER;
ALTER TABLE ordering.sales_contract ADD CONSTRAINT ck_sales_contract_failed_delivery_reply_days CHECK (
    failed_delivery_reply_days IS NULL OR failed_delivery_reply_days BETWEEN 1 AND 60);
COMMENT ON COLUMN ordering.sales_contract.failed_delivery_reply_days IS
    'WF-05 redelivery spec R4: the days the customer (party B) has to answer after a failed delivery it caused, as printed on this '
    'contract''s delivery clause; written when it is drawn up, or when a draft without them is sent, never changed. '
    'NULL: the contract was sent before the clause existed (reminded by '
    'stockflow.order.contract.failed-delivery-reply-days; no redelivery fee, A6).';

CREATE FUNCTION ordering.check_sales_contract_failed_delivery_reply_days() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
BEGIN
    -- Written once: on a draft, from none (review lifecycle m5 - a draft without the clause is given it when sent).
    IF NEW.failed_delivery_reply_days IS DISTINCT FROM OLD.failed_delivery_reply_days
        AND NOT (OLD.failed_delivery_reply_days IS NULL AND OLD.status = 'DRAFT') THEN
        RAISE EXCEPTION 'sales contract %: the days of its failed-delivery clause are written once, on a draft',
            OLD.contract_number USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_sales_contract_failed_delivery_reply_days
    BEFORE UPDATE OF failed_delivery_reply_days ON ordering.sales_contract
    FOR EACH ROW EXECUTE FUNCTION ordering.check_sales_contract_failed_delivery_reply_days();

-- 6. ---------------------------------------------------------------------------------------------------------------
ALTER TABLE ordering.delivery_failure_case ALTER COLUMN receipt_id DROP NOT NULL;
ALTER TABLE ordering.delivery_failure_case ALTER COLUMN receipt_number DROP NOT NULL;
ALTER TABLE ordering.delivery_failure_case ADD COLUMN goods_back_at TIMESTAMPTZ;
ALTER TABLE ordering.delivery_failure_case ADD COLUMN decided_cause VARCHAR(24);
ALTER TABLE ordering.delivery_failure_case ADD COLUMN termination_basis VARCHAR(16);
-- Every existing case was opened when its receipt was confirmed. A closed case (REDELIVERED, CANCELLED) takes the
-- column too, and tg_delivery_failure_case refuses any change to one ("it is CANCELLED and does not change"), so the
-- trigger is off for this one backfill. Fixed 2026-12-01 after a cancelled case on the VPS failed this migration on
-- three deploys; it never applied there, so no database that ran it holds rows it would have refused.
ALTER TABLE ordering.delivery_failure_case DISABLE TRIGGER tg_delivery_failure_case;
UPDATE ordering.delivery_failure_case SET goods_back_at = opened_at;
ALTER TABLE ordering.delivery_failure_case ENABLE TRIGGER tg_delivery_failure_case;
ALTER TABLE ordering.delivery_failure_case ADD CONSTRAINT ck_delivery_failure_case_receipt CHECK (
    (receipt_id IS NULL) = (receipt_number IS NULL)
    AND (receipt_id IS NULL) = (goods_back_at IS NULL)
    AND (receipt_id IS NOT NULL OR status IN ('OPEN', 'CANCELLED')));
ALTER TABLE ordering.delivery_failure_case ADD CONSTRAINT ck_delivery_failure_case_decided_cause CHECK (
    decided_cause IS NULL OR (decided_cause IN ('CUSTOMER_ABSENT', 'REFUSED', 'WRONG_ADDRESS', 'LOST', 'DAMAGED',
                                                'OTHER') AND status <> 'OPEN'));
ALTER TABLE ordering.delivery_failure_case ADD CONSTRAINT ck_delivery_failure_case_termination_basis CHECK (
    termination_basis IS NULL OR (termination_basis IN ('AGREED', 'NOTICE') AND status = 'CANCELLED'));
COMMENT ON COLUMN ordering.delivery_failure_case.receipt_id IS
    'The return receipt the goods came back on. NULL while they are on their way back: since redelivery spec PR 1 a '
    'case opens at the carrier''s report for a reason Sales decide (17 §4.15 step 62); its receipt fills this once, with '
    'receipt_number and goods_back_at - also on a case Sales terminated meanwhile.';
COMMENT ON COLUMN ordering.delivery_failure_case.goods_back_at IS
    'When the warehouse confirmed the return receipt: the day the customer''s answer period counts from (17 §4.15 step '
    '66). NULL while the goods are on their way back.';
COMMENT ON COLUMN ordering.delivery_failure_case.decided_cause IS
    'Redelivery spec r2: the cause Sales found when they decided the case, as agreed with the customer (OTHER: not the '
    'customer''s, see the note). failure_reason stays the carrier''s or the warehouse''s word, which chose the path. NULL '
    'while OPEN, on the system''s closure (RECORDED_ON_RETURN) and on cases decided before it was recorded. Written once.';
COMMENT ON COLUMN ordering.delivery_failure_case.termination_basis IS
    'Review item 9: on what footing Sales terminated - AGREED (the customer agreed to cancel) or NOTICE (terminated by '
    'notice after the customer stayed silent past the contract''s days). NULL unless a Sales termination recorded it. '
    'Written once; it changes no fee limit (the owner decides the rule for NOTICE).';

CREATE OR REPLACE FUNCTION ordering.check_delivery_failure_case() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
DECLARE
    shipment RECORD;
    receipt  RECORD;
    attaching BOOLEAN;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'delivery failure case % of order %: cases are kept', OLD.id, OLD.order_id
            USING ERRCODE = 'check_violation';
    END IF;
    IF TG_OP = 'INSERT' THEN
        SELECT s.order_id, s.status, s.delivery_batch_id, s.failure_reason, s.units_closed_at INTO shipment
          FROM ordering.order_shipment s WHERE s.id = NEW.shipment_id;
        IF NOT FOUND OR shipment.order_id <> NEW.order_id OR shipment.status <> 'RETURNED' THEN
            RAISE EXCEPTION 'delivery failure case of order %: shipment % is not a returned shipment of that order',
                NEW.order_id, NEW.shipment_id USING ERRCODE = 'check_violation';
        END IF;
        -- A shipment written before failure reasons were recorded has none: its case says OTHER.
        IF shipment.delivery_batch_id IS DISTINCT FROM NEW.delivery_batch_id
            OR coalesce(shipment.failure_reason, 'OTHER') <> NEW.failure_reason THEN
            RAISE EXCEPTION 'delivery failure case of order %: it carries its shipment''s delivery batch and failure reason',
                NEW.order_id USING ERRCODE = 'check_violation';
        END IF;
        IF NEW.status <> 'OPEN' THEN
            RAISE EXCEPTION 'delivery failure case of order %: it is opened OPEN, for Sales to decide', NEW.order_id
                USING ERRCODE = 'check_violation';
        END IF;
        IF NEW.receipt_id IS NULL THEN
            -- 17 §4.15 step 62: opened at the carrier's report, for a reason Sales decide, the goods on their way.
            IF shipment.units_closed_at IS NOT NULL OR NEW.failure_reason IN ('LOST', 'DAMAGED') THEN
                RAISE EXCEPTION 'delivery failure case of order %: only goods of a reason Sales decide, still on their '
                    'way back, open a case before their receipt', NEW.order_id USING ERRCODE = 'check_violation';
            END IF;
            RETURN NEW;
        END IF;
        SELECT r.receipt_type, r.status, r.return_shipment_id, r.customer_order_id, r.warehouse_id, r.receipt_number
          INTO receipt FROM procurement.goods_receipts r WHERE r.id = NEW.receipt_id;
        IF NOT FOUND OR receipt.receipt_type <> 'RETURN' OR receipt.status <> 'CLOSED'
            OR receipt.return_shipment_id IS DISTINCT FROM NEW.shipment_id
            OR receipt.customer_order_id IS DISTINCT FROM NEW.order_id
            OR receipt.warehouse_id IS DISTINCT FROM NEW.warehouse_id
            OR receipt.receipt_number IS DISTINCT FROM NEW.receipt_number THEN
            RAISE EXCEPTION 'delivery failure case of order %: receipt % is not the closed return receipt of shipment %',
                NEW.order_id, NEW.receipt_number, NEW.shipment_id USING ERRCODE = 'check_violation';
        END IF;
        -- A case opened at its receipt (every writer before this change): the answer period counts from its opening.
        NEW.goods_back_at := coalesce(NEW.goods_back_at, NEW.opened_at);
        RETURN NEW;
    END IF;
    -- The receipt of a case opened at the report: written once - also on a case Sales terminated meanwhile - with the
    -- warehouse the goods came back to.
    attaching := OLD.receipt_id IS NULL AND NEW.receipt_id IS NOT NULL;
    IF OLD.receipt_id IS NOT NULL AND (NEW.receipt_id IS DISTINCT FROM OLD.receipt_id
            OR NEW.receipt_number IS DISTINCT FROM OLD.receipt_number
            OR NEW.goods_back_at IS DISTINCT FROM OLD.goods_back_at) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: its return receipt does not change', OLD.id, OLD.order_id
            USING ERRCODE = 'check_violation';
    END IF;
    IF attaching THEN
        SELECT r.receipt_type, r.status, r.return_shipment_id, r.customer_order_id, r.warehouse_id, r.receipt_number
          INTO receipt FROM procurement.goods_receipts r WHERE r.id = NEW.receipt_id;
        IF NOT FOUND OR receipt.receipt_type <> 'RETURN' OR receipt.status <> 'CLOSED'
            OR receipt.return_shipment_id IS DISTINCT FROM NEW.shipment_id
            OR receipt.customer_order_id IS DISTINCT FROM NEW.order_id
            OR receipt.warehouse_id IS DISTINCT FROM NEW.warehouse_id
            OR receipt.receipt_number IS DISTINCT FROM NEW.receipt_number THEN
            RAISE EXCEPTION 'delivery failure case % of order %: receipt % is not the closed return receipt of shipment %',
                OLD.id, OLD.order_id, NEW.receipt_number, NEW.shipment_id USING ERRCODE = 'check_violation';
        END IF;
    END IF;
    -- While its goods are on their way back an OPEN case follows its shipment's reason (corrected within the waiting
    -- reasons); from its receipt, or its decision, the reason is fixed.
    IF (NEW.failure_reason IS DISTINCT FROM OLD.failure_reason OR NEW.failure_note IS DISTINCT FROM OLD.failure_note)
        AND NOT (OLD.receipt_id IS NULL AND OLD.status = 'OPEN' AND NEW.failure_reason = (
                    SELECT coalesce(s.failure_reason, 'OTHER') FROM ordering.order_shipment s
                     WHERE s.id = NEW.shipment_id)) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: its failure reason is fixed', OLD.id, OLD.order_id
            USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.order_id IS DISTINCT FROM OLD.order_id OR NEW.shipment_id IS DISTINCT FROM OLD.shipment_id
        OR NEW.delivery_batch_id IS DISTINCT FROM OLD.delivery_batch_id
        OR (NEW.warehouse_id IS DISTINCT FROM OLD.warehouse_id AND NOT attaching)
        OR NEW.opened_at IS DISTINCT FROM OLD.opened_at THEN
        RAISE EXCEPTION 'delivery failure case % of order %: what it is about does not change', OLD.id, OLD.order_id
            USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.status IN ('REDELIVERED', 'CANCELLED') AND (NEW.status IS DISTINCT FROM OLD.status
            OR NEW.decided_at IS DISTINCT FROM OLD.decided_at OR NEW.decision_note IS DISTINCT FROM OLD.decision_note
            OR NEW.closed_at IS DISTINCT FROM OLD.closed_at OR NEW.closed_by IS DISTINCT FROM OLD.closed_by
            OR NEW.decided_cause IS DISTINCT FROM OLD.decided_cause
            OR NEW.termination_basis IS DISTINCT FROM OLD.termination_basis
            OR NEW.failed_trip_fee IS DISTINCT FROM OLD.failed_trip_fee
            OR NEW.redelivery_shipment_id IS DISTINCT FROM OLD.redelivery_shipment_id
            OR NOT attaching) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: it is % and does not change', OLD.id, OLD.order_id,
            OLD.status USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.status <> OLD.status AND NOT (
           (OLD.status = 'OPEN' AND NEW.status IN ('REDELIVERY', 'CANCELLED'))
        OR (OLD.status = 'REDELIVERY' AND NEW.status IN ('REDELIVERED', 'CANCELLED'))) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: % -> % is not a transition', OLD.id, OLD.order_id,
            OLD.status, NEW.status USING ERRCODE = 'check_violation';
    END IF;
    -- The decision and the release are made once.
    IF OLD.decided_at IS NOT NULL AND (NEW.decided_at IS DISTINCT FROM OLD.decided_at
            OR NEW.decided_by IS DISTINCT FROM OLD.decided_by) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: it was decided on %; that does not change', OLD.id,
            OLD.order_id, OLD.decided_at USING ERRCODE = 'check_violation';
    END IF;
    -- Redelivery spec r2, review item 9: the cause Sales found and the footing of a termination are recorded once.
    IF (OLD.decided_cause IS NOT NULL AND NEW.decided_cause IS DISTINCT FROM OLD.decided_cause)
        OR (OLD.termination_basis IS NOT NULL AND NEW.termination_basis IS DISTINCT FROM OLD.termination_basis) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: the cause decided and the footing of its termination do '
            'not change', OLD.id, OLD.order_id USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.failed_trip_fee IS NOT NULL AND (NEW.failed_trip_fee IS DISTINCT FROM OLD.failed_trip_fee
            OR NEW.fee_installment_id IS DISTINCT FROM OLD.fee_installment_id) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: the fee of the failed trip does not change', OLD.id,
            OLD.order_id USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.released_at IS NOT NULL AND (NEW.released_at IS DISTINCT FROM OLD.released_at
            OR NEW.released_by IS DISTINCT FROM OLD.released_by) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: it was released on %; that does not change', OLD.id,
            OLD.order_id, OLD.released_at USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.redelivery_shipment_id IS NOT NULL AND NOT EXISTS (
            SELECT 1 FROM ordering.order_shipment s
             WHERE s.id = NEW.redelivery_shipment_id AND s.order_id = NEW.order_id) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: its redelivery is a shipment of that order', OLD.id,
            OLD.order_id USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;

-- 7. ---------------------------------------------------------------------------------------------------------------
ALTER TABLE payment.order_settlement ADD COLUMN returned_goods_amount NUMERIC(19, 4) NOT NULL DEFAULT 0;
ALTER TABLE payment.order_settlement ADD CONSTRAINT ck_order_settlement_returned_goods CHECK (
    returned_goods_amount >= 0 AND (kind = 'REMAINDER_CLOSED' OR returned_goods_amount = 0));
COMMENT ON COLUMN payment.order_settlement.returned_goods_amount IS
    'Review money m1 (redelivery spec A1): the goods of returns a termination closed with their shipping fee share '
    'waived - counted with the shipment returns'' goods by every later share. 0 otherwise.';

CREATE OR REPLACE FUNCTION payment.check_order_settlement_shipping_waiver() RETURNS trigger
    LANGUAGE plpgsql AS
$$
DECLARE
    fee    NUMERIC;
    waived NUMERIC;
BEGIN
    -- 17 §4.8 step 33: a closure keeps an agreed fee for goods made, at most what the goods closed were worth - never
    -- the shipping fee waived beside them (check_order_settlement bounds it by closed_amount, which now holds both).
    IF NEW.kind = 'REMAINDER_CLOSED' AND NEW.fee_amount > NEW.closed_amount - NEW.shipping_fee_waived_amount THEN
        RAISE EXCEPTION 'settlement of order %: a fee of % is above the goods closed (17 §4.8 step 33)',
            NEW.order_number, NEW.fee_amount USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.shipping_fee_waived_amount = 0 THEN
        RETURN NEW;
    END IF;
    SELECT COALESCE(SUM(f.amount + f.tax_amount), 0) INTO fee
      FROM ordering.order_fee_line f
     WHERE f.order_id = NEW.order_id AND f.kind = 'SHIPPING_FEE';
    SELECT COALESCE(SUM(s.shipping_fee_waived_amount), 0) INTO waived
      FROM payment.order_settlement s
     WHERE s.order_id = NEW.order_id;
    IF waived + NEW.shipping_fee_waived_amount > fee THEN
        RAISE EXCEPTION 'settlement of order %: its settlements would waive % of a shipping fee of % (WF-05 Q-19)',
            NEW.order_number, waived + NEW.shipping_fee_waived_amount, fee USING ERRCODE = 'check_violation';
    END IF;
    -- A closure of the rest waives either to end, after a carrier return, an order with nothing delivered (Q-19 edge,
    -- owner 2026-11-23) - all that is left of it - or (redelivery spec A1) as the termination of returns owed again on
    -- this path, decided by Sales in this same moment (review money m8: a case closed at this settlement's time, so a
    -- replayed or hand-written closure cannot borrow an earlier decision). Which causes waive is the application's
    -- (DeliveryFailureService.waivesShippingFeeOnTermination).
    IF NEW.kind = 'REMAINDER_CLOSED'
        AND NOT EXISTS (SELECT 1 FROM ordering.delivery_failure_case c
                          JOIN ordering.order_shipment sh ON sh.id = c.shipment_id
                         WHERE c.order_id = NEW.order_id AND c.status = 'CANCELLED' AND c.decided_cause IS NOT NULL
                           AND c.closed_at = NEW.settled_at
                           AND sh.path_fixed_at IS NOT NULL AND sh.closed_goods_value IS NULL)
        AND (waived + NEW.shipping_fee_waived_amount <> fee
            OR NOT EXISTS (SELECT 1 FROM payment.order_settlement s
                            WHERE s.order_id = NEW.order_id AND s.kind = 'SHIPMENT_RETURNED')
            OR EXISTS (SELECT 1 FROM ordering.order_shipment sh
                        WHERE sh.order_id = NEW.order_id AND sh.status IN ('DELIVERED', 'HANDED_OVER'))) THEN
        RAISE EXCEPTION 'settlement of order %: a closure of the rest waives the shipping fee only to end, after a '
            'carrier return, an order with nothing delivered - all that is left of it - or as the termination of '
            'returns Sales decided (WF-05 Q-19, redelivery spec A1)', NEW.order_number
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;

COMMENT ON COLUMN payment.order_settlement.shipping_fee_waived_amount IS
    'The part of closed_amount that is the order''s shipping fee waived, whole (WF-05 Q-19). SHIPMENT_RETURNED: the fee '
    'in proportion to the shipment''s goods of the order''s goods, or all that is left of it when the order ends with '
    'nothing delivered; REMAINDER_CLOSED: what the shipments brought back left of it, when the closure ends the order '
    'with nothing delivered (owner 2026-11-23), or - a termination of returns that waited for Sales - the share A1 '
    'grants (redelivery spec); 0 otherwise. The order''s settlements never waive more between them than its shipping '
    'fee line with VAT (tg_order_settlement_shipping_waiver).';

-- 8. ---------------------------------------------------------------------------------------------------------------
ALTER TABLE ordering.order_hold ADD COLUMN suspended_at TIMESTAMPTZ;
ALTER TABLE ordering.order_hold ADD CONSTRAINT ck_order_hold_suspended CHECK (
    suspended_at IS NULL OR suspended_at >= raised_at);
-- One hold stands in the way at a time; suspended ones wait under it.
DROP INDEX ordering.uk_order_active_hold;
CREATE UNIQUE INDEX uk_order_active_hold ON ordering.order_hold (order_id)
    WHERE resolved_at IS NULL AND suspended_at IS NULL;
COMMENT ON COLUMN ordering.order_hold.suspended_at IS
    'Review lifecycle M2 (17 §4.9, BR-17): when this hold was suspended under the order''s DELIVERY_FAILED hold - an '
    'earlier hold the failed delivery took over, or one raised while the order waited for Sales. It stays open: a '
    'redelivery holds the order for it again (the newest first, suspended_at cleared), a termination resolves it by '
    'the Sales user who decided. NULL: the hold the order stands on, or one resolved without being suspended.';
