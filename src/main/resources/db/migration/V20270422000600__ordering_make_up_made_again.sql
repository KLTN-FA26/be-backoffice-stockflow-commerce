-- A make-up delivery's carton is made again whenever the warehouse loses it before it leaves (issues #689 and #690; owner
-- 2026-12-22), as many times as it takes:
--   1. delivery_shortfall_card_hold.carton_removed_at: the carton of the hold was removed at the check station, or out of a
--      shipment cancelled before dispatch. The hold is kept - the carton is put back through it - but the make-up lacks
--      that carton again, as delivery_batch_hold loses its row for a delivery batch.
--   2. production_order.lost_cartons_note / lost_cartons_confirmed_at: cartons a count did not find may turn up again, so they are
--      printed again only once the coordinator confirms, with why, that they are gone.
--   3. check_production_order_make_up_cartons: a carton more for each written off for another reason than damage, once a
--      production order of the card carries such a note - cancelled since or not: what it says of the cartons stays true,
--      and another order may count on it. It counts every write-off, found again or not: a carton found once
--      its replacement was ordered must not stop that order from being received. ProductionOrderService.makeUpLacking,
--      which decides what is drawn up, sent or edited, leaves out the ones found.

-- 1. --------------------------------------------------------------------------------------------------------------------------
ALTER TABLE ordering.delivery_shortfall_card_hold ADD COLUMN carton_removed_at TIMESTAMPTZ;
COMMENT ON COLUMN ordering.delivery_shortfall_card_hold.carton_removed_at IS
    'When its picked carton was removed from the make-up (check station, or a shipment cancelled before dispatch): the make-up lacks it again; null otherwise.';

CREATE OR REPLACE FUNCTION ordering.check_delivery_shortfall_card_hold() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
BEGIN
    IF TG_OP = 'UPDATE' AND OLD.carton_removed_at IS NULL AND NEW.carton_removed_at IS NOT NULL
        AND (NEW.reservation_id, NEW.card_id, NEW.order_line_id, NEW.created_at)
            = (OLD.reservation_id, OLD.card_id, OLD.order_line_id, OLD.created_at) THEN
        RETURN NEW;
    END IF;
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'hold % of shortfall card %: holds are recorded, not changed', OLD.reservation_id, OLD.card_id
            USING ERRCODE = 'check_violation';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM ordering.delivery_shortfall_card c
                     JOIN ordering.delivery_shortfall_card_line l ON l.card_id = c.id
                    WHERE c.id = NEW.card_id AND l.order_line_id = NEW.order_line_id AND c.status = 'EXECUTED'
                      AND c.choice IN ('MAKE_UP_WITH_NEXT_BATCH', 'MAKE_UP_SEPARATE')) THEN
        RAISE EXCEPTION 'hold % of shortfall card %: the card is not a make-up carried out of line %',
            NEW.reservation_id, NEW.card_id, NEW.order_line_id USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;

-- 2. --------------------------------------------------------------------------------------------------------------------------
ALTER TABLE ordering.production_order
    ADD COLUMN lost_cartons_note VARCHAR(500),
    ADD COLUMN lost_cartons_confirmed_at TIMESTAMPTZ,
    ADD CONSTRAINT ck_production_order_lost_cartons CHECK (
        (lost_cartons_note IS NULL) = (lost_cartons_confirmed_at IS NULL)
        AND (lost_cartons_note IS NULL OR (kind = 'MAKE_UP' AND btrim(lost_cartons_note) <> '')));
COMMENT ON COLUMN ordering.production_order.lost_cartons_note IS
    'MAKE_UP: why the coordinator is sure the lost cartons it makes again will not be found; null when it makes none.';
COMMENT ON COLUMN ordering.production_order.lost_cartons_confirmed_at IS
    'When they confirmed it: a carton lost later needs a confirmation of its own.';

-- 3. --------------------------------------------------------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION ordering.check_production_order_make_up_cartons() RETURNS trigger
    LANGUAGE plpgsql AS
$$
DECLARE
    the_order UUID;
    po        RECORD;
    over      TEXT;
BEGIN
    IF TG_TABLE_NAME = 'production_order' THEN
        the_order := NEW.id;
    ELSE
        the_order := NEW.production_order_id;
    END IF;
    SELECT p.code, p.shortfall_card_id,
           EXISTS (SELECT 1 FROM ordering.production_order o
                    WHERE o.shortfall_card_id = p.shortfall_card_id AND o.lost_cartons_note IS NOT NULL) AS lost_confirmed
      INTO po FROM ordering.production_order p WHERE p.id = the_order;
    IF po.shortfall_card_id IS NULL THEN
        RETURN NULL;
    END IF;
    SELECT string_agg(format('%s: %s carton(s), %s missing', made.sku, made.cartons, made.missing), '; ')
      INTO over
      FROM (SELECT l.sku, sum(CASE p.status WHEN 'CANCELLED' THEN 0 WHEN 'CLOSED' THEN l.received_cartons
                                            ELSE l.cartons END) AS cartons,
                   coalesce(max(cl.missing_cartons), 0)
                       + (SELECT count(*)
                            FROM ordering.delivery_shortfall_card c
                            JOIN warehouse.storage_location sl ON sl.warehouse_id = c.make_up_warehouse_id
                            JOIN inventory.stock_adjustment a ON a.location_code = sl.location_code
                           WHERE c.id = po.shortfall_card_id AND a.sku = l.sku
                             AND (a.reason_code = 'DAMAGED' OR po.lost_confirmed)
                             AND a.status = 'POSTED' AND a.direction = 'WRITE_OFF'
                             AND a.posted_at >= c.executed_at) AS missing
              FROM ordering.production_order p
              JOIN ordering.production_order_line l ON l.production_order_id = p.id
              LEFT JOIN ordering.delivery_shortfall_card_line cl
                     ON cl.card_id = p.shortfall_card_id AND cl.order_line_id = l.order_line_id
             WHERE p.shortfall_card_id = po.shortfall_card_id
             GROUP BY l.order_line_id, l.sku) made
     WHERE made.cartons > made.missing;
    IF over IS NOT NULL THEN
        RAISE EXCEPTION 'production order %: the production orders of a make-up make no more cartons than its card misses and were written off since (lost ones once confirmed): %',
            po.code, over USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END;
$$;
