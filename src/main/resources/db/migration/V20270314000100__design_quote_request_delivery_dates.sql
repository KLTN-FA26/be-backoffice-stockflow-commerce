-- =============================================================================
-- The customer suggests several delivery dates when asking a quote (plan 2 of 2026-12-04, section C). Modules: design
-- (the request) and order (the quote drawn from it). Only columns are added; no row changes meaning.
--
-- design.design_project_quote_request.desired_delivery_dates: the dates the customer would like the goods delivered
-- on, one per delivery, ascending, at most 20; empty when they asked one date or none. A suggestion for Sales only -
-- nothing is scheduled from it; the contract's schedule is the agreement. desired_delivery_date stays the first
-- delivery's date: when the list is not empty it is its first element (ck_dpqr_desired_dates). Each date is today or
-- later when asked, which the application checks (a CHECK cannot read the clock); the first one, the earliest, is
-- desired_delivery_date and so is held by ck_design_project_quote_request_delivery_date.
--
-- ordering.quote.suggested_delivery_dates: the dates the requests the quote answers suggested - the request it was
-- drawn from, and the merge asks Sales absorbed into it - ascending, at most 20. Kept for the contract of the order the
-- quote becomes, whose form offers them as the batches' "deliver by" days. Never edited by Sales: the quote's own
-- requested_delivery_date is what they change.
--
-- design.dates_ascending / ordering.dates_ascending: whether a date array has no NULL and is strictly ascending (so with
-- no date twice); one per schema, as each module keeps its own functions.
-- =============================================================================

CREATE FUNCTION design.dates_ascending(dates date[]) RETURNS boolean
    LANGUAGE sql IMMUTABLE PARALLEL SAFE AS $$
    SELECT array_position(dates, NULL) IS NULL
       AND NOT EXISTS (SELECT 1 FROM generate_subscripts(dates, 1) AS i
                        WHERE i > array_lower(dates, 1) AND dates[i] <= dates[i - 1])
$$;

COMMENT ON FUNCTION design.dates_ascending(date[]) IS 'Plan 2 of 2026-12-04, section C: no NULL element, each date after the one before it (so none twice). Used by the CHECK of design.design_project_quote_request.desired_delivery_dates.';

ALTER TABLE design.design_project_quote_request
    ADD COLUMN desired_delivery_dates date[] NOT NULL DEFAULT '{}',
    ADD CONSTRAINT ck_dpqr_desired_dates CHECK (
        cardinality(desired_delivery_dates) <= 20
        AND array_ndims(desired_delivery_dates) IS NOT DISTINCT FROM
            (CASE WHEN cardinality(desired_delivery_dates) = 0 THEN NULL ELSE 1 END)
        AND design.dates_ascending(desired_delivery_dates)
        AND (cardinality(desired_delivery_dates) = 0
             OR desired_delivery_dates[array_lower(desired_delivery_dates, 1)] IS NOT DISTINCT FROM desired_delivery_date));

COMMENT ON COLUMN design.design_project_quote_request.desired_delivery_dates IS 'Plan 2 of 2026-12-04, section C: the delivery dates the customer suggested, one per delivery, ascending, at most 20; empty for one date or none. When not empty its first element is desired_delivery_date. A suggestion for Sales, never a schedule.';

CREATE FUNCTION ordering.dates_ascending(dates date[]) RETURNS boolean
    LANGUAGE sql IMMUTABLE PARALLEL SAFE AS $$
    SELECT array_position(dates, NULL) IS NULL
       AND NOT EXISTS (SELECT 1 FROM generate_subscripts(dates, 1) AS i
                        WHERE i > array_lower(dates, 1) AND dates[i] <= dates[i - 1])
$$;

COMMENT ON FUNCTION ordering.dates_ascending(date[]) IS 'Plan 2 of 2026-12-04, section C: no NULL element, each date after the one before it (so none twice). Used by the CHECK of ordering.quote.suggested_delivery_dates (design.dates_ascending is its twin in the design schema: each module keeps its own functions).';

ALTER TABLE ordering.quote
    ADD COLUMN suggested_delivery_dates date[] NOT NULL DEFAULT '{}',
    ADD CONSTRAINT ck_quote_suggested_delivery_dates CHECK (
        cardinality(suggested_delivery_dates) <= 20
        AND array_ndims(suggested_delivery_dates) IS NOT DISTINCT FROM
            (CASE WHEN cardinality(suggested_delivery_dates) = 0 THEN NULL ELSE 1 END)
        AND ordering.dates_ascending(suggested_delivery_dates));

COMMENT ON COLUMN ordering.quote.suggested_delivery_dates IS 'Plan 2 of 2026-12-04, section C: the delivery dates the customer suggested on the requests this quote answers (the one it was drawn from, the merge asks absorbed into it), ascending, at most 20. Offered by the contract form of the order it becomes; never edited.';
