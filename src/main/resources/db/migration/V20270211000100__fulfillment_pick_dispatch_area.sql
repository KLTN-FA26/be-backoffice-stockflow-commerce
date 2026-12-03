-- WF-05 redelivery (team decision 2026-12-02): goods a carrier brings back for a reason Sales decide go back to the
-- dispatch area they left from, carton by carton - not into quarantine. Until now nothing recorded which DISPATCH area
-- a carton left from: a pick deducts the carton from its bin (stock_movement PICK, to_location_code NULL by
-- ck_stock_movement_shape) and the carton keeps that bin as its last place, while the picker brings it to "the
-- warehouse's dispatch area" - the first usable one by code, the very rule the pick route starts from
-- (PickListService.dispatchAreaOf). A warehouse may have several (the demo's DNI has two).
--
-- The task records it now: fulfillment.pick.dispatch_location_code, written when the task's first carton leaves stock
-- for dispatch (a DISPATCH task's scan, or a STAGING task's move to dispatch) and never changed after. A carton's
-- origin is its last pick line's task's area (ShippedCartonQueries), so cartons of one order that left from different
-- areas keep their own.
--
-- Backfill: a task that already took cartons is given the area the same rule named - the warehouse's DISPATCH area,
-- active ones first, then by code. A warehouse with no DISPATCH area keeps NULL, and a return of such a carton is
-- refused with RETURN_DISPATCH_ORIGIN_UNKNOWN rather than guessed.

ALTER TABLE fulfillment.pick ADD COLUMN dispatch_location_code VARCHAR(64);

ALTER TABLE fulfillment.pick ADD CONSTRAINT fk_pick_dispatch_location FOREIGN KEY (dispatch_location_code)
    REFERENCES warehouse.storage_location (location_code) ON DELETE RESTRICT;

COMMENT ON COLUMN fulfillment.pick.dispatch_location_code IS
    'The DISPATCH area this task''s cartons were brought to when they left stock; where a carrier''s return of them '
    'for a reason Sales decide goes back to (WF-05, team decision 2026-12-02). Written once.';

CREATE OR REPLACE FUNCTION fulfillment.check_pick_dispatch_area() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF TG_OP = 'UPDATE' AND OLD.dispatch_location_code IS NOT NULL
       AND NEW.dispatch_location_code IS DISTINCT FROM OLD.dispatch_location_code THEN
        RAISE EXCEPTION 'pick %: the dispatch area its cartons left from is written once', NEW.id
            USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.dispatch_location_code IS NOT NULL
       AND (TG_OP = 'INSERT' OR NEW.dispatch_location_code IS DISTINCT FROM OLD.dispatch_location_code)
       AND NOT EXISTS (SELECT 1
                         FROM warehouse.storage_location l
                         JOIN warehouse.area a ON a.location_id = l.id
                        WHERE l.location_code = NEW.dispatch_location_code
                          AND l.warehouse_id = NEW.warehouse_id
                          AND a.type = 'DISPATCH') THEN
        RAISE EXCEPTION 'pick % names % as its dispatch area; it is not a DISPATCH area of warehouse %', NEW.id,
            NEW.dispatch_location_code, NEW.warehouse_id USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_pick_dispatch_area BEFORE INSERT OR UPDATE OF dispatch_location_code ON fulfillment.pick
    FOR EACH ROW EXECUTE FUNCTION fulfillment.check_pick_dispatch_area();

UPDATE fulfillment.pick k
   SET dispatch_location_code = (SELECT l.location_code
                                   FROM warehouse.storage_location l
                                   JOIN warehouse.area a ON a.location_id = l.id
                                  WHERE l.warehouse_id = k.warehouse_id AND a.type = 'DISPATCH'
                                  ORDER BY (l.status = 'ACTIVE' AND a.status = 'ACTIVE') DESC, l.location_code
                                  LIMIT 1)
 WHERE k.dispatch_location_code IS NULL
   AND EXISTS (SELECT 1 FROM fulfillment.pick_line l WHERE l.pick_id = k.id AND l.consumed_at IS NOT NULL);
