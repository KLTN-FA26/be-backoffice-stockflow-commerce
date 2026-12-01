-- =============================================================================
-- WF-05 redelivery, review rounds 4-5 of PR #540 + #541 (owner, 2026-12-01; unmerged, revised in place for round 5):
--
--   1. R4-2: a FAILED_TRIP_FEE item paid in full may be cancelled (its trip no longer makes the fee due; the case owes
--      the money back). A cancelled item never comes back (round 5 R5-2/R5-3, owner: simplest, no netting): a fee
--      charged again opens a new item, due when that outcome is known. ck_installment_status_facts and
--      payment.check_installment_transition (V20261202000200's body) widened for that milestone only.
--   2. R4-4, round 5 m5-2/m5-3: the refund owed is recorded as made by Accounting - ordering.delivery_failure_fee_refund,
--      append-only, the whole figure - and voided when recorded by mistake (delivery_failure_fee_refund_void,
--      append-only). The case's figure falls only with a refund recorded in the same transaction and rises back only
--      with a void, or when a charge is undone (redelivery_fee_cancelled_item_id: the item last cancelled).
--   3. R4-1 / R4-3: a decision withdrawn is recorded with why - by Sales, or a ride missed once the batch left without
--      the goods (redelivery_withdrawn_reason / _at); a released case is withdrawn only as a missed ride.
-- =============================================================================

-- 1. ---------------------------------------------------------------------------------------------------------------
ALTER TABLE payment.installment DROP CONSTRAINT ck_installment_status_facts;
ALTER TABLE payment.installment ADD CONSTRAINT ck_installment_status_facts CHECK (
    ((status = 'NOT_DUE' AND reached_at IS NULL AND paid_amount = 0 AND reduced_amount < amount)
  OR (status = 'DUE' AND reached_at IS NOT NULL AND paid_amount = 0 AND reduced_amount < amount)
  OR (status = 'PARTIALLY_PAID' AND paid_amount > 0 AND paid_amount + reduced_amount < amount)
  OR (status = 'PAID' AND paid_amount > 0 AND paid_amount + reduced_amount = amount)
  OR (status = 'CANCELLED' AND (paid_amount < amount OR (milestone = 'FAILED_TRIP_FEE' AND paid_amount = amount))))
    AND (status = 'PAID') = (paid_at IS NOT NULL)
    AND (status = 'CANCELLED') = (cancelled_at IS NOT NULL));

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
        OR NEW.delivery_batch_seq IS DISTINCT FROM OLD.delivery_batch_seq OR NEW.amount IS DISTINCT FROM OLD.amount
        OR NEW.currency IS DISTINCT FROM OLD.currency OR NEW.due_days IS DISTINCT FROM OLD.due_days THEN
        RAISE EXCEPTION 'installment % of contract %: what it is does not change (14 BR-14)', OLD.seq,
            OLD.contract_number USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.reduced_amount < OLD.reduced_amount THEN
        RAISE EXCEPTION 'installment % of contract %: what a closure took off is not given back (15 §4.6 step 19)',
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
    IF OLD.status = 'CANCELLED' THEN
        RAISE EXCEPTION 'installment % of contract %: a CANCELLED installment does not change', OLD.seq,
            OLD.contract_number USING ERRCODE = 'check_violation';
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

-- 2. ---------------------------------------------------------------------------------------------------------------
ALTER TABLE ordering.delivery_failure_case
    ADD COLUMN redelivery_fee_cancelled_item_id UUID,
    ADD COLUMN redelivery_withdrawn_reason      VARCHAR(16),
    ADD COLUMN redelivery_withdrawn_at          TIMESTAMPTZ,
    ADD COLUMN last_missed_ride_at              TIMESTAMPTZ,
    ADD CONSTRAINT fk_delivery_failure_case_cancelled_fee_item FOREIGN KEY (redelivery_fee_cancelled_item_id)
        REFERENCES payment.installment (id) ON DELETE RESTRICT,
    ADD CONSTRAINT ck_delivery_failure_case_withdrawn CHECK (
        (redelivery_withdrawn_reason IS NULL) = (redelivery_withdrawn_at IS NULL)
        AND (redelivery_withdrawn_reason IS NULL OR redelivery_withdrawn_reason IN ('SALES', 'MISSED_RIDE')));
COMMENT ON COLUMN ordering.delivery_failure_case.redelivery_fee_cancelled_item_id IS
    'Round 4: the fee item cancelled when the fee last left CHARGED - a record only; a fee charged again opens a new '
    'item (round 5).';
COMMENT ON COLUMN ordering.delivery_failure_case.redelivery_fee_refund_owed IS
    'What was paid on fee items cancelled since and not refunded yet - owed back to the customer. Rises when a charge is '
    'undone or a refund voided; falls to 0 only when Accounting record the refund (delivery_failure_fee_refund).';
COMMENT ON COLUMN ordering.delivery_failure_case.last_missed_ride_at IS
    'Round 5 R5-4, round 6 m6-1: when the warehouse last missed the ride of these goods (a MISSED_RIDE withdrawal). The '
    'customer''s answer period counts from the later of this and goods_back_at - kept apart from '
    'redelivery_withdrawn_at, so a later withdrawal by Sales never takes the restart back. Set only by such a '
    'withdrawal, never cleared or moved back.';
COMMENT ON COLUMN ordering.delivery_failure_case.redelivery_withdrawn_reason IS
    'Round 4: why the last decision to deliver again was withdrawn - SALES (before its release) or MISSED_RIDE (its '
    'batch left without the goods riding with it). NULL when none was.';

CREATE TABLE ordering.delivery_failure_fee_refund (
    id           UUID          NOT NULL,
    case_id      UUID          NOT NULL,
    amount       NUMERIC(19,4) NOT NULL,
    refunded_on  DATE          NOT NULL,
    reference    VARCHAR(100)  NOT NULL,
    note         VARCHAR(1000),
    recorded_by  UUID          NOT NULL,
    recorded_at  TIMESTAMPTZ   NOT NULL,
    created_at   TIMESTAMPTZ   NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_delivery_failure_fee_refund PRIMARY KEY (id),
    CONSTRAINT ck_delivery_failure_fee_refund_amount CHECK (amount > 0 AND amount = TRUNC(amount)),
    CONSTRAINT fk_delivery_failure_fee_refund_case FOREIGN KEY (case_id)
        REFERENCES ordering.delivery_failure_case (id) ON DELETE RESTRICT,
    CONSTRAINT fk_delivery_failure_fee_refund_by FOREIGN KEY (recorded_by) REFERENCES identity.app_user (id)
);
CREATE INDEX ix_delivery_failure_fee_refund_case ON ordering.delivery_failure_fee_refund (case_id, recorded_at);
CREATE TRIGGER tg_delivery_failure_fee_refund_append_only
    BEFORE DELETE OR UPDATE ON ordering.delivery_failure_fee_refund
    FOR EACH ROW EXECUTE FUNCTION platform.append_only('ordering.delivery_failure_case', 'case_id');
COMMENT ON TABLE ordering.delivery_failure_fee_refund IS
    'Round 4 R4-4: Accounting''s record that the redelivery fee paid and then dropped was refunded to the customer, '
    'outside the system - the whole figure owed at once. Append-only; voided by delivery_failure_fee_refund_void.';

-- Round 5 m5-3: a refund recorded by mistake is voided - never deleted - and the case owes its amount again.
CREATE TABLE ordering.delivery_failure_fee_refund_void (
    refund_id   UUID          NOT NULL,
    reason      VARCHAR(500)  NOT NULL,
    voided_by   UUID          NOT NULL,
    voided_at   TIMESTAMPTZ   NOT NULL,
    created_at  TIMESTAMPTZ   NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_delivery_failure_fee_refund_void PRIMARY KEY (refund_id),
    CONSTRAINT ck_delivery_failure_fee_refund_void_reason CHECK (btrim(reason) <> ''),
    CONSTRAINT fk_delivery_failure_fee_refund_void_refund FOREIGN KEY (refund_id)
        REFERENCES ordering.delivery_failure_fee_refund (id) ON DELETE RESTRICT,
    CONSTRAINT fk_delivery_failure_fee_refund_void_by FOREIGN KEY (voided_by) REFERENCES identity.app_user (id)
);
CREATE TRIGGER tg_delivery_failure_fee_refund_void_append_only
    BEFORE DELETE OR UPDATE ON ordering.delivery_failure_fee_refund_void
    FOR EACH ROW EXECUTE FUNCTION platform.append_only('ordering.delivery_failure_fee_refund', 'refund_id');
COMMENT ON TABLE ordering.delivery_failure_fee_refund_void IS
    'Round 5 m5-3: a redelivery fee refund recorded by mistake, voided by Accounting with why; the case owes it again.';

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
    refunding  BOOLEAN;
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
