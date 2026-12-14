-- P9 (kltn-docs 17 §4.6 step 22, §5.1, BR-20; 15 §5.2, BR-39; TT-8, TT-14): an order no longer goes REFUNDED /
-- PARTIALLY_REFUNDED - the refund is information on its payment, not its status. A RETURNED (or PARTIALLY_FULFILLED)
-- order the carrier's returns, losses or a termination ended closes once nothing is left to refund: refunded, or kept by
-- the customer as a credit (payment.order_refund_remaining, V20270402000300). Before, a settlement that made money
-- refundable sent it to the refund branch and this trigger refused the close.
--
-- Only the function changes; old orders in REFUNDED / PARTIALLY_REFUNDED keep closing from there as before.

CREATE OR REPLACE FUNCTION ordering.check_order_closed_without_refund() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
BEGIN
    IF NEW.status = 'CLOSED' AND OLD.status IN ('RETURNED', 'PARTIALLY_FULFILLED') THEN
        IF NOT EXISTS (SELECT 1 FROM ordering.order_shipment s
                        WHERE s.order_id = NEW.id AND s.units_closed_at IS NOT NULL)
            OR EXISTS (SELECT 1 FROM ordering.order_shipment s
                        WHERE s.order_id = NEW.id AND s.status <> 'DELIVERED' AND s.units_closed_at IS NULL) THEN
            RAISE EXCEPTION 'order % is closed from % only once the carrier''s returns and losses ended it, nothing '
                'still on its way', NEW.order_number, OLD.status
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_order_closed_without_refund';
        END IF;
        -- Redelivery spec G4: units owed again (a return waiting for Sales) are units the order still owes - in no
        -- shipment holding its units and not closed on their lines.
        IF (SELECT COALESCE(SUM(l.quantity - l.cancelled_quantity), 0) FROM ordering.order_line l
             WHERE l.order_id = NEW.id)
           > (SELECT COALESCE(SUM(sl.quantity), 0) FROM ordering.order_shipment_line sl
                JOIN ordering.order_shipment s ON s.id = sl.shipment_id
               WHERE s.order_id = NEW.id AND s.units_closed_at IS NULL) THEN
            RAISE EXCEPTION 'order % still owes units (goods that came back wait for Sales); it is not closed',
                NEW.order_number USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_order_closed_without_refund';
        END IF;
        IF OLD.status = 'RETURNED' AND EXISTS (SELECT 1 FROM ordering.order_shipment s
                                                WHERE s.order_id = NEW.id AND s.status = 'DELIVERED') THEN
            RAISE EXCEPTION 'order % is RETURNED by a customer''s return; its claims decide where it goes',
                NEW.order_number USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_order_closed_without_refund';
        END IF;
        -- P9 (TT-14): closed only once nothing is left to refund.
        IF payment.order_refund_remaining(NEW.id) > 0 THEN
            RAISE EXCEPTION 'order %: money is still to refund to the customer; it closes once refunded or kept as a '
                'credit (TT-14)', NEW.order_number
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_order_closed_without_refund';
        END IF;
    END IF;
    RETURN NEW;
END
$$;
