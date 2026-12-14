-- =============================================================================
-- P7c - a shortfall settled by a reduction or a make-up delivery takes effect on the order (kltn-docs 17 §4.6 step 20,
-- §4.16 steps 73-74, §5.5, BR-40, BR-41; TT-9). Module: ordering.
--
-- P7b recorded a reduction (order_reduction) and a make-up choice carried out (delivery_shortfall_card EXECUTED) but
-- the order did not move: a delivery with exceptions stayed "still to be decided" for ever, so the order was never
-- DELIVERED and its batch never delivered. The batch lines are frozen once the contract is sent
-- (tg_delivery_batch_line_draft) and the shipment still carries the units it carried, so nothing is decremented.
-- Instead the delivery with exceptions records, per order line, how its missing cartons were settled:
--
--   1. order_shipment_line.reduced_cartons - missing cartons a reduction in force took off the order: owed to nobody,
--      counted as a received carton is (the batch's delivered units, the order delivered in full).
--      order_shipment_line.made_up_cartons - missing cartons a make-up delivery carries again: their units leave the
--      shipment and are owed again on the order, so the make-up shipment of the same batch can carry them; the batch
--      counts them through that shipment once it is delivered.
--      Only on a shipment DELIVERED_WITH_EXCEPTIONS, and received + reduced + made up never more than it carried
--      (tg_order_shipment_line_received, rewritten; tg_order_shipment_received_cleared, rewritten).
--   2. tg_order_shipment_line_settled / tg_order_reduction_settled / tg_delivery_shortfall_card_settled (deferred to
--      commit): the two columns are exactly what the shipment's cards say - the cartons of its reductions in force, and
--      the missing cartons of its cards carried out as a make-up. A reversal gives the reduced cartons back.
--   3. tg_order_delivered_settled: an order becomes DELIVERED only when no delivery with exceptions of it still misses a
--      carton (neither received, reduced nor made up) and every make-up carried out was delivered (BR-40, 17 §4.6 step
--      20: "mọi thùng của đơn đã được khách nhận, hoặc phần thiếu đã xử lý xong bằng bớt / giao bù").
-- The application says the same in OrderShipment (openShortfall, deliveredSettled, heldUnitsOf) and Order
-- (reduceShortfall, revertReduction, makeUpShortfall, shipmentsStatus). The money stays payment's (OrderReduced, P8).
-- Rows: reductions in force before this migration are written onto their shipments' lines (none outside a test).
-- =============================================================================

-- 1. --------------------------------------------------------------------------------------------------------------------
ALTER TABLE ordering.order_shipment_line
    ADD COLUMN reduced_cartons integer NOT NULL DEFAULT 0,
    ADD COLUMN made_up_cartons integer NOT NULL DEFAULT 0;
ALTER TABLE ordering.order_shipment_line
    ADD CONSTRAINT ck_order_shipment_line_settled CHECK (reduced_cartons >= 0 AND made_up_cartons >= 0);
-- Owner 12/12/2026: when the last missing carton was reduced or made up - the order is delivered in full as of it
-- (Order.deliveriesEndedAt; AFTER_DELIVERY counts from it).
ALTER TABLE ordering.order_shipment ADD COLUMN shortfall_settled_at timestamptz;
ALTER TABLE ordering.order_shipment ADD CONSTRAINT ck_order_shipment_shortfall_settled
    CHECK (shortfall_settled_at IS NULL OR status = 'DELIVERED_WITH_EXCEPTIONS');
COMMENT ON COLUMN ordering.order_shipment_line.reduced_cartons IS
    'P7c, DELIVERED_WITH_EXCEPTIONS only: missing cartons of the line a reduction in force took off the order (17 §4.16).';
COMMENT ON COLUMN ordering.order_shipment_line.made_up_cartons IS
    'P7c, DELIVERED_WITH_EXCEPTIONS only: missing cartons of the line a make-up delivery carries again; owed again on the order.';

CREATE OR REPLACE FUNCTION ordering.check_order_shipment_line_received() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    shipment_status varchar;
    per_carton      integer;
BEGIN
    IF NEW.received_cartons IS NULL AND NEW.reduced_cartons = 0 AND NEW.made_up_cartons = 0 THEN
        RETURN NEW;
    END IF;
    SELECT s.status INTO shipment_status FROM ordering.order_shipment s WHERE s.id = NEW.shipment_id;
    IF shipment_status IS DISTINCT FROM 'DELIVERED_WITH_EXCEPTIONS' THEN
        RAISE EXCEPTION 'order_shipment_line: cartons received, reduced or made up are recorded on a shipment delivered '
            'with exceptions only (shipment % is %)', NEW.shipment_id, shipment_status USING ERRCODE = 'check_violation';
    END IF;
    SELECT coalesce(l.units_per_carton, 1) INTO per_carton FROM ordering.order_line l WHERE l.id = NEW.order_line_id;
    IF coalesce(NEW.received_cartons, 0)::bigint * coalesce(per_carton, 1) > NEW.quantity THEN
        RAISE EXCEPTION 'order_shipment_line: % carton(s) received of line % is more than the shipment carried (% units)',
            NEW.received_cartons, NEW.order_line_id, NEW.quantity USING ERRCODE = 'check_violation';
    END IF;
    IF (coalesce(NEW.received_cartons, 0) + NEW.reduced_cartons + NEW.made_up_cartons)::bigint
           * coalesce(per_carton, 1) > NEW.quantity THEN
        RAISE EXCEPTION 'order_shipment_line: line % of shipment % has % received, % reduced and % made up - more '
            'cartons than it carried (% units)', NEW.order_line_id, NEW.shipment_id, coalesce(NEW.received_cartons, 0),
            NEW.reduced_cartons, NEW.made_up_cartons, NEW.quantity USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;

DROP TRIGGER tg_order_shipment_line_received ON ordering.order_shipment_line;
CREATE TRIGGER tg_order_shipment_line_received
    BEFORE INSERT OR UPDATE OF received_cartons, reduced_cartons, made_up_cartons, quantity
    ON ordering.order_shipment_line
    FOR EACH ROW EXECUTE FUNCTION ordering.check_order_shipment_line_received();

-- A shipment leaving DELIVERED_WITH_EXCEPTIONS (a correction) keeps nothing settled either: a reduction is reversed
-- first (TT-9), and a make-up carried out keeps the shipment where it is (OrderShipment.requireNothingSettled).
CREATE OR REPLACE FUNCTION ordering.check_order_shipment_received_cleared() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM ordering.order_shipment s
                WHERE s.id = NEW.id AND s.status <> 'DELIVERED_WITH_EXCEPTIONS')
       AND EXISTS (SELECT 1 FROM ordering.order_shipment_line l
                    WHERE l.shipment_id = NEW.id
                      AND (l.received_cartons IS NOT NULL OR l.reduced_cartons > 0 OR l.made_up_cartons > 0)) THEN
        RAISE EXCEPTION 'tg_order_shipment_received_cleared: order shipment % left DELIVERED_WITH_EXCEPTIONS with '
            'cartons received, reduced or made up still on its lines', NEW.id USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END
$$;

-- 2. --------------------------------------------------------------------------------------------------------------------
-- What the shipment's cards say, per line: reduced = the cartons of its reductions in force; made up = the missing
-- cartons of its cards carried out as a make-up.
CREATE FUNCTION ordering.check_shortfall_settled(p_shipment_id uuid) RETURNS void
    LANGUAGE plpgsql AS
$$
DECLARE
    bad RECORD;
BEGIN
    SELECT sl.order_line_id, sl.reduced_cartons, sl.made_up_cartons,
           coalesce((SELECT sum(rl.cartons) FROM ordering.order_reduction_line rl
                       JOIN ordering.order_reduction r ON r.id = rl.reduction_id
                       JOIN ordering.delivery_shortfall_card c ON c.id = r.source_id
                      WHERE r.source = 'SHORTFALL_CARD' AND r.reverted_at IS NULL AND c.shipment_id = p_shipment_id
                        AND rl.order_line_id = sl.order_line_id), 0) AS reductions,
           coalesce((SELECT sum(cl.missing_cartons) FROM ordering.delivery_shortfall_card_line cl
                       JOIN ordering.delivery_shortfall_card c ON c.id = cl.card_id
                      WHERE c.shipment_id = p_shipment_id AND c.status = 'EXECUTED'
                        AND c.choice IN ('MAKE_UP_WITH_NEXT_BATCH', 'MAKE_UP_SEPARATE')
                        AND cl.order_line_id = sl.order_line_id), 0) AS make_ups
      INTO bad
      FROM ordering.order_shipment_line sl
     WHERE sl.shipment_id = p_shipment_id
       AND (sl.reduced_cartons <> coalesce((SELECT sum(rl.cartons) FROM ordering.order_reduction_line rl
                       JOIN ordering.order_reduction r ON r.id = rl.reduction_id
                       JOIN ordering.delivery_shortfall_card c ON c.id = r.source_id
                      WHERE r.source = 'SHORTFALL_CARD' AND r.reverted_at IS NULL AND c.shipment_id = p_shipment_id
                        AND rl.order_line_id = sl.order_line_id), 0)
         OR sl.made_up_cartons <> coalesce((SELECT sum(cl.missing_cartons)
                       FROM ordering.delivery_shortfall_card_line cl
                       JOIN ordering.delivery_shortfall_card c ON c.id = cl.card_id
                      WHERE c.shipment_id = p_shipment_id AND c.status = 'EXECUTED'
                        AND c.choice IN ('MAKE_UP_WITH_NEXT_BATCH', 'MAKE_UP_SEPARATE')
                        AND cl.order_line_id = sl.order_line_id), 0))
     LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'shipment %, line %: % carton(s) reduced and % made up on the shipment, but its cards say % and %',
            p_shipment_id, bad.order_line_id, bad.reduced_cartons, bad.made_up_cartons, bad.reductions, bad.make_ups
            USING ERRCODE = 'check_violation';
    END IF;
END
$$;

CREATE FUNCTION ordering.check_order_shipment_line_settled() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    PERFORM ordering.check_shortfall_settled(NEW.shipment_id);
    RETURN NULL;
END
$$;
CREATE CONSTRAINT TRIGGER tg_order_shipment_line_settled
    AFTER UPDATE OF reduced_cartons, made_up_cartons ON ordering.order_shipment_line
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ordering.check_order_shipment_line_settled();

CREATE FUNCTION ordering.check_order_reduction_settled() RETURNS trigger
    LANGUAGE plpgsql AS
$$
DECLARE
    shipment uuid;
BEGIN
    IF NEW.source <> 'SHORTFALL_CARD' THEN
        RETURN NULL;
    END IF;
    SELECT c.shipment_id INTO shipment FROM ordering.delivery_shortfall_card c WHERE c.id = NEW.source_id;
    IF shipment IS NOT NULL THEN
        PERFORM ordering.check_shortfall_settled(shipment);
    END IF;
    RETURN NULL;
END
$$;
CREATE CONSTRAINT TRIGGER tg_order_reduction_settled
    AFTER INSERT OR UPDATE OF reverted_at ON ordering.order_reduction
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ordering.check_order_reduction_settled();

CREATE FUNCTION ordering.check_delivery_shortfall_card_settled() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    PERFORM ordering.check_shortfall_settled(NEW.shipment_id);
    RETURN NULL;
END
$$;
CREATE CONSTRAINT TRIGGER tg_delivery_shortfall_card_settled
    AFTER UPDATE OF status ON ordering.delivery_shortfall_card
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (NEW.status = 'EXECUTED' AND OLD.status <> 'EXECUTED')
    EXECUTE FUNCTION ordering.check_delivery_shortfall_card_settled();

-- The reductions in force before this migration (P7b, unmerged: none outside a test) and the make-ups carried out.
UPDATE ordering.order_shipment_line sl
   SET reduced_cartons = x.cartons
  FROM (SELECT c.shipment_id, rl.order_line_id, sum(rl.cartons) AS cartons
          FROM ordering.order_reduction_line rl
          JOIN ordering.order_reduction r ON r.id = rl.reduction_id
          JOIN ordering.delivery_shortfall_card c ON c.id = r.source_id
         WHERE r.source = 'SHORTFALL_CARD' AND r.reverted_at IS NULL
         GROUP BY c.shipment_id, rl.order_line_id) x
 WHERE sl.shipment_id = x.shipment_id AND sl.order_line_id = x.order_line_id;
UPDATE ordering.order_shipment_line sl
   SET made_up_cartons = x.cartons
  FROM (SELECT c.shipment_id, cl.order_line_id, sum(cl.missing_cartons) AS cartons
          FROM ordering.delivery_shortfall_card_line cl
          JOIN ordering.delivery_shortfall_card c ON c.id = cl.card_id
         WHERE c.status = 'EXECUTED' AND c.choice IN ('MAKE_UP_WITH_NEXT_BATCH', 'MAKE_UP_SEPARATE')
         GROUP BY c.shipment_id, cl.order_line_id) x
 WHERE sl.shipment_id = x.shipment_id AND sl.order_line_id = x.order_line_id;

-- 3. --------------------------------------------------------------------------------------------------------------------
-- Deferred to commit: the order row is written before its shipments' rows (OrderRepositoryAdapter.save), so the
-- shipments are judged where the transaction leaves them, and only while the order is still DELIVERED then.
CREATE FUNCTION ordering.check_order_delivered_settled() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM ordering.customer_order o WHERE o.id = NEW.id AND o.status = 'DELIVERED') THEN
        RETURN NULL;
    END IF;
    IF EXISTS (SELECT 1 FROM ordering.order_shipment s
                 JOIN ordering.order_shipment_line sl ON sl.shipment_id = s.id
                 JOIN ordering.order_line l ON l.id = sl.order_line_id
                WHERE s.order_id = NEW.id AND s.status = 'DELIVERED_WITH_EXCEPTIONS'
                  AND (coalesce(sl.received_cartons, 0) + sl.reduced_cartons + sl.made_up_cartons)::bigint
                      * coalesce(l.units_per_carton, 1) < sl.quantity) THEN
        RAISE EXCEPTION 'order %: a delivery with exceptions of it still misses cartons neither reduced nor made up; it '
            'is not delivered (BR-40)', NEW.order_number
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_order_delivered_settled';
    END IF;
    IF EXISTS (SELECT 1 FROM ordering.delivery_shortfall_card c
                WHERE c.order_id = NEW.id AND c.status = 'EXECUTED'
                  AND c.choice IN ('MAKE_UP_WITH_NEXT_BATCH', 'MAKE_UP_SEPARATE')
                  AND NOT EXISTS (SELECT 1 FROM ordering.order_shipment m
                                   WHERE m.id = c.make_up_shipment_id
                                     AND m.status IN ('DELIVERED', 'DELIVERED_WITH_EXCEPTIONS'))) THEN
        RAISE EXCEPTION 'order %: a make-up delivery carried out is not delivered yet; the order is not delivered '
            '(BR-40)', NEW.order_number
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_order_delivered_settled';
    END IF;
    RETURN NULL;
END
$$;
CREATE CONSTRAINT TRIGGER tg_order_delivered_settled AFTER UPDATE OF status ON ordering.customer_order
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (NEW.status = 'DELIVERED' AND OLD.status IS DISTINCT FROM 'DELIVERED')
    EXECUTE FUNCTION ordering.check_order_delivered_settled();
