-- =============================================================================
-- A price review is a review of zones, not of a threshold (ADR-0021; KE-HOACH 3.7, 3.8, 3.10; THIET-KE-DU-LIEU c.10,
-- c.11, d; B2.3).
--
-- A quote waits for the Sales Manager when a break is priced below its floor (BELOW_FLOOR) or below its cost
-- (BELOW_COST); the reference price and the threshold under it are gone. Each submission keeps what the approver saw, one
-- row per price break of a goods line (and, from B2.5, per plate fee) in ordering.quote_price_review_line - the price,
-- the cost, the floor, the suggested price, the pair and its layer, the zone - in place of the old lines jsonb, so a
-- report reads the figures decided on whatever happened to the costs since.
--
--   quote_price_review.due_at        when the Sales Manager should have answered (submitted + price_review_due_hours)
--   quote_price_review.below_cost    a line of the submission is BELOW_COST (kept equal by a deferred trigger)
--   quote_price_review.note_to_sales whether Sales read the approver's note (reason); the approver chooses
--   an approval of a BELOW_COST submission needs its reason (ck_quote_price_review_below_cost_reason)
--
-- The rows of the old shape are deleted (they measured a threshold that no longer means anything; QD-1: every database
-- holds demo or test data, and the demo has none), and a draft still waiting is Sales' to send again. The old
-- threshold's tables go with it (ordering.price_approval_setting, _change). A SKU band set from a review now also needs
-- the review to have had no break below cost (tg_sku_margin_override_from_review, as V20270420000200 announced).
-- =============================================================================

-- 1. The rows of the old shape ---------------------------------------------------------------------------------------

UPDATE ordering.quote SET price_review = 'NONE' WHERE price_review = 'PENDING';
DELETE FROM ordering.quote_price_review;

ALTER TABLE ordering.quote_price_review
    DROP CONSTRAINT ck_quote_price_review_threshold,
    DROP CONSTRAINT ck_quote_price_review_lines,
    DROP COLUMN threshold_percent,
    DROP COLUMN lines,
    ADD COLUMN due_at        TIMESTAMPTZ NOT NULL,
    ADD COLUMN below_cost    BOOLEAN     NOT NULL,
    ADD COLUMN note_to_sales BOOLEAN     NOT NULL DEFAULT FALSE,
    ADD CONSTRAINT ck_quote_price_review_due CHECK (due_at > submitted_at),
    ADD CONSTRAINT ck_quote_price_review_below_cost_reason CHECK (
        NOT (outcome = 'APPROVED' AND below_cost) OR (reason IS NOT NULL AND btrim(reason) <> '')),
    ADD CONSTRAINT ck_quote_price_review_note_to_sales CHECK (NOT note_to_sales OR reason IS NOT NULL);

COMMENT ON COLUMN ordering.quote_price_review.due_at IS 'B2.3: when the Sales Manager should have answered - submitted_at plus pricing_policy.price_review_due_hours.';
COMMENT ON COLUMN ordering.quote_price_review.below_cost IS 'B2.3: a line of the submission is BELOW_COST (tg_quote_price_review_below_cost keeps it equal to its lines). Approving it needs a reason; it never becomes a SKU band.';
COMMENT ON COLUMN ordering.quote_price_review.note_to_sales IS 'B2.3: whether Sales read the approver''s note (reason). Rejections always tell Sales why.';
COMMENT ON COLUMN ordering.quote_price_review.reason IS 'Why it was rejected (required), or the approver''s note (required when below_cost; Sales read it only with note_to_sales).';

-- 2. What the approver saw --------------------------------------------------------------------------------------------

CREATE TABLE ordering.quote_price_review_line (
    id                    UUID          NOT NULL,
    review_id             UUID          NOT NULL,
    kind                  VARCHAR(16)   NOT NULL,
    line_no               INTEGER       NOT NULL,
    sku                   VARCHAR(64)   NOT NULL,
    min_cartons           INTEGER,
    price                 NUMERIC(19,0) NOT NULL,
    unit_cost             NUMERIC(19,0) NOT NULL,
    floor_price           NUMERIC(19,0) NOT NULL,
    suggested_price       NUMERIC(19,0),
    min_markup_percent    NUMERIC(6,2),
    target_markup_percent NUMERIC(6,2),
    band_layer            VARCHAR(16),
    cost_sheet_id         UUID,
    price_zone            VARCHAR(24)   NOT NULL,
    created_at            TIMESTAMPTZ   NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_quote_price_review_line PRIMARY KEY (id),
    CONSTRAINT uk_quote_price_review_line UNIQUE NULLS NOT DISTINCT (review_id, kind, line_no, min_cartons),
    CONSTRAINT fk_quote_price_review_line_review FOREIGN KEY (review_id)
        REFERENCES ordering.quote_price_review (id) ON DELETE CASCADE,
    CONSTRAINT fk_quote_price_review_line_cost_sheet FOREIGN KEY (cost_sheet_id)
        REFERENCES ordering.sku_cost_sheet (id) ON DELETE RESTRICT,
    CONSTRAINT ck_quote_price_review_line_kind CHECK (kind IN ('GOODS', 'PLATE_FEE')),
    CONSTRAINT ck_quote_price_review_line_no CHECK (line_no >= 1),
    CONSTRAINT ck_quote_price_review_line_sku CHECK (btrim(sku) <> ''),
    -- A goods break: its cartons, a band of a cost sheet and a suggested price. A plate fee (B2.5): its cost is its
    -- floor, no cartons, no pair, no suggested price.
    CONSTRAINT ck_quote_price_review_line_shape CHECK (
        (kind = 'GOODS' AND min_cartons >= 1 AND suggested_price IS NOT NULL AND min_markup_percent IS NOT NULL
            AND target_markup_percent IS NOT NULL AND band_layer IS NOT NULL AND cost_sheet_id IS NOT NULL)
        OR (kind = 'PLATE_FEE' AND min_cartons IS NULL AND suggested_price IS NULL AND min_markup_percent IS NULL
            AND target_markup_percent IS NULL AND band_layer IS NULL AND cost_sheet_id IS NULL
            AND floor_price = unit_cost)),
    CONSTRAINT ck_quote_price_review_line_figures CHECK (price >= 0 AND unit_cost >= 0 AND floor_price >= unit_cost
        AND (suggested_price IS NULL OR suggested_price >= floor_price)),
    CONSTRAINT ck_quote_price_review_line_markup CHECK (min_markup_percent IS NULL OR (min_markup_percent >= 0
        AND target_markup_percent >= min_markup_percent AND target_markup_percent <= 1000)),
    CONSTRAINT ck_quote_price_review_line_layer CHECK (
        band_layer IS NULL OR band_layer IN ('DEFAULT', 'PRODUCT_TYPE', 'SKU', 'SKU_BREAK')),
    CONSTRAINT ck_quote_price_review_line_zone CHECK (
        price_zone IN ('AT_OR_ABOVE_SUGGESTED', 'DISCRETION', 'BELOW_FLOOR', 'BELOW_COST')
        AND price_zone = CASE WHEN kind = 'GOODS'
                              THEN ordering.price_zone_of(price, unit_cost, floor_price, suggested_price)
                              WHEN price >= floor_price THEN 'AT_OR_ABOVE_SUGGESTED'
                              ELSE 'BELOW_FLOOR' END)
);
CREATE INDEX ix_quote_price_review_line_cost_sheet ON ordering.quote_price_review_line (cost_sheet_id)
    WHERE cost_sheet_id IS NOT NULL;

CREATE TRIGGER tg_quote_price_review_line_append_only BEFORE UPDATE ON ordering.quote_price_review_line
    FOR EACH ROW EXECUTE FUNCTION platform.append_only();

COMMENT ON TABLE ordering.quote_price_review_line IS 'B2.3 (THIET-KE c.10): one price break of a goods line (or a plate fee, B2.5) as the Sales Manager saw it when the quote was sent for review: price, cost, floor, suggested price, pair, layer and zone, per unit. Kept as written; the margin is read from price and unit_cost, never stored.';
COMMENT ON COLUMN ordering.quote_price_review_line.min_cartons IS 'The break''s cartons on a goods line; NULL for a plate fee.';
COMMENT ON COLUMN ordering.quote_price_review_line.cost_sheet_id IS 'The cost sheet the goods break was measured against.';

-- 3. below_cost says what the lines say ------------------------------------------------------------------------------

CREATE FUNCTION ordering.check_quote_price_review_below_cost() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    -- Read through jsonb: PL/pgSQL plans NEW.review_id even in the branch not taken, and the review row has none.
    review UUID := CASE WHEN TG_TABLE_NAME = 'quote_price_review' THEN NEW.id
                        ELSE (to_jsonb(NEW) ->> 'review_id')::uuid END;
    flagged BOOLEAN;
BEGIN
    SELECT r.below_cost INTO flagged FROM ordering.quote_price_review r WHERE r.id = review;
    IF NOT FOUND THEN
        RETURN NULL;
    END IF;
    IF flagged IS DISTINCT FROM EXISTS (SELECT 1 FROM ordering.quote_price_review_line l
                                         WHERE l.review_id = review AND l.price_zone = 'BELOW_COST') THEN
        RAISE EXCEPTION 'price review %: below_cost must say whether a line of it is BELOW_COST', review
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_price_review_below_cost';
    END IF;
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER tg_quote_price_review_below_cost AFTER INSERT OR UPDATE OF below_cost
    ON ordering.quote_price_review DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ordering.check_quote_price_review_below_cost();
CREATE CONSTRAINT TRIGGER tg_quote_price_review_line_below_cost AFTER INSERT
    ON ordering.quote_price_review_line DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ordering.check_quote_price_review_below_cost();

-- 4. A SKU band from a review: approved, its reason, and nothing of it below cost -------------------------------------

CREATE OR REPLACE FUNCTION ordering.check_sku_margin_override_from_review() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF NEW.from_price_review_id IS NOT NULL AND NOT EXISTS (
            SELECT 1 FROM ordering.quote_price_review r
             WHERE r.id = NEW.from_price_review_id AND r.outcome = 'APPROVED' AND r.reason = NEW.reason
               AND NOT r.below_cost) THEN
        RAISE EXCEPTION 'band %: a band from a price review needs the review approved, its reason, none of it below cost',
            NEW.id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_sku_margin_override_from_review';
    END IF;
    RETURN NULL;
END
$$;

-- 5. The threshold under the reference price, gone --------------------------------------------------------------------

DROP TABLE ordering.price_approval_setting_change;
DROP TABLE ordering.price_approval_setting;
