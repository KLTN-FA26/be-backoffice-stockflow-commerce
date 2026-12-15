-- =============================================================================
-- The price band a quote was sent with (ADR-0021; KE-HOACH 3.5 - 3.7; THIET-KE-DU-LIEU c.9, c.11; B2.3).
--
-- Each price break of a carton line carries, from the send on, the band it was measured against: the cost sheet and
-- break it read, the unit cost, the markup pair and the layer it came from, the floor and the suggested price worked
-- out from them (PriceBand, the one place prices are rounded), and the zone the break's price falls in. A later cost or
-- policy change moves the drafts, never what was sent (BR-Q12).
--
--   floor_unit_price     = ceil(unit_cost x (100 + min %) / 100)                         ck_quote_price_tier_floor
--   suggested_unit_price = ceil(unit_cost x (100 + target %) / 100 / step) x step        ck_quote_price_tier_suggested
--   price_zone           = ordering.price_zone_of(unit_price, unit_cost, floor, suggested) ck_quote_price_tier_zone
--
-- All eleven band columns are set together or none (ck_quote_price_tier_band_all): none on a draft not sent, on a KEEP
-- line of a supplement, on a line drafted before 4B-2, and on the quotes sent before this migration (history, QD-1).
-- print_product_type_id is the SKU's type when the snapshot was taken (none for a SKU with no type), required when the
-- pair came from it.
--
-- Written while the quote is still a DRAFT and flushed before its status moves (QuoteService.send): Hibernate writes the
-- quote's UPDATE before it rewrites an element collection, so one flush would let tg_quote_send_ready see breaks with no
-- snapshot. Once the quote is no longer a DRAFT its breaks are frozen (tg_quote_price_tier_band_frozen): no break is
-- added, removed or changed. A break written into a quote that is not a DRAFT is let through only with its line, in the
-- transaction that inserts that line, and without a snapshot: how data loading (the test seed, fixtures of quotes
-- already sent) writes a quote's history row by row. The application never does it.
--
-- tg_quote_send_ready (quote_send_ready, rewritten) adds two rules to VC-2/7/9/10: a quote becomes SENT only when every
-- break of its carton lines that are not KEEP has its snapshot, and a break below the floor only with an APPROVED price
-- review of that revision. The rules live in the trigger, not in a row CHECK, because quotes sent before have none.
--
-- c.11: quote.requoted_from_quote_id / requoted_from_order_id - the quote or order a quote was drawn up again from
-- (B3.1), at most one, never changed once set.
-- =============================================================================

-- 1. The zone of a price, as PriceZone.of says it ---------------------------------------------------------------------

CREATE FUNCTION ordering.price_zone_of(unit_price NUMERIC, unit_cost NUMERIC, floor_unit_price NUMERIC,
                                       suggested_unit_price NUMERIC) RETURNS VARCHAR
    LANGUAGE sql IMMUTABLE PARALLEL SAFE
    AS $$
    SELECT CASE
               WHEN unit_price >= suggested_unit_price THEN 'AT_OR_ABOVE_SUGGESTED'
               WHEN unit_price >= floor_unit_price THEN 'DISCRETION'
               WHEN unit_price >= unit_cost THEN 'BELOW_FLOOR'
               ELSE 'BELOW_COST'
           END
$$;

COMMENT ON FUNCTION ordering.price_zone_of(NUMERIC, NUMERIC, NUMERIC, NUMERIC) IS 'BR-Q10, PriceZone.of: AT_OR_ABOVE_SUGGESTED (price >= suggested), DISCRETION (>= floor), BELOW_FLOOR (>= cost), BELOW_COST. A function of the four numbers, so the zone stored beside them is checked.';

-- 2. The snapshot on each break ---------------------------------------------------------------------------------------

ALTER TABLE ordering.quote_price_tier
    ADD COLUMN cost_sheet_id         UUID,
    ADD COLUMN cost_break_cartons    INTEGER,
    ADD COLUMN unit_cost             NUMERIC(19,0),
    ADD COLUMN min_markup_percent    NUMERIC(6,2),
    ADD COLUMN target_markup_percent NUMERIC(6,2),
    ADD COLUMN floor_unit_price      NUMERIC(19,0),
    ADD COLUMN suggested_unit_price  NUMERIC(19,0),
    ADD COLUMN suggested_price_step  INTEGER,
    ADD COLUMN band_layer            VARCHAR(16),
    ADD COLUMN print_product_type_id UUID,
    ADD COLUMN price_zone            VARCHAR(24),
    ADD COLUMN band_snapshot_at      TIMESTAMPTZ;

ALTER TABLE ordering.quote_price_tier
    ADD CONSTRAINT fk_quote_price_tier_cost_sheet FOREIGN KEY (cost_sheet_id)
        REFERENCES ordering.sku_cost_sheet (id) ON DELETE RESTRICT,
    ADD CONSTRAINT fk_quote_price_tier_cost_break FOREIGN KEY (cost_sheet_id, cost_break_cartons)
        REFERENCES ordering.sku_cost_break (cost_sheet_id, min_cartons) ON DELETE RESTRICT,
    ADD CONSTRAINT fk_quote_price_tier_print_product_type FOREIGN KEY (print_product_type_id)
        REFERENCES product.print_product_types (id) ON DELETE RESTRICT,
    ADD CONSTRAINT ck_quote_price_tier_band_all CHECK (
        (cost_sheet_id IS NULL AND cost_break_cartons IS NULL AND unit_cost IS NULL AND min_markup_percent IS NULL
            AND target_markup_percent IS NULL AND floor_unit_price IS NULL AND suggested_unit_price IS NULL
            AND suggested_price_step IS NULL AND band_layer IS NULL AND price_zone IS NULL
            AND band_snapshot_at IS NULL AND print_product_type_id IS NULL)
        OR (cost_sheet_id IS NOT NULL AND cost_break_cartons IS NOT NULL AND unit_cost IS NOT NULL
            AND min_markup_percent IS NOT NULL AND target_markup_percent IS NOT NULL AND floor_unit_price IS NOT NULL
            AND suggested_unit_price IS NOT NULL AND suggested_price_step IS NOT NULL AND band_layer IS NOT NULL
            AND price_zone IS NOT NULL AND band_snapshot_at IS NOT NULL)),
    ADD CONSTRAINT ck_quote_price_tier_unit_cost CHECK (unit_cost > 0 AND unit_cost = trunc(unit_cost)),
    ADD CONSTRAINT ck_quote_price_tier_markup CHECK (min_markup_percent >= 0
        AND target_markup_percent >= min_markup_percent AND target_markup_percent <= 1000),
    ADD CONSTRAINT ck_quote_price_tier_step CHECK (suggested_price_step >= 1),
    ADD CONSTRAINT ck_quote_price_tier_floor CHECK (
        floor_unit_price = ceil(unit_cost * (100 + min_markup_percent) / 100)),
    ADD CONSTRAINT ck_quote_price_tier_suggested CHECK (
        suggested_unit_price % suggested_price_step = 0
        AND suggested_unit_price >= unit_cost * (100 + target_markup_percent) / 100
        AND suggested_unit_price - suggested_price_step < unit_cost * (100 + target_markup_percent) / 100),
    ADD CONSTRAINT ck_quote_price_tier_layer CHECK (
        band_layer IN ('DEFAULT', 'PRODUCT_TYPE', 'SKU', 'SKU_BREAK')),
    ADD CONSTRAINT ck_quote_price_tier_layer_type CHECK (
        band_layer IS DISTINCT FROM 'PRODUCT_TYPE' OR print_product_type_id IS NOT NULL),
    ADD CONSTRAINT ck_quote_price_tier_zone CHECK (
        price_zone = ordering.price_zone_of(unit_price, unit_cost, floor_unit_price, suggested_unit_price));

CREATE INDEX ix_quote_price_tier_cost_break ON ordering.quote_price_tier (cost_sheet_id, cost_break_cartons)
    WHERE cost_sheet_id IS NOT NULL;
CREATE INDEX ix_quote_price_tier_print_product_type ON ordering.quote_price_tier (print_product_type_id)
    WHERE print_product_type_id IS NOT NULL;

COMMENT ON COLUMN ordering.quote_price_tier.cost_sheet_id IS 'B2.3: the cost sheet the break was measured against when the quote was sent (or sent for review); with the other band columns, all or none.';
COMMENT ON COLUMN ordering.quote_price_tier.cost_break_cartons IS 'The carton break of that sheet read: the highest at or below the break''s cartons.';
COMMENT ON COLUMN ordering.quote_price_tier.unit_cost IS 'Cost of one unit at that break, whole VND. Staff with sales-quote-price-approvals:APPROVE only; never shown to Sales.';
COMMENT ON COLUMN ordering.quote_price_tier.band_layer IS 'Where the markup pair came from: DEFAULT, PRODUCT_TYPE, SKU (the SKU band''s pair) or SKU_BREAK (its pair of that break).';
COMMENT ON COLUMN ordering.quote_price_tier.suggested_price_step IS 'The policy''s price step when the snapshot was taken, so ck_quote_price_tier_suggested checks it without reading pricing_policy.';
COMMENT ON COLUMN ordering.quote_price_tier.print_product_type_id IS 'The SKU''s print product type when the snapshot was taken; NULL for a SKU without one. Required when band_layer = PRODUCT_TYPE.';
COMMENT ON COLUMN ordering.quote_price_tier.price_zone IS 'BR-Q10: where unit_price fell against the band (ordering.price_zone_of). BELOW_FLOOR and BELOW_COST were sent only with an approved price review of that revision.';
COMMENT ON COLUMN ordering.quote_price_tier.band_snapshot_at IS 'When the band was taken: the send, or the submission for review.';

-- 3. Frozen once the quote is not a draft -----------------------------------------------------------------------------

CREATE FUNCTION ordering.check_quote_price_tier_band_frozen() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    line UUID := CASE WHEN TG_OP = 'DELETE' THEN OLD.quote_line_id ELSE NEW.quote_line_id END;
    quote_status VARCHAR(32);
    number VARCHAR(64);
    line_born_now BOOLEAN;
BEGIN
    SELECT q.status, q.quote_number, l.xmin::text::bigint = txid_current() % 4294967296
      INTO quote_status, number, line_born_now
      FROM ordering.quote_line l
      JOIN ordering.quote q ON q.id = l.quote_id
     WHERE l.id = line;
    IF NOT FOUND OR quote_status = 'DRAFT' THEN
        RETURN CASE WHEN TG_OP = 'DELETE' THEN OLD ELSE NEW END;   -- a draft, or the line is going with its quote
    END IF;
    IF TG_OP = 'UPDATE' AND NEW IS NOT DISTINCT FROM OLD THEN
        RETURN NEW;
    END IF;
    IF TG_OP = 'INSERT' AND line_born_now AND NEW.band_snapshot_at IS NULL THEN
        RETURN NEW;                                                   -- loading a quote's history with its line
    END IF;
    RAISE EXCEPTION 'quote % is %: its price breaks and their bands are kept as sent', number, quote_status
        USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_price_tier_band_frozen';
END
$$;

CREATE TRIGGER tg_quote_price_tier_band_frozen BEFORE INSERT OR UPDATE OR DELETE ON ordering.quote_price_tier
    FOR EACH ROW EXECUTE FUNCTION ordering.check_quote_price_tier_band_frozen();

-- 4. Sent only with its bands, and below the floor only once approved --------------------------------------------------

CREATE OR REPLACE FUNCTION ordering.quote_send_ready() RETURNS trigger
    LANGUAGE plpgsql AS $$
DECLARE
    missing_line INTEGER;
BEGIN
    IF NEW.delivery_line1 IS NULL THEN
        RAISE EXCEPTION 'quote %: no delivery address to send it with (VC-7)', NEW.quote_number
            USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.origin_warehouse_id IS NULL THEN
        RAISE EXCEPTION 'quote %: no origin warehouse to send it with (VC-9)', NEW.quote_number
            USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.planned_delivery_batches IS NULL THEN
        RAISE EXCEPTION 'quote %: no planned delivery batches to send it with (VC-10)', NEW.quote_number
            USING ERRCODE = 'check_violation';
    END IF;
    SELECT l.line_no INTO missing_line FROM ordering.quote_line l
     WHERE l.quote_id = NEW.id AND l.cartons IS NOT NULL
       AND (l.batch_cartons IS NULL OR l.shipping_surcharge_per_carton IS NULL)
     ORDER BY l.line_no LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'quote % line %: no cartons per batch or no shipping surcharge per carton (VC-2, VC-10)',
            NEW.quote_number, missing_line USING ERRCODE = 'check_violation';
    END IF;
    SELECT l.line_no INTO missing_line FROM ordering.quote_line l
      JOIN ordering.quote_price_tier t ON t.quote_line_id = l.id
     WHERE l.quote_id = NEW.id AND l.cartons IS NOT NULL AND l.line_role IS DISTINCT FROM 'KEEP'
       AND t.band_snapshot_at IS NULL
     ORDER BY l.line_no LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'quote % line %: a price break with no price band taken (B2.3, BR-Q12)', NEW.quote_number,
            missing_line USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_send_ready';
    END IF;
    SELECT l.line_no INTO missing_line FROM ordering.quote_line l
      JOIN ordering.quote_price_tier t ON t.quote_line_id = l.id
     WHERE l.quote_id = NEW.id AND t.price_zone IN ('BELOW_FLOOR', 'BELOW_COST')
     ORDER BY l.line_no LIMIT 1;
    IF FOUND AND NOT EXISTS (SELECT 1 FROM ordering.quote_price_review r
                              WHERE r.quote_id = NEW.id AND r.revision = NEW.revision AND r.outcome = 'APPROVED') THEN
        RAISE EXCEPTION 'quote % line %: priced below its floor with no approved price review of revision % (BR-Q11)',
            NEW.quote_number, missing_line, NEW.revision
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_send_ready';
    END IF;
    RETURN NEW;
END
$$;

COMMENT ON FUNCTION ordering.quote_send_ready() IS 'VC-2, VC-7, VC-9, VC-10, B2.3: a quote becomes SENT only with its delivery address, origin warehouse, planned batches, every carton line''s batches and surcharge, a price band on every break of a carton line that is not KEEP, and an approved price review of the revision when a break is below its floor (Quote.requireSendable and QuoteService.send say it first).';

-- 5. c.11: where a quote drawn up again came from ---------------------------------------------------------------------

ALTER TABLE ordering.quote
    ADD COLUMN requoted_from_quote_id UUID,
    ADD COLUMN requoted_from_order_id UUID,
    ADD CONSTRAINT fk_quote_requoted_from_quote FOREIGN KEY (requoted_from_quote_id)
        REFERENCES ordering.quote (id) ON DELETE RESTRICT,
    ADD CONSTRAINT fk_quote_requoted_from_order FOREIGN KEY (requoted_from_order_id)
        REFERENCES ordering.customer_order (id) ON DELETE RESTRICT,
    ADD CONSTRAINT ck_quote_requote_source CHECK (
        (requoted_from_quote_id IS NULL OR requoted_from_order_id IS NULL)
        AND requoted_from_quote_id IS DISTINCT FROM id);

CREATE INDEX ix_quote_requoted_from_quote ON ordering.quote (requoted_from_quote_id)
    WHERE requoted_from_quote_id IS NOT NULL;
CREATE INDEX ix_quote_requoted_from_order ON ordering.quote (requoted_from_order_id)
    WHERE requoted_from_order_id IS NOT NULL;

COMMENT ON COLUMN ordering.quote.requoted_from_quote_id IS 'B3.1: the quote this one was drawn up again from (an expired or ended one); at most one source, never changed.';
COMMENT ON COLUMN ordering.quote.requoted_from_order_id IS 'B3.1: the order this one was drawn up again from (a reorder); at most one source, never changed.';

CREATE FUNCTION ordering.check_quote_requote_source_fixed() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF NEW.requoted_from_quote_id IS DISTINCT FROM OLD.requoted_from_quote_id
            OR NEW.requoted_from_order_id IS DISTINCT FROM OLD.requoted_from_order_id THEN
        RAISE EXCEPTION 'quote %: where it was drawn up again from never changes', OLD.quote_number
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_requote_source_fixed';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_quote_requote_source_fixed BEFORE UPDATE OF requoted_from_quote_id, requoted_from_order_id
    ON ordering.quote FOR EACH ROW EXECUTE FUNCTION ordering.check_quote_requote_source_fixed();
