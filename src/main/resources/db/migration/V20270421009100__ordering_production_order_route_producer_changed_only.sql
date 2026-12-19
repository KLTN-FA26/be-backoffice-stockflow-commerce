-- Quote rework 18/12, review: tg_production_order_route_producer (V20270421003100) was meant to judge a production
-- order when it is written or its producer changes, "never again afterwards". It fired AFTER UPDATE OF producer_id,
-- and Hibernate writes every column of a row it updates, so every later save of the order (accepted, started,
-- received, closed) judged it again against the route as it is then. A route change may move a line whose production
-- orders are RECEIVED or CLOSED (RouteChangeService refuses only SENT ... PARTIALLY_RECEIVED and cancels the DRAFT
-- ones), so the next save of such an order - closing it - would fail at commit.
--
-- Now: judged when inserted, and on an update only when the producer really changes. Same function, same name for the
-- insert trigger (the error names it).

DROP TRIGGER tg_production_order_route_producer ON ordering.production_order;

CREATE CONSTRAINT TRIGGER tg_production_order_route_producer
    AFTER INSERT
    ON ordering.production_order
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
EXECUTE FUNCTION ordering.check_production_order_route_producer();

CREATE CONSTRAINT TRIGGER tg_production_order_route_producer_changed
    AFTER UPDATE OF producer_id
    ON ordering.production_order
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
    WHEN (OLD.producer_id IS DISTINCT FROM NEW.producer_id)
EXECUTE FUNCTION ordering.check_production_order_route_producer();
