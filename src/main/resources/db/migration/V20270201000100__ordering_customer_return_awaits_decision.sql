-- =============================================================================
-- WF-05 redelivery spec, PR 1 (R1, R2c, R3, R4; r2 of 2026-12-01): goods of a shipment that came back for a reason
-- Sales decide - any reason but LOST and DAMAGED, or none - wait for Sales at their return receipt instead of being
-- settled at once.
--
-- The representation (spec §1, option C): at such a receipt the shipment's units leave it (units_closed_at) but are NOT
-- closed on their lines - closed_goods_value stays NULL, nothing is settled - so they are owed again on the order until
-- Sales terminate (a closure of the rest closes them with its fee) or deliver them again on a new shipment. NULL value
-- with units_closed_at set used to mean only "backfilled by V20261217000400"; it now means "owed again" for both.
--
--   1. Comments on units_closed_at / closed_goods_value with that meaning.
--   2. check_order_shipment_units_closed: units leave a shipment unsettled only on a RETURNED shipment whose reason is
--      not LOST / DAMAGED (OrderShipment.releaseUnitsForDecision says it first). A trigger rule on the transition, not
--      a CHECK ... NOT VALID: such a check is evaluated on every later UPDATE of a backfilled row, and the order's save
--      rewrites shipment rows that did not change.
--   3. G2 - tg_order_shipment_reason_locked: once its units left the shipment, its failure reason and note stay. The
--      reason chose the path at the receipt; the cause that decides money is Sales' (step 6).
--   4. check_order_closed_without_refund: no RETURNED / PARTIALLY_FULFILLED -> CLOSED while the order still owes a unit
--      (Order.deliveriesOver says it first) - units_closed_at alone no longer means settled.
--   5. R4 - ordering.sales_contract.failed_delivery_reply_days: the days the failed-delivery clause prints, written when
--      a contract is drawn up and never changed. Contracts already sent keep their stored PDF and get NULL (A6: no
--      clause, no redelivery fee); a DRAFT has been shown to nobody and gets the default 7.
--   6. r2 - ordering.delivery_failure_case.decided_cause: the cause Sales found when they decided, one of the six
--      reasons, never on an OPEN case, written once. Required on a Sales decision is the application's rule
--      (DeliveryFailureCase.cancel): the database cannot tell Sales' cancellation from the system's carrier-path
--      closure, which records none. Existing rows: NULL (decided before it was recorded, or closed by the system).
--   7. Open decision A1 (DeliveryFailureService.waivesShippingFeeOnTermination): a closure of the rest may waive a share
--      of the shipping fee when it closes units owed again by a shipment brought back whose case Sales decided now -
--      the share a shipment return would have waived (Q-19). payment.check_order_settlement_shipping_waiver allowed a
--      closure to waive only to end a whole return after a SHIPMENT_RETURNED settlement; it now also accepts this, and
--      is neutral on A1 itself: which causes waive is the application's call, the bound (never above the fee) stays.
--
-- Old rows behave as before: every SHIPMENT_RETURNED settlement and RECORDED_ON_RETURN case is untouched, a backfilled
-- shipment row is not updated by any step, and no constraint becomes stricter for a row as it stands.
-- =============================================================================

-- 1. ---------------------------------------------------------------------------------------------------------------
COMMENT ON COLUMN ordering.order_shipment.units_closed_at IS
    'WF-05 Q-7 / Q-12, redelivery spec R1: when the shipment''s units left it without being delivered - its return '
    'receipt confirmed, or closed as lost. Null while they are still the shipment''s. Set once; the shipment never '
    'carries them again. Whether they were also closed on their lines is closed_goods_value.';
COMMENT ON COLUMN ordering.order_shipment.closed_goods_value IS
    'WF-05 Q-2: what the units that left at units_closed_at were worth with VAT when they were closed on their lines and '
    'settled (a LOST / DAMAGED receipt, a lost shipment closed). NULL with units_closed_at set: the units are OWED AGAIN '
    'on the order - a row backfilled by V20261217000400, or (redelivery spec R1) a return waiting for Sales, closed later '
    'by a termination or carried by a redelivery. NULL while the units are the shipment''s.';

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
    -- Redelivery spec R1 (G3): units leave a shipment unsettled - owed again for Sales' decision - only from a shipment
    -- brought back for a reason Sales decide. LOST and DAMAGED are the carrier's: their receipt settles them.
    IF OLD.units_closed_at IS NULL AND NEW.units_closed_at IS NOT NULL AND NEW.closed_goods_value IS NULL
            AND NOT (NEW.status = 'RETURNED'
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

-- 3. ---------------------------------------------------------------------------------------------------------------
CREATE FUNCTION ordering.check_order_shipment_reason_locked() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
BEGIN
    IF OLD.units_closed_at IS NOT NULL AND (NEW.failure_reason IS DISTINCT FROM OLD.failure_reason
            OR NEW.failure_note IS DISTINCT FROM OLD.failure_note) THEN
        RAISE EXCEPTION 'shipment % of order %: its units left it at %; its failure reason chose their path and stays',
            OLD.id, OLD.order_id, OLD.units_closed_at USING ERRCODE = 'check_violation';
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
    'WF-05 redelivery spec R4: the days Bên B has to answer after a failed delivery it caused, as printed on this '
    'contract''s delivery clause; written when it is drawn up, never changed. NULL: the contract was sent before the '
    'clause existed (reminded by stockflow.order.contract.failed-delivery-reply-days; no redelivery fee, A6).';

-- A draft has been shown to nobody: it prints the clause like any contract drawn up from now on.
UPDATE ordering.sales_contract SET failed_delivery_reply_days = 7 WHERE status = 'DRAFT';

CREATE FUNCTION ordering.check_sales_contract_failed_delivery_reply_days() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
BEGIN
    IF NEW.failed_delivery_reply_days IS DISTINCT FROM OLD.failed_delivery_reply_days THEN
        RAISE EXCEPTION 'sales contract %: the days of its failed-delivery clause are written when it is drawn up and '
            'do not change', OLD.contract_number USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_sales_contract_failed_delivery_reply_days
    BEFORE UPDATE OF failed_delivery_reply_days ON ordering.sales_contract
    FOR EACH ROW EXECUTE FUNCTION ordering.check_sales_contract_failed_delivery_reply_days();

-- 6. ---------------------------------------------------------------------------------------------------------------
ALTER TABLE ordering.delivery_failure_case ADD COLUMN decided_cause VARCHAR(24);
ALTER TABLE ordering.delivery_failure_case ADD CONSTRAINT ck_delivery_failure_case_decided_cause CHECK (
    decided_cause IS NULL OR (decided_cause IN ('CUSTOMER_ABSENT', 'REFUSED', 'WRONG_ADDRESS', 'LOST', 'DAMAGED',
                                                'OTHER') AND status <> 'OPEN'));
COMMENT ON COLUMN ordering.delivery_failure_case.decided_cause IS
    'Redelivery spec r2: the cause Sales found when they decided the case, as agreed with the customer (OTHER: not the '
    'customer''s, see the note). failure_reason stays the carrier''s or the warehouse''s word, which chose the path at '
    'the receipt. NULL while OPEN, on the system''s carrier-path closure (RECORDED_ON_RETURN) and on cases decided '
    'before it was recorded. Written once.';

CREATE OR REPLACE FUNCTION ordering.check_delivery_failure_case() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
DECLARE
    shipment RECORD;
    receipt  RECORD;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'delivery failure case % of order %: cases are kept', OLD.id, OLD.order_id
            USING ERRCODE = 'check_violation';
    END IF;
    IF TG_OP = 'INSERT' THEN
        SELECT s.order_id, s.status, s.delivery_batch_id, s.failure_reason INTO shipment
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
        IF NEW.status <> 'OPEN' THEN
            RAISE EXCEPTION 'delivery failure case of order %: it is opened OPEN, for Sales to decide', NEW.order_id
                USING ERRCODE = 'check_violation';
        END IF;
        RETURN NEW;
    END IF;
    IF NEW.order_id IS DISTINCT FROM OLD.order_id OR NEW.shipment_id IS DISTINCT FROM OLD.shipment_id
        OR NEW.delivery_batch_id IS DISTINCT FROM OLD.delivery_batch_id OR NEW.receipt_id IS DISTINCT FROM OLD.receipt_id
        OR NEW.receipt_number IS DISTINCT FROM OLD.receipt_number OR NEW.warehouse_id IS DISTINCT FROM OLD.warehouse_id
        OR NEW.failure_reason IS DISTINCT FROM OLD.failure_reason OR NEW.failure_note IS DISTINCT FROM OLD.failure_note
        OR NEW.opened_at IS DISTINCT FROM OLD.opened_at THEN
        RAISE EXCEPTION 'delivery failure case % of order %: what it is about does not change', OLD.id, OLD.order_id
            USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.status IN ('REDELIVERED', 'CANCELLED') THEN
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
    -- Redelivery spec r2: the cause Sales found is recorded once, with their decision.
    IF OLD.decided_cause IS NOT NULL AND NEW.decided_cause IS DISTINCT FROM OLD.decided_cause THEN
        RAISE EXCEPTION 'delivery failure case % of order %: the cause decided (%) does not change', OLD.id,
            OLD.order_id, OLD.decided_cause USING ERRCODE = 'check_violation';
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
    -- owner 2026-11-23) - all that is left of the fee - or (redelivery spec A1) for goods it closes that came back and
    -- were owed again AT ITS OWN RECEIPT: a shipment of the order brought back, its units owed again (no value settled)
    -- since the receipt its case was opened on (units_closed_at = opened_at; a row backfilled before RTM-RETURNED is
    -- not one, D58), the case decided by Sales with a cause. Which causes waive is the application's
    -- (DeliveryFailureService.waivesShippingFeeOnTermination).
    IF NEW.kind = 'REMAINDER_CLOSED'
        AND NOT EXISTS (SELECT 1 FROM ordering.delivery_failure_case c
                          JOIN ordering.order_shipment sh ON sh.id = c.shipment_id
                         WHERE c.order_id = NEW.order_id AND c.status = 'CANCELLED' AND c.decided_cause IS NOT NULL
                           AND sh.units_closed_at = c.opened_at AND sh.closed_goods_value IS NULL)
        AND (waived + NEW.shipping_fee_waived_amount <> fee
            OR NOT EXISTS (SELECT 1 FROM payment.order_settlement s
                            WHERE s.order_id = NEW.order_id AND s.kind = 'SHIPMENT_RETURNED')
            OR EXISTS (SELECT 1 FROM ordering.order_shipment sh
                        WHERE sh.order_id = NEW.order_id AND sh.status IN ('DELIVERED', 'HANDED_OVER'))) THEN
        RAISE EXCEPTION 'settlement of order %: a closure of the rest waives the shipping fee only to end, after a '
            'carrier return, an order with nothing delivered - all that is left of it - or for goods that came back '
            'whose case Sales decided (WF-05 Q-19, redelivery spec A1)', NEW.order_number
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;

COMMENT ON COLUMN payment.order_settlement.shipping_fee_waived_amount IS
    'The part of closed_amount that is the order''s shipping fee waived, whole (WF-05 Q-19). SHIPMENT_RETURNED: the fee '
    'in proportion to the shipment''s goods of the order''s goods, or all that is left of it when the order ends with '
    'nothing delivered; REMAINDER_CLOSED: what the shipments brought back left of it, when the closure ends the order '
    'with nothing delivered (owner 2026-11-23), or the share of goods brought back that it closes, owed again and '
    'decided by Sales with a cause that waives it (redelivery spec A1); 0 otherwise. The order''s settlements never '
    'waive more between them than its shipping fee line with VAT (tg_order_settlement_shipping_waiver).';
