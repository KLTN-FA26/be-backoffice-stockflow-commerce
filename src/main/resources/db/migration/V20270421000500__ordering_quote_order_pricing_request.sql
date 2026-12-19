-- =============================================================================
-- Quotes and orders name the pricing request they come from (quote rework 2026-12-18; THIET-KE-BE D6, D12, §2 L0).
-- Module: order.
--
--   quote.pricing_request_id         the costed request a quote was drawn from (L2 makes it required for a quote sent);
--                                    at most one live quote per request - a quote cancelled before it was ever sent
--                                    gives its request back (QUOTED -> COSTED). It moves only while the quote is a
--                                    DRAFT, and only to a newer revision of the same root (a rebase, D12).
--   quote_line.pricing_request_line_id  the request line a quote line prices.
--   customer_order.pricing_request_id   the request the order's quote came from, written once: the route is read live
--                                    from it, never copied (D6).
--   order_line.pricing_request_line_id  the request line an order line is, or the supplement request's line that
--                                    added it.
--
-- All nullable: quotes and orders placed before, and fixture orders, have none (D7's branch).
-- =============================================================================

ALTER TABLE ordering.quote
    ADD COLUMN pricing_request_id UUID,
    ADD CONSTRAINT fk_quote_pricing_request FOREIGN KEY (pricing_request_id) REFERENCES ordering.pricing_request (id);
CREATE INDEX ix_quote_pricing_request ON ordering.quote (pricing_request_id) WHERE pricing_request_id IS NOT NULL;
CREATE UNIQUE INDEX uk_quote_pricing_request_live ON ordering.quote (pricing_request_id)
    WHERE pricing_request_id IS NOT NULL AND NOT (status = 'CANCELLED' AND sent_at IS NULL);

COMMENT ON COLUMN ordering.quote.pricing_request_id IS 'Quote rework 18/12: the costed pricing request the quote was drawn from; one live quote per request (uk_quote_pricing_request_live). Moves only while DRAFT, to a newer revision of the same root (rebase, D12).';

CREATE FUNCTION ordering.check_quote_pricing_request() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    request ordering.pricing_request%ROWTYPE;
    previous ordering.pricing_request%ROWTYPE;
BEGIN
    IF NEW.pricing_request_id IS NULL THEN
        IF TG_OP = 'UPDATE' AND OLD.pricing_request_id IS NOT NULL THEN
            RAISE EXCEPTION 'quote %: the pricing request it was drawn from is never taken away', NEW.quote_number
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_pricing_request_customer';
        END IF;
        RETURN NEW;
    END IF;
    SELECT * INTO request FROM ordering.pricing_request r WHERE r.id = NEW.pricing_request_id;
    IF NOT FOUND THEN
        RETURN NEW; -- fk_quote_pricing_request reports it
    END IF;
    IF request.customer_id <> NEW.customer_id THEN
        RAISE EXCEPTION 'quote %: pricing request % is another customer''s', NEW.quote_number, request.request_number
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_pricing_request_customer';
    END IF;
    IF TG_OP = 'UPDATE' AND OLD.pricing_request_id IS NOT NULL
       AND NEW.pricing_request_id IS DISTINCT FROM OLD.pricing_request_id THEN
        SELECT * INTO previous FROM ordering.pricing_request r WHERE r.id = OLD.pricing_request_id;
        IF OLD.status <> 'DRAFT' OR NEW.status <> 'DRAFT' THEN
            RAISE EXCEPTION 'quote % is %: it moves to another revision of its pricing request only as a draft',
                NEW.quote_number, OLD.status
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_pricing_request_customer';
        END IF;
        IF request.root_id <> previous.root_id OR request.revision_no <= previous.revision_no THEN
            RAISE EXCEPTION 'quote %: pricing request % revision % is not a newer revision of %', NEW.quote_number,
                request.request_number, request.revision_no, previous.request_number
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_pricing_request_customer';
        END IF;
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_quote_pricing_request_customer BEFORE INSERT OR UPDATE OF pricing_request_id, customer_id
    ON ordering.quote FOR EACH ROW EXECUTE FUNCTION ordering.check_quote_pricing_request();

ALTER TABLE ordering.quote_line
    ADD COLUMN pricing_request_line_id UUID,
    ADD CONSTRAINT fk_quote_line_pricing_request_line FOREIGN KEY (pricing_request_line_id)
        REFERENCES ordering.pricing_request_line (id);
CREATE INDEX ix_quote_line_pricing_request_line ON ordering.quote_line (pricing_request_line_id)
    WHERE pricing_request_line_id IS NOT NULL;

COMMENT ON COLUMN ordering.quote_line.pricing_request_line_id IS 'Quote rework 18/12: the pricing request line this quote line prices (its SKU, cartons and batches); NULL on quotes of before.';

ALTER TABLE ordering.customer_order
    ADD COLUMN pricing_request_id UUID,
    ADD CONSTRAINT fk_customer_order_pricing_request FOREIGN KEY (pricing_request_id)
        REFERENCES ordering.pricing_request (id);
CREATE INDEX ix_customer_order_pricing_request ON ordering.customer_order (pricing_request_id)
    WHERE pricing_request_id IS NOT NULL;

COMMENT ON COLUMN ordering.customer_order.pricing_request_id IS 'Quote rework 18/12 (D6): the pricing request the order''s quote came from, written once; its current route is the order''s warehouse and producers, read live. NULL for orders placed before and fixture orders (D7).';

-- Written once, and the request is the order's customer's.
CREATE FUNCTION ordering.check_customer_order_pricing_request() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF TG_OP = 'UPDATE' AND OLD.pricing_request_id IS NOT NULL
       AND NEW.pricing_request_id IS DISTINCT FROM OLD.pricing_request_id THEN
        RAISE EXCEPTION 'order %: the pricing request it came from is written once', OLD.order_number
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_customer_order_pricing_request_once';
    END IF;
    IF NEW.pricing_request_id IS NOT NULL AND NOT EXISTS (
            SELECT 1 FROM ordering.pricing_request r
             WHERE r.id = NEW.pricing_request_id AND r.customer_id = NEW.customer_id) THEN
        RAISE EXCEPTION 'order %: pricing request % is not its customer''s', NEW.order_number, NEW.pricing_request_id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_customer_order_pricing_request_once';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_customer_order_pricing_request_once BEFORE INSERT OR UPDATE OF pricing_request_id
    ON ordering.customer_order FOR EACH ROW EXECUTE FUNCTION ordering.check_customer_order_pricing_request();

ALTER TABLE ordering.order_line
    ADD COLUMN pricing_request_line_id UUID,
    ADD CONSTRAINT fk_order_line_pricing_request_line FOREIGN KEY (pricing_request_line_id)
        REFERENCES ordering.pricing_request_line (id);
CREATE INDEX ix_order_line_pricing_request_line ON ordering.order_line (pricing_request_line_id)
    WHERE pricing_request_line_id IS NOT NULL;

COMMENT ON COLUMN ordering.order_line.pricing_request_line_id IS 'Quote rework 18/12 (D6): the pricing request line this order line is - of the order''s own request, or of a SUPPLEMENT request amending the order; NULL on orders of before.';

-- The request line is a line of the order's request, or of a supplement request amending this order, with the order
-- line's SKU and carton.
CREATE FUNCTION ordering.check_order_line_pricing_request_line() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF NOT EXISTS (
            SELECT 1
              FROM ordering.pricing_request_line l
              JOIN ordering.pricing_request r ON r.id = l.pricing_request_id
              JOIN ordering.customer_order o ON o.id = NEW.order_id
             WHERE l.id = NEW.pricing_request_line_id
               AND (r.id = o.pricing_request_id OR (r.source = 'SUPPLEMENT' AND r.amends_order_id = o.id))
               AND l.sku = NEW.sku AND l.units_per_carton IS NOT DISTINCT FROM NEW.units_per_carton) THEN
        RAISE EXCEPTION 'order line %: pricing request line % is not a line of SKU % of the order''s request or of a '
            'supplement to it', NEW.id, NEW.pricing_request_line_id, NEW.sku
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_order_line_pricing_request_line';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_order_line_pricing_request_line BEFORE INSERT OR UPDATE OF pricing_request_line_id, sku,
    units_per_carton ON ordering.order_line FOR EACH ROW WHEN (NEW.pricing_request_line_id IS NOT NULL)
    EXECUTE FUNCTION ordering.check_order_line_pricing_request_line();
