-- =============================================================================
-- Role screens wave 2, AC (HOP-DONG-API-2 §C3.1; QUYET-DINH C3 as revised 29/11): the shipping surcharge agreed when the
-- delivery address of a signed contract's order changes is owed on a fee item of its own, milestone
-- ADDRESS_CHANGE_FEE - an installment with no plan row, due at once, numbered 21-40 with the contract's other fee
-- items, for the surcharge with its VAT (the net amount, the rate and the VAT stay on ordering.order_address_change,
-- V20270131000310; the e-invoice line is invoicing's).
--
-- It is paid and counted as every fee item is - receivables, credit exposure, the customer's ledger; never lowered by a
-- closure, never blocking a handover - with one difference, the fallback of §I (b) pending the owner: a whole
-- cancellation (always before the first label, so before any trip to the new address) cancels what is unpaid of it, as
-- it does a row of the plan, and counts what was paid on it as collected (the agreed fee first, the rest refundable,
-- 15 BR-15). Every other settlement leaves it as a fee item: owed, its money its own.
--
-- Stated again here what payment's Java states (InstallmentMilestone, Installment.cancel, OrderSettlement.cancel):
--   * the milestone is known, numbered as a fee item and names no plan row (ck_installment_milestone,
--     ck_installment_seq, ck_installment_fee_item); a fee item is still never CANCELLED - but this one;
--   * a settlement's collected_amount counts what such an item was paid when, and only when, the settlement is a
--     whole cancellation (payment.check_order_settlement);
--   * a closure or a return never takes anything off it (payment.check_installment_reduction);
--   * a receipt that paid it, recorded before a whole cancellation counted that money, is not voided
--     (payment.check_payment_receipt_void).
-- The three functions are rewritten from their latest bodies (V20261216000100, V20261216000100, V20261224000110), the
-- only change being the new milestone. payment.assert_fee_item stays the cancellation fee item's: an
-- ADDRESS_CHANGE_FEE item is named by its address change (payment.check_address_change_fee_item, V20270131000310).
--
-- Additive: every installment and settlement written before passes the rewritten rules as it is. No backfill.
-- =============================================================================

-- The name is longer than the column the baseline gave the milestone (16): widened, no row rewritten.
ALTER TABLE payment.installment ALTER COLUMN milestone TYPE VARCHAR(32);

ALTER TABLE payment.installment DROP CONSTRAINT ck_installment_milestone;
ALTER TABLE payment.installment DROP CONSTRAINT ck_installment_seq;
ALTER TABLE payment.installment DROP CONSTRAINT ck_installment_fee_item;

ALTER TABLE payment.installment
    ADD CONSTRAINT ck_installment_milestone CHECK (milestone IN ('ON_SIGNING', 'BEFORE_DELIVERY', 'AFTER_DELIVERY',
                                                                'CANCELLATION_FEE', 'FAILED_TRIP_FEE',
                                                                'ADDRESS_CHANGE_FEE')),
    -- A plan row is 1-20 of its contract; a fee item comes after them, 21-40 (uk_installment_seq keeps one per number).
    ADD CONSTRAINT ck_installment_seq CHECK (
        (milestone IN ('CANCELLATION_FEE', 'FAILED_TRIP_FEE', 'ADDRESS_CHANGE_FEE') AND seq BETWEEN 21 AND 40)
        OR (milestone NOT IN ('CANCELLATION_FEE', 'FAILED_TRIP_FEE', 'ADDRESS_CHANGE_FEE') AND seq BETWEEN 1 AND 20)),
    -- A fee item is no plan row; it is due from the day it is opened (15 §5.1 "bắt đầu từ Due"), tied to no delivery
    -- batch and never lowered by a closure. It is never cancelled - the fee is what is still owed whatever became of the
    -- order - except the address change surcharge, which a whole cancellation cancels while unpaid.
    ADD CONSTRAINT ck_installment_fee_item CHECK (
        (milestone IN ('CANCELLATION_FEE', 'FAILED_TRIP_FEE', 'ADDRESS_CHANGE_FEE')) = (contract_installment_id IS NULL)
        AND (milestone NOT IN ('CANCELLATION_FEE', 'FAILED_TRIP_FEE', 'ADDRESS_CHANGE_FEE')
             OR (due_days = 0 AND reached_at IS NOT NULL AND delivery_batch_id IS NULL AND reduced_amount = 0
                 AND (status <> 'CANCELLED' OR milestone = 'ADDRESS_CHANGE_FEE'))));

COMMENT ON COLUMN payment.installment.contract_installment_id IS
    'The signed plan row it was made from; null only for a fee item - CANCELLATION_FEE (15 §4.6 step 18), '
    'ADDRESS_CHANGE_FEE (the surcharge of an address change after signing) or FAILED_TRIP_FEE (historical) - which has '
    'none.';

-- As V20261216000100, plus: a whole cancellation counts what an address change surcharge item was paid as collected;
-- every other settlement counts no fee item's money.
CREATE OR REPLACE FUNCTION payment.check_order_settlement()
 RETURNS trigger
 LANGUAGE plpgsql
AS $function$
DECLARE
    o         RECORD;
    collected NUMERIC;
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'settlement % of order %: a settlement is kept as it was made', OLD.kind, OLD.order_number
            USING ERRCODE = 'check_violation';
    END IF;
    SELECT co.order_number, co.customer_id, co.currency, co.total_amount, co.closed_amount, co.printing_started_at,
           c.contract_number, c.status AS contract_status, c.order_id AS contract_order_id
      INTO o
      FROM ordering.customer_order co
      JOIN ordering.sales_contract c ON c.id = NEW.contract_id
     WHERE co.id = NEW.order_id;
    IF NOT FOUND OR o.contract_order_id <> NEW.order_id OR o.contract_status NOT IN ('SIGNED', 'COMPLETED') THEN
        RAISE EXCEPTION 'settlement of order %: contract % is not its signed one', NEW.order_number, NEW.contract_number
            USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.customer_id IS DISTINCT FROM o.customer_id OR NEW.order_number IS DISTINCT FROM o.order_number
        OR NEW.contract_number IS DISTINCT FROM o.contract_number OR NEW.currency IS DISTINCT FROM o.currency THEN
        RAISE EXCEPTION 'settlement of order %: it is that order''s, of its customer, in its currency', o.order_number
            USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.fee_amount > 0 AND o.printing_started_at IS NULL AND NOT (NEW.kind = 'REMAINDER_CLOSED' AND EXISTS (
            SELECT 1 FROM ordering.order_shipment s WHERE s.order_id = NEW.order_id AND s.status = 'RETURNED')) THEN
        RAISE EXCEPTION 'settlement of order %: no fee before mass printing started (17 BR-11)', o.order_number
            USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.kind = 'ORDER_CANCELLED' AND NEW.fee_amount > o.total_amount - o.closed_amount THEN
        RAISE EXCEPTION 'settlement of order %: a fee of % is above what the order is worth (17 §4.8 step 30)',
            o.order_number, NEW.fee_amount USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.kind = 'REMAINDER_CLOSED' AND NEW.fee_amount > NEW.closed_amount THEN
        RAISE EXCEPTION 'settlement of order %: a fee of % is above the goods closed (17 §4.8 step 33)',
            o.order_number, NEW.fee_amount USING ERRCODE = 'check_violation';
    END IF;
    -- 4D-3: a return's refund settles the return of this order whose refund was proposed at this value.
    IF NEW.kind = 'GOODS_RETURNED' AND NOT EXISTS (
            SELECT 1 FROM ordering.return_request r
             WHERE r.id = NEW.source_id AND r.order_id = NEW.order_id
               AND r.status IN ('SETTLEMENT_PENDING', 'RESOLVED') AND r.settlement_amount = NEW.closed_amount) THEN
        RAISE EXCEPTION 'settlement of order %: goods returned are settled for a return of the order whose refund is '
            'proposed at %', o.order_number, NEW.closed_amount USING ERRCODE = 'check_violation';
    END IF;
    -- WF-05 Q-2, Q-12: a shipment's units brought back by the carrier (RETURNED), or lost (DELIVERY_FAILED for LOST) -
    -- never a shipment the customer has, nor one still on its way.
    IF NEW.kind = 'SHIPMENT_RETURNED' AND NOT EXISTS (
            SELECT 1 FROM ordering.order_shipment s
             WHERE s.id = NEW.shipment_id AND s.order_id = NEW.order_id
               AND (s.status = 'RETURNED' OR (s.status = 'DELIVERY_FAILED' AND s.failure_reason = 'LOST'))) THEN
        RAISE EXCEPTION 'settlement of order %: a shipment is settled as brought back for a shipment of the order the '
            'carrier brought back or lost', o.order_number USING ERRCODE = 'check_violation';
    END IF;
    -- 15 BR-14: the money paid for goods, never a fee item's - but a whole cancellation settles the address change
    -- surcharge as a row of the plan (HOP-DONG-API-2 §C3.1) and counts what was paid on it.
    SELECT COALESCE(SUM(i.paid_amount), 0) INTO collected
      FROM payment.installment i
     WHERE i.order_id = NEW.order_id
       AND (i.milestone NOT IN ('CANCELLATION_FEE', 'FAILED_TRIP_FEE', 'ADDRESS_CHANGE_FEE')
            OR (NEW.kind = 'ORDER_CANCELLED' AND i.milestone = 'ADDRESS_CHANGE_FEE'));
    IF collected <> NEW.collected_amount THEN
        RAISE EXCEPTION 'settlement of order %: % collected on record, its installments were paid % (15 BR-14)',
            o.order_number, NEW.collected_amount, collected USING ERRCODE = 'check_violation';
    END IF;
    -- 15 BR-14: what the order's settlements make refundable, this one with them, never exceeds what was collected.
    IF NEW.refundable_amount + (SELECT COALESCE(SUM(s.refundable_amount), 0) FROM payment.order_settlement s
                                 WHERE s.order_id = NEW.order_id) > collected THEN
        RAISE EXCEPTION 'settlement of order %: more to refund than the % collected (15 BR-14)', o.order_number,
            collected USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$function$;

-- As V20261216000100, plus: never the address change surcharge's item either - no fee item of any kind.
CREATE OR REPLACE FUNCTION payment.check_installment_reduction() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
DECLARE
    settlement  RECORD;
    installment RECORD;
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'installment reduction %: kept as written', OLD.id USING ERRCODE = 'check_violation';
    END IF;
    SELECT s.kind, s.order_id, s.order_number INTO settlement FROM payment.order_settlement s
     WHERE s.id = NEW.settlement_id;
    SELECT i.order_id, i.milestone, i.seq INTO installment FROM payment.installment i WHERE i.id = NEW.installment_id;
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

-- As V20261224000110, plus: a receipt that paid the address change surcharge's item is settled with the order once a
-- whole cancellation recorded after it counted that money as collected; any other settlement leaves it voidable, as
-- every fee item's receipt is.
CREATE OR REPLACE FUNCTION payment.check_payment_receipt_void()
 RETURNS trigger
 LANGUAGE plpgsql
AS $function$
DECLARE
    settled VARCHAR;
BEGIN
    IF NEW.status = 'VOIDED' AND OLD.status = 'RECORDED' THEN
        SELECT s.order_number INTO settled
          FROM payment.payment_receipt_line l
          JOIN payment.installment i ON i.id = l.installment_id
          JOIN payment.order_settlement s ON s.order_id = i.order_id
         WHERE l.receipt_id = NEW.id
           AND OLD.recorded_at <= s.settled_at
           AND ((i.milestone NOT IN ('CANCELLATION_FEE', 'FAILED_TRIP_FEE', 'ADDRESS_CHANGE_FEE')
                 AND (s.kind = 'ORDER_CANCELLED' OR s.surplus_amount > 0))
                OR (i.milestone = 'ADDRESS_CHANGE_FEE' AND s.kind = 'ORDER_CANCELLED'))
         LIMIT 1;
        IF FOUND THEN
            RAISE EXCEPTION 'payment receipt %: order % was settled on what it paid (15 §4.4 step 13)', OLD.reference,
                settled USING ERRCODE = 'check_violation';
        END IF;
        SELECT s.order_number INTO settled
          FROM payment.payment_receipt_line l
          JOIN payment.installment i ON i.id = l.installment_id
          JOIN payment.installment_reduction r ON r.installment_id = i.id
          JOIN payment.order_settlement s ON s.id = r.settlement_id
         WHERE l.receipt_id = NEW.id AND i.milestone = 'BEFORE_DELIVERY' AND i.delivery_batch_id IS NOT NULL
           AND i.status IN ('PAID', 'CANCELLED')
           AND s.kind = 'REMAINDER_CLOSED' AND OLD.recorded_at <= s.settled_at
           AND NOT EXISTS (SELECT 1 FROM ordering.order_shipment sh
                            WHERE sh.order_id = i.order_id AND sh.delivery_batch_id = i.delivery_batch_id
                              AND sh.status IN ('HANDED_OVER', 'DELIVERED'))
         LIMIT 1;
        IF FOUND THEN
            RAISE EXCEPTION 'payment receipt %: it paid an installment before delivery of a batch the closure of the rest '
                'of order % closed; voided, it would owe again with no milestone and no due day (audit r3 LM-3)',
                OLD.reference, settled USING ERRCODE = 'check_violation';
        END IF;
    END IF;
    RETURN NEW;
END;
$function$;
