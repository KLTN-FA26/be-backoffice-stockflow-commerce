-- Quote rework 18/12 (decision 7): a production order of an order born from a pricing request goes to the producer the
-- locked route gives its lines. ProductionOrderService (ProductionOrderRoutes) refuses anything else; this states the
-- same rule in the database, so a row written past the service cannot name another producer.
--
-- Judged at commit (constraint triggers, deferred): the order is inserted before its lines, and a route change cancels
-- the DRAFT orders it concerns before it moves the route, all in one transaction.
--
-- Judged when a production order is written, or its producer changes, or a line is added - never again afterwards: a
-- route changed later does not make an order of before wrong (a change is refused once an order was sent, and the
-- DRAFT ones are cancelled with it). A CANCELLED order is not judged. A MAKE_UP (shortfall_card_id) is not judged
-- here: it follows its card and may be drawn for lines the route gives to several producers.
-- Lines that name no pricing request line (orders of before the rework) are free, as they were.

CREATE FUNCTION ordering.check_production_order_route_producer() RETURNS trigger
    LANGUAGE plpgsql
AS
$$
DECLARE
    production ordering.production_order%ROWTYPE;
    wrong      RECORD;
BEGIN
    IF TG_TABLE_NAME = 'production_order_line' THEN
        SELECT * INTO production FROM ordering.production_order p WHERE p.id = NEW.production_order_id;
    ELSE
        SELECT * INTO production FROM ordering.production_order p WHERE p.id = NEW.id;
    END IF;
    IF NOT FOUND OR production.status = 'CANCELLED' OR production.shortfall_card_id IS NOT NULL THEN
        RETURN NULL;
    END IF;

    SELECT pl.sku, rl.producer_id
      INTO wrong
      FROM ordering.production_order_line pl
               JOIN ordering.order_line ol ON ol.id = pl.order_line_id
               JOIN ordering.pricing_request_line rql ON rql.id = ol.pricing_request_line_id
               JOIN ordering.pricing_request rq ON rq.id = rql.pricing_request_id
               JOIN ordering.pricing_request_route_line rl
                    ON rl.route_id = rq.current_route_id AND rl.pricing_request_line_id = rql.id
     WHERE pl.production_order_id = production.id
       AND rl.producer_id <> production.producer_id
     LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'production order %: SKU % goes to producer % by the locked route, not to %',
            production.id, wrong.sku, wrong.producer_id, production.producer_id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_production_order_route_producer';
    END IF;
    RETURN NULL;
END
$$;

COMMENT ON FUNCTION ordering.check_production_order_route_producer() IS 'Quote rework 18/12: a live production order names the producer the current route of the pricing request gives each of its lines; judged at commit when the order or a line is written.';

CREATE CONSTRAINT TRIGGER tg_production_order_route_producer
    AFTER INSERT OR UPDATE OF producer_id
    ON ordering.production_order
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
EXECUTE FUNCTION ordering.check_production_order_route_producer();

CREATE CONSTRAINT TRIGGER tg_production_order_line_route_producer
    AFTER INSERT
    ON ordering.production_order_line
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
EXECUTE FUNCTION ordering.check_production_order_route_producer();
