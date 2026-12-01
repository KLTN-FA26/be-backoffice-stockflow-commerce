-- =============================================================================
-- WF-05 redelivery, review round 3 of PR #540 + #541 (owner, 2026-12-01):
--
--   1. The redelivery fee is one explicit lifecycle per case, re-evaluated from the facts of its trip
--      (DeliveryFailureCase.FeeState, OrderServiceImpl.reevaluateTripFees): redelivery_fee_state PENDING / CHARGED /
--      DROPPED, set from the handover on for a fee above 0. CHARGED names the item in force (failed_trip_fee,
--      fee_installment_id); a charge undone cancels that item and owes back what was paid on it
--      (redelivery_fee_refund_owed, never falling); a charge made again opens a new item. Decisions and withdrawals
--      never settle a fee; the trip's outcome and the follow-up case's final cause do.
--   2. check_delivery_failure_case (V20270201000600's body): the fee columns move on a REDELIVERED case as often as
--      the facts change; a WITH_NEXT_BATCH case released and missed by its batch is withdrawn to OPEN (R3-4).
--   3. ck_installment_fee_item: a FAILED_TRIP_FEE item may be CANCELLED whatever was paid on it - the case records
--      the part to refund.
-- Rows of V20270201000500/600 are moved to the states (unmerged branch: test databases only).
-- =============================================================================

-- 1. ---------------------------------------------------------------------------------------------------------------
ALTER TABLE ordering.delivery_failure_case
    ADD COLUMN redelivery_fee_state       VARCHAR(16),
    ADD COLUMN redelivery_fee_refund_owed NUMERIC(19,4) NOT NULL DEFAULT 0;
ALTER TABLE ordering.delivery_failure_case DROP CONSTRAINT ck_delivery_failure_case_fee;
COMMENT ON COLUMN ordering.delivery_failure_case.redelivery_fee_state IS
    'Round 3: where the redelivery fee stands, re-evaluated from the trip''s facts - PENDING (the trip''s outcome or the '
    'final cause on its follow-up case not known), CHARGED (failed_trip_fee owed on fee_installment_id), DROPPED (LOST, '
    'DAMAGED, a cause not the customer''s, or the order closed with it pending). NULL: no fee above 0, not handed over '
    'yet, or decided before PR 2.';
COMMENT ON COLUMN ordering.delivery_failure_case.redelivery_fee_refund_owed IS
    'Round 3: what was paid on redelivery fee items cancelled since (a charge undone) - owed back to the customer. '
    'Only grows.';

-- 2. ---------------------------------------------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION ordering.check_delivery_failure_case() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
DECLARE
    shipment   RECORD;
    receipt    RECORD;
    attaching  BOOLEAN;
    withdrawing BOOLEAN;
    settling   BOOLEAN;
    suggestion RECORD;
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
    -- Review C1 (owner decision 1): a decision to deliver again withdrawn before its release - back to OPEN, every
    -- column of the decision cleared, nothing charged. Round 3 R3-4: goods riding with the next batch whose batch left
    -- without them are withdrawn the same way after their release (the release cleared too).
    withdrawing := OLD.status = 'REDELIVERY' AND NEW.status = 'OPEN';
    IF withdrawing AND ((OLD.released_at IS NOT NULL AND OLD.redelivery_mode IS DISTINCT FROM 'WITH_NEXT_BATCH')
            OR NEW.released_at IS NOT NULL OR NEW.released_by IS NOT NULL OR NEW.decided_at IS NOT NULL
            OR NEW.decided_by IS NOT NULL OR NEW.decision_note IS NOT NULL OR NEW.decided_cause IS NOT NULL
            OR NEW.termination_basis IS NOT NULL OR NEW.redelivery_mode IS NOT NULL
            OR NEW.travels_with_batch_id IS NOT NULL OR NEW.fee_suggestion_id IS NOT NULL
            OR NEW.redelivery_fee_suggested IS NOT NULL OR NEW.failed_trip_fee IS NOT NULL
            OR NEW.fee_installment_id IS NOT NULL OR NEW.carrier_claim) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: only a redelivery not released is withdrawn, its whole '
            'decision cleared', OLD.id, OLD.order_id USING ERRCODE = 'check_violation';
    END IF;
    -- Round 3 R3-1/2/3 (owner): the fee of a redelivery is re-evaluated from the facts of its trip after REDELIVERED -
    -- PENDING, CHARGED (failed_trip_fee, fee_installment_id: the item in force) or DROPPED (redelivery_fee_cancelled_at)
    -- - as often as the facts change; only those columns move then, and the refund owed for a paid part never falls.
    settling := OLD.status = 'REDELIVERED' AND NEW.status = 'REDELIVERED' AND OLD.redelivery_mode IS NOT NULL
        AND (NEW.redelivery_fee_state IS DISTINCT FROM OLD.redelivery_fee_state
             OR NEW.failed_trip_fee IS DISTINCT FROM OLD.failed_trip_fee
             OR NEW.fee_installment_id IS DISTINCT FROM OLD.fee_installment_id
             OR NEW.redelivery_fee_cancelled_at IS DISTINCT FROM OLD.redelivery_fee_cancelled_at
             OR NEW.redelivery_fee_refund_owed IS DISTINCT FROM OLD.redelivery_fee_refund_owed);
    IF NEW.redelivery_fee_refund_owed < OLD.redelivery_fee_refund_owed
        OR (NOT settling AND (NEW.redelivery_fee_state IS DISTINCT FROM OLD.redelivery_fee_state
                              AND NOT (OLD.status = 'REDELIVERY' AND NEW.status = 'REDELIVERED')
                              OR NEW.redelivery_fee_cancelled_at IS DISTINCT FROM OLD.redelivery_fee_cancelled_at
                              OR NEW.redelivery_fee_refund_owed IS DISTINCT FROM OLD.redelivery_fee_refund_owed)) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: a redelivery fee moves only on a REDELIVERED case, and '
            'the refund owed for it never falls', OLD.id, OLD.order_id USING ERRCODE = 'check_violation';
    END IF;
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
            OR (NEW.failed_trip_fee IS DISTINCT FROM OLD.failed_trip_fee AND NOT settling)
            OR NEW.redelivery_shipment_id IS DISTINCT FROM OLD.redelivery_shipment_id
            OR NOT (attaching OR settling)) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: it is % and does not change', OLD.id, OLD.order_id,
            OLD.status USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.status <> OLD.status AND NOT (
           (OLD.status = 'OPEN' AND NEW.status IN ('REDELIVERY', 'CANCELLED'))
        OR (OLD.status = 'REDELIVERY' AND NEW.status IN ('REDELIVERED', 'CANCELLED'))
        OR withdrawing) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: % -> % is not a transition', OLD.id, OLD.order_id,
            OLD.status, NEW.status USING ERRCODE = 'check_violation';
    END IF;
    -- The decision and the release are made once.
    IF OLD.decided_at IS NOT NULL AND NOT withdrawing AND (NEW.decided_at IS DISTINCT FROM OLD.decided_at
            OR NEW.decided_by IS DISTINCT FROM OLD.decided_by) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: it was decided on %; that does not change', OLD.id,
            OLD.order_id, OLD.decided_at USING ERRCODE = 'check_violation';
    END IF;
    -- Redelivery spec r2, review item 9: the cause Sales found and the footing of a termination are recorded once.
    IF (OLD.decided_cause IS NOT NULL AND NEW.decided_cause IS DISTINCT FROM OLD.decided_cause AND NOT withdrawing)
        OR (OLD.termination_basis IS NOT NULL AND NEW.termination_basis IS DISTINCT FROM OLD.termination_basis) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: the cause decided and the footing of its termination do '
            'not change', OLD.id, OLD.order_id USING ERRCODE = 'check_violation';
    END IF;
    -- Redelivery spec PR 2: the decision to deliver again - its mode, batch, fee, rate, VAT and the suggestion seen -
    -- is written once, with the decision; only the fee item comes later, at the handover.
    IF OLD.redelivery_mode IS NOT NULL AND NOT withdrawing
        AND (NEW.redelivery_mode IS DISTINCT FROM OLD.redelivery_mode
            OR NEW.travels_with_batch_id IS DISTINCT FROM OLD.travels_with_batch_id
            OR NEW.redelivery_fee_net IS DISTINCT FROM OLD.redelivery_fee_net
            OR NEW.redelivery_fee_tax_rate IS DISTINCT FROM OLD.redelivery_fee_tax_rate
            OR NEW.redelivery_fee_tax IS DISTINCT FROM OLD.redelivery_fee_tax
            OR NEW.fee_suggestion_id IS DISTINCT FROM OLD.fee_suggestion_id
            OR NEW.redelivery_fee_suggested IS DISTINCT FROM OLD.redelivery_fee_suggested) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: the decision to deliver again does not change', OLD.id,
            OLD.order_id USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.redelivery_mode IS NULL AND NEW.redelivery_mode IS NOT NULL AND NOT (
            OLD.status = 'OPEN' AND NEW.status = 'REDELIVERY') THEN
        RAISE EXCEPTION 'delivery failure case % of order %: a redelivery is decided on an OPEN case', OLD.id,
            OLD.order_id USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.redelivery_mode IS NULL AND NEW.travels_with_batch_id IS NOT NULL AND NOT EXISTS (
            SELECT 1 FROM ordering.delivery_batch b
              JOIN ordering.sales_contract sc ON sc.id = b.contract_id
              JOIN ordering.delivery_batch own ON own.id = NEW.delivery_batch_id AND own.contract_id = b.contract_id
             WHERE b.id = NEW.travels_with_batch_id AND sc.order_id = NEW.order_id AND b.seq > own.seq) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: it rides with a later batch of its own contract', OLD.id,
            OLD.order_id USING ERRCODE = 'check_violation';
    END IF;
    -- Review money m6 (invariant twice): a fee above 0 only on a contract that prints the failed-delivery clause - the
    -- reply days the clause states (FailedDeliveryReplyDays.printed).
    IF OLD.redelivery_mode IS NULL AND NEW.redelivery_fee_net > 0 AND NOT EXISTS (
            SELECT 1 FROM ordering.sales_contract sc
             WHERE sc.order_id = NEW.order_id AND sc.status <> 'CANCELLED'
               AND sc.failed_delivery_reply_days IS NOT NULL) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: a redelivery fee above 0 needs a contract with the '
            'failed-delivery clause', OLD.id, OLD.order_id USING ERRCODE = 'check_violation';
    END IF;
    -- Review C1 / S2 (owner decisions 1-2): goods ride with a batch not released yet, and are released in the same
    -- step as it - never alone, never after it left.
    IF OLD.redelivery_mode IS NULL AND NEW.travels_with_batch_id IS NOT NULL AND EXISTS (
            SELECT 1 FROM ordering.delivery_batch_release r WHERE r.delivery_batch_id = NEW.travels_with_batch_id) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: it rides with a batch not released yet', OLD.id,
            OLD.order_id USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.released_at IS NULL AND NEW.released_at IS NOT NULL AND NEW.travels_with_batch_id IS NOT NULL
        AND NOT EXISTS (SELECT 1 FROM ordering.delivery_batch_release r
                         WHERE r.delivery_batch_id = NEW.travels_with_batch_id AND r.released_at = NEW.released_at) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: goods riding with the next batch are released with it, in '
            'one step', OLD.id, OLD.order_id USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.redelivery_mode IS NULL AND NEW.fee_suggestion_id IS NOT NULL THEN
        SELECT s.case_id, s.mode, s.travels_with_batch_id, s.amount INTO suggestion
          FROM ordering.delivery_failure_fee_suggestion s WHERE s.id = NEW.fee_suggestion_id;
        IF NOT FOUND OR suggestion.case_id <> NEW.id OR suggestion.mode <> NEW.redelivery_mode
            OR suggestion.travels_with_batch_id IS DISTINCT FROM NEW.travels_with_batch_id
            OR suggestion.amount IS DISTINCT FROM NEW.redelivery_fee_suggested THEN
            RAISE EXCEPTION 'delivery failure case % of order %: the fee suggestion it names is its own, of the same '
                'mode and batch, and its amount is the one copied', OLD.id, OLD.order_id
                USING ERRCODE = 'check_violation';
        END IF;
    END IF;
    IF OLD.failed_trip_fee IS NOT NULL AND NOT settling AND (NEW.failed_trip_fee IS DISTINCT FROM OLD.failed_trip_fee
            OR NEW.fee_installment_id IS DISTINCT FROM OLD.fee_installment_id) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: the fee of the failed trip does not change', OLD.id,
            OLD.order_id USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.released_at IS NOT NULL AND NOT withdrawing AND (NEW.released_at IS DISTINCT FROM OLD.released_at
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

-- 2b. Rows written under V20270201000500/600 take their state (test databases only).
UPDATE ordering.delivery_failure_case
   SET redelivery_fee_state = CASE WHEN redelivery_fee_cancelled_at IS NOT NULL THEN 'DROPPED'
                                   WHEN failed_trip_fee IS NOT NULL THEN 'CHARGED' ELSE 'PENDING' END,
       failed_trip_fee = CASE WHEN redelivery_fee_cancelled_at IS NOT NULL THEN NULL ELSE failed_trip_fee END,
       fee_installment_id = CASE WHEN redelivery_fee_cancelled_at IS NOT NULL THEN NULL ELSE fee_installment_id END
 WHERE redelivery_mode IS NOT NULL AND status = 'REDELIVERED' AND redelivery_fee_net > 0;

ALTER TABLE ordering.delivery_failure_case ADD CONSTRAINT ck_delivery_failure_case_fee CHECK (
    -- Decided before PR 2 (or not decided to deliver again): the rule of V20261121000300, verbatim.
    (redelivery_mode IS NULL
     AND redelivery_fee_state IS NULL AND redelivery_fee_refund_owed = 0
     AND redelivery_fee_cancelled_at IS NULL
     AND (failed_trip_fee IS NULL) = (fee_installment_id IS NULL)
     AND (failed_trip_fee IS NULL OR (failed_trip_fee > 0 AND failed_trip_fee = TRUNC(failed_trip_fee)
                                      AND failure_reason IN ('REFUSED', 'WRONG_ADDRESS') AND status <> 'OPEN'))
     AND (NOT carrier_claim OR (failure_reason NOT IN ('REFUSED', 'WRONG_ADDRESS') AND status <> 'OPEN'
                                AND failed_trip_fee IS NULL))
     AND (status NOT IN ('REDELIVERY', 'REDELIVERED')
          OR (failure_reason IN ('REFUSED', 'WRONG_ADDRESS')) = (failed_trip_fee IS NOT NULL))
     AND (status NOT IN ('REDELIVERY', 'REDELIVERED')
          OR (failure_reason NOT IN ('REFUSED', 'WRONG_ADDRESS')) = carrier_claim))
    OR
    -- Redelivery spec PR 2, round 3: the fee's state from the handover on, for a fee above 0 only; CHARGED exactly when
    -- an item is in force, for the fee with its VAT; DROPPED exactly when dropped. A fee above 0 needs a cause Sales
    -- found to be the customer's.
    (redelivery_mode IS NOT NULL
     AND NOT carrier_claim
     AND decided_cause IS NOT NULL
     AND redelivery_fee_refund_owed >= 0
     AND (redelivery_fee_state IS NULL OR redelivery_fee_state IN ('PENDING', 'CHARGED', 'DROPPED'))
     AND (redelivery_fee_state IS NOT NULL) = (status = 'REDELIVERED' AND redelivery_fee_net > 0)
     AND (failed_trip_fee IS NULL) = (fee_installment_id IS NULL)
     AND (failed_trip_fee IS NOT NULL) = (redelivery_fee_state IS NOT DISTINCT FROM 'CHARGED')
     AND (failed_trip_fee IS NULL OR failed_trip_fee = redelivery_fee_net + redelivery_fee_tax)
     AND (redelivery_fee_cancelled_at IS NOT NULL) = (redelivery_fee_state IS NOT DISTINCT FROM 'DROPPED')
     AND (redelivery_fee_net = 0 OR decided_cause IN ('CUSTOMER_ABSENT', 'REFUSED', 'WRONG_ADDRESS'))));

-- 3. ---------------------------------------------------------------------------------------------------------------
ALTER TABLE payment.installment DROP CONSTRAINT ck_installment_fee_item;
ALTER TABLE payment.installment
    ADD CONSTRAINT ck_installment_fee_item CHECK (
        (milestone IN ('CANCELLATION_FEE', 'FAILED_TRIP_FEE', 'ADDRESS_CHANGE_FEE')) = (contract_installment_id IS NULL)
        AND (milestone NOT IN ('CANCELLATION_FEE', 'FAILED_TRIP_FEE', 'ADDRESS_CHANGE_FEE')
             OR (due_days = 0 AND reached_at IS NOT NULL AND delivery_batch_id IS NULL AND reduced_amount = 0
                 AND (status <> 'CANCELLED' OR milestone IN ('ADDRESS_CHANGE_FEE', 'FAILED_TRIP_FEE')))));
