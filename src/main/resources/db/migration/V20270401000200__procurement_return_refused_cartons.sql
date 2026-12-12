-- =============================================================================
-- Return receipts take back a failed shipment, or the cartons refused on a delivery with exceptions, and everything
-- goes into quarantine (kltn-docs 03 §4.2, 09 §5; delivery round P7a, data design P1a D5). Module: procurement.
--
--   1. goods_receipt_return_cartons.source - why a shipment's carton comes back: FAILED_SHIPMENT (the whole shipment
--      failed; every carton of it) or REFUSED_CARTON (the customer refused it on a delivery with exceptions - only the
--      cartons whose current outcome is REFUSED). Null on a return request's receipt. The cartons of every shipment
--      receipt written before are FAILED_SHIPMENT: until now only a shipment brought back whole had a receipt.
--   2. check_return_receipt: a shipment receipt is opened for a DELIVERY_FAILED shipment (confirming it makes the
--      shipment RETURNED, ShipmentReturns), a RETURNED one (a later trip of its goods, WF-05 Q-11), or one
--      DELIVERED_WITH_EXCEPTIONS that has refused cartons; and every receipt opened from now on names a QUARANTINE
--      area (owner, P7: all returned goods into quarantine). Receipts opened before keep their way back to the
--      dispatch areas (V20270211000200): the rule binds INSERT only, and what a receipt is against never changes.
--   3. check_return_receipt_carton: the source is named on a shipment receipt's carton and only there, never changes,
--      and agrees with the shipment - REFUSED_CARTON on a delivery with exceptions whose current outcome of that carton
--      is REFUSED, FAILED_SHIPMENT on a failed or returned shipment. ReturnReceipt.scan / ShippedCartons say it too.
-- =============================================================================

-- 1. --------------------------------------------------------------------------------------------------------------------
ALTER TABLE procurement.goods_receipt_return_cartons ADD COLUMN source varchar(16);

-- The cartons of confirmed receipts are frozen by tg_goods_receipt_return_cartons; the backfill names their source
-- only, once, with the trigger off for this statement.
ALTER TABLE procurement.goods_receipt_return_cartons DISABLE TRIGGER tg_goods_receipt_return_cartons;
UPDATE procurement.goods_receipt_return_cartons c
   SET source = 'FAILED_SHIPMENT'
  FROM procurement.goods_receipts g
 WHERE g.id = c.receipt_id AND g.return_shipment_id IS NOT NULL;
ALTER TABLE procurement.goods_receipt_return_cartons ENABLE TRIGGER tg_goods_receipt_return_cartons;

ALTER TABLE procurement.goods_receipt_return_cartons
    ADD CONSTRAINT ck_goods_receipt_return_cartons_source
        CHECK (source IS NULL OR source IN ('FAILED_SHIPMENT', 'REFUSED_CARTON'));

COMMENT ON COLUMN procurement.goods_receipt_return_cartons.source IS
    'Why a shipment''s carton came back: FAILED_SHIPMENT or REFUSED_CARTON (P7a, D5); null on a return request''s receipt';

-- 2. --------------------------------------------------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION procurement.check_return_receipt() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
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
        -- P7a (03 §4.2): a failed shipment, one received back already (a later trip, WF-05 Q-11), or the refused
        -- cartons of a delivery with exceptions.
        IF NOT (source_status IN ('DELIVERY_FAILED', 'RETURNED')
                OR (source_status = 'DELIVERED_WITH_EXCEPTIONS'
                    AND EXISTS (SELECT 1 FROM fulfillment.shipment_carton_outcome o
                                 WHERE o.shipment_id = NEW.return_shipment_id AND o.superseded_at IS NULL
                                   AND o.outcome = 'REFUSED'))) THEN
            RAISE EXCEPTION 'return receipt %: the shipment is %; goods come back from a failed shipment, or the '
                'cartons refused on a delivery with exceptions (kltn-docs 03 §4.2, 09 BR-06)', NEW.receipt_number,
                source_status USING ERRCODE = 'check_violation';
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
    -- P7a (owner): every return comes back into a QUARANTINE area. The way back to the dispatch areas
    -- (V20270211000200) is kept by the receipts opened before, which this INSERT-only rule never sees again.
    IF NEW.quarantine_location_id IS NULL THEN
        RAISE EXCEPTION 'return receipt %: returned goods come back into a QUARANTINE area (03 §4.2, BR-14)',
            NEW.receipt_number USING ERRCODE = 'check_violation';
    ELSIF NOT EXISTS (SELECT 1 FROM warehouse.storage_location s JOIN warehouse.area a ON a.location_id = s.id
                    WHERE s.id = NEW.quarantine_location_id AND s.warehouse_id = NEW.warehouse_id
                      AND a.type = 'QUARANTINE' AND s.status = 'ACTIVE' AND a.status = 'ACTIVE') THEN
        RAISE EXCEPTION 'return receipt %: goods come back into an active QUARANTINE area of its warehouse (BR-14)',
            NEW.receipt_number USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;

-- 3. --------------------------------------------------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION procurement.check_return_receipt_carton() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
DECLARE
    receipt          procurement.goods_receipts%ROWTYPE;
    pkg              RECORD;
    request_shipment UUID;
    approved         BIGINT;
    shipment_status  VARCHAR(32);
BEGIN
    SELECT * INTO receipt FROM procurement.goods_receipts WHERE id = COALESCE(NEW.receipt_id, OLD.receipt_id);
    IF receipt.receipt_type IS DISTINCT FROM 'RETURN' THEN
        RAISE EXCEPTION 'cartons are scanned on a RETURN receipt only' USING ERRCODE = 'check_violation';
    END IF;
    IF receipt.status <> 'DRAFT' THEN
        RAISE EXCEPTION 'return receipt % is %: its cartons are kept as they were confirmed', receipt.receipt_number,
            receipt.status USING ERRCODE = 'check_violation';
    END IF;
    IF TG_OP = 'DELETE' THEN
        RETURN OLD;
    END IF;
    -- A writer that says nothing of the count took the carton whole: what it was before counted_qty existed. NOT NULL
    -- is checked after this trigger, so it still refuses an explicit NULL on an update.
    IF TG_OP = 'INSERT' AND NEW.counted_qty IS NULL THEN
        NEW.counted_qty := NEW.quantity;
    END IF;
    IF TG_OP = 'INSERT' AND NEW.counted_by IS NULL THEN
        NEW.counted_by := NEW.scanned_by;
    END IF;
    IF TG_OP = 'INSERT' AND NEW.stock_entered IS NULL THEN
        NEW.stock_entered := NEW.counted_qty = NEW.quantity;
    END IF;
    -- On a draft, whether the carton will enter stock follows its count: a recount (by the service or straight in the
    -- database) moves both together, so ck_goods_receipt_return_cartons_stock_entered never sees them disagree.
    IF TG_OP = 'UPDATE' THEN
        NEW.stock_entered := NEW.counted_qty = NEW.quantity;
    END IF;
    IF TG_OP = 'UPDATE' AND (NEW.receipt_id IS DISTINCT FROM OLD.receipt_id
        OR NEW.stock_package_id IS DISTINCT FROM OLD.stock_package_id OR NEW.lpn IS DISTINCT FROM OLD.lpn
        OR NEW.sku IS DISTINCT FROM OLD.sku OR NEW.lot_number IS DISTINCT FROM OLD.lot_number
        OR NEW.quantity IS DISTINCT FROM OLD.quantity OR NEW.scanned_by IS DISTINCT FROM OLD.scanned_by
        OR NEW.source IS DISTINCT FROM OLD.source) THEN
        RAISE EXCEPTION 'return receipt %: only the condition and the count inside a scanned carton are changed',
            receipt.receipt_number USING ERRCODE = 'check_violation';
    END IF;
    -- P7a (D5): a shipment's carton says why it comes back, and agrees with the shipment; a return request's does not.
    IF TG_OP = 'INSERT' THEN
        IF receipt.return_shipment_id IS NULL THEN
            IF NEW.source IS NOT NULL THEN
                RAISE EXCEPTION 'return receipt %: carton % comes back on a return request, not as a failed or '
                    'refused shipment''s', receipt.receipt_number, NEW.lpn USING ERRCODE = 'check_violation';
            END IF;
        ELSE
            SELECT s.status INTO shipment_status FROM fulfillment.shipment s WHERE s.id = receipt.return_shipment_id;
            IF NEW.source IS NULL THEN
                RAISE EXCEPTION 'return receipt %: carton % of a shipment says why it comes back (FAILED_SHIPMENT or '
                    'REFUSED_CARTON)', receipt.receipt_number, NEW.lpn USING ERRCODE = 'check_violation';
            END IF;
            IF NEW.source = 'FAILED_SHIPMENT' AND shipment_status NOT IN ('DELIVERY_FAILED', 'RETURNED') THEN
                RAISE EXCEPTION 'return receipt %: carton % comes back as a failed shipment''s, but the shipment is %',
                    receipt.receipt_number, NEW.lpn, shipment_status USING ERRCODE = 'check_violation';
            END IF;
            IF NEW.source = 'REFUSED_CARTON' AND NOT (shipment_status = 'DELIVERED_WITH_EXCEPTIONS' AND EXISTS (
                    SELECT 1 FROM fulfillment.shipment_carton_outcome o
                      JOIN fulfillment.package p ON p.id = o.package_id
                      LEFT JOIN fulfillment.pick_line l ON l.id = p.pick_line_id
                     WHERE o.shipment_id = receipt.return_shipment_id AND o.superseded_at IS NULL
                       AND o.outcome = 'REFUSED' AND upper(coalesce(p.lpn, l.lpn)) = upper(NEW.lpn))) THEN
                RAISE EXCEPTION 'return receipt %: carton % was not refused on the delivery of its shipment (%): only '
                    'the refused cartons of a delivery with exceptions come back', receipt.receipt_number, NEW.lpn,
                    shipment_status USING ERRCODE = 'check_violation';
            END IF;
        END IF;
    END IF;
    SELECT p.lpn, i.sku, p.nominal_qty, p.counted_at, p.return_opened_at, p.return_ownership, l.lot_number,
           p.lot_id
      INTO pkg
      FROM inventory.stock_package p
      JOIN inventory.inventory_items i ON i.id = p.inventory_item_id
      LEFT JOIN inventory.stock_lot l ON l.id = p.lot_id
     WHERE p.id = NEW.stock_package_id;
    IF NOT FOUND THEN
        RETURN NEW; -- fk_goods_receipt_return_cartons_package reports it
    END IF;
    IF pkg.lpn <> NEW.lpn OR pkg.sku <> NEW.sku OR pkg.counted_at IS NULL OR pkg.nominal_qty IS DISTINCT FROM NEW.quantity
       OR pkg.lot_id IS NULL OR pkg.lot_number IS DISTINCT FROM NEW.lot_number THEN
        RAISE EXCEPTION 'return receipt %: carton % is named as it was shipped - its LPN, SKU, count and lot (BR-03)',
            receipt.receipt_number, NEW.lpn USING ERRCODE = 'check_violation';
    END IF;
    IF TG_OP = 'INSERT' AND pkg.return_opened_at IS NOT NULL THEN
        RAISE EXCEPTION 'return receipt %: carton % came back opened on an earlier return receipt (WF-05 Q-18)',
            receipt.receipt_number, NEW.lpn USING ERRCODE = 'check_violation';
    END IF;
    IF TG_OP = 'INSERT' AND pkg.return_ownership IN ('CUSTOMER_HELD', 'CUSTOMER_DESTROYED') THEN
        RAISE EXCEPTION 'return receipt %: carton % is the customer''s, held for them or destroyed on their behalf '
            '(WF-05 Q-4)', receipt.receipt_number, NEW.lpn USING ERRCODE = 'check_violation';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM fulfillment.pick_line l JOIN fulfillment.pick k ON k.id = l.pick_id
                    WHERE k.order_id = receipt.customer_order_id AND l.lpn = NEW.lpn
                      AND l.picked_qty > l.put_back_qty) THEN
        RAISE EXCEPTION 'return receipt %: carton % was not shipped on its order (BR-14)', receipt.receipt_number,
            NEW.lpn USING ERRCODE = 'check_violation';
    END IF;
    IF receipt.return_request_id IS NOT NULL THEN
        IF TG_OP = 'INSERT' THEN
            -- WF-05 TH-1: a return against a delivery takes back that delivery's cartons only.
            SELECT r.shipment_id INTO request_shipment FROM ordering.return_request r
             WHERE r.id = receipt.return_request_id;
            IF request_shipment IS NOT NULL AND NOT EXISTS (
                    SELECT 1 FROM fulfillment.package p JOIN fulfillment.pick_line l ON l.id = p.pick_line_id
                     WHERE p.shipment_id = request_shipment AND p.status = 'LABELED' AND l.lpn = NEW.lpn) THEN
                RAISE EXCEPTION 'return receipt %: carton % was not delivered on the shipment the return is against',
                    receipt.receipt_number, NEW.lpn USING ERRCODE = 'check_violation';
            END IF;
        END IF;
        -- WF-05 Q-11 (BE-22, M3, L6): only goods the return approved, and never above it - on the scan and on a
        -- recount alike. Units beyond are the customer's, kept in custody on the return request.
        IF TG_OP = 'INSERT' OR NEW.counted_qty > OLD.counted_qty THEN
            approved := procurement.return_units_approved(receipt.return_request_id, NEW.sku);
            IF approved = 0 OR procurement.return_units_received(receipt.return_request_id, NEW.sku, NEW.id, NULL)
                               + NEW.counted_qty > approved THEN
                RAISE EXCEPTION 'return receipt %: carton % holds % the return did not approve, or more of it than is '
                    'still to come back: it is kept in custody on the return request (WF-05 Q-11)',
                    receipt.receipt_number, NEW.lpn, NEW.sku USING ERRCODE = 'check_violation';
            END IF;
        END IF;
    END IF;
    RETURN NEW;
END
$$;
