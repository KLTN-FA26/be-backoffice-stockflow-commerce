-- WF-05 redelivery (team decision 2026-12-02): a carton a carrier brought back for a reason Sales decide waits AVAILABLE
-- in the dispatch area it left from (V20270211000200). Putting it away is optional - it may stay there until it is
-- delivered again - so its task is opened with the receipt and waits PENDING until a warehouse manager puts it on a
-- putaway trip (05 §4.5). Like a quarantine release it names no receipt line; the order it came back for is read from
-- the carton's ledger (its GOODS_RECEIPT line).

ALTER TABLE warehouse.putaway_task DROP CONSTRAINT ck_putaway_task_source;
ALTER TABLE warehouse.putaway_task ADD CONSTRAINT ck_putaway_task_source CHECK (
    (source = 'RECEIPT' AND goods_receipt_line_id IS NOT NULL)
    OR (source IN ('QUARANTINE_RELEASE', 'CARRIER_RETURN') AND goods_receipt_line_id IS NULL
        AND stock_package_id IS NOT NULL));

CREATE OR REPLACE FUNCTION warehouse.check_putaway_task_package() RETURNS trigger AS $$
DECLARE
    pkg_status   VARCHAR(16);
    pkg_stock    VARCHAR(32);
    pkg_area     VARCHAR(32);
    newly_set    BOOLEAN;
BEGIN
    SELECT p.status, p.stock_status, a.type INTO pkg_status, pkg_stock, pkg_area
      FROM inventory.stock_package p JOIN inventory.inventory_items i ON i.id = p.inventory_item_id
      LEFT JOIN warehouse.storage_location l ON l.location_code = p.location_code
      LEFT JOIN warehouse.area a ON a.location_id = l.id
     WHERE p.id = NEW.stock_package_id AND i.sku = NEW.sku;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'putaway task for % names a stock package of another SKU', NEW.sku
            USING ERRCODE = 'check_violation';
    END IF;
    IF TG_OP = 'INSERT' THEN
        newly_set := TRUE;
    ELSE
        newly_set := NEW.stock_package_id IS DISTINCT FROM OLD.stock_package_id;
    END IF;
    IF newly_set AND pkg_status NOT IN ('RECEIVING', 'IN_STOCK') THEN
        RAISE EXCEPTION 'putaway task for % names a stock package that is %', NEW.sku, pkg_status
            USING ERRCODE = 'check_violation';
    END IF;
    IF newly_set AND NEW.source = 'QUARANTINE_RELEASE' AND pkg_stock IS DISTINCT FROM 'QUARANTINE' THEN
        RAISE EXCEPTION 'a quarantine release puts away a carton in stock whose units are all QUARANTINE'
            USING ERRCODE = 'check_violation';
    END IF;
    IF newly_set AND NEW.source = 'CARRIER_RETURN'
       AND (pkg_stock IS DISTINCT FROM 'AVAILABLE' OR pkg_area IS DISTINCT FROM 'DISPATCH') THEN
        RAISE EXCEPTION 'a carrier''s return puts away a carton AVAILABLE in the dispatch area it came back to'
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$ LANGUAGE plpgsql;
