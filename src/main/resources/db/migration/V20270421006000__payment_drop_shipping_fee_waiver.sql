-- =============================================================================
-- Owner decision 18/12/2026 (plans/bao-gia-2026-12-18/QUYET-DINH.md, "bỏ hẳn phí vận chuyển"): there is no separate
-- shipping fee any more - the Accountant's unit cost already contains freight - and the WF-05 Q-19 waiver of the
-- shipping fee on returns is gone for every order. A legacy SHIPPING_FEE line of an order signed before the decision
-- stays owed whole and is still invoiced; nothing waives any of it.
--
-- Dropped: what held the waiver - payment.order_settlement.shipping_fee_waived_amount and returned_goods_amount, the
-- trigger tg_order_settlement_shipping_waiver and its function, ordering.order_shipment.shipping_fee_waived and
-- ordering.order_remainder_closure.shipping_fee_waived. No database holds a waiver above zero (the demo seed has
-- none), so no row is cleaned.
--
-- Kept, stated again: the rule the waiver trigger also held - a closure of the rest keeps an agreed fee of at most the
-- goods it closed (17 §4.8 step 33) - is now ck_order_settlement_closure_fee; the shipment's closure rules are
-- check_order_shipment_units_closed as before, less the waiver (rewritten here since its body named the column).
-- =============================================================================

-- payment -------------------------------------------------------------------------------------------------------------
DROP TRIGGER tg_order_settlement_shipping_waiver ON payment.order_settlement;
DROP FUNCTION payment.check_order_settlement_shipping_waiver();

ALTER TABLE payment.order_settlement DROP CONSTRAINT ck_order_settlement_shipment;
ALTER TABLE payment.order_settlement ADD CONSTRAINT ck_order_settlement_shipment CHECK (
    (kind = 'SHIPMENT_RETURNED') = (shipment_id IS NOT NULL));
ALTER TABLE payment.order_settlement DROP CONSTRAINT ck_order_settlement_returned_goods;
ALTER TABLE payment.order_settlement DROP COLUMN shipping_fee_waived_amount;
ALTER TABLE payment.order_settlement DROP COLUMN returned_goods_amount;

ALTER TABLE payment.order_settlement ADD CONSTRAINT ck_order_settlement_closure_fee CHECK (
    kind <> 'REMAINDER_CLOSED' OR fee_amount <= closed_amount);

COMMENT ON COLUMN payment.order_settlement.closed_amount IS
    'REMAINDER_CLOSED: what the goods closed were worth with VAT; GOODS_RETURNED: what the goods refunded on a return '
    'were worth with VAT (team plan 4D-3); SHIPMENT_RETURNED: what the shipment''s units brought back or lost were worth '
    'with VAT (WF-05 Q-2; no shipping fee is waived with them since 18/12/2026); 0 for a cancellation.';
COMMENT ON CONSTRAINT ck_order_settlement_closure_fee ON payment.order_settlement IS
    '17 §4.8 step 33: a closure of the rest keeps an agreed fee for goods made, at most what the goods closed were '
    'worth (OrderSettlement.closeRemainder says it first). Held by tg_order_settlement_shipping_waiver until 18/12/2026.';

-- ordering ------------------------------------------------------------------------------------------------------------
DROP TRIGGER tg_order_shipment_units_closed ON ordering.order_shipment;
ALTER TABLE ordering.order_shipment DROP CONSTRAINT ck_order_shipment_closed_money;
ALTER TABLE ordering.order_shipment DROP COLUMN shipping_fee_waived;
ALTER TABLE ordering.order_shipment ADD CONSTRAINT ck_order_shipment_closed_money CHECK (
    (closed_goods_value IS NULL OR closed_goods_value >= 0)
    AND (units_closed_at IS NOT NULL OR closed_goods_value IS NULL));

ALTER TABLE ordering.order_remainder_closure DROP CONSTRAINT ck_order_remainder_closure_fee_waived;
ALTER TABLE ordering.order_remainder_closure DROP COLUMN shipping_fee_waived;

CREATE OR REPLACE FUNCTION ordering.check_order_shipment_units_closed() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
BEGIN
    IF OLD.units_closed_at IS NOT NULL AND (NEW.units_closed_at IS DISTINCT FROM OLD.units_closed_at
            OR NEW.closed_goods_value IS DISTINCT FROM OLD.closed_goods_value) THEN
        RAISE EXCEPTION 'shipment % of order %: its units were closed at % and stay closed', OLD.id, OLD.order_id,
            OLD.units_closed_at USING ERRCODE = 'check_violation';
    END IF;
    -- Redelivery spec G2: the path is fixed once, with the units leaving; the wait of units owed again ends once.
    IF (OLD.path_fixed_at IS NOT NULL AND NEW.path_fixed_at IS DISTINCT FROM OLD.path_fixed_at)
        OR (OLD.path_fixed_at IS NULL AND NEW.path_fixed_at IS NOT NULL AND OLD.units_closed_at IS NOT NULL)
        OR (OLD.owed_again_ended_at IS NOT NULL AND NEW.owed_again_ended_at IS DISTINCT FROM OLD.owed_again_ended_at)
            THEN
        RAISE EXCEPTION 'shipment % of order %: when its path was fixed and when its units stopped being owed are '
            'written once', OLD.id, OLD.order_id USING ERRCODE = 'check_violation';
    END IF;
    -- Redelivery spec R1 (G3): units leave a shipment unsettled - owed again for Sales' decision - only from a shipment
    -- brought back for a reason Sales decide. LOST and DAMAGED are the carrier's: their receipt settles them.
    -- P7c: or from one the driver recorded DELIVERY_FAILED, its goods still riding back, that Sales terminate before
    -- its receipt (17 §4.15 step 64: a termination may be recorded from the moment the case opens).
    IF OLD.units_closed_at IS NULL AND NEW.units_closed_at IS NOT NULL AND NEW.closed_goods_value IS NULL
            AND NOT (NEW.status IN ('RETURNED', 'DELIVERY_FAILED') AND NEW.path_fixed_at IS NOT NULL
                     AND (NEW.failure_reason IS NULL OR NEW.failure_reason NOT IN ('LOST', 'DAMAGED'))) THEN
        RAISE EXCEPTION 'shipment % of order %: only a shipment brought back for a reason Sales decide has its units '
            'owed again unsettled; a % % shipment is settled when its units leave it', NEW.id, NEW.order_id,
            NEW.status, COALESCE(NEW.failure_reason, '') USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_order_shipment_units_closed
    BEFORE UPDATE OF units_closed_at, closed_goods_value, path_fixed_at, owed_again_ended_at
    ON ordering.order_shipment
    FOR EACH ROW EXECUTE FUNCTION ordering.check_order_shipment_units_closed();
