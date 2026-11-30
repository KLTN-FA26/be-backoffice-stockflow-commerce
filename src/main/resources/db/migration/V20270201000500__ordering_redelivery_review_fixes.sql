-- =============================================================================
-- WF-05 redelivery, review round of PR #540 + #541 (owner decisions 2026-12-01, items 1-6):
--
--   1. redelivery_fee_cancelled_at: the fee of a redelivery falls due when its trip's outcome is known, not at the
--      handover (review lifecycle m1, owner decision 6c) - charged when the goods are delivered, or come back again for
--      a cause of the customer's; dropped, never charged nor invoiced, when the carrier lost or damaged them or the
--      cause is not the customer's (review money M4, decision 6b). Rows decided before keep their fee as charged.
--   2. ck_delivery_failure_case_fee: the PR 2 branch allows a REDELIVERED case whose fee waits for the outcome, or
--      was dropped; the branch of rows decided before PR 2 is kept verbatim.
--   3. check_delivery_failure_case (V20270201000200's body, revised):
--      - a decision to deliver again not released yet may be withdrawn (REDELIVERY -> OPEN, its decision cleared;
--        review C1, decision 1);
--      - the fee is charged or dropped once, on the REDELIVERED case;
--      - a fee above 0 needs a contract printing the failed-delivery clause (review money m6: invariant twice);
--      - goods ride with a batch not released yet, and are released in the same step as it (review C1 / S2).
--   4. ux_delivery_failure_case_own_trip_in_flight: one own-trip redelivery of an order released and not handed over
--      at a time (review m3 / S6, decision 3).
-- =============================================================================

-- 1. ---------------------------------------------------------------------------------------------------------------
ALTER TABLE ordering.delivery_failure_case ADD COLUMN redelivery_fee_cancelled_at TIMESTAMPTZ;
COMMENT ON COLUMN ordering.delivery_failure_case.redelivery_fee_cancelled_at IS
    'Review money M4 (owner decision 6b): when the fee of a redelivery whose trip did not arrive through no fault of the '
    'customer''s (LOST, DAMAGED, or a cause not theirs) was dropped - never charged, never invoiced. NULL otherwise.';
COMMENT ON COLUMN ordering.delivery_failure_case.failed_trip_fee IS
    'Redelivery spec PR 2: the redelivery fee with VAT (redelivery_fee_net + redelivery_fee_tax) owed on the fee item '
    'fee_installment_id (payment.installment, milestone FAILED_TRIP_FEE), written once the trip that delivered the goods '
    'again has its outcome - delivered, or back again for a cause of the customer''s - and only for a fee above 0. On '
    'rows decided before V20270201000200 (redelivery_mode NULL): the failed trip fee of the removed flow, charged at the '
    'decision.';

-- 2. ---------------------------------------------------------------------------------------------------------------
ALTER TABLE ordering.delivery_failure_case DROP CONSTRAINT ck_delivery_failure_case_fee;
ALTER TABLE ordering.delivery_failure_case ADD CONSTRAINT ck_delivery_failure_case_fee CHECK (
    -- Decided before PR 2 (or not decided to deliver again): the rule of V20261121000300, verbatim.
    (redelivery_mode IS NULL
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
    -- Redelivery spec PR 2: the fee item is opened at the trip's outcome, for the fee with its VAT, and only for a fee
    -- above 0 - which needs a cause Sales found to be the customer's; or the fee is dropped. Never both.
    (redelivery_mode IS NOT NULL
     AND NOT carrier_claim
     AND decided_cause IS NOT NULL
     AND (failed_trip_fee IS NULL) = (fee_installment_id IS NULL)
     AND (failed_trip_fee IS NULL OR (status = 'REDELIVERED' AND redelivery_fee_net > 0
                                      AND failed_trip_fee = redelivery_fee_net + redelivery_fee_tax))
     AND (redelivery_fee_cancelled_at IS NULL OR (status = 'REDELIVERED' AND redelivery_fee_net > 0
                                                  AND failed_trip_fee IS NULL))
     AND (redelivery_fee_net = 0 OR decided_cause IN ('CUSTOMER_ABSENT', 'REFUSED', 'WRONG_ADDRESS'))));

-- 3. ---------------------------------------------------------------------------------------------------------------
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
    -- column of the decision cleared, nothing charged.
    withdrawing := OLD.status = 'REDELIVERY' AND NEW.status = 'OPEN';
    IF withdrawing AND (OLD.released_at IS NOT NULL OR NEW.released_at IS NOT NULL OR NEW.decided_at IS NOT NULL
            OR NEW.decided_by IS NOT NULL OR NEW.decision_note IS NOT NULL OR NEW.decided_cause IS NOT NULL
            OR NEW.termination_basis IS NOT NULL OR NEW.redelivery_mode IS NOT NULL
            OR NEW.travels_with_batch_id IS NOT NULL OR NEW.fee_suggestion_id IS NOT NULL
            OR NEW.redelivery_fee_suggested IS NOT NULL OR NEW.failed_trip_fee IS NOT NULL
            OR NEW.fee_installment_id IS NOT NULL OR NEW.carrier_claim) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: only a redelivery not released is withdrawn, its whole '
            'decision cleared', OLD.id, OLD.order_id USING ERRCODE = 'check_violation';
    END IF;
    -- Review lifecycle m1 / money M4 (owner decision 6): the fee of a redelivery falls due at its trip's outcome - after
    -- REDELIVERED, once: charged (failed_trip_fee, fee_installment_id) or dropped (redelivery_fee_cancelled_at).
    settling := OLD.status = 'REDELIVERED' AND NEW.status = 'REDELIVERED' AND OLD.redelivery_mode IS NOT NULL
        AND OLD.failed_trip_fee IS NULL AND OLD.redelivery_fee_cancelled_at IS NULL
        AND (NEW.failed_trip_fee IS NOT NULL OR NEW.redelivery_fee_cancelled_at IS NOT NULL);
    IF (OLD.redelivery_fee_cancelled_at IS NOT NULL
            AND NEW.redelivery_fee_cancelled_at IS DISTINCT FROM OLD.redelivery_fee_cancelled_at)
        OR (OLD.redelivery_fee_cancelled_at IS NULL AND NEW.redelivery_fee_cancelled_at IS NOT NULL AND NOT settling) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: a redelivery fee is dropped once, at its trip''s outcome',
            OLD.id, OLD.order_id USING ERRCODE = 'check_violation';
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

-- 4. ---------------------------------------------------------------------------------------------------------------
CREATE UNIQUE INDEX ux_delivery_failure_case_own_trip_in_flight ON ordering.delivery_failure_case (order_id)
    WHERE status = 'REDELIVERY' AND released_at IS NOT NULL AND redelivery_mode = 'OWN_TRIP';
COMMENT ON INDEX ordering.ux_delivery_failure_case_own_trip_in_flight IS
    'Review m3 / S6 (owner decision 3): two own-trip redeliveries of one order are never released at once - the second '
    'waits for the first to be handed over (OrderReleaseService refuses it first, DELIVERY_FAILURE_REDELIVERY_IN_FLIGHT).';

COMMENT ON FUNCTION invoicing.einvoice_redelivery_fee_once() IS
    'WF-05 redelivery spec PR 2 (21 BR-16; owner 2026-12-01): a REDELIVERY_FEE line on an original only for a case of '
    'its order whose fee was charged (at its trip''s outcome; a fee dropped is never invoiced), at its fee before VAT, on '
    'the original of the redelivery shipment - or, that trip ended undelivered, on the order''s next original (a '
    'delivery''s, or the fee rest''s) - and only while no invoice of the order in force carries a line of that case: '
    'each redelivery fee invoiced once, keyed by its case.';
