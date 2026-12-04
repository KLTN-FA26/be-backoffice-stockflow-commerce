-- =============================================================================
-- WF-05 redelivery, review round 2 of PR #540 + #541 (owner decisions 2026-12-01):
--
--   1. N4: a redelivery fee charged at a delivery later corrected to a failure that is not the customer's is dropped.
--      ck_delivery_failure_case_fee lets a REDELIVERED case carry the figure charged and its drop together;
--      check_delivery_failure_case (V20270202000500's body) allows that one change after REDELIVERED, once.
--   2. ck_installment_fee_item: a FAILED_TRIP_FEE item may be CANCELLED - only while nothing was paid on it, the one
--      way it stops being owed (RedeliveryFeeService.cancelUnpaid). Every other fee item keeps its rule.
--   3. einvoice_redelivery_fee_once (V20270202000400's body): a dropped fee is never invoiced.
-- Additive: every row written before passes as it is.
-- =============================================================================

-- 1. ---------------------------------------------------------------------------------------------------------------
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
    -- above 0 - which needs a cause Sales found to be the customer's; or the fee is dropped, before or after it was
    -- charged (N4: a delivery corrected to a failure).
    (redelivery_mode IS NOT NULL
     AND NOT carrier_claim
     AND decided_cause IS NOT NULL
     AND (failed_trip_fee IS NULL) = (fee_installment_id IS NULL)
     AND (failed_trip_fee IS NULL OR (status = 'REDELIVERED' AND redelivery_fee_net > 0
                                      AND failed_trip_fee = redelivery_fee_net + redelivery_fee_tax))
     AND (redelivery_fee_cancelled_at IS NULL OR (status = 'REDELIVERED' AND redelivery_fee_net > 0))
     AND (redelivery_fee_net = 0 OR decided_cause IN ('CUSTOMER_ABSENT', 'REFUSED', 'WRONG_ADDRESS'))));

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
        AND OLD.redelivery_fee_cancelled_at IS NULL
        AND ((OLD.failed_trip_fee IS NULL
              AND (NEW.failed_trip_fee IS NOT NULL OR NEW.redelivery_fee_cancelled_at IS NOT NULL))
             -- Review round 2 N4: a fee charged at a delivery later corrected to a failure that is not the customer's
             -- is dropped, the figure charged and its item kept as written (the item itself is cancelled by payment).
             OR (OLD.failed_trip_fee IS NOT NULL AND NEW.redelivery_fee_cancelled_at IS NOT NULL
                 AND NEW.failed_trip_fee = OLD.failed_trip_fee
                 AND NEW.fee_installment_id IS NOT DISTINCT FROM OLD.fee_installment_id));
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

-- 2. ---------------------------------------------------------------------------------------------------------------
ALTER TABLE payment.installment DROP CONSTRAINT ck_installment_fee_item;
ALTER TABLE payment.installment
    ADD CONSTRAINT ck_installment_fee_item CHECK (
        (milestone IN ('CANCELLATION_FEE', 'FAILED_TRIP_FEE', 'ADDRESS_CHANGE_FEE')) = (contract_installment_id IS NULL)
        AND (milestone NOT IN ('CANCELLATION_FEE', 'FAILED_TRIP_FEE', 'ADDRESS_CHANGE_FEE')
             OR (due_days = 0 AND reached_at IS NOT NULL AND delivery_batch_id IS NULL AND reduced_amount = 0
                 AND (status <> 'CANCELLED' OR milestone = 'ADDRESS_CHANGE_FEE'
                      OR (milestone = 'FAILED_TRIP_FEE' AND paid_amount = 0)))));

-- 3. ---------------------------------------------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION invoicing.einvoice_redelivery_fee_once() RETURNS trigger
    LANGUAGE plpgsql AS
$$
DECLARE
    invoice    invoicing.einvoice%ROWTYPE;
    failure    RECORD;
    trip_status TEXT;
    trip_closed TIMESTAMPTZ;
    carried    BIGINT;
BEGIN
    IF NEW.fee_kind IS DISTINCT FROM 'REDELIVERY_FEE' THEN
        RETURN NEW;
    END IF;
    SELECT * INTO invoice FROM invoicing.einvoice WHERE id = NEW.einvoice_id;
    IF invoice.type IS DISTINCT FROM 'ORIGINAL' THEN
        -- A replacement restates its original and an adjustment corrects one: neither invoices the fee anew.
        RETURN NEW;
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended('einvoice-order:' || invoice.order_id, 0));
    SELECT c.order_id, c.failed_trip_fee, c.redelivery_fee_net, c.redelivery_shipment_id,
           c.redelivery_fee_cancelled_at INTO failure
      FROM ordering.delivery_failure_case c WHERE c.id = NEW.delivery_failure_case_id;
    IF FOUND THEN
        SELECT s.status, s.units_closed_at INTO trip_status, trip_closed FROM ordering.order_shipment s
         WHERE s.id = failure.redelivery_shipment_id;
    END IF;
    IF NOT FOUND OR failure.order_id <> invoice.order_id OR failure.failed_trip_fee IS NULL
        OR failure.redelivery_fee_cancelled_at IS NOT NULL
        OR failure.redelivery_fee_net IS NULL OR failure.redelivery_fee_net <> NEW.amount
        OR NOT (invoice.shipment_id IS NOT DISTINCT FROM failure.redelivery_shipment_id
                OR (trip_status IS DISTINCT FROM 'DELIVERED'
                    AND (trip_status = 'RETURNED' OR trip_closed IS NOT NULL))) THEN
        RAISE EXCEPTION 'e-invoice % of order %: a redelivery fee line is the fee of a case of its order, charged at its '
                        'handover, at the fee before VAT, on the original of the shipment that carried the goods again '
                        '- or, that trip having ended undelivered, on another original of its order', invoice.id,
            invoice.order_number
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_einvoice_redelivery_fee_once';
    END IF;
    SELECT count(*) INTO carried
      FROM invoicing.einvoice i
      JOIN invoicing.einvoice_line l ON l.einvoice_id = i.id
     WHERE i.order_id = invoice.order_id AND i.type IN ('ORIGINAL', 'REPLACEMENT')
       AND i.status NOT IN ('VOIDED_DRAFT', 'REPLACED') AND i.reversed_at IS NULL
       AND l.delivery_failure_case_id = NEW.delivery_failure_case_id AND l.id <> NEW.id;
    IF carried > 0 THEN
        RAISE EXCEPTION 'order %: the redelivery fee of case % is on an invoice in force already; it is invoiced once',
            invoice.order_number, NEW.delivery_failure_case_id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_einvoice_redelivery_fee_once';
    END IF;
    RETURN NEW;
END
$$;
