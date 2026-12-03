-- WF-05 redelivery (team decision 2026-12-03, kltn-docs 05, D117): goods a carrier brought back for a reason Sales
-- decide are not put away any more. They wait in the dispatch area they came back to until they are delivered again;
-- the warehouse sends a damaged carton into quarantine at the receipt, and what Sales terminate goes into quarantine
-- then - from there the warehouse manager releases it to a bin (QUARANTINE_RELEASE) or writes it off, as for any
-- quarantined carton. The optional CARRIER_RETURN putaway of V20270211000400 is withdrawn:
--
-- 1. a CARRIER_RETURN carton still on a putaway cart is taken off (RETURNED, the bin space it held given back) and every
--    open CARRIER_RETURN task is cancelled - the carton stays where it stands;
-- 2. no CARRIER_RETURN task is opened again. The constant stays for the rows that carry it (history).

UPDATE warehouse.putaway_trip_item i
   SET status = 'RETURNED',
       hold_released_at = CASE WHEN i.assigned_location_id IS NOT NULL THEN COALESCE(i.hold_released_at, NOW()) END,
       last_modified_at = NOW(), last_modified_by = 'flyway'
  FROM warehouse.putaway_task t
 WHERE t.id = i.putaway_task_id AND t.source = 'CARRIER_RETURN' AND i.status = 'ON_CART';

UPDATE warehouse.putaway_task
   SET status = 'CANCELLED', last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE source = 'CARRIER_RETURN' AND status IN ('PENDING', 'IN_PROGRESS');

CREATE OR REPLACE FUNCTION warehouse.refuse_carrier_return_putaway() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    RAISE EXCEPTION 'a carrier''s return is not put away: it waits at dispatch to be delivered again or goes into '
        'quarantine (WF-05, 2026-12-03)' USING ERRCODE = 'check_violation';
END
$$;

CREATE TRIGGER tg_putaway_task_no_carrier_return
    BEFORE INSERT ON warehouse.putaway_task
    FOR EACH ROW WHEN (NEW.source = 'CARRIER_RETURN')
    EXECUTE FUNCTION warehouse.refuse_carrier_return_putaway();
