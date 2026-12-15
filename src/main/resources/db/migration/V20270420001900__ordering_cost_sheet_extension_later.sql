-- =============================================================================
-- An extension never shortens a cost sheet (quote rework 2026-12-15, ADR-0021; KE-HOACH 3.2c T1b; BR-Q36;
-- SOAT-CODE-5 F1). Module: order.
--
-- "Gia hạn" makes a new sheet with the old one's breaks and supersedes the old one. Before this, its last day was
-- always today + cost_validity_days, so a sheet entered to run six months lost five of them to a click. CostSheet.extend
-- now refuses an extension that ends on or before the last day of the sheet it extends (COST_SHEET_EXTENSION_NOT_LATER);
-- the same day would only supersede the sheet with its twin. Stated again here, on the row: an EXTENDED sheet ends
-- strictly after its source sheet.
--
-- Its own trigger rather than one more branch in check_sku_cost_sheet_origin(): that function is rewritten by more than
-- one migration of this rework, and a rule kept in a separate function cannot be lost by the next rewrite. Deferred
-- like the origin trigger, so the insert and the supersede of the old row may come in either order. Rows written
-- before it are not checked again (it fires on INSERT only).
-- =============================================================================

CREATE FUNCTION ordering.check_sku_cost_sheet_extension_later() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    source_until DATE;
BEGIN
    IF NEW.origin <> 'EXTENDED' THEN
        RETURN NULL;
    END IF;
    SELECT s.valid_until INTO source_until FROM ordering.sku_cost_sheet s WHERE s.id = NEW.source_sheet_id;
    IF source_until IS NOT NULL AND NEW.valid_until <= source_until THEN
        RAISE EXCEPTION 'cost sheet %: an extension ends after the sheet it extends (% <= %)', NEW.id,
            NEW.valid_until, source_until
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_sku_cost_sheet_extension_later';
    END IF;
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER tg_sku_cost_sheet_extension_later AFTER INSERT ON ordering.sku_cost_sheet
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ordering.check_sku_cost_sheet_extension_later();

COMMENT ON FUNCTION ordering.check_sku_cost_sheet_extension_later() IS 'ADR-0021 T1b (SOAT-CODE-5 F1): an EXTENDED cost sheet ends strictly after the sheet it extends - an extension never shortens, and one ending the same day changes nothing. The rule CostSheet.extend states in Java.';
