-- =============================================================================
-- The order knows a shipment delivered with exceptions and the cartons received (kltn-docs 09 §4.3 step 4, §5.1;
-- 17 §5.1; 21 §4.1; delivery round P5, data design P1a C7). Module: ordering.
--
--   1. order_shipment: the status DELIVERED_WITH_EXCEPTIONS (25 characters: the column widens to 32);
--      received_package_count - the cartons the customer took, on a shipment delivered with exceptions;
--      delivered_on - the Vietnam day of the delivery (the invoice date, 21 §4.1), on DELIVERED and
--      DELIVERED_WITH_EXCEPTIONS, backfilled for the deliveries of before.
--   2. order_shipment_line.received_cartons - the cartons of the line the customer took, set with
--      DELIVERED_WITH_EXCEPTIONS only. order_shipment_line.quantity is UNITS (pieces: cartons x units_per_carton,
--      OrderShipment.quantities, Order.shippedUnits), so the cartons are a column of their own, never derived from a
--      quantity that is not a whole number of cartons on a line of before; tg_order_shipment_line_received keeps them
--      within the line's cartons on the shipment.
--   3. The failure reason VEHICLE_ISSUE (09 §4.3 step 5) on every column that carries a shipment's reason:
--      order_shipment, customer_order.delivery_failure_reason, delivery_failure_case.failure_reason and decided_cause.
--   4. order_delivered_something: a shipment delivered with exceptions delivered something (cartons were received) -
--      as Order.deliveredSomething says (Q-6: the contract completes, not liquidates).
-- A shipment delivered with exceptions is not delivered in full: nothing reads it as DELIVERED, so no after-delivery
-- installment comes due and no invoice is drawn up for it here (P6 draws the invoice by the cartons received, P8 splits
-- the installment).
-- =============================================================================

-- 1. --------------------------------------------------------------------------------------------------------------------
ALTER TABLE ordering.order_shipment ALTER COLUMN status TYPE varchar(32);
ALTER TABLE ordering.order_shipment
    ADD COLUMN received_package_count integer,
    ADD COLUMN delivered_on date;

ALTER TABLE ordering.order_shipment
    DROP CONSTRAINT ck_order_shipment_status,
    DROP CONSTRAINT ck_order_shipment_failure;
ALTER TABLE ordering.order_shipment
    ADD CONSTRAINT ck_order_shipment_status CHECK (status IN ('HANDED_OVER', 'DELIVERED', 'DELIVERED_WITH_EXCEPTIONS',
        'DELIVERY_FAILED', 'RETURNED')),
    ADD CONSTRAINT ck_order_shipment_failure CHECK ((status <> 'DELIVERY_FAILED' OR failure_reason IS NOT NULL)
        AND (failure_reason IS NULL OR failure_reason IN ('CUSTOMER_ABSENT', 'REFUSED', 'WRONG_ADDRESS',
            'VEHICLE_ISSUE', 'LOST', 'DAMAGED', 'OTHER'))),
    -- Delivered with exceptions: some cartons received, on a day (BR-46).
    ADD CONSTRAINT ck_order_shipment_received CHECK ((status = 'DELIVERED_WITH_EXCEPTIONS')
        = (received_package_count IS NOT NULL)
        AND (received_package_count IS NULL OR received_package_count > 0)
        AND (status <> 'DELIVERED_WITH_EXCEPTIONS' OR delivered_on IS NOT NULL)),
    ADD CONSTRAINT ck_order_shipment_delivered_on CHECK (delivered_on IS NULL
        OR status IN ('DELIVERED', 'DELIVERED_WITH_EXCEPTIONS'));

UPDATE ordering.order_shipment
   SET delivered_on = (outcome_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date
 WHERE status = 'DELIVERED' AND outcome_at IS NOT NULL;

COMMENT ON COLUMN ordering.order_shipment.received_package_count IS 'DELIVERED_WITH_EXCEPTIONS only: the cartons the customer received (09 §4.3 step 4) - what P6 invoices by.';
COMMENT ON COLUMN ordering.order_shipment.delivered_on IS 'The Vietnam day of the delivery (the invoice date, 21 §4.1); DELIVERED and DELIVERED_WITH_EXCEPTIONS.';

-- 2. --------------------------------------------------------------------------------------------------------------------
ALTER TABLE ordering.order_shipment_line ADD COLUMN received_cartons integer;
ALTER TABLE ordering.order_shipment_line
    ADD CONSTRAINT ck_order_shipment_line_received CHECK (received_cartons IS NULL OR received_cartons >= 0);

COMMENT ON COLUMN ordering.order_shipment_line.received_cartons IS 'DELIVERED_WITH_EXCEPTIONS only: the cartons of the line the customer received (09 §4.3 step 4); quantity is in units (cartons x units_per_carton).';

CREATE FUNCTION ordering.check_order_shipment_line_received() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    shipment_status varchar;
    per_carton      integer;
BEGIN
    IF NEW.received_cartons IS NULL THEN
        RETURN NEW;
    END IF;
    SELECT s.status INTO shipment_status FROM ordering.order_shipment s WHERE s.id = NEW.shipment_id;
    IF shipment_status IS DISTINCT FROM 'DELIVERED_WITH_EXCEPTIONS' THEN
        RAISE EXCEPTION 'order_shipment_line: cartons received are recorded on a shipment delivered with exceptions '
            'only (shipment % is %)', NEW.shipment_id, shipment_status USING ERRCODE = 'check_violation';
    END IF;
    SELECT coalesce(l.units_per_carton, 1) INTO per_carton FROM ordering.order_line l WHERE l.id = NEW.order_line_id;
    IF NEW.received_cartons::bigint * coalesce(per_carton, 1) > NEW.quantity THEN
        RAISE EXCEPTION 'order_shipment_line: % carton(s) received of line % is more than the shipment carried (% units)',
            NEW.received_cartons, NEW.order_line_id, NEW.quantity USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_order_shipment_line_received BEFORE INSERT OR UPDATE OF received_cartons, quantity
    ON ordering.order_shipment_line
    FOR EACH ROW EXECUTE FUNCTION ordering.check_order_shipment_line_received();

-- 3. --------------------------------------------------------------------------------------------------------------------
ALTER TABLE ordering.customer_order DROP CONSTRAINT ck_order_delivery_failure;
ALTER TABLE ordering.customer_order ADD CONSTRAINT ck_order_delivery_failure CHECK (
    (status = 'DELIVERY_FAILED') = (delivery_failure_reason IS NOT NULL)
    AND (delivery_failure_reason IS NULL OR delivery_failure_reason IN ('CUSTOMER_ABSENT', 'REFUSED', 'WRONG_ADDRESS',
        'VEHICLE_ISSUE', 'LOST', 'DAMAGED', 'OTHER')));

ALTER TABLE ordering.delivery_failure_case DROP CONSTRAINT ck_delivery_failure_case_reason;
ALTER TABLE ordering.delivery_failure_case ADD CONSTRAINT ck_delivery_failure_case_reason CHECK (failure_reason IN (
    'CUSTOMER_ABSENT', 'REFUSED', 'WRONG_ADDRESS', 'VEHICLE_ISSUE', 'LOST', 'DAMAGED', 'OTHER'));
-- The cause Sales decide is one of the same reasons (DeliveryFailureReason).
ALTER TABLE ordering.delivery_failure_case DROP CONSTRAINT ck_delivery_failure_case_decided_cause;
ALTER TABLE ordering.delivery_failure_case ADD CONSTRAINT ck_delivery_failure_case_decided_cause CHECK (
    decided_cause IS NULL OR (decided_cause IN ('CUSTOMER_ABSENT', 'REFUSED', 'WRONG_ADDRESS', 'VEHICLE_ISSUE', 'LOST',
                                                'DAMAGED', 'OTHER') AND status <> 'OPEN'));

-- 4. --------------------------------------------------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION ordering.order_delivered_something(p_order_id UUID) RETURNS BOOLEAN
    LANGUAGE sql STABLE AS
$$
SELECT EXISTS (SELECT 1 FROM ordering.order_shipment s
                WHERE s.order_id = p_order_id AND s.status IN ('DELIVERED', 'DELIVERED_WITH_EXCEPTIONS'))
    OR (NOT EXISTS (SELECT 1 FROM ordering.order_shipment s WHERE s.order_id = p_order_id)
        AND EXISTS (SELECT 1 FROM ordering.customer_order o WHERE o.id = p_order_id AND o.delivered_at IS NOT NULL))
$$;
