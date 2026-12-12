-- =============================================================================
-- The order follows the warehouse manager's correction of a delivery result (kltn-docs 17 §5.1 row Delivered: "→
-- Shipped chỉ khi Quản lý kho sửa kết quả một shipment thành chưa giao đủ, kèm lý do, đơn chưa hoàn tất" - BR-27, E17;
-- 09 §4.3 step 10; delivery round P6). Module: ordering.
--
--   1. DELIVERED → SHIPPED: an order delivered in full whose shipment is corrected to a delivery with exceptions is no
--      longer delivered in full - the shortfall waits (BR-40) - and goes back to SHIPPED (Order.followShipments; the
--      application states the same in OrderStatus.canTransitionTo). DELIVERY_FAILED → SHIPPED likewise: a failure
--      corrected to a delivery with exceptions is delivered, not in full.
--   2. tg_order_shipment_received_cleared (deferred to commit): an order shipment that is not DELIVERED_WITH_EXCEPTIONS
--      keeps no cartons received on its lines. P5's tg_order_shipment_line_received checks a line when it is written; a
--      correction moves the shipment off the status while its lines still carry them, so the shipment is judged where
--      the transaction leaves it.
-- No row is touched.
-- =============================================================================

INSERT INTO ordering.order_status_transition (from_status, to_status)
VALUES ('DELIVERED', 'SHIPPED'), ('DELIVERY_FAILED', 'SHIPPED')
ON CONFLICT DO NOTHING;

CREATE FUNCTION ordering.check_order_shipment_received_cleared() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM ordering.order_shipment s
                WHERE s.id = NEW.id AND s.status <> 'DELIVERED_WITH_EXCEPTIONS')
       AND EXISTS (SELECT 1 FROM ordering.order_shipment_line l
                    WHERE l.shipment_id = NEW.id AND l.received_cartons IS NOT NULL) THEN
        RAISE EXCEPTION 'tg_order_shipment_received_cleared: order shipment % left DELIVERED_WITH_EXCEPTIONS with '
            'cartons received still on its lines', NEW.id USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER tg_order_shipment_received_cleared
    AFTER UPDATE OF status ON ordering.order_shipment DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (OLD.status = 'DELIVERED_WITH_EXCEPTIONS' AND NEW.status <> 'DELIVERED_WITH_EXCEPTIONS')
    EXECUTE FUNCTION ordering.check_order_shipment_received_cleared();
