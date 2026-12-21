-- =============================================================================
-- ADR-0021, B2.1 / B2.1b: the rules CostSheet and SkuMarginBand state that the cost sheet tables did not state yet
-- (CLAUDE.md §7: every invariant twice).
--
-- 1. A sheet starts on or before the Vietnam day it is entered (ck_sku_cost_sheet_window; CostSheet.enter, refusal
--    COST_SHEET_VALIDITY_INVALID). A sheet in force is read as "ACTIVE and not past its last day"
--    (ordering.cost_sheet_valid), so one starting later would price quotes before its first day. Its last day may be
--    in the past: a copy of an expired parent's sheet (T2) is saved expired, and the Accountant extends it.
-- 2. A sheet is drawn for a SKU that can still be quoted (tg_sku_cost_sheet_sku_active; CostSheetService, refusal
--    COST_SHEET_SKU_INACTIVE): a BLOCKED or OBSOLETE SKU gets no new cost.
-- 3. "Keep as the previous sheet" copies the band of the sheet the band's own sheet replaced, nothing else
--    (tg_sku_margin_override_kept_from; SkuMarginBand.keptOn, refusal MARGIN_POLICY_INVALID).
-- =============================================================================

ALTER TABLE ordering.sku_cost_sheet
    ADD CONSTRAINT ck_sku_cost_sheet_window
        CHECK (valid_from <= (entered_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date);

CREATE FUNCTION ordering.check_cost_sheet_sku_active() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    sku_status VARCHAR(16);
BEGIN
    SELECT s.status INTO sku_status FROM product.customer_skus s WHERE s.id = NEW.customer_sku_id;
    IF sku_status IS DISTINCT FROM 'ACTIVE' THEN
        RAISE EXCEPTION 'customer SKU % is %: it gets no new cost sheet', NEW.sku, coalesce(sku_status, 'missing')
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_sku_cost_sheet_sku_active';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_sku_cost_sheet_sku_active BEFORE INSERT ON ordering.sku_cost_sheet
    FOR EACH ROW EXECUTE FUNCTION ordering.check_cost_sheet_sku_active();

CREATE FUNCTION ordering.check_margin_override_kept_from() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF NEW.kept_from_override_id IS NOT NULL AND NOT EXISTS (
            SELECT 1
              FROM ordering.sku_margin_override kept
              JOIN ordering.sku_cost_sheet kept_sheet ON kept_sheet.id = kept.cost_sheet_id
             WHERE kept.id = NEW.kept_from_override_id
               AND kept_sheet.superseded_by_id = NEW.cost_sheet_id) THEN
        RAISE EXCEPTION 'band %: it keeps band %, which is not on the sheet its own sheet replaced', NEW.id,
            NEW.kept_from_override_id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_sku_margin_override_kept_from';
    END IF;
    RETURN NEW;
END
$$;

-- After the row, so the table's own CHECKs (ck_sku_margin_override_origin, _kept_from) speak first.
CREATE CONSTRAINT TRIGGER tg_sku_margin_override_kept_from AFTER INSERT OR UPDATE OF kept_from_override_id, cost_sheet_id
    ON ordering.sku_margin_override
    FOR EACH ROW EXECUTE FUNCTION ordering.check_margin_override_kept_from();
