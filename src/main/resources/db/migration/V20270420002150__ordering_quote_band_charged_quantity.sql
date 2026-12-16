-- =============================================================================
-- A price break is measured at the quantity it is charged at, stated once (SOAT-CODE-6 #3; B2.3, BR-Q11).
--
-- The customer is charged, on every line of a SKU, the break the SKU's cartons over all the quote's lines fall in
-- (Quote.accept, QuoteLine.priceFor; the cartons are fixed at send, VC-16). The send read every break at its own first
-- carton, so a sheet whose cost rises with cartons ([1: 1,000; 100: 1,200]) let a break "from 1" priced 1,150 go out
-- unreviewed and be charged at 100 cartons, under that quantity's cost. QuoteFloorCheck.measuredAt now reads the
-- charged break at the SKU's cartons and every other break at its first carton; quote_send_ready states it again: the
-- cost break each banded break names is the sheet's largest not above the quantity it is read at. The cost_break_cartons
-- comment says so.
-- =============================================================================

COMMENT ON COLUMN ordering.quote_price_tier.cost_break_cartons IS 'B2.3, SOAT-CODE-6 #3: the cost break the band was read at - the sheet''s largest break not above the SKU''s cartons over every line for the charged break (the one QuoteLine.priceFor charges), not above the break''s own first carton for every other.';

CREATE OR REPLACE FUNCTION ordering.quote_send_ready() RETURNS trigger
    LANGUAGE plpgsql AS $$
DECLARE
    missing_line INTEGER;
    fee_sku VARCHAR(64);
    approved UUID;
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
    -- SOAT-CODE-6 #3 (QuoteFloorCheck.measuredAt): the charged break of a line - the largest first carton not above
    -- its SKU's cartons over every line - is read at those cartons, every other break at its own first carton; the
    -- cost break it names is the sheet's largest not above that quantity.
    SELECT r.line_no INTO missing_line FROM (
        SELECT l.line_no, t.min_quantity, t.cost_sheet_id, t.cost_break_cartons, tot.cartons AS sku_cartons,
               max(t.min_quantity) FILTER (WHERE t.min_quantity <= tot.cartons)
                   OVER (PARTITION BY t.quote_line_id) AS charged
          FROM ordering.quote_line l
          JOIN ordering.quote_price_tier t ON t.quote_line_id = l.id
          JOIN (SELECT q.sku, sum(q.cartons) AS cartons FROM ordering.quote_line q
                 WHERE q.quote_id = NEW.id AND q.cartons IS NOT NULL GROUP BY q.sku) tot ON tot.sku = l.sku
         WHERE l.quote_id = NEW.id AND l.cartons IS NOT NULL AND l.line_role IS DISTINCT FROM 'KEEP') r
     WHERE r.cost_break_cartons IS DISTINCT FROM (
               SELECT max(b.min_cartons) FROM ordering.sku_cost_break b
                WHERE b.cost_sheet_id = r.cost_sheet_id
                  AND b.min_cartons <= CASE WHEN r.min_quantity = r.charged THEN r.sku_cartons ELSE r.min_quantity END)
     ORDER BY r.line_no LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'quote % line %: a price break banded at a cost break other than the one of the cartons it is read at (SOAT-CODE-6 #3)',
            NEW.quote_number, missing_line USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_send_ready';
    END IF;
    -- B2.5: every plate fee of the quote's own SKUs is charged for a set.
    SELECT f.sku INTO fee_sku FROM ordering.quote_fee_line f
      JOIN ordering.quote_line l ON l.quote_id = f.quote_id AND l.sku = f.sku
     WHERE f.quote_id = NEW.id AND f.kind = 'PLATE_FEE' AND l.cartons IS NOT NULL
       AND (l.line_role IS NULL OR l.line_role = 'ADD') AND f.plate_set_id IS NULL
     ORDER BY f.sku LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'quote %: the plate fee of % names no plate set it is charged for (B2.5, c.13)',
            NEW.quote_number, fee_sku USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_send_ready';
    END IF;
    -- B2.5 (BR-Q24): the charged set prints the SKU, is not the company's to bear, and its making is no other order's.
    SELECT f.sku INTO fee_sku FROM ordering.quote_fee_line f
      JOIN ordering.plate_set s ON s.id = f.plate_set_id
      LEFT JOIN ordering.customer_order o ON o.id = s.fee_order_id
     WHERE f.quote_id = NEW.id AND f.kind = 'PLATE_FEE'
       AND (NOT EXISTS (SELECT 1 FROM ordering.plate_set_sku p WHERE p.plate_set_id = s.id AND p.sku = f.sku)
            OR s.company_borne
            OR (s.plate_reuse = 'REUSABLE' AND (s.status <> 'NOT_MADE'
                                                OR (s.fee_order_id IS NOT NULL AND o.status <> 'CANCELLED')))
            OR (s.plate_reuse = 'PER_RUN' AND s.status = 'RETIRED'))
     ORDER BY f.sku LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'quote %: the plate fee of % charges a making it must not (BR-Q24)', NEW.quote_number, fee_sku
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_plate_fee_once';
    END IF;
    SELECT r.id INTO approved FROM ordering.quote_price_review r
     WHERE r.quote_id = NEW.id AND r.revision = NEW.revision AND r.outcome = 'APPROVED'
     ORDER BY r.decided_at DESC, r.id DESC LIMIT 1;
    SELECT l.line_no INTO missing_line FROM ordering.quote_line l
      JOIN ordering.quote_price_tier t ON t.quote_line_id = l.id
     WHERE l.quote_id = NEW.id AND t.price_zone IN ('BELOW_FLOOR', 'BELOW_COST')
    UNION ALL
    SELECT l.line_no FROM ordering.quote_fee_line f
      JOIN ordering.quote_line l ON l.quote_id = f.quote_id AND l.sku = f.sku
     WHERE f.quote_id = NEW.id AND f.price_zone = 'BELOW_FLOOR'
     ORDER BY 1 LIMIT 1;
    IF FOUND AND approved IS NULL THEN
        RAISE EXCEPTION 'quote % line %: priced below its floor with no approved price review of revision % (BR-Q11)',
            NEW.quote_number, missing_line, NEW.revision
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_send_ready';
    END IF;
    -- D1: sent through an approval, it carries the figures that approval measured - every banded break the APPROVED
    -- line of its line and first carton, every charged plate fee the APPROVED plate-fee line of its SKU.
    IF approved IS NOT NULL THEN
        SELECT l.line_no INTO missing_line FROM ordering.quote_line l
          JOIN ordering.quote_price_tier t ON t.quote_line_id = l.id
         WHERE l.quote_id = NEW.id AND t.band_snapshot_at IS NOT NULL
           AND NOT EXISTS (SELECT 1 FROM ordering.quote_price_review_line a
                            WHERE a.review_id = approved AND a.stage = 'APPROVED' AND a.kind = 'GOODS'
                              AND a.line_no = l.line_no AND a.min_cartons = t.min_quantity
                              AND a.cost_sheet_id = t.cost_sheet_id AND a.unit_cost = t.unit_cost
                              AND a.floor_price = t.floor_unit_price AND a.suggested_price = t.suggested_unit_price
                              AND a.price = t.unit_price AND a.price_zone = t.price_zone)
        UNION ALL
        SELECT l.line_no FROM ordering.quote_fee_line f
          JOIN ordering.quote_line l ON l.quote_id = f.quote_id AND l.sku = f.sku
         WHERE f.quote_id = NEW.id AND f.plate_set_id IS NOT NULL
           AND NOT EXISTS (SELECT 1 FROM ordering.quote_price_review_line a
                            WHERE a.review_id = approved AND a.stage = 'APPROVED' AND a.kind = 'PLATE_FEE'
                              AND a.sku = f.sku AND a.unit_cost = f.plate_cost AND a.price = f.amount
                              AND a.price_zone = f.price_zone)
         ORDER BY 1 LIMIT 1;
        IF FOUND THEN
            RAISE EXCEPTION 'quote % line %: sent with figures other than those its price review approved (D1)',
                NEW.quote_number, missing_line
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_send_ready';
        END IF;
    END IF;
    RETURN NEW;
END
$$;

COMMENT ON FUNCTION ordering.quote_send_ready() IS 'VC-2, VC-7, VC-9, VC-10, B2.3, B2.5, D1, SOAT-CODE-6 #3: a quote becomes SENT only with its delivery address, origin warehouse, planned batches, every carton line''s batches and surcharge, a price band on every break of a carton line that is not KEEP, a plate charge on every plate fee of its own SKUs - a set printing the SKU, not borne by the company, its making no other order''s - an approved price review of the revision when a break or a plate fee is below its floor, and, sent through an approval, exactly the figures that approval measured on every banded break and charged plate fee with each charged break banded at the cost break of the SKU''s cartons and every other break at that of its own first carton (SOAT-CODE-6 #3) (Quote.requireSendable and QuoteService.send / approvePrice say it first).';
