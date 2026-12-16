-- =============================================================================
-- ordering: a plate fee below the plates' cost is below cost for the price review (QUYET-DINH-16-12 C6; SOAT-CODE-13
-- Q5). Module: order. Java says it first (QuotePriceReviews.Line.belowCost, read by QuotePriceApproval.belowCost and
-- QuotePriceReviewsAdapter).
--
-- Owner rules: the floor of a plate fee is the plates' cost (no markup, KE-HOACH 3.11.5); a waiver needs the Sales
-- Manager; selling below cost needs a reason (BR-Q15). A plate fee's zone is AT_OR_ABOVE_SUGGESTED or BELOW_FLOOR - its
-- floor being its cost, BELOW_FLOOR is below the cost (a fee of 0 included), so approving it needs the reason exactly as
-- a goods price BELOW_COST does.
--
--   quote_price_review.below_cost         says whether a line of the deciding figures is BELOW_COST, or a PLATE_FEE line
--                                         BELOW_FLOOR (tg_quote_price_review_below_cost, V20270420002120's function on
--                                         its latest body, one condition widened) - so
--                                         ck_quote_price_review_below_cost_reason asks the approval for its reason.
-- Existing rows: a review still waiting whose submission holds a plate fee below its floor is flagged now (a rejection
-- or a withdrawal keeps the submission's flag, which must say what its lines say). A decided review is left as decided.
-- =============================================================================

-- 1. below_cost counts a plate fee below its floor -----------------------------------------------------------------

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
                                           AND (l.price_zone = 'BELOW_COST'
                                                OR (l.kind = 'PLATE_FEE' AND l.price_zone = 'BELOW_FLOOR'))) THEN
        RAISE EXCEPTION 'price review %: below_cost must say whether a line of it is below its cost (% figures)', review,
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

-- 2. Reviews still waiting -----------------------------------------------------------------------------------------------

UPDATE ordering.quote_price_review r
   SET below_cost = TRUE, last_modified_by = 'flyway'
 WHERE r.outcome = 'PENDING' AND NOT r.below_cost
   AND EXISTS (SELECT 1 FROM ordering.quote_price_review_line l
                WHERE l.review_id = r.id AND l.stage = 'SUBMITTED' AND l.kind = 'PLATE_FEE'
                  AND l.price_zone = 'BELOW_FLOOR');

COMMENT ON COLUMN ordering.quote_price_review.below_cost IS 'B2.3, D1, SOAT-CODE-13 Q5: a line of the deciding figures is under its cost - BELOW_COST, or a plate fee BELOW_FLOOR (its floor is the plates'' cost) - the approval''s once approved, the submission''s otherwise (tg_quote_price_review_below_cost keeps it equal to them). Approving it needs a reason.';
