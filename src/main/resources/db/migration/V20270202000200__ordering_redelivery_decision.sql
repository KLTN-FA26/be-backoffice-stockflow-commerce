-- =============================================================================
-- WF-05 redelivery spec, PR 2 (R2a, R2b; r2 of 2026-12-01; kltn-docs 17 §4.15 step 64-65, 15 §4.10, D58 (3)-(4)):
-- Sales deliver again the goods of a shipment that came back - on a trip of their own (OWN_TRIP) or with the earliest
-- batch of the order not released yet (WITH_NEXT_BATCH) - and enter the redelivery fee, before VAT, required, 0 allowed.
--
--   1. The decision on the case: mode, the batch it rides with, the fee before VAT, the STANDARD rate of the decision
--      day and its VAT (fixed: the fee item and the invoice line carry them unchanged, D34), and the suggestion Sales
--      looked at with its amount (both figures kept, D58 (4)).
--   2. ck_delivery_failure_case_redelivery_decision: the decision's shape (DeliveryFailureCase.Redelivery says it first).
--   3. ck_delivery_failure_case_fee: rows decided before PR 2 keep the old rule verbatim (redelivery_mode NULL); a new
--      decision charges only through a fee item opened at the redelivery handover (failed_trip_fee = net + VAT, spec
--      A7), never a carrier claim, and above 0 only for a cause Sales found to be the customer's (G10: decided_cause,
--      never the carrier's failure_reason).
--   3b. ordering.delivery_failure_fee_suggestion: the stored suggestion (vehicles x the reference rental price of the
--      cheapest priced vehicle type, spec §3.9), append-only; the case names the one Sales chose.
--   4. check_delivery_failure_case (from PR 1's body in V20270202000100, as revised: a case opened at the carrier's
--      report, its receipt attached once): the decision columns are written once; the batch ridden with is a later
--      batch of the order's contract; the suggestion is the case's own, of the same mode and batch, and its amount is
--      what the case copied. A redelivery needs the receipt already - ck_delivery_failure_case_receipt (PR 1) allows
--      no REDELIVERY without one.
--   5. On-behalf record (17 BR-32): REDELIVER among the actions.
--
-- Payment needs nothing: FAILED_TRIP_FEE is in every fee-item CHECK, function and IN list, and
-- payment.check_delivery_failure_fee_item already wants a case that names the item and its amount. Old rows behave as
-- before: no column of an existing row is written, and the old CHECK is kept verbatim for them.
-- =============================================================================

-- 1. ---------------------------------------------------------------------------------------------------------------
ALTER TABLE ordering.delivery_failure_case
    ADD COLUMN redelivery_mode         VARCHAR(16),
    ADD COLUMN travels_with_batch_id   UUID,
    ADD COLUMN redelivery_fee_net      NUMERIC(19,4),
    ADD COLUMN redelivery_fee_tax_rate NUMERIC(5,2),
    ADD COLUMN redelivery_fee_tax      NUMERIC(19,4),
    ADD COLUMN fee_suggestion_id       UUID,
    ADD COLUMN redelivery_fee_suggested NUMERIC(19,4);

ALTER TABLE ordering.delivery_failure_case
    ADD CONSTRAINT fk_delivery_failure_case_travels_with FOREIGN KEY (travels_with_batch_id)
        REFERENCES ordering.delivery_batch (id) ON DELETE RESTRICT;

-- 2. ---------------------------------------------------------------------------------------------------------------
ALTER TABLE ordering.delivery_failure_case ADD CONSTRAINT ck_delivery_failure_case_redelivery_decision CHECK (
    (redelivery_mode IS NULL OR redelivery_mode IN ('OWN_TRIP', 'WITH_NEXT_BATCH'))
    AND (redelivery_mode IS NULL) = (redelivery_fee_net IS NULL)
    AND (redelivery_mode IS NULL) = (redelivery_fee_tax_rate IS NULL)
    AND (redelivery_mode IS NULL) = (redelivery_fee_tax IS NULL)
    AND (redelivery_mode IS NOT DISTINCT FROM 'WITH_NEXT_BATCH') = (travels_with_batch_id IS NOT NULL)
    AND (travels_with_batch_id IS NULL OR travels_with_batch_id IS DISTINCT FROM delivery_batch_id)
    AND (redelivery_mode IS NULL OR status IN ('REDELIVERY', 'REDELIVERED', 'CANCELLED'))
    AND (redelivery_fee_net IS NULL OR (redelivery_fee_net >= 0 AND redelivery_fee_net = TRUNC(redelivery_fee_net)))
    AND (redelivery_fee_tax IS NULL OR (redelivery_fee_tax >= 0 AND redelivery_fee_tax = TRUNC(redelivery_fee_tax)))
    AND (redelivery_fee_tax_rate IS NULL OR redelivery_fee_tax_rate BETWEEN 0 AND 100)
    AND (redelivery_fee_net IS NULL OR redelivery_fee_net > 0 OR redelivery_fee_tax = 0));

-- 3. ---------------------------------------------------------------------------------------------------------------
ALTER TABLE ordering.delivery_failure_case DROP CONSTRAINT ck_delivery_failure_case_fee;
ALTER TABLE ordering.delivery_failure_case ADD CONSTRAINT ck_delivery_failure_case_fee CHECK (
    -- Decided before PR 2 (or not decided to deliver again): the rule of V20261121000300, verbatim.
    (redelivery_mode IS NULL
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
    -- Redelivery spec PR 2: the fee item is opened at the redelivery handover, for the fee with its VAT, and only for a
    -- fee above 0 - which needs a cause Sales found to be the customer's.
    (redelivery_mode IS NOT NULL
     AND NOT carrier_claim
     AND decided_cause IS NOT NULL
     AND (failed_trip_fee IS NULL) = (fee_installment_id IS NULL)
     AND (failed_trip_fee IS NULL OR (status = 'REDELIVERED' AND redelivery_fee_net > 0
                                      AND failed_trip_fee = redelivery_fee_net + redelivery_fee_tax))
     AND (status <> 'REDELIVERED' OR redelivery_fee_net = 0 OR failed_trip_fee IS NOT NULL)
     AND (redelivery_fee_net = 0 OR decided_cause IN ('CUSTOMER_ABSENT', 'REFUSED', 'WRONG_ADDRESS'))));

-- 3b. --------------------------------------------------------------------------------------------------------------
CREATE TABLE ordering.delivery_failure_fee_suggestion (
    id                    UUID          NOT NULL,
    case_id               UUID          NOT NULL,
    mode                  VARCHAR(16)   NOT NULL,
    travels_with_batch_id UUID,
    amount                NUMERIC(19,4),
    currency              VARCHAR(3),
    source                VARCHAR(32)   NOT NULL,
    not_priced_because    VARCHAR(32),
    basis                 JSONB         NOT NULL,
    computed_by           UUID          NOT NULL,
    computed_at           TIMESTAMPTZ   NOT NULL,
    created_at            TIMESTAMPTZ   NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_delivery_failure_fee_suggestion PRIMARY KEY (id),
    CONSTRAINT ck_delivery_failure_fee_suggestion_mode CHECK (mode IN ('OWN_TRIP', 'WITH_NEXT_BATCH')),
    CONSTRAINT ck_delivery_failure_fee_suggestion_batch CHECK (
        (mode = 'WITH_NEXT_BATCH') = (travels_with_batch_id IS NOT NULL)),
    CONSTRAINT ck_delivery_failure_fee_suggestion_amount CHECK (
        (amount IS NULL OR (amount >= 0 AND amount = TRUNC(amount)))
        AND (amount IS NULL) = (currency IS NULL)
        AND (currency IS NULL OR currency = 'VND')
        AND (amount IS NULL) = (not_priced_because IS NOT NULL)),
    -- Widened by a live carrier quote (spec §3.9.4) when one is added ahead of the rental estimate.
    CONSTRAINT ck_delivery_failure_fee_suggestion_source CHECK (source IN ('VEHICLE_RENTAL_ESTIMATE')),
    CONSTRAINT ck_delivery_failure_fee_suggestion_not_priced CHECK (
        not_priced_because IS NULL OR not_priced_because IN ('NO_PRICED_VEHICLE', 'TIMED_OUT', 'NOTHING_ESTIMABLE')),
    CONSTRAINT fk_delivery_failure_fee_suggestion_case FOREIGN KEY (case_id)
        REFERENCES ordering.delivery_failure_case (id) ON DELETE RESTRICT,
    CONSTRAINT fk_delivery_failure_fee_suggestion_batch FOREIGN KEY (travels_with_batch_id)
        REFERENCES ordering.delivery_batch (id) ON DELETE RESTRICT,
    CONSTRAINT fk_delivery_failure_fee_suggestion_by FOREIGN KEY (computed_by) REFERENCES identity.app_user (id)
);
CREATE INDEX ix_delivery_failure_fee_suggestion_case
    ON ordering.delivery_failure_fee_suggestion (case_id, computed_at DESC);

CREATE TRIGGER tg_delivery_failure_fee_suggestion_append_only
    BEFORE DELETE OR UPDATE ON ordering.delivery_failure_fee_suggestion
    FOR EACH ROW EXECUTE FUNCTION platform.append_only('ordering.delivery_failure_case', 'case_id');

COMMENT ON TABLE ordering.delivery_failure_fee_suggestion IS
    'WF-05 redelivery spec §3.9 (D58 (4)): what the system suggested Sales charge for delivering again the goods of a '
    'case - vehicles x the reference rental price of the cheapest priced vehicle type for the returned cartons, or for '
    'WITH_NEXT_BATCH the difference the returned cartons make to the next batch, floored at 0. A suggestion, never a '
    'rule: Sales enter the fee. basis keeps the vehicle options it was priced from. Append-only.';

ALTER TABLE ordering.delivery_failure_case
    ADD CONSTRAINT fk_delivery_failure_case_fee_suggestion FOREIGN KEY (fee_suggestion_id)
        REFERENCES ordering.delivery_failure_fee_suggestion (id) ON DELETE RESTRICT,
    ADD CONSTRAINT ck_delivery_failure_case_fee_suggestion CHECK (
        (fee_suggestion_id IS NOT NULL OR redelivery_fee_suggested IS NULL)
        AND (fee_suggestion_id IS NULL OR redelivery_mode IS NOT NULL)
        AND (redelivery_fee_suggested IS NULL OR redelivery_fee_suggested >= 0));

-- 6. On the shipment that came back: its units owed again left on a redelivery (OrderShipment.redeliveredAt) - the
--    goods were delivered on this order after all, so it is not "ended undelivered" (a redelivered order is DELIVERED,
--    not partly fulfilled). Ends the wait PR 1 records (owed_again_ended_at), at the same moment.
ALTER TABLE ordering.order_shipment ADD COLUMN redelivered_at TIMESTAMPTZ;
ALTER TABLE ordering.order_shipment ADD CONSTRAINT ck_order_shipment_redelivered CHECK (
    redelivered_at IS NULL OR (redelivered_at = owed_again_ended_at AND path_fixed_at IS NOT NULL));
COMMENT ON COLUMN ordering.order_shipment.redelivered_at IS
    'Redelivery spec PR 2: when the units this returned shipment left owed again were handed over on a redelivery - '
    'owed_again_ended_at ended by a trip, not a termination. NULL otherwise.';

-- 5 (comments) ------------------------------------------------------------------------------------------------------
COMMENT ON COLUMN ordering.delivery_failure_case.failed_trip_fee IS
    'Redelivery spec PR 2: the redelivery fee with VAT (redelivery_fee_net + redelivery_fee_tax) owed on the fee item '
    'fee_installment_id (payment.installment, milestone FAILED_TRIP_FEE), written when the redelivery is handed over '
    'and only for a fee above 0. On rows decided before V20270202000200 (redelivery_mode NULL): the failed trip fee of '
    'the removed flow, charged at the decision.';
COMMENT ON COLUMN ordering.delivery_failure_case.redelivery_mode IS
    'Redelivery spec R2: OWN_TRIP (a trip of its own; the next batch waits for its handover) or WITH_NEXT_BATCH (released '
    'with travels_with_batch_id and loaded on the same vehicle). NULL while OPEN, when terminated from OPEN, and on '
    'cases decided before PR 2.';
COMMENT ON COLUMN ordering.delivery_failure_case.redelivery_fee_net IS
    'Redelivery spec PR 2 (D58 (4)): the fee Sales entered, before VAT, whole VND, 0 allowed; above 0 only for a cause '
    'of the customer''s and a contract carrying the failed-delivery clause. redelivery_fee_tax_rate / redelivery_fee_tax: '
    'the STANDARD rate of the decision day and its VAT, fixed.';
COMMENT ON COLUMN ordering.delivery_failure_case.redelivery_fee_suggested IS
    'Redelivery spec r2: the amount of the suggestion fee_suggestion_id Sales looked at, copied so the row shows '
    '"suggested X, charged Y". NULL when none was asked, or it priced nothing.';

-- 4. ---------------------------------------------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION ordering.check_delivery_failure_case() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
DECLARE
    shipment   RECORD;
    receipt    RECORD;
    attaching  BOOLEAN;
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
    -- Redelivery spec PR 2: the decision to deliver again - its mode, batch, fee, rate, VAT and the suggestion seen -
    -- is written once, with the decision; only the fee item comes later, at the handover.
    IF OLD.redelivery_mode IS NOT NULL AND (NEW.redelivery_mode IS DISTINCT FROM OLD.redelivery_mode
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

-- 5. ---------------------------------------------------------------------------------------------------------------
ALTER TABLE ordering.order_on_behalf_action DROP CONSTRAINT ck_order_on_behalf_action_action;
ALTER TABLE ordering.order_on_behalf_action ADD CONSTRAINT ck_order_on_behalf_action_action CHECK (action IN (
    'CHOOSE_SHIPPING_WAREHOUSE', 'HOLD', 'RESOLVE_HOLD', 'HOLD_COMPLETION', 'RELEASE_COMPLETION_HOLD',
    'APPROVE_CANCELLATION_REQUEST', 'REJECT_CANCELLATION_REQUEST', 'CANCEL_ORDER', 'CLOSE_REMAINDER',
    'DECIDE_PARTIAL_SHIPMENT', 'CANCEL_UNDELIVERED', 'CHANGE_SHIPPING_ADDRESS', 'REDELIVER'));
