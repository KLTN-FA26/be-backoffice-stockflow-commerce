-- WF-05 redelivery (team decision 2026-12-02): a return receipt brings each carton back whole, one RECEIPT line per
-- carton - into QUARANTINE as before, or AVAILABLE into the dispatch area it left from for a carrier's return Sales
-- decide (V20270207000200). Stock in a DISPATCH area is on no pickable location, so it is in no promise and no
-- allocation (PickableStock): goods held back for an order ON_HOLD are not offered to another order.

ALTER TABLE inventory.stock_movement DROP CONSTRAINT ck_stock_movement_return_receipt;
ALTER TABLE inventory.stock_movement ADD CONSTRAINT ck_stock_movement_return_receipt CHECK (
    reference_type <> 'GOODS_RECEIPT'
    OR (movement_type = 'RECEIPT' AND stock_package_id IS NOT NULL AND to_status IN ('QUARANTINE', 'AVAILABLE')));

COMMENT ON CONSTRAINT ck_stock_movement_return_receipt ON inventory.stock_movement IS
    'Kltn-docs 03 BR-14: a return receipt brings each carton back whole, one RECEIPT line per carton - into QUARANTINE, '
    'or AVAILABLE into the dispatch area it left from for a carrier''s return Sales decide (WF-05, 2026-12-02).';
