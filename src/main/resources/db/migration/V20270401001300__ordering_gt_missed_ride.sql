-- =============================================================================
-- P7c (fixing P7a, V20270401000100): a GT case whose goods ride with the next batch may miss that ride - the batch's
-- plan finished without them (Sales allowed a partial shipment, or the plan was finished by a drop). The application
-- withdraws the decision then (DeliveryFailureCase.missedTheRide, OrderServiceImpl.withdrawMissedRides): REDELIVERY ->
-- OPEN, the release cleared, redelivery_withdrawn_reason MISSED_RIDE, the answer period not reset (17 §4.15 step 66,
-- GT-4). check_delivery_failure_case refused it ("it was released on ...; that does not change"), so every missed ride
-- of a GT case answered 409 and rolled the batch's handover back. The rule for released_at now lets go of exactly that
-- withdrawal - the batch left (one of its shipments exists), the goods not handed over - and nothing else.
--
-- The function is V20270401000100's with that one change (missed_ride); the legacy branch is untouched. Adversarial
-- checks: tools/db/qa/99_gt_missed_ride.sql.
-- =============================================================================

CREATE OR REPLACE FUNCTION ordering.check_delivery_failure_case() RETURNS TRIGGER LANGUAGE plpgsql AS $function$
DECLARE
    shipment   RECORD;
    receipt    RECORD;
    attaching  BOOLEAN;
    withdrawing BOOLEAN;
    settling   BOOLEAN;
    refunding  BOOLEAN;
    reopening  BOOLEAN;
    missed_ride BOOLEAN;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'delivery failure case % of order %: cases are kept', OLD.id, OLD.order_id
            USING ERRCODE = 'check_violation';
    END IF;
    -- P7a (17 §4.15, §5.7; GT-1 ... GT-9, GT-30): a case opened since the failure-case rewrite is not D58's. Its own
    -- rules below; the D58 rules after this branch keep governing the legacy rows, which never take a GT write.
    IF TG_OP = 'UPDATE' AND NEW.legacy IS DISTINCT FROM OLD.legacy THEN
        RAISE EXCEPTION 'delivery failure case % of order %: legacy or not is fixed', OLD.id, OLD.order_id
            USING ERRCODE = 'check_violation';
    END IF;
    IF NOT NEW.legacy THEN
        IF TG_OP = 'INSERT' THEN
            SELECT s.order_id, s.status, s.delivery_batch_id, s.failure_reason, s.units_closed_at INTO shipment
              FROM ordering.order_shipment s WHERE s.id = NEW.shipment_id;
            -- Opened at the failure itself (driver, on-behalf or correction), never at a report or a receipt.
            IF NOT FOUND OR shipment.order_id <> NEW.order_id OR shipment.status <> 'DELIVERY_FAILED'
                OR shipment.units_closed_at IS NOT NULL THEN
                RAISE EXCEPTION 'delivery failure case of order %: shipment % is not a failed shipment of that order',
                    NEW.order_id, NEW.shipment_id USING ERRCODE = 'check_violation';
            END IF;
            IF shipment.delivery_batch_id IS DISTINCT FROM NEW.delivery_batch_id
                OR coalesce(shipment.failure_reason, 'OTHER') <> NEW.failure_reason
                OR NEW.failed_shipment_id IS DISTINCT FROM NEW.shipment_id OR NEW.status <> 'OPEN'
                OR NEW.receipt_id IS NOT NULL OR NEW.decided_at IS NOT NULL THEN
                RAISE EXCEPTION 'delivery failure case of order %: it opens OPEN, undecided, with no goods back, '
                    'carrying its shipment''s batch and reason', NEW.order_id USING ERRCODE = 'check_violation';
            END IF;
            RETURN NEW;
        END IF;
        reopening := OLD.status = 'REDELIVERY' AND NEW.status = 'OPEN'
            AND NEW.failed_shipment_id IS DISTINCT FROM OLD.failed_shipment_id;
        -- P7c (17 §4.15 step 66, round 3 R3-4): goods riding with the next batch whose batch left without them - a
        -- missed ride. The system withdraws the decision after its release: OPEN again, the release cleared, about the
        -- same shipment, its answer period not reset. Only while those goods were not handed over (a rider that left on
        -- any vehicle of the plan rode with its batch), and only once some of the batch left.
        missed_ride := OLD.status = 'REDELIVERY' AND NEW.status = 'OPEN' AND NOT reopening
            AND OLD.released_at IS NOT NULL AND NEW.released_at IS NULL
            AND OLD.redelivery_mode = 'WITH_NEXT_BATCH' AND OLD.redelivery_shipment_id IS NULL
            AND NEW.redelivery_shipment_id IS NULL
            AND NEW.redelivery_withdrawn_reason IS NOT DISTINCT FROM 'MISSED_RIDE'
            AND EXISTS (SELECT 1 FROM ordering.order_shipment s
                         WHERE s.order_id = OLD.order_id AND s.delivery_batch_id = OLD.travels_with_batch_id);
        IF NEW.order_id IS DISTINCT FROM OLD.order_id OR NEW.shipment_id IS DISTINCT FROM OLD.shipment_id
            OR NEW.delivery_batch_id IS DISTINCT FROM OLD.delivery_batch_id
            OR NEW.opened_at IS DISTINCT FROM OLD.opened_at
            OR NEW.first_failed_on IS DISTINCT FROM OLD.first_failed_on
            OR NEW.reply_due_on IS DISTINCT FROM OLD.reply_due_on THEN
            -- GT-4: the answer period runs from the first failure and is never reset, not even by GT-30.
            RAISE EXCEPTION 'delivery failure case % of order %: what it is about and its answer period do not change',
                OLD.id, OLD.order_id USING ERRCODE = 'check_violation';
        END IF;
        IF OLD.status IN ('REDELIVERED', 'CANCELLED') AND (NEW.status IS DISTINCT FROM OLD.status
                OR NEW.closed_at IS DISTINCT FROM OLD.closed_at OR NEW.closed_reason IS DISTINCT FROM OLD.closed_reason
                OR NEW.decided_at IS DISTINCT FROM OLD.decided_at
                OR NEW.redelivery_shipment_id IS DISTINCT FROM OLD.redelivery_shipment_id
                OR NEW.failed_shipment_id IS DISTINCT FROM OLD.failed_shipment_id
                OR (NEW.receipt_id IS DISTINCT FROM OLD.receipt_id AND OLD.receipt_id IS NOT NULL)) THEN
            -- 17 §4.6 step 20: a closed case is never reopened; goods coming back later only book in their receipt.
            RAISE EXCEPTION 'delivery failure case % of order %: it is % and does not change', OLD.id, OLD.order_id,
                OLD.status USING ERRCODE = 'check_violation';
        END IF;
        IF NEW.status <> OLD.status AND NOT (
               (OLD.status = 'OPEN' AND NEW.status IN ('REDELIVERY', 'AWAITING_CUSTOMER', 'CANCELLED'))
            OR (OLD.status = 'AWAITING_CUSTOMER' AND NEW.status IN ('OPEN', 'REDELIVERY', 'CANCELLED'))
            OR (OLD.status = 'REDELIVERY' AND NEW.status IN ('OPEN', 'REDELIVERED', 'CANCELLED'))) THEN
            RAISE EXCEPTION 'delivery failure case % of order %: % -> % is not a transition', OLD.id, OLD.order_id,
                OLD.status, NEW.status USING ERRCODE = 'check_violation';
        END IF;
        -- GT-30: a redelivery that failed again brings the case back OPEN, about the shipment that failed now; its
        -- goods come back on that shipment's own receipt, so the receipt columns start again.
        IF NEW.failed_shipment_id IS DISTINCT FROM OLD.failed_shipment_id AND NOT (reopening
                AND NEW.failed_shipment_id = OLD.redelivery_shipment_id AND NEW.redelivery_shipment_id IS NULL
                AND EXISTS (SELECT 1 FROM ordering.order_shipment s WHERE s.id = NEW.failed_shipment_id
                               AND s.order_id = NEW.order_id AND s.status = 'DELIVERY_FAILED')) THEN
            RAISE EXCEPTION 'delivery failure case % of order %: it moves to a shipment only when its redelivery '
                'failed again', OLD.id, OLD.order_id USING ERRCODE = 'check_violation';
        END IF;
        IF OLD.receipt_id IS NOT NULL AND NOT reopening AND (NEW.receipt_id IS DISTINCT FROM OLD.receipt_id
                OR NEW.receipt_number IS DISTINCT FROM OLD.receipt_number
                OR NEW.goods_back_at IS DISTINCT FROM OLD.goods_back_at) THEN
            RAISE EXCEPTION 'delivery failure case % of order %: its return receipt does not change', OLD.id,
                OLD.order_id USING ERRCODE = 'check_violation';
        END IF;
        IF reopening AND NEW.receipt_id IS NOT NULL THEN
            RAISE EXCEPTION 'delivery failure case % of order %: reopened, it waits for the goods of the shipment that '
                'failed again', OLD.id, OLD.order_id USING ERRCODE = 'check_violation';
        END IF;
        IF NEW.receipt_id IS NOT NULL AND NEW.receipt_id IS DISTINCT FROM OLD.receipt_id THEN
            SELECT r.receipt_type, r.status, r.return_shipment_id, r.customer_order_id, r.warehouse_id, r.receipt_number
              INTO receipt FROM procurement.goods_receipts r WHERE r.id = NEW.receipt_id;
            IF NOT FOUND OR receipt.receipt_type <> 'RETURN' OR receipt.status <> 'CLOSED'
                OR receipt.return_shipment_id IS DISTINCT FROM NEW.failed_shipment_id
                OR receipt.customer_order_id IS DISTINCT FROM NEW.order_id
                OR receipt.receipt_number IS DISTINCT FROM NEW.receipt_number THEN
                RAISE EXCEPTION 'delivery failure case % of order %: receipt % is not the closed return receipt of '
                    'shipment %', OLD.id, OLD.order_id, NEW.receipt_number, NEW.failed_shipment_id
                    USING ERRCODE = 'check_violation';
            END IF;
        END IF;
        IF (NEW.failure_reason IS DISTINCT FROM OLD.failure_reason OR NEW.failure_note IS DISTINCT FROM OLD.failure_note)
            AND NOT (NEW.status = 'OPEN' AND NEW.failure_reason = (SELECT coalesce(s.failure_reason, 'OTHER')
                                                                    FROM ordering.order_shipment s
                                                                   WHERE s.id = NEW.failed_shipment_id)) THEN
            RAISE EXCEPTION 'delivery failure case % of order %: it carries the reason of the shipment that failed',
                OLD.id, OLD.order_id USING ERRCODE = 'check_violation';
        END IF;
        IF OLD.released_at IS NOT NULL AND NEW.released_at IS DISTINCT FROM OLD.released_at AND NOT reopening
            AND NOT missed_ride THEN
            -- 17 §4.15: a decision released to the warehouse is no longer withdrawn (DELIVERY_FAILURE_ALREADY_RELEASED).
            RAISE EXCEPTION 'delivery failure case % of order %: it was released on %; that does not change', OLD.id,
                OLD.order_id, OLD.released_at USING ERRCODE = 'check_violation';
        END IF;
        IF OLD.released_at IS NULL AND NEW.released_at IS NOT NULL AND NEW.travels_with_batch_id IS NOT NULL
            AND NOT EXISTS (SELECT 1 FROM ordering.delivery_batch_release r
                             WHERE r.delivery_batch_id = NEW.travels_with_batch_id
                               AND r.released_at = NEW.released_at) THEN
            -- BR-42: goods riding with the next batch are released with it, in one step.
            RAISE EXCEPTION 'delivery failure case % of order %: goods riding with the next batch are released with '
                'it, in one step', OLD.id, OLD.order_id USING ERRCODE = 'check_violation';
        END IF;
        IF NEW.redelivery_shipment_id IS NOT NULL AND NEW.redelivery_shipment_id IS DISTINCT FROM OLD.redelivery_shipment_id
            AND NOT EXISTS (SELECT 1 FROM ordering.order_shipment s
                             WHERE s.id = NEW.redelivery_shipment_id AND s.order_id = NEW.order_id) THEN
            RAISE EXCEPTION 'delivery failure case % of order %: its redelivery is a shipment of that order', OLD.id,
                OLD.order_id USING ERRCODE = 'check_violation';
        END IF;
        -- The decision in force is the latest row of delivery_failure_decision not withdrawn; written before the case.
        IF NEW.status IN ('REDELIVERY', 'AWAITING_CUSTOMER') AND NEW.decided_at IS DISTINCT FROM OLD.decided_at
            AND NOT EXISTS (SELECT 1 FROM ordering.delivery_failure_decision d
                             WHERE d.case_id = NEW.id AND d.decided_at = NEW.decided_at AND d.withdrawn_at IS NULL
                               AND d.decision IN ('REDELIVER_SEPARATE', 'REDELIVER_WITH_NEXT_BATCH',
                                                  'REDELIVER_NEW_ADDRESS', 'HOLD_FOR_CUSTOMER')) THEN
            RAISE EXCEPTION 'delivery failure case % of order %: a decision is recorded before the case follows it',
                OLD.id, OLD.order_id USING ERRCODE = 'check_violation';
        END IF;
        RETURN NEW;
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
    -- Round 6 m6-1: the answer period's restart point moves only with a missed-ride withdrawal, to its time.
    IF NEW.last_missed_ride_at IS DISTINCT FROM OLD.last_missed_ride_at AND NOT (withdrawing
            AND NEW.redelivery_withdrawn_reason = 'MISSED_RIDE'
            AND NEW.last_missed_ride_at = NEW.redelivery_withdrawn_at) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: the last missed ride is set only by a missed-ride '
            'withdrawal', OLD.id, OLD.order_id USING ERRCODE = 'check_violation';
    END IF;
    -- Round 4 R4-1 / m4-5: released and withdrawn only as a missed ride - its batch left - recorded as such. An
    -- order_shipment row exists only from its handover (handed_over_at NOT NULL), so the row of the batch is "some of
    -- it handed over"; "all of it" lives in fulfillment's shipments, which this schema does not read - the order
    -- service checks it (DeliveryBatchService.onItsWayOut, round 5 m5-2).
    IF withdrawing AND OLD.released_at IS NOT NULL AND (NEW.redelivery_withdrawn_reason IS DISTINCT FROM 'MISSED_RIDE'
            OR NOT EXISTS (SELECT 1 FROM ordering.order_shipment s
                            WHERE s.order_id = OLD.order_id AND s.delivery_batch_id = OLD.travels_with_batch_id)) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: a released redelivery is withdrawn only once its batch '
            'left without it', OLD.id, OLD.order_id USING ERRCODE = 'check_violation';
    END IF;
    IF withdrawing AND ((OLD.released_at IS NOT NULL AND OLD.redelivery_mode IS DISTINCT FROM 'WITH_NEXT_BATCH')
            OR NEW.released_at IS NOT NULL OR NEW.released_by IS NOT NULL OR NEW.decided_at IS NOT NULL
            OR NEW.decided_by IS NOT NULL OR NEW.decision_note IS NOT NULL OR NEW.decided_cause IS NOT NULL
            OR NEW.termination_basis IS NOT NULL OR NEW.redelivery_mode IS NOT NULL
            OR NEW.travels_with_batch_id IS NOT NULL OR NEW.failed_trip_fee IS NOT NULL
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
             OR NEW.redelivery_fee_cancelled_item_id IS DISTINCT FROM OLD.redelivery_fee_cancelled_item_id);
    -- (The refund owed moving alone is not settling: only a refund or a void row moves it then, below.)
    -- Round 4 R4-4, round 5 m5-2: the refund owed falls to 0 only with Accounting's refund of that whole figure
    -- recorded in this transaction, and rises back only with a void of one recorded in this transaction (the rows are
    -- written before the case: created_at = NOW(), the transaction's own time).
    refunding := OLD.status = 'REDELIVERED' AND NOT settling
        AND ((OLD.redelivery_fee_refund_owed > 0 AND NEW.redelivery_fee_refund_owed = 0
              AND EXISTS (SELECT 1 FROM ordering.delivery_failure_fee_refund r
                           WHERE r.case_id = OLD.id AND r.amount = OLD.redelivery_fee_refund_owed
                             AND r.created_at = NOW()))
          OR (NEW.redelivery_fee_refund_owed > OLD.redelivery_fee_refund_owed
              AND EXISTS (SELECT 1 FROM ordering.delivery_failure_fee_refund_void v
                            JOIN ordering.delivery_failure_fee_refund r ON r.id = v.refund_id
                           WHERE r.case_id = OLD.id
                             AND r.amount = NEW.redelivery_fee_refund_owed - OLD.redelivery_fee_refund_owed
                             AND v.created_at = NOW())));
    -- A charge undone only adds what was paid on the item it cancels (round 5 m5-2): never lowers the figure.
    IF settling AND NEW.redelivery_fee_refund_owed < OLD.redelivery_fee_refund_owed THEN
        RAISE EXCEPTION 'delivery failure case % of order %: the refund owed falls only by a refund recorded', OLD.id,
            OLD.order_id USING ERRCODE = 'check_violation';
    END IF;
    IF (NOT settling AND NOT refunding AND (NEW.redelivery_fee_state IS DISTINCT FROM OLD.redelivery_fee_state
                              AND NOT (OLD.status = 'REDELIVERY' AND NEW.status = 'REDELIVERED')
                              OR NEW.redelivery_fee_cancelled_at IS DISTINCT FROM OLD.redelivery_fee_cancelled_at
                              OR NEW.redelivery_fee_cancelled_item_id IS DISTINCT FROM OLD.redelivery_fee_cancelled_item_id
                              OR NEW.redelivery_fee_refund_owed IS DISTINCT FROM OLD.redelivery_fee_refund_owed))
        -- m4-5: an item in force is replaced only through leaving CHARGED, which cancels it.
        OR (OLD.redelivery_fee_state = 'CHARGED' AND NEW.redelivery_fee_state = 'CHARGED'
            AND NEW.fee_installment_id IS DISTINCT FROM OLD.fee_installment_id) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: a redelivery fee moves only on a REDELIVERED case, by '
            'its trip''s facts or a refund recorded', OLD.id, OLD.order_id USING ERRCODE = 'check_violation';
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
            OR NOT (attaching OR settling OR refunding)) THEN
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
    -- Redelivery spec PR 2: the decision to deliver again - its mode, batch, fee, rate and VAT -
    -- is written once, with the decision; only the fee item comes later, at the handover.
    IF OLD.redelivery_mode IS NOT NULL AND NOT withdrawing
        AND (NEW.redelivery_mode IS DISTINCT FROM OLD.redelivery_mode
            OR NEW.travels_with_batch_id IS DISTINCT FROM OLD.travels_with_batch_id
            OR NEW.redelivery_fee_net IS DISTINCT FROM OLD.redelivery_fee_net
            OR NEW.redelivery_fee_tax_rate IS DISTINCT FROM OLD.redelivery_fee_tax_rate
            OR NEW.redelivery_fee_tax IS DISTINCT FROM OLD.redelivery_fee_tax) THEN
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
$function$;
