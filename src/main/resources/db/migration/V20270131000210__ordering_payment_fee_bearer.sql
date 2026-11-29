-- =============================================================================
-- Role screens wave 2, FB (HOP-DONG-API-2 §C7; kltn-docs 15 §4.6 steps 18-19, 17 §4.8 steps 30, 33; open questions
-- D46, D50): who bears a cancellation or closure fee - the customer, as every fee before, or the company. Sales must say
-- which whenever a fee is given (no default); a percentage is always the customer's. A fee the company bears costs the
-- customer nothing: payment settles exactly as with no fee (no fee item, everything collected above the goods
-- refundable) and keeps the agreed amount, its reason and detail as the company's cost. The accountant sees it labelled
-- and the order list filters on it.
--
--   * ordering.customer_order.cancellation_fee_bearer: who bears the cancellation's fee, only on a CANCELLED order; the
--     company bears an agreed amount (ck_order_cancellation_fee_bearer);
--   * ordering.order_remainder_closure.fee_amount / fee_bearer: each closure's agreed fee and who bears it, together or
--     not at all (ck_order_remainder_closure_fee). Append-only table: new columns, no row updated;
--   * payment.order_settlement.fee_bearer / company_fee_amount: a company-borne fee is an amount kept apart from the
--     customer's fee - fee_amount 0, no share, its reason and detail kept (ck_order_settlement_fee_bearer; the reason
--     rule of ck_order_settlement_fee_terms widened to it);
--   * every rule an agreed fee follows - none before printing (17 BR-11), at most the order's worth or the goods closed
--     (17 §4.8 steps 30, 33) - holds for the company's amount too (payment.check_order_settlement and
--     payment.check_order_settlement_shipping_waiver, rewritten from their latest bodies, V20270131000200 and
--     V20261216000400).
--
-- Rows written before stay as they are: NULL bearer (the customer's, before the decision), company amount 0. No
-- backfill. Partial indexes serve the order list's companyBorneFee filter.
-- =============================================================================

-- ---------------------------------------------------------------------------------------------
-- 1. ordering: the order's cancellation and each closure of its rest
-- ---------------------------------------------------------------------------------------------
ALTER TABLE ordering.customer_order ADD COLUMN cancellation_fee_bearer VARCHAR(16);
ALTER TABLE ordering.customer_order ADD CONSTRAINT ck_order_cancellation_fee_bearer CHECK (
    (cancellation_fee_bearer IS NULL
        OR (cancellation_fee_bearer IN ('CUSTOMER', 'COMPANY') AND status = 'CANCELLED'))
    AND (cancellation_fee_bearer IS DISTINCT FROM 'COMPANY' OR cancellation_fee_amount IS NOT NULL));
COMMENT ON COLUMN ordering.customer_order.cancellation_fee_bearer IS
    'Who bears the cancellation''s fee (D46, D50): CUSTOMER (a percentage, or an agreed amount paid from what was '
    'collected) or COMPANY (an agreed amount the company bears; the customer pays nothing). Null for no fee, and on '
    'orders cancelled before it was recorded (the customer''s).';
CREATE INDEX ix_customer_order_company_fee ON ordering.customer_order (id)
    WHERE cancellation_fee_bearer = 'COMPANY';

ALTER TABLE ordering.order_remainder_closure ADD COLUMN fee_amount NUMERIC(19, 4);
ALTER TABLE ordering.order_remainder_closure ADD COLUMN fee_bearer VARCHAR(16);
ALTER TABLE ordering.order_remainder_closure ADD CONSTRAINT ck_order_remainder_closure_fee CHECK (
    (fee_amount IS NULL) = (fee_bearer IS NULL)
    AND (fee_amount IS NULL OR (fee_amount > 0 AND fee_amount = trunc(fee_amount)))
    AND (fee_bearer IS NULL OR fee_bearer IN ('CUSTOMER', 'COMPANY')));
COMMENT ON COLUMN ordering.order_remainder_closure.fee_amount IS
    'The amount agreed for the goods made that this closure kept (17 §4.8 step 33), whole; null for none and on '
    'closures written before it was recorded.';
COMMENT ON COLUMN ordering.order_remainder_closure.fee_bearer IS
    'Who bears fee_amount (D46, D50): CUSTOMER or COMPANY; null exactly when there is no fee.';
CREATE INDEX ix_order_remainder_closure_company_fee ON ordering.order_remainder_closure (order_id)
    WHERE fee_bearer = 'COMPANY';

-- ---------------------------------------------------------------------------------------------
-- 2. payment: the settlement keeps a company-borne fee apart from the customer's
-- ---------------------------------------------------------------------------------------------
ALTER TABLE payment.order_settlement ADD COLUMN fee_bearer VARCHAR(16);
ALTER TABLE payment.order_settlement ADD COLUMN company_fee_amount NUMERIC(19, 4) NOT NULL DEFAULT 0;
ALTER TABLE payment.order_settlement ADD CONSTRAINT ck_order_settlement_fee_bearer CHECK (
    (fee_bearer IS NULL OR fee_bearer IN ('CUSTOMER', 'COMPANY'))
    AND company_fee_amount >= 0 AND company_fee_amount = trunc(company_fee_amount)
    AND (company_fee_amount > 0) = (fee_bearer IS NOT DISTINCT FROM 'COMPANY')
    -- The company bears an agreed amount, not a share, and the customer keeps no fee then.
    AND (fee_bearer IS DISTINCT FROM 'COMPANY' OR (fee_amount = 0 AND fee_percent IS NULL AND fee_reason IS NOT NULL))
    -- The customer bears a share or an agreed amount: a bearer names a fee.
    AND (fee_bearer IS DISTINCT FROM 'CUSTOMER' OR fee_amount > 0 OR fee_percent IS NOT NULL));

-- As the baseline, with the reason and detail also going with an amount the company bears.
ALTER TABLE payment.order_settlement DROP CONSTRAINT ck_order_settlement_fee_terms;
ALTER TABLE payment.order_settlement ADD CONSTRAINT ck_order_settlement_fee_terms CHECK (
    (fee_reason IS NULL) = (fee_detail IS NULL)
    AND NOT (fee_percent IS NOT NULL AND fee_reason IS NOT NULL)
    AND (fee_reason IS NULL OR (btrim(fee_reason) <> '' AND btrim(fee_detail) <> ''
                                AND (fee_amount > 0 OR company_fee_amount > 0)))
    AND (fee_percent IS NULL OR (fee_percent > 0 AND fee_percent <= 100
                                 AND fee_amount = round(collected_amount * fee_percent / 100)))
    AND (fee_amount = 0 OR fee_percent IS NOT NULL OR fee_reason IS NOT NULL));

COMMENT ON COLUMN payment.order_settlement.fee_bearer IS
    'Who bears the fee (D46, D50): CUSTOMER (fee_amount / fee_percent, paid from what was collected, a shortfall on a '
    'fee item) or COMPANY (company_fee_amount; the customer settled as with no fee). Null for no fee, and on '
    'settlements written before it was recorded (the customer''s).';
COMMENT ON COLUMN payment.order_settlement.company_fee_amount IS
    'The agreed amount the company bears, with fee_reason and fee_detail - its cost, no part of fee_amount; 0 otherwise.';

-- As V20270131000200, plus: the rules of an agreed fee - none before printing, at most the order's worth or the goods
-- closed - hold for an amount the company bears as for the customer's.
CREATE OR REPLACE FUNCTION payment.check_order_settlement()
 RETURNS trigger
 LANGUAGE plpgsql
AS $function$
DECLARE
    o         RECORD;
    collected NUMERIC;
    agreed    NUMERIC;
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
    -- The fee agreed, whoever bears it (one of the two is 0, ck_order_settlement_fee_bearer).
    agreed := NEW.fee_amount + NEW.company_fee_amount;
    IF agreed > 0 AND o.printing_started_at IS NULL AND NOT (NEW.kind = 'REMAINDER_CLOSED' AND EXISTS (
            SELECT 1 FROM ordering.order_shipment s WHERE s.order_id = NEW.order_id AND s.status = 'RETURNED')) THEN
        RAISE EXCEPTION 'settlement of order %: no fee before mass printing started (17 BR-11)', o.order_number
            USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.kind = 'ORDER_CANCELLED' AND agreed > o.total_amount - o.closed_amount THEN
        RAISE EXCEPTION 'settlement of order %: a fee of % is above what the order is worth (17 §4.8 step 30)',
            o.order_number, agreed USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.kind = 'REMAINDER_CLOSED' AND agreed > NEW.closed_amount THEN
        RAISE EXCEPTION 'settlement of order %: a fee of % is above the goods closed (17 §4.8 step 33)',
            o.order_number, agreed USING ERRCODE = 'check_violation';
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

-- As V20261216000400, plus: a closure's fee the company bears is bounded by the goods closed as the customer's is.
CREATE OR REPLACE FUNCTION payment.check_order_settlement_shipping_waiver() RETURNS trigger
    LANGUAGE plpgsql AS
$$
DECLARE
    fee    NUMERIC;
    waived NUMERIC;
BEGIN
    -- 17 §4.8 step 33: a closure keeps an agreed fee for goods made, at most what the goods closed were worth - never
    -- the shipping fee waived beside them (check_order_settlement bounds it by closed_amount, which now holds both).
    IF NEW.kind = 'REMAINDER_CLOSED'
        AND NEW.fee_amount + NEW.company_fee_amount > NEW.closed_amount - NEW.shipping_fee_waived_amount THEN
        RAISE EXCEPTION 'settlement of order %: a fee of % is above the goods closed (17 §4.8 step 33)',
            NEW.order_number, NEW.fee_amount + NEW.company_fee_amount USING ERRCODE = 'check_violation';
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
    IF NEW.kind = 'REMAINDER_CLOSED' AND (
            waived + NEW.shipping_fee_waived_amount <> fee
            OR NOT EXISTS (SELECT 1 FROM payment.order_settlement s
                            WHERE s.order_id = NEW.order_id AND s.kind = 'SHIPMENT_RETURNED')
            OR EXISTS (SELECT 1 FROM ordering.order_shipment sh
                        WHERE sh.order_id = NEW.order_id AND sh.status IN ('DELIVERED', 'HANDED_OVER'))) THEN
        RAISE EXCEPTION 'settlement of order %: a closure of the rest waives the shipping fee only to end, after a '
            'carrier return, an order with nothing delivered - all that is left of it (WF-05 Q-19)', NEW.order_number
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;
