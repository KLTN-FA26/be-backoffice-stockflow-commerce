-- =============================================================================
-- P7a fix: Sales may terminate a failed delivery before its goods are back (kltn-docs 17 §4.15 step 64, row
-- "Chấm dứt": "Ghi được từ khi ca mở, kể cả khi hàng chưa về"; "Trong lúc hàng chưa về kho, Sale chỉ chấm dứt được").
-- Since P7a a shipment the driver records DELIVERY_FAILED stays so until its return receipt makes it RETURNED (the
-- carrier's "RETURNED" by hand is gone), so a termination in between finds it DELIVERY_FAILED, its units still on it.
-- As for goods reported back before their receipt (review C1), its units leave it owed again (units_closed_at,
-- path_fixed_at, closed_goods_value NULL) and the closure of the rest closes them; the later receipt only books the
-- goods in (Order.releaseReturnsOnTheirWay, OrderShipment.releaseUnitsForDecision). ck_order_shipment_units_closed
-- and check_order_shipment_units_closed allowed that from RETURNED only (and a LOST shipment closed); both now allow a
-- DELIVERY_FAILED shipment whose units are owed again on this path (closed_goods_value NULL, path_fixed_at set). No
-- row is touched.
-- =============================================================================

CREATE OR REPLACE FUNCTION ordering.check_order_shipment_units_closed() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
BEGIN
    -- The waiver is written once, after payment answered: the closure is flushed before payment is asked (its
    -- triggers read the shipments), so it may go from 0 to its amount once, never change after.
    IF OLD.units_closed_at IS NOT NULL AND (NEW.units_closed_at IS DISTINCT FROM OLD.units_closed_at
            OR NEW.closed_goods_value IS DISTINCT FROM OLD.closed_goods_value
            OR (NEW.shipping_fee_waived IS DISTINCT FROM OLD.shipping_fee_waived AND OLD.shipping_fee_waived <> 0))
            THEN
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
    -- P7a: or from one the driver recorded DELIVERY_FAILED, its goods still riding back, that Sales terminate before
    -- its receipt (17 §4.15 step 64: a termination may be recorded from the moment the case opens).
    IF OLD.units_closed_at IS NULL AND NEW.units_closed_at IS NOT NULL AND NEW.closed_goods_value IS NULL
            AND NOT (NEW.status IN ('RETURNED', 'DELIVERY_FAILED') AND NEW.path_fixed_at IS NOT NULL
                     AND (NEW.failure_reason IS NULL OR NEW.failure_reason NOT IN ('LOST', 'DAMAGED'))) THEN
        RAISE EXCEPTION 'shipment % of order %: only a shipment brought back for a reason Sales decide has its units '
            'owed again unsettled; a % % shipment is settled when its units leave it', NEW.id, NEW.order_id,
            NEW.status, COALESCE(NEW.failure_reason, '') USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.shipping_fee_waived > 0 AND NEW.units_closed_at IS NULL THEN
        RAISE EXCEPTION 'shipment % of order %: only closed units waive the shipping fee', OLD.id, OLD.order_id
            USING ERRCODE = 'check_violation';
    END IF;
    -- Q-19: the order's closures together never waive more than its shipping fee with VAT.
    IF NEW.shipping_fee_waived > 0 AND NEW.shipping_fee_waived
            + (SELECT COALESCE(SUM(s.shipping_fee_waived), 0) FROM ordering.order_shipment s
                WHERE s.order_id = NEW.order_id AND s.id <> NEW.id)
            + (SELECT COALESCE(SUM(c.shipping_fee_waived), 0) FROM ordering.order_remainder_closure c
                WHERE c.order_id = NEW.order_id)
            > (SELECT COALESCE(SUM(f.amount + f.tax_amount), 0) FROM ordering.order_fee_line f
                WHERE f.order_id = NEW.order_id AND f.kind = 'SHIPPING_FEE') THEN
        RAISE EXCEPTION 'order %: its shipments would waive more than its shipping fee', NEW.order_id
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;

ALTER TABLE ordering.order_shipment DROP CONSTRAINT ck_order_shipment_units_closed;
ALTER TABLE ordering.order_shipment ADD CONSTRAINT ck_order_shipment_units_closed CHECK (
    units_closed_at IS NULL OR status = 'RETURNED'
    OR (status = 'DELIVERY_FAILED' AND (failure_reason = 'LOST'
        OR (closed_goods_value IS NULL AND path_fixed_at IS NOT NULL))));
