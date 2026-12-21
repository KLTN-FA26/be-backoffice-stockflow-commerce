-- =============================================================================
-- B2.5 (KE-HOACH 3.11.5, 3.11.6; THIET-KE-DU-LIEU c.13; BR-Q24): the plate fee is charged once per making of a plate
-- set. Java decides it (PlateFeeRule over the SKU's plate sets, QuoteService.requirePlateFees); this file states the
-- part the database can see.
--
-- c.13, the plate charge a plate fee is sent with (quote_fee_line):
--   plate_set_id   the set the fee is charged for
--   plate_cause    why that set is made (its cause when the quote was sent)
--   plate_cost     what making it cost then - the fee's floor (no markup)
--   plate_floor    = plate_cost, kept beside it so the zone reads from one row
--   price_zone     AT_OR_ABOVE_SUGGESTED (amount >= floor) or BELOW_FLOOR - below it the fee waits for the Sales
--                  Manager, as a price below its floor does
-- All five or none (ck_quote_fee_line_plate), only on a priced PLATE_FEE row. Taken while the quote is a DRAFT, with the
-- bands, and kept as sent: on a quote that is not a DRAFT neither the charge nor the amount of a charged row changes
-- (tg_quote_fee_line_plate_frozen; the same shape as tg_quote_price_tier_band_frozen).
--
-- tg_quote_send_ready (quote_send_ready, rewritten from V20270420001000) adds to it: every plate fee of a SKU whose line
-- is the quote's own (a standard quote's lines; a supplement's ADD lines - KEEP / CHANGE carry the order's fee) has its
-- charge; the charged set prints the SKU, the company does not bear it, and its making is not carried by another order
-- (a kept set: NOT_MADE and its fee order NULL or cancelled; a set made for every run: not retired); a plate fee below its
-- floor needs an APPROVED price review of the revision, as a break below its floor does.
--
-- tg_quote_plate_fee_recorded (deferred, at the conversion - status to CONVERTED, a supplement's application included):
-- the order the quote becomes carries the fee of every kept set its plate fees are charged for
-- (plate_set.fee_order_id = converted_order_id), recorded in the same transaction (PlateSetService.recordFees). With
-- tg_plate_set_transition (a fee order is never moved) this is "one making, one order": a second conversion charging the
-- same making cannot commit. Rows sent before the rule have no charge and are not checked.
-- =============================================================================

-- 1. The charge on the fee line ----------------------------------------------------------------------------------------

ALTER TABLE ordering.quote_fee_line
    ADD COLUMN plate_set_id UUID,
    ADD COLUMN plate_cause  VARCHAR(24),
    ADD COLUMN plate_cost   NUMERIC(19,0),
    ADD COLUMN plate_floor  NUMERIC(19,0),
    ADD COLUMN price_zone   VARCHAR(24),
    ADD CONSTRAINT fk_quote_fee_line_plate_set FOREIGN KEY (plate_set_id)
        REFERENCES ordering.plate_set (id) ON DELETE RESTRICT,
    ADD CONSTRAINT ck_quote_fee_line_plate CHECK (
        (plate_set_id IS NULL AND plate_cause IS NULL AND plate_cost IS NULL AND plate_floor IS NULL
            AND price_zone IS NULL)
        -- each column tested IS NOT NULL: a NULL would make the IN / = below NULL, which a CHECK lets through
        OR (plate_set_id IS NOT NULL AND kind = 'PLATE_FEE' AND amount IS NOT NULL AND plate_cause IS NOT NULL
            AND plate_cost IS NOT NULL AND plate_floor IS NOT NULL AND price_zone IS NOT NULL
            AND plate_cause IN ('NEW_DESIGN', 'PARTIAL', 'PER_RUN', 'REMAKE_EXPIRED', 'REMAKE_WORN', 'REMAKE_WORKSHOP',
                                'REMAKE_PRODUCER', 'BACKFILL')
            AND plate_cost >= 0 AND plate_floor = plate_cost
            AND price_zone = CASE WHEN amount >= plate_floor THEN 'AT_OR_ABOVE_SUGGESTED' ELSE 'BELOW_FLOOR' END));

CREATE INDEX ix_quote_fee_line_plate_set ON ordering.quote_fee_line (plate_set_id) WHERE plate_set_id IS NOT NULL;

COMMENT ON COLUMN ordering.quote_fee_line.plate_set_id IS 'B2.5 (c.13): the plate set a plate fee is charged for, taken when the quote is sent; NULL on a draft, on other fees, and on fees sent before the rule.';
COMMENT ON COLUMN ordering.quote_fee_line.plate_cause IS 'B2.5: why the charged set is made, as it was when the quote was sent.';
COMMENT ON COLUMN ordering.quote_fee_line.plate_cost IS 'B2.5: what making the charged set cost when the quote was sent - the fee''s floor, no markup.';
COMMENT ON COLUMN ordering.quote_fee_line.plate_floor IS 'B2.5: the fee''s floor, = plate_cost.';
COMMENT ON COLUMN ordering.quote_fee_line.price_zone IS 'B2.5: AT_OR_ABOVE_SUGGESTED (amount >= floor) or BELOW_FLOOR (waits for the Sales Manager).';

-- 2. Kept as sent -------------------------------------------------------------------------------------------------------

CREATE FUNCTION ordering.check_quote_fee_line_plate_frozen() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    the_quote UUID := CASE WHEN TG_OP = 'DELETE' THEN OLD.quote_id ELSE NEW.quote_id END;
    quote_status VARCHAR(32);
    number VARCHAR(64);
BEGIN
    SELECT q.status, q.quote_number INTO quote_status, number FROM ordering.quote q WHERE q.id = the_quote;
    IF NOT FOUND OR quote_status = 'DRAFT' THEN
        RETURN CASE WHEN TG_OP = 'DELETE' THEN OLD ELSE NEW END;   -- a draft, or the row goes with its quote
    END IF;
    IF TG_OP = 'INSERT' AND NEW.plate_set_id IS NULL THEN
        RETURN NEW;                                                   -- loading a quote's history: never charged
    END IF;
    IF TG_OP = 'UPDATE' AND NEW.plate_set_id IS NOT DISTINCT FROM OLD.plate_set_id
       AND NEW.plate_cause IS NOT DISTINCT FROM OLD.plate_cause AND NEW.plate_cost IS NOT DISTINCT FROM OLD.plate_cost
       AND NEW.plate_floor IS NOT DISTINCT FROM OLD.plate_floor AND NEW.price_zone IS NOT DISTINCT FROM OLD.price_zone
       AND (OLD.plate_set_id IS NULL OR NEW.amount IS NOT DISTINCT FROM OLD.amount) THEN
        RETURN NEW;
    END IF;
    IF TG_OP = 'DELETE' AND OLD.plate_set_id IS NULL THEN
        RETURN OLD;
    END IF;
    RAISE EXCEPTION 'quote % is %: its plate fees and what they are charged for are kept as sent', number, quote_status
        USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_fee_line_plate_frozen';
END
$$;

CREATE TRIGGER tg_quote_fee_line_plate_frozen BEFORE INSERT OR UPDATE OR DELETE ON ordering.quote_fee_line
    FOR EACH ROW EXECUTE FUNCTION ordering.check_quote_fee_line_plate_frozen();

-- 3. Sent only with its plate charges, below the floor only once approved, never for a making carried or borne -----------

CREATE OR REPLACE FUNCTION ordering.quote_send_ready() RETURNS trigger
    LANGUAGE plpgsql AS $$
DECLARE
    missing_line INTEGER;
    fee_sku VARCHAR(64);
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
    SELECT l.line_no INTO missing_line FROM ordering.quote_line l
      JOIN ordering.quote_price_tier t ON t.quote_line_id = l.id
     WHERE l.quote_id = NEW.id AND t.price_zone IN ('BELOW_FLOOR', 'BELOW_COST')
    UNION ALL
    SELECT l.line_no FROM ordering.quote_fee_line f
      JOIN ordering.quote_line l ON l.quote_id = f.quote_id AND l.sku = f.sku
     WHERE f.quote_id = NEW.id AND f.price_zone = 'BELOW_FLOOR'
     ORDER BY 1 LIMIT 1;
    IF FOUND AND NOT EXISTS (SELECT 1 FROM ordering.quote_price_review r
                              WHERE r.quote_id = NEW.id AND r.revision = NEW.revision AND r.outcome = 'APPROVED') THEN
        RAISE EXCEPTION 'quote % line %: priced below its floor with no approved price review of revision % (BR-Q11)',
            NEW.quote_number, missing_line, NEW.revision
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_send_ready';
    END IF;
    RETURN NEW;
END
$$;

COMMENT ON FUNCTION ordering.quote_send_ready() IS 'VC-2, VC-7, VC-9, VC-10, B2.3, B2.5: a quote becomes SENT only with its delivery address, origin warehouse, planned batches, every carton line''s batches and surcharge, a price band on every break of a carton line that is not KEEP, a plate charge on every plate fee of its own SKUs - a set printing the SKU, not borne by the company, its making no other order''s - and an approved price review of the revision when a break or a plate fee is below its floor (Quote.requireSendable and QuoteService.send say it first).';

-- 4. The order a quote becomes carries the makings it charges ------------------------------------------------------------

CREATE FUNCTION ordering.check_quote_plate_fee_recorded() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    fee_sku VARCHAR(64);
BEGIN
    SELECT f.sku INTO fee_sku FROM ordering.quote_fee_line f
      JOIN ordering.plate_set s ON s.id = f.plate_set_id
     WHERE f.quote_id = NEW.id AND f.kind = 'PLATE_FEE' AND s.plate_reuse = 'REUSABLE'
       AND s.fee_order_id IS DISTINCT FROM NEW.converted_order_id
     ORDER BY f.sku LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'quote %: its order does not carry the plate fee of % (BR-Q24)', NEW.quote_number, fee_sku
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_plate_fee_recorded';
    END IF;
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER tg_quote_plate_fee_recorded AFTER UPDATE OF status ON ordering.quote
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
    WHEN (NEW.status = 'CONVERTED' AND OLD.status IS DISTINCT FROM 'CONVERTED')
    EXECUTE FUNCTION ordering.check_quote_plate_fee_recorded();
