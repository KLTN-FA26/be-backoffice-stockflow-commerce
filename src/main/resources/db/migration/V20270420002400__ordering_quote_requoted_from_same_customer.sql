-- =============================================================================
-- A quote drawn up again names a source of its own customer (B3.1; BR-Q23; SOAT-CODE-11 #5).
--
-- quote.requoted_from_quote_id / requoted_from_order_id (V20270420001000, c.11) name the quote or order a draft was
-- drawn up again from: at most one (ck_quote_requote_source), never changed (tg_quote_requote_source_fixed). That the
-- source is the same customer's was stated only in RequoteService; it is stated here too (house rule: every invariant
-- twice). The columns are written once, at insert, so the check runs on INSERT only - and a quote's customer never
-- changes once a source is named, since tg_quote_requote_source_fixed and the quote's own rules keep both.
-- =============================================================================

CREATE FUNCTION ordering.check_quote_requote_same_customer() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    source_customer UUID;
BEGIN
    IF NEW.requoted_from_quote_id IS NOT NULL THEN
        SELECT q.customer_id INTO source_customer FROM ordering.quote q WHERE q.id = NEW.requoted_from_quote_id;
    ELSIF NEW.requoted_from_order_id IS NOT NULL THEN
        SELECT o.customer_id INTO source_customer FROM ordering.customer_order o WHERE o.id = NEW.requoted_from_order_id;
    ELSE
        RETURN NEW;
    END IF;
    -- A missing source is fk_quote_requoted_from_*'s to refuse.
    IF FOUND AND source_customer IS DISTINCT FROM NEW.customer_id THEN
        RAISE EXCEPTION 'quote %: drawn up again from a quote or order of another customer', NEW.quote_number
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_requote_same_customer';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_quote_requote_same_customer BEFORE INSERT ON ordering.quote
    FOR EACH ROW WHEN (NEW.requoted_from_quote_id IS NOT NULL OR NEW.requoted_from_order_id IS NOT NULL)
    EXECUTE FUNCTION ordering.check_quote_requote_same_customer();

COMMENT ON FUNCTION ordering.check_quote_requote_same_customer() IS 'B3.1 (SOAT-CODE-11 #5): a quote drawn up again names a quote or order of its own customer; RequoteService refuses it first (REQUOTE_SOURCE_INVALID, OTHER_CUSTOMER).';
