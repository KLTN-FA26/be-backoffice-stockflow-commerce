-- The quote's shipping estimate, the trip budget behind it, the redelivery fee suggestion and Goong's points are gone
-- (owner decision 2026-12-02: Q7, Q13, Q14, Q12; kltn-docs 14, 17, 18; open-questions E28). Shipping is declared by
-- hand in fulfillment (V20270206000100); the quote keeps its surcharge per carton and the SHIPPING_FEE line they make.
--
-- What changes:
--   1. ordering.quote_shipping_estimate (SE1-SE3 and the budget estimate a send used to need), the budget parameters
--      ordering.freight_budget_setting and their change log go; quote_line and order_line lose the budget of one
--      carton (freight_budget_per_carton) that a booking used to check its price against.
--   2. delivery_failure_case loses the suggestion Sales looked at (fee_suggestion_id, redelivery_fee_suggested) and
--      ordering.delivery_failure_fee_suggestion goes; check_delivery_failure_case is rewritten without them (the
--      fee Sales typed, its rate and VAT are untouched).
--   3. The map point an address kept (Goong) goes from the order's addresses, its address changes and the quote's
--      delivery address; guard_order_label_lock is rewritten without it.
-- No row of a kept table is removed; the dropped tables' rows go with them (no archive, QD-1).

-- 1. The quote's shipping estimate and the budget parameters.
DROP TABLE ordering.quote_shipping_estimate;
DROP TABLE ordering.freight_budget_setting_change;
DROP TABLE ordering.freight_budget_setting;
ALTER TABLE ordering.quote_line
    DROP CONSTRAINT IF EXISTS ck_quote_line_freight_budget,
    DROP COLUMN freight_budget_per_carton;
ALTER TABLE ordering.order_line
    DROP CONSTRAINT IF EXISTS ck_order_line_freight_budget,
    DROP COLUMN freight_budget_per_carton;

-- 2. The redelivery fee suggestion. The function first: it reads the columns about to go.
CREATE OR REPLACE FUNCTION ordering.check_delivery_failure_case()
 RETURNS trigger
 LANGUAGE plpgsql
AS $$
DECLARE
    shipment   RECORD;
    receipt    RECORD;
    attaching  BOOLEAN;
    withdrawing BOOLEAN;
    settling   BOOLEAN;
    refunding  BOOLEAN;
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
$$;

ALTER TABLE ordering.delivery_failure_case
    DROP CONSTRAINT IF EXISTS ck_delivery_failure_case_fee_suggestion,
    DROP CONSTRAINT IF EXISTS fk_delivery_failure_case_fee_suggestion,
    DROP COLUMN fee_suggestion_id,
    DROP COLUMN redelivery_fee_suggested;
DROP TABLE ordering.delivery_failure_fee_suggestion;

-- 3. Goong's points. The label lock compares the address without them.
CREATE OR REPLACE FUNCTION ordering.guard_order_label_lock()
    RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF OLD.first_labeled_at IS NULL THEN
        IF NEW.first_labeled_at IS NOT NULL AND NEW.status = 'ON_HOLD' THEN
            RAISE EXCEPTION 'tg_order_label_lock: order % is on hold; its first carton is labelled once the hold is '
                'resolved (kltn-docs 08 BR-04)', OLD.order_number
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_order_label_lock';
        END IF;
        RETURN NEW;
    END IF;
    IF NEW.first_labeled_at IS DISTINCT FROM OLD.first_labeled_at THEN
        RAISE EXCEPTION 'tg_order_label_lock: order % was first labelled at %; that does not change',
            OLD.order_number, OLD.first_labeled_at
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_order_label_lock';
    END IF;
    IF ROW(NEW.shipping_recipient_name, NEW.shipping_phone, NEW.shipping_line1, NEW.shipping_line2,
           NEW.shipping_ward_code, NEW.shipping_ward_name, NEW.shipping_province_code, NEW.shipping_province_name,
           NEW.shipping_country_code, NEW.shipping_postal_code)
       IS DISTINCT FROM
       ROW(OLD.shipping_recipient_name, OLD.shipping_phone, OLD.shipping_line1, OLD.shipping_line2,
           OLD.shipping_ward_code, OLD.shipping_ward_name, OLD.shipping_province_code, OLD.shipping_province_name,
           OLD.shipping_country_code, OLD.shipping_postal_code) THEN
        RAISE EXCEPTION 'tg_order_label_lock: order % has a labelled carton; its delivery address does not change '
            '(kltn-docs 17 BR-16)', OLD.order_number
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_order_label_lock';
    END IF;
    RETURN NEW;
END
$$;

ALTER TABLE ordering.customer_order
    DROP CONSTRAINT IF EXISTS ck_customer_order_shipping_geo,
    DROP CONSTRAINT IF EXISTS ck_customer_order_billing_geo,
    DROP COLUMN shipping_latitude,
    DROP COLUMN shipping_longitude,
    DROP COLUMN shipping_geo_source,
    DROP COLUMN billing_latitude,
    DROP COLUMN billing_longitude,
    DROP COLUMN billing_geo_source;
ALTER TABLE ordering.order_address_change
    DROP CONSTRAINT IF EXISTS ck_order_address_change_previous_geo,
    DROP CONSTRAINT IF EXISTS ck_order_address_change_new_geo,
    DROP COLUMN previous_latitude,
    DROP COLUMN previous_longitude,
    DROP COLUMN previous_geo_source,
    DROP COLUMN new_latitude,
    DROP COLUMN new_longitude,
    DROP COLUMN new_geo_source;
ALTER TABLE ordering.quote
    DROP CONSTRAINT IF EXISTS ck_quote_delivery_geo,
    DROP COLUMN delivery_latitude,
    DROP COLUMN delivery_longitude,
    DROP COLUMN delivery_geo_source;
