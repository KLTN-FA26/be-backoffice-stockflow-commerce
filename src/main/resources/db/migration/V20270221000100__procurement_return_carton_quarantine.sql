-- WF-05 redelivery (team decision 2026-12-03): a carrier's return for a reason Sales decide goes back to the dispatch
-- areas its cartons left from (V20270211000200) - and the warehouse sends a carton it finds damaged into a QUARANTINE
-- area instead, chosen per carton on the receipt (kltn-docs 03 §4.2, D117). Nothing of such a return is put away any
-- more (V20270221000200): a carton waits at dispatch to be delivered again, or goes into quarantine.
--
-- 1. goods_receipt_return_cartons.quarantine_location_id: the area chosen for that carton; NULL - back to its dispatch
--    area. Only on a receipt that names no quarantine area of its own (a return request's, and a LOST / DAMAGED
--    return's, cartons all go into the receipt's area), and only an active QUARANTINE area of the receipt's warehouse.
-- 2. check_return_receipt_closed: such a carton is received into its chosen area.

ALTER TABLE procurement.goods_receipt_return_cartons
    ADD COLUMN quarantine_location_id UUID,
    ADD CONSTRAINT fk_goods_receipt_return_cartons_quarantine FOREIGN KEY (quarantine_location_id)
        REFERENCES warehouse.storage_location (id);

COMMENT ON COLUMN procurement.goods_receipt_return_cartons.quarantine_location_id IS
    'WF-05 2026-12-03: the QUARANTINE area the warehouse chose for this damaged carton of a carrier''s return that '
    'otherwise goes back to the dispatch areas; NULL - back to the dispatch area it left from.';

CREATE OR REPLACE FUNCTION procurement.check_return_carton_quarantine() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    the_receipt RECORD;
BEGIN
    SELECT g.receipt_number, g.warehouse_id, g.quarantine_location_id, g.return_shipment_id INTO the_receipt
      FROM procurement.goods_receipts g WHERE g.id = NEW.receipt_id;
    IF the_receipt.quarantine_location_id IS NOT NULL OR the_receipt.return_shipment_id IS NULL THEN
        RAISE EXCEPTION 'return receipt %: every carton goes into its quarantine area; one is sent there on its own only '
            'on a carrier''s return that goes back to the dispatch areas', the_receipt.receipt_number
            USING ERRCODE = 'check_violation';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM warehouse.storage_location s JOIN warehouse.area a ON a.location_id = s.id
                    WHERE s.id = NEW.quarantine_location_id AND s.warehouse_id = the_receipt.warehouse_id
                      AND a.type = 'QUARANTINE' AND s.status = 'ACTIVE' AND a.status = 'ACTIVE') THEN
        RAISE EXCEPTION 'return receipt %: carton % goes into an active QUARANTINE area of its warehouse',
            the_receipt.receipt_number, NEW.lpn USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.counted_qty < NEW.quantity THEN
        RAISE EXCEPTION 'return receipt %: carton % came back opened and goes into no stock, so into no quarantine',
            the_receipt.receipt_number, NEW.lpn USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_goods_receipt_return_carton_quarantine
    BEFORE INSERT OR UPDATE OF quarantine_location_id, counted_qty ON procurement.goods_receipt_return_cartons
    FOR EACH ROW WHEN (NEW.quarantine_location_id IS NOT NULL)
    EXECUTE FUNCTION procurement.check_return_carton_quarantine();

CREATE OR REPLACE FUNCTION procurement.check_return_receipt_closed() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    area_code VARCHAR(64);
    cartons   BIGINT;
    entered   BIGINT;
    loose     BIGINT;
    received  BIGINT;
    missing   TEXT;
    unmarked  TEXT;
    unowned   TEXT;
BEGIN
    SELECT location_code INTO area_code FROM warehouse.storage_location WHERE id = NEW.quarantine_location_id;
    SELECT count(*), count(*) FILTER (WHERE stock_entered) INTO cartons, entered
      FROM procurement.goods_receipt_return_cartons WHERE receipt_id = NEW.id;
    SELECT count(*) INTO loose FROM procurement.goods_receipt_return_loose_lines WHERE receipt_id = NEW.id;
    IF cartons = 0 AND loose = 0 THEN
        RAISE EXCEPTION 'return receipt % is closed with nothing received', NEW.receipt_number
            USING ERRCODE = 'check_violation';
    END IF;
    SELECT string_agg(c.lpn, ', ' ORDER BY c.lpn) INTO missing
      FROM procurement.goods_receipt_return_cartons c
     WHERE c.receipt_id = NEW.id AND c.stock_entered
       AND NOT EXISTS (SELECT 1 FROM inventory.stock_movement m
                        WHERE m.reference_type = 'GOODS_RECEIPT' AND m.reference_id = NEW.id
                          AND m.stock_package_id = c.stock_package_id
                          -- WF-05 redelivery (2026-12-02): with no quarantine area, each carton into the dispatch
                          -- area its last pick for the order brought it to.
                          AND m.to_location_code = COALESCE(area_code,
                              -- 2026-12-03: or the quarantine area the warehouse chose for the carton
                              (SELECT q.location_code FROM warehouse.storage_location q
                                WHERE q.id = c.quarantine_location_id),
                              (SELECT k.dispatch_location_code
                                 FROM fulfillment.pick_line l JOIN fulfillment.pick k ON k.id = l.pick_id
                                WHERE k.order_id = NEW.customer_order_id AND l.lpn = c.lpn
                                  AND l.consumed_at IS NOT NULL
                                ORDER BY l.consumed_at DESC, l.id DESC LIMIT 1)));
    IF missing IS NOT NULL THEN
        RAISE EXCEPTION 'return receipt % is closed but carton(s) % were not received into %', NEW.receipt_number,
            missing, COALESCE(area_code, 'the dispatch areas they left from') USING ERRCODE = 'check_violation';
    END IF;
    -- Loose units and opened cartons have no stock entry: only the cartons that entered stock are in the ledger.
    SELECT count(*) INTO received FROM inventory.stock_movement
     WHERE reference_type = 'GOODS_RECEIPT' AND reference_id = NEW.id;
    IF received <> entered THEN
        RAISE EXCEPTION 'return receipt % puts % carton(s) into stock but the ledger received %', NEW.receipt_number,
            entered, received USING ERRCODE = 'check_violation';
    END IF;
    -- WF-05 Q-18: an opened carton stays out of stock, and is marked so it is never taken back again.
    SELECT string_agg(c.lpn, ', ' ORDER BY c.lpn) INTO unmarked
      FROM procurement.goods_receipt_return_cartons c
      JOIN inventory.stock_package p ON p.id = c.stock_package_id
     WHERE c.receipt_id = NEW.id AND NOT c.stock_entered
       AND (p.return_opened_at IS NULL OR p.status <> 'CONSUMED');
    IF unmarked IS NOT NULL THEN
        RAISE EXCEPTION 'return receipt %: opened carton(s) % are not kept out of stock as opened', NEW.receipt_number,
            unmarked USING ERRCODE = 'check_violation';
    END IF;
    -- WF-05 Q-4 (H1): a sealed carton of a return request waits for its refund decision; one a carrier brought back is
    -- the company's.
    SELECT string_agg(c.lpn, ', ' ORDER BY c.lpn) INTO unowned
      FROM procurement.goods_receipt_return_cartons c
      JOIN inventory.stock_package p ON p.id = c.stock_package_id
     WHERE c.receipt_id = NEW.id AND c.stock_entered
       AND (CASE WHEN NEW.return_request_id IS NULL THEN p.return_ownership IS NOT NULL
                 ELSE p.return_request_id IS DISTINCT FROM NEW.return_request_id
                      OR p.return_ownership IS DISTINCT FROM 'PENDING' END);
    IF unowned IS NOT NULL THEN
        RAISE EXCEPTION 'return receipt %: carton(s) % do not wait for the return''s refund decision as they came back '
            '(WF-05 Q-4)', NEW.receipt_number, unowned USING ERRCODE = 'check_violation';
    END IF;
    -- WF-05 Q-18 add-on: a receipt with an opened carton or a loose line is confirmed by someone who counted nothing
    -- on it.
    IF (loose > 0 OR EXISTS (SELECT 1 FROM procurement.goods_receipt_return_cartons c
                              WHERE c.receipt_id = NEW.id AND c.counted_qty < c.quantity))
       AND (EXISTS (SELECT 1 FROM procurement.goods_receipt_return_cartons c
                     WHERE c.receipt_id = NEW.id AND NEW.confirmed_by IN (c.scanned_by, c.counted_by))
            OR EXISTS (SELECT 1 FROM procurement.goods_receipt_return_loose_lines l
                        WHERE l.receipt_id = NEW.id AND l.recorded_by = NEW.confirmed_by)) THEN
        RAISE EXCEPTION 'return receipt %: confirmed by who counted it; a receipt with opened cartons or loose units is '
            'confirmed by someone else (WF-05 Q-18)', NEW.receipt_number USING ERRCODE = 'check_violation';
    END IF;
    -- WF-05 BE-23: the return is told the draft is closed in the same transaction.
    IF NEW.return_request_id IS NOT NULL AND EXISTS (SELECT 1 FROM ordering.return_request r
                                                      WHERE r.id = NEW.return_request_id
                                                        AND r.open_draft_receipt_id = NEW.id) THEN
        RAISE EXCEPTION 'return receipt % is closed but its return still counts it as an open draft',
            NEW.receipt_number USING ERRCODE = 'check_violation';
    END IF;
    -- WF-05 M1: and it has taken the receipt's goods, in the same transaction - never after a commit a refund decision
    -- could slip into.
    IF NEW.return_request_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM ordering.return_request_receipt t
                                                          WHERE t.goods_receipt_id = NEW.id
                                                            AND t.return_request_id = NEW.return_request_id) THEN
        RAISE EXCEPTION 'return receipt % is closed but its return has not taken its goods', NEW.receipt_number
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END
$$;
