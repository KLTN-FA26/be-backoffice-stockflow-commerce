-- =============================================================================
-- A sent quote's price breaks stay as sent: a break with no band joins only a line born in the same transaction
-- (SOAT-CODE-6 #2; B2.3, V20270420001000).
--
-- tg_quote_price_tier_band_frozen let a band-less break into a quote that is not a draft when its line's xmin was the
-- current transaction - meant for seed data loading a quote's history with its lines. But xmin is the last transaction
-- that WROTE the row, not the one that inserted it: any UPDATE of a sent quote's line (its accepted figures, say) made
-- the line "born now" and opened the door to a break added to it in the same transaction. The line now notes its own
-- birth in a transaction-local setting, stockflow.quote_lines_born (as stockflow.cost_sheets_born does for cost
-- sheets, V20270420000200), which a rolled-back savepoint undoes with the insert; the exemption reads that.
-- =============================================================================

CREATE FUNCTION ordering.note_quote_line_born() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    PERFORM set_config('stockflow.quote_lines_born',
        coalesce(nullif(current_setting('stockflow.quote_lines_born', true), ''), '') || ',' || NEW.id::text, true);
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_quote_line_born AFTER INSERT ON ordering.quote_line
    FOR EACH ROW EXECUTE FUNCTION ordering.note_quote_line_born();

CREATE OR REPLACE FUNCTION ordering.check_quote_price_tier_band_frozen() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    line UUID := CASE WHEN TG_OP = 'DELETE' THEN OLD.quote_line_id ELSE NEW.quote_line_id END;
    quote_status VARCHAR(32);
    number VARCHAR(64);
BEGIN
    SELECT q.status, q.quote_number INTO quote_status, number
      FROM ordering.quote_line l
      JOIN ordering.quote q ON q.id = l.quote_id
     WHERE l.id = line;
    IF NOT FOUND OR quote_status = 'DRAFT' THEN
        RETURN CASE WHEN TG_OP = 'DELETE' THEN OLD ELSE NEW END;   -- a draft, or the line is going with its quote
    END IF;
    IF TG_OP = 'UPDATE' AND NEW IS NOT DISTINCT FROM OLD THEN
        RETURN NEW;
    END IF;
    IF TG_OP = 'INSERT' AND NEW.band_snapshot_at IS NULL
       AND position(',' || line::text || ','
                    IN coalesce(current_setting('stockflow.quote_lines_born', true), '') || ',') > 0 THEN
        RETURN NEW;                                                   -- loading a quote's history with its line
    END IF;
    RAISE EXCEPTION 'quote % is %: its price breaks and their bands are kept as sent', number, quote_status
        USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_price_tier_band_frozen';
END
$$;

COMMENT ON FUNCTION ordering.check_quote_price_tier_band_frozen() IS 'B2.3, SOAT-CODE-6 #2: once a quote is not a DRAFT its price breaks are neither added, changed nor removed; a break with no band may join only a line inserted in the same transaction (stockflow.quote_lines_born, noted by tg_quote_line_born) - seed data loading a quote''s history.';
