-- =============================================================================
-- Pricing requests: a quote request's withdrawn source no longer blocks it from asking again (SOAT-CODE-3 #1).
-- Module: order. Follows V20270420000300__ordering_cost_request.
--
-- uk_cost_request_source_request counted withdrawn sources, so a quote request whose source on an open request was
-- withdrawn (its design left the request, the SKU was blocked for a while, the quote drawn from it dropped the SKU)
-- could never name that request again while it stayed open for another reason: the cartons it asked again were
-- dropped and nobody was asked for them. The rule is now the aggregate's (CostRequest.add): at most one LIVE source of
-- a quote request per request; a withdrawn one stays as the record of what was asked before, and a new source asks
-- again. What a request must price is the union of its live sources' counts.
--
-- A withdrawn source asks nothing: its cartons are frozen with it (CostRequest.Source.recount refuses a withdrawn
-- source; tg_cost_request_source_withdrawn_frozen says it again).
--
-- Due time (SOAT-CODE-3 #10): pricing_policy.cost_request_due_hours counts the hours of an eight-hour working day, so
-- eight of them are one whole day of the 08:00-17:30 calendar (CostRequest.dueAt) - "1 ngày làm việc".
-- =============================================================================

DROP INDEX ordering.uk_cost_request_source_request;
CREATE UNIQUE INDEX uk_cost_request_source_request ON ordering.cost_request_source (cost_request_id, quote_request_id)
    WHERE quote_request_id IS NOT NULL AND withdrawn_at IS NULL;
COMMENT ON INDEX ordering.uk_cost_request_source_request IS 'SOAT-CODE-3 #1: at most one live source of a quote request per pricing request; a withdrawn one may be followed by a new one.';

CREATE FUNCTION ordering.check_cost_request_source_withdrawn_frozen() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF OLD.withdrawn_at IS NOT NULL AND NEW.cartons IS DISTINCT FROM OLD.cartons THEN
        RAISE EXCEPTION 'pricing request source % was withdrawn: it asks nothing more', OLD.id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_cost_request_source_withdrawn_frozen';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_cost_request_source_withdrawn_frozen BEFORE UPDATE ON ordering.cost_request_source
    FOR EACH ROW EXECUTE FUNCTION ordering.check_cost_request_source_withdrawn_frozen();

COMMENT ON COLUMN ordering.cost_request.due_at IS 'opened_at + pricing_policy.cost_request_due_hours hours of an eight-hour working day, each eight one whole working day of BusinessHours.standard() (CostRequest.dueAt).';
