-- =============================================================================
-- A price review is judged on the costs of the approval day (owner decision D1, QUYET-DINH-16-12; KE-HOACH 3.8).
--
-- The Sales Manager approves the quote's prices, not the figures of the day they were submitted: at the approval every
-- break and plate fee is measured again against the costs, the margin policy and the plate sets then in force, and
-- those figures are frozen on the quote when it goes SENT. The submission is kept as history.
--
--   quote_price_review_line.stage   SUBMITTED (what the quote was sent for review with) or APPROVED (what the approval
--                                   measured; only on an APPROVED review, the same breaks as the submission)
--   quote_price_review.below_cost   says what the lines of the deciding stage say: the approval's once approved, the
--                                   submission's otherwise - so ck_quote_price_review_below_cost_reason asks for the
--                                   reason on the figures of the approval day
--   tg_quote_send_ready             a quote sent through an approved review carries exactly the figures that review
--                                   approved on every banded break and charged plate fee
--
-- The rows written before keep their meaning: every existing line was a submission's, and an approved review of
-- before has no approval lines - none exists outside test data (QD-1), so its check is simply that it has none either.
-- =============================================================================

-- 1. Which figures a line holds ----------------------------------------------------------------------------------------

ALTER TABLE ordering.quote_price_review_line ADD COLUMN stage VARCHAR(16) NOT NULL DEFAULT 'SUBMITTED';
ALTER TABLE ordering.quote_price_review_line ALTER COLUMN stage DROP DEFAULT;
ALTER TABLE ordering.quote_price_review_line
    ADD CONSTRAINT ck_quote_price_review_line_stage CHECK (stage IN ('SUBMITTED', 'APPROVED')),
    DROP CONSTRAINT uk_quote_price_review_line,
    ADD CONSTRAINT uk_quote_price_review_line UNIQUE NULLS NOT DISTINCT (review_id, stage, kind, line_no, min_cartons);

COMMENT ON COLUMN ordering.quote_price_review_line.stage IS 'D1: SUBMITTED - the figures the quote was sent for review with; APPROVED - the figures measured again at the approval (the costs and policy of that day), the ones frozen on the quote. APPROVED lines only on an APPROVED review, naming the same breaks as its SUBMITTED ones.';
COMMENT ON TABLE ordering.quote_price_review_line IS 'B2.3 (THIET-KE c.10), D1: one price break of a goods line (or a plate fee, B2.5) of a review: as the quote was submitted (stage SUBMITTED) and, once approved, as measured at the approval (stage APPROVED) - price, cost, floor, suggested price, pair, layer and zone, per unit. Kept as written; the margin is read from price and unit_cost, never stored.';

-- 2. A line joins only a review still waiting ------------------------------------------------------------------------

CREATE FUNCTION ordering.check_quote_price_review_line_waiting() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    review_outcome VARCHAR(16);
BEGIN
    SELECT r.outcome INTO review_outcome FROM ordering.quote_price_review r WHERE r.id = NEW.review_id;
    IF review_outcome IS DISTINCT FROM 'PENDING' THEN
        RAISE EXCEPTION 'price review % is %: its figures are kept as decided', NEW.review_id, review_outcome
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_price_review_line_waiting';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_quote_price_review_line_waiting BEFORE INSERT ON ordering.quote_price_review_line
    FOR EACH ROW EXECUTE FUNCTION ordering.check_quote_price_review_line_waiting();

-- 3. below_cost says what the deciding figures say; approval figures only on an approval, of the same breaks ----------

CREATE OR REPLACE FUNCTION ordering.check_quote_price_review_below_cost() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    -- Read through jsonb: PL/pgSQL plans NEW.review_id even in the branch not taken, and the review row has none.
    review UUID := CASE WHEN TG_TABLE_NAME = 'quote_price_review' THEN NEW.id
                        ELSE (to_jsonb(NEW) ->> 'review_id')::uuid END;
    flagged BOOLEAN;
    review_outcome VARCHAR(16);
    deciding VARCHAR(16);
BEGIN
    SELECT r.below_cost, r.outcome INTO flagged, review_outcome FROM ordering.quote_price_review r WHERE r.id = review;
    IF NOT FOUND THEN
        RETURN NULL;
    END IF;
    deciding := CASE WHEN review_outcome = 'APPROVED' THEN 'APPROVED' ELSE 'SUBMITTED' END;
    IF flagged IS DISTINCT FROM EXISTS (SELECT 1 FROM ordering.quote_price_review_line l
                                         WHERE l.review_id = review AND l.stage = deciding
                                           AND l.price_zone = 'BELOW_COST') THEN
        RAISE EXCEPTION 'price review %: below_cost must say whether a line of it is BELOW_COST (% figures)', review,
            deciding USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_price_review_below_cost';
    END IF;
    IF review_outcome <> 'APPROVED' AND EXISTS (SELECT 1 FROM ordering.quote_price_review_line l
                                                 WHERE l.review_id = review AND l.stage = 'APPROVED') THEN
        RAISE EXCEPTION 'price review % is %: only an approval keeps the figures it measured', review, review_outcome
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_price_review_approval_lines';
    END IF;
    IF review_outcome = 'APPROVED' AND EXISTS (
            (SELECT l.kind, l.line_no, l.min_cartons FROM ordering.quote_price_review_line l
              WHERE l.review_id = review AND l.stage = 'SUBMITTED'
             EXCEPT
             SELECT l.kind, l.line_no, l.min_cartons FROM ordering.quote_price_review_line l
              WHERE l.review_id = review AND l.stage = 'APPROVED')
            UNION ALL
            (SELECT l.kind, l.line_no, l.min_cartons FROM ordering.quote_price_review_line l
              WHERE l.review_id = review AND l.stage = 'APPROVED'
             EXCEPT
             SELECT l.kind, l.line_no, l.min_cartons FROM ordering.quote_price_review_line l
              WHERE l.review_id = review AND l.stage = 'SUBMITTED')) THEN
        RAISE EXCEPTION 'price review %: the approval measures exactly the breaks submitted', review
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_price_review_approval_lines';
    END IF;
    RETURN NULL;
END
$$;

DROP TRIGGER tg_quote_price_review_below_cost ON ordering.quote_price_review;
CREATE CONSTRAINT TRIGGER tg_quote_price_review_below_cost AFTER INSERT OR UPDATE OF below_cost, outcome
    ON ordering.quote_price_review DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ordering.check_quote_price_review_below_cost();

COMMENT ON COLUMN ordering.quote_price_review.below_cost IS 'B2.3, D1: a line of the deciding figures is BELOW_COST - the approval''s once approved, the submission''s otherwise (tg_quote_price_review_below_cost keeps it equal to them). Approving it needs a reason.';

-- 4. Sent with the figures it was approved on --------------------------------------------------------------------------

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

COMMENT ON FUNCTION ordering.quote_send_ready() IS 'VC-2, VC-7, VC-9, VC-10, B2.3, B2.5, D1: a quote becomes SENT only with its delivery address, origin warehouse, planned batches, every carton line''s batches and surcharge, a price band on every break of a carton line that is not KEEP, a plate charge on every plate fee of its own SKUs - a set printing the SKU, not borne by the company, its making no other order''s - an approved price review of the revision when a break or a plate fee is below its floor, and, sent through an approval, exactly the figures that approval measured on every banded break and charged plate fee (Quote.requireSendable and QuoteService.send / approvePrice say it first).';
