-- WF-05 redelivery (team decision 2026-12-02; kltn-docs 03 §4.2, 17 §4.15 as amended): quarantine is for goods that
-- are faulty, to be isolated or destroyed - not for sound goods waiting to be delivered again. A return receipt of a
-- shipment the carrier brought back for a reason Sales decide (any but LOST / DAMAGED, or none) therefore names no
-- quarantine area: each carton goes back, AVAILABLE, to the DISPATCH area it left from
-- (fulfillment.pick.dispatch_location_code, V20270211000100), where it may stay until it is delivered again or be put
-- away by a putaway task (source CARRIER_RETURN, V20270211000400). A return request's receipt and a carrier's
-- LOST / DAMAGED return still come back into a QUARANTINE area, as before.

ALTER TABLE procurement.goods_receipts DROP CONSTRAINT ck_goods_receipts_return_source;
ALTER TABLE procurement.goods_receipts ADD CONSTRAINT ck_goods_receipts_return_source CHECK (
    CASE
        WHEN receipt_type = 'RETURN' THEN customer_order_id IS NOT NULL
            AND (quarantine_location_id IS NOT NULL OR return_shipment_id IS NOT NULL)
            AND num_nonnulls(return_shipment_id, return_request_id) = 1 AND production_order_id IS NULL
        ELSE customer_order_id IS NULL AND quarantine_location_id IS NULL AND return_shipment_id IS NULL
            AND return_request_id IS NULL
    END);

COMMENT ON COLUMN procurement.goods_receipts.quarantine_location_id IS
    'RETURN: the QUARANTINE area the cartons go into (kltn-docs 03 BR-14); NULL for a carrier''s return for a reason '
    'Sales decide, whose cartons go back to the dispatch areas they left from (WF-05, 2026-12-02).';

CREATE OR REPLACE FUNCTION procurement.check_return_receipt() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    source_order     UUID;
    source_status    VARCHAR(32);
    source_warehouse UUID;
    source_decided   TIMESTAMPTZ;
    source_required  BOOLEAN;
BEGIN
    IF TG_OP = 'UPDATE' THEN
        IF NEW.receipt_type IS DISTINCT FROM OLD.receipt_type
            OR NEW.customer_order_id IS DISTINCT FROM OLD.customer_order_id
            OR NEW.return_shipment_id IS DISTINCT FROM OLD.return_shipment_id
            OR NEW.return_request_id IS DISTINCT FROM OLD.return_request_id
            OR NEW.quarantine_location_id IS DISTINCT FROM OLD.quarantine_location_id THEN
            RAISE EXCEPTION 'return receipt %: what it is against and where its goods go do not change',
                OLD.receipt_number USING ERRCODE = 'check_violation';
        END IF;
        RETURN NEW;
    END IF;
    IF NEW.return_shipment_id IS NOT NULL THEN
        SELECT s.order_id, s.status, s.warehouse_id INTO source_order, source_status, source_warehouse
          FROM fulfillment.shipment s WHERE s.id = NEW.return_shipment_id;
        IF NOT FOUND THEN
            RETURN NEW; -- fk_goods_receipts_return_shipment reports it
        END IF;
        IF source_status <> 'RETURNED' THEN
            RAISE EXCEPTION 'return receipt %: the shipment is %, not RETURNED (kltn-docs 09 BR-06)',
                NEW.receipt_number, source_status USING ERRCODE = 'check_violation';
        END IF;
    ELSE
        SELECT r.order_id, r.status, o.warehouse_id, r.decided_at, r.return_required
          INTO source_order, source_status, source_warehouse, source_decided, source_required
          FROM ordering.return_request r JOIN ordering.customer_order o ON o.id = r.order_id
         WHERE r.id = NEW.return_request_id;
        IF NOT FOUND THEN
            RETURN NEW; -- fk_goods_receipts_return_request reports it
        END IF;
        -- ReturnRequest.receiptOpenable: approved, and its money not settled yet.
        IF NOT (source_status IN ('AWAITING_RETURN', 'RECEIVED', 'SETTLEMENT_PENDING', 'EXPIRED')
                OR (source_status = 'CANCELLED' AND source_decided IS NOT NULL AND source_required IS TRUE)) THEN
            RAISE EXCEPTION 'return receipt %: the return request is %; its goods are received while it is approved '
                'and its refund not settled (WF-05 Q-11)', NEW.receipt_number, source_status
                USING ERRCODE = 'check_violation';
        END IF;
    END IF;
    IF source_order IS DISTINCT FROM NEW.customer_order_id THEN
        RAISE EXCEPTION 'return receipt %: its order is not the order of the shipment or return request',
            NEW.receipt_number USING ERRCODE = 'check_violation';
    END IF;
    IF source_warehouse IS DISTINCT FROM NEW.warehouse_id THEN
        RAISE EXCEPTION 'return receipt %: goods come back to the warehouse they left from (kltn-docs 03 §4.2)',
            NEW.receipt_number USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.quarantine_location_id IS NULL THEN
        -- WF-05 redelivery (team decision 2026-12-02): a carrier's return for a reason Sales decide - any but the
        -- carrier's own LOST / DAMAGED, or none - goes back carton by carton to the dispatch area each left from.
        IF NEW.return_shipment_id IS NULL OR EXISTS (SELECT 1 FROM fulfillment.shipment s
                                                      WHERE s.id = NEW.return_shipment_id
                                                        AND s.failure_reason IN ('LOST', 'DAMAGED')) THEN
            RAISE EXCEPTION 'return receipt %: only a carrier''s return for a reason Sales decide goes back to the '
                'dispatch areas its cartons left from; anything else comes back into a QUARANTINE area (BR-14)',
                NEW.receipt_number USING ERRCODE = 'check_violation';
        END IF;
    ELSIF NOT EXISTS (SELECT 1 FROM warehouse.storage_location s JOIN warehouse.area a ON a.location_id = s.id
                    WHERE s.id = NEW.quarantine_location_id AND s.warehouse_id = NEW.warehouse_id
                      AND a.type = 'QUARANTINE' AND s.status = 'ACTIVE' AND a.status = 'ACTIVE') THEN
        RAISE EXCEPTION 'return receipt %: goods come back into an active QUARANTINE area of its warehouse (BR-14)',
            NEW.receipt_number USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;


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

