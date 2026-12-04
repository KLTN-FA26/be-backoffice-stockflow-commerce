-- Flow audit 2026-12-03 §6.3: a supplementary quote's KEEP line is the order line it keeps, as agreed - its carton unit
-- and pieces per carton the order line's, not the variant's carton today (QuoteService.asOrdered). A variant whose
-- carton changed since the order retired the unit the order line names, and ordering.check_line_carton_unit refused a
-- retired unit on every new quote line, so a supplement of such an order could not be drawn up at all, or (before the
-- fix) re-measured the kept cartons in the new carton and changed what the line costs.
--
-- The rule now: a new quote line takes an active unit, except a KEEP line naming exactly the unit of the order line it
-- keeps (amends_order_line_id). Nothing else changes; the body is the one of V20270105000100 with that exception.
-- The other half of the invariant is in QuoteService.asOrdered (the aggregate side), and tools/db/qa/99_keep_line_unit.sql
-- checks the trigger refuses what it should.

CREATE OR REPLACE FUNCTION ordering.check_line_carton_unit() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    unit      inventory.uom_conversions%ROWTYPE;
    variant   UUID;
    new_unit  BOOLEAN;
    owner     UUID;
    customer  UUID;
BEGIN
    PERFORM pg_advisory_xact_lock_shared(inventory.unit_lock_key(NEW.uom_conversion_id));
    SELECT * INTO unit FROM inventory.uom_conversions WHERE id = NEW.uom_conversion_id;
    IF NOT FOUND THEN
        RETURN NEW; -- the foreign key reports it
    END IF;
    -- A customer's SKU is packed in its variant's carton (Q1).
    SELECT c.variant_id, c.customer_id INTO variant, owner FROM product.customer_skus c WHERE c.sku = NEW.sku;
    IF variant IS DISTINCT FROM unit.variant_id THEN
        RAISE EXCEPTION '% line: unit % is not the carton of %', TG_TABLE_NAME, unit.unit_of_measure, NEW.sku
            USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.units_per_carton <> unit.factor THEN
        RAISE EXCEPTION '% line: % holds % pieces, not %', TG_TABLE_NAME, unit.unit_of_measure, unit.factor,
            NEW.units_per_carton USING ERRCODE = 'check_violation';
    END IF;
    -- 14 BR-04: the customer's own SKU.
    IF TG_TABLE_NAME = 'quote_line' THEN
        SELECT q.customer_id INTO customer FROM ordering.quote q WHERE q.id = NEW.quote_id;
    ELSE
        SELECT o.customer_id INTO customer FROM ordering.customer_order o WHERE o.id = NEW.order_id;
    END IF;
    IF owner IS DISTINCT FROM customer THEN
        RAISE EXCEPTION '% line: % is not a SKU of customer % (14 BR-04)', TG_TABLE_NAME, NEW.sku, customer
            USING ERRCODE = 'check_violation';
    END IF;
    -- A new quote line takes an active unit; an order line copies the unit of its accepted quote line; a supplement's
    -- KEEP line keeps the unit of the order line it keeps (§6.3), retired or not.
    IF TG_TABLE_NAME = 'order_line' THEN
        new_unit := FALSE;
    ELSIF NEW.line_role = 'KEEP' AND EXISTS (
            SELECT 1 FROM ordering.order_line ol
             WHERE ol.id = NEW.amends_order_line_id AND ol.uom_conversion_id = NEW.uom_conversion_id) THEN
        new_unit := FALSE;
    ELSIF TG_OP = 'INSERT' THEN
        new_unit := TRUE;
    ELSE
        new_unit := NEW.uom_conversion_id IS DISTINCT FROM OLD.uom_conversion_id;
    END IF;
    IF new_unit AND NOT unit.active THEN
        RAISE EXCEPTION '% line: unit % of % is retired', TG_TABLE_NAME, unit.unit_of_measure, NEW.sku
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;
