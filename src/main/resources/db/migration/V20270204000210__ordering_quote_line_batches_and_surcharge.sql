-- =============================================================================
-- Cartons per delivery batch, the shipping surcharge per carton and the budget per carton of a quote line, and the
-- send-readiness rule of a quote (shipping fee plan 2026-12-01, VC-1, VC-2, VC-10, VC-11; HOP-DONG-API §1.2, §1.6,
-- §1.7, §2.2).
--
--   batch_cartons                 VC-10: the line's cartons in each planned delivery batch, one element per batch
--                                 (quote.planned_delivery_batches of them - a rule across rows, kept by the aggregate),
--                                 none negative, adding up to the line's cartons. Each batch is estimated on its own.
--   shipping_surcharge_per_carton VC-2: what Sales charge per carton for the shipping, whole VND 0..10 000 000; the
--                                 quote's SHIPPING_FEE line is the sum of surcharge x cartons over the lines (VC-1)
--   freight_budget_per_carton     VC-11: the budget of one carton of the line, from the estimate the revision was sent
--                                 with (budget x carton m3 / quote m3); copied to the order line at conversion
--
-- All three exist on carton lines only. No backfill: lines saved before have none; a draft saved after this file gets
-- an even split and N = 1 when Sales give none.
--
-- tg_quote_send_ready (the second statement of Quote.requireSendable): a quote moves to SENT only with its delivery
-- address, its origin warehouse, its planned batches, and every carton line's batches and surcharge. It fires on the
-- move to SENT only, so quotes sent before this file are untouched.
-- =============================================================================

CREATE FUNCTION ordering.int_array_sum(integer[]) RETURNS BIGINT
    LANGUAGE sql IMMUTABLE PARALLEL SAFE AS $$ SELECT COALESCE(SUM(x), 0) FROM unnest($1) AS x $$;

COMMENT ON FUNCTION ordering.int_array_sum(integer[]) IS 'The sum of an integer array as BIGINT (0 for an empty one): what ck_quote_line_batch_cartons compares with cartons.';

ALTER TABLE ordering.quote_line
    ADD COLUMN batch_cartons                 INTEGER[],
    ADD COLUMN shipping_surcharge_per_carton NUMERIC(19,4),
    ADD COLUMN freight_budget_per_carton     NUMERIC(19,4),
    ADD CONSTRAINT ck_quote_line_batch_cartons CHECK (batch_cartons IS NULL OR (cartons IS NOT NULL
        AND array_ndims(batch_cartons) = 1 AND cardinality(batch_cartons) BETWEEN 1 AND 20
        AND array_position(batch_cartons, NULL) IS NULL
        AND 0 <= ALL (batch_cartons) AND ordering.int_array_sum(batch_cartons) = cartons)),
    ADD CONSTRAINT ck_quote_line_shipping_surcharge CHECK (shipping_surcharge_per_carton IS NULL OR (cartons IS NOT NULL
        AND shipping_surcharge_per_carton BETWEEN 0 AND 10000000
        AND shipping_surcharge_per_carton = trunc(shipping_surcharge_per_carton))),
    ADD CONSTRAINT ck_quote_line_freight_budget CHECK (freight_budget_per_carton IS NULL
        OR (cartons IS NOT NULL AND freight_budget_per_carton >= 0));

COMMENT ON COLUMN ordering.quote_line.batch_cartons IS 'VC-10: cartons of the line in each planned delivery batch (one element per batch, none negative, summing to cartons). Default: an even split.';
COMMENT ON COLUMN ordering.quote_line.shipping_surcharge_per_carton IS 'VC-2: the shipping surcharge per carton Sales set, whole VND 0..10 000 000; the SHIPPING_FEE line is the sum of surcharge x cartons (VC-1). Required on every carton line to send.';
COMMENT ON COLUMN ordering.quote_line.freight_budget_per_carton IS 'VC-11: the shipping budget of one carton of the line from the estimate the revision was sent with (budget x carton m3 / quote m3); NULL before the send, for a carton that could not be measured, or when nothing was priced.';

CREATE FUNCTION ordering.quote_send_ready() RETURNS trigger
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
    RETURN NEW;
END
$$;

COMMENT ON FUNCTION ordering.quote_send_ready() IS 'VC-2, VC-7, VC-9, VC-10: a quote becomes SENT only with its delivery address, origin warehouse, planned batches, and every carton line''s batches and surcharge (Quote.requireSendable says it first).';

CREATE TRIGGER tg_quote_send_ready BEFORE UPDATE OF status ON ordering.quote FOR EACH ROW
    WHEN (NEW.status = 'SENT' AND OLD.status IS DISTINCT FROM 'SENT')
    EXECUTE FUNCTION ordering.quote_send_ready();
