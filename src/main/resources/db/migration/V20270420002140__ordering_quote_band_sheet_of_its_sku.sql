-- =============================================================================
-- The cost sheet a price band is taken from is the sheet of the break's own SKU (SOAT-CODE-6 #4; B2.3, D1).
--
-- QuoteFloorCheck reads every break against its own SKU's sheet (CostBands.read(sku, ...)); the database said only
-- that the sheet exists and has the break. Now it says whose sheet it is, on the band frozen on the quote's break and on
-- every review line (submitted or approved) that names a sheet.
-- =============================================================================

CREATE FUNCTION ordering.check_quote_band_sheet_sku() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    -- Read through jsonb: PL/pgSQL plans every field even in the branch not taken, and the tables differ.
    sheet UUID := (to_jsonb(NEW) ->> 'cost_sheet_id')::uuid;
    owner VARCHAR(64);
    priced VARCHAR(64);
BEGIN
    IF sheet IS NULL THEN
        RETURN NEW;
    END IF;
    SELECT s.sku INTO owner FROM ordering.sku_cost_sheet s WHERE s.id = sheet;
    IF TG_TABLE_NAME = 'quote_price_tier' THEN
        SELECT l.sku INTO priced FROM ordering.quote_line l WHERE l.id = (to_jsonb(NEW) ->> 'quote_line_id')::uuid;
    ELSE
        priced := to_jsonb(NEW) ->> 'sku';
    END IF;
    IF owner IS DISTINCT FROM priced THEN
        RAISE EXCEPTION 'cost sheet % is the sheet of %, not of % (B2.3)', sheet, owner, priced
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_band_sheet_sku';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_quote_price_tier_sheet_sku BEFORE INSERT OR UPDATE OF cost_sheet_id ON ordering.quote_price_tier
    FOR EACH ROW EXECUTE FUNCTION ordering.check_quote_band_sheet_sku();
CREATE TRIGGER tg_quote_price_review_line_sheet_sku BEFORE INSERT ON ordering.quote_price_review_line
    FOR EACH ROW EXECUTE FUNCTION ordering.check_quote_band_sheet_sku();

COMMENT ON FUNCTION ordering.check_quote_band_sheet_sku() IS 'SOAT-CODE-6 #4: the cost sheet of a quote break''s band (quote_price_tier) or of a price review line is the sheet of that break''s own SKU.';
