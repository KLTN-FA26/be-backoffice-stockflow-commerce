-- =============================================================================
-- A customer asks to merge designs into a live quote of the same project and address (flow audit 2026-12-03 §4,
-- decisions Q1, Q2, Q11-Q13). Module: design.
--
-- A merge ask is a design_project_quote_request with merge_quote_id: the STANDARD quote the customer chose (a quote
-- converted into an order takes the merge in its supplementary quote, §6). Its lines say what to do with a design
-- already on that quote (on_existing: REPLACE its cartons, or ADD to them; NULL for a design new to it). What became of
-- it is merge_outcome:
--
--   status  merge_quote_id  merge_outcome
--   OPEN    set             NULL         waiting for Sales                     (one per quote: ..._merge_pending)
--   CLOSED  set             ABSORBED     merged into merged_into_quote_id (the quote itself, or its supplement)
--   OPEN    set             DECLINED     declined; now an ordinary request of its project and address
--   CLOSED  set             DECLINED     declined while the address had an ordinary request open: closed
--   either  set             WITHDRAWN    the customer took it back: closed, or an ordinary request (SEPARATE)
--
-- A merge ask still waiting is not the ordinary request of its address: uk_design_project_quote_request_open_address
-- leaves it out, so a project may have both; once decided, an open one counts again.
--
-- merge_decided_by is NULL when the system decided (the quote was cancelled or expired, §4.6).
-- tg_dpqr_merge_target: the quote is of the request's project and of its customer, and never changes.
-- tg_dpqr_line_on_existing (deferred): on_existing is only on the lines of a merge ask.
-- =============================================================================

ALTER TABLE design.design_project_quote_request
    ADD COLUMN merge_quote_id uuid,
    ADD COLUMN merged_into_quote_id uuid,
    ADD COLUMN merge_outcome varchar(12),
    ADD COLUMN merge_decided_at timestamptz,
    ADD COLUMN merge_decided_by uuid,
    ADD COLUMN merge_decline_reason varchar(500);

ALTER TABLE design.design_project_quote_request
    ADD CONSTRAINT fk_dpqr_merge_quote FOREIGN KEY (merge_quote_id) REFERENCES ordering.quote (id),
    ADD CONSTRAINT fk_dpqr_merged_into_quote FOREIGN KEY (merged_into_quote_id) REFERENCES ordering.quote (id),
    ADD CONSTRAINT fk_dpqr_merge_decided_by FOREIGN KEY (merge_decided_by) REFERENCES identity.app_user (id),
    ADD CONSTRAINT ck_dpqr_merge_outcome CHECK (merge_outcome IS NULL
        OR merge_outcome IN ('ABSORBED', 'DECLINED', 'WITHDRAWN')),
    ADD CONSTRAINT ck_dpqr_merge_shape CHECK (
        (merge_outcome IS NULL OR merge_quote_id IS NOT NULL)
        AND ((merge_outcome IS NULL) = (merge_decided_at IS NULL))
        AND ((merge_outcome IS NOT DISTINCT FROM 'ABSORBED') = (merged_into_quote_id IS NOT NULL))
        AND (merge_outcome IS DISTINCT FROM 'ABSORBED' OR status = 'CLOSED')
        AND ((merge_outcome IS NOT DISTINCT FROM 'DECLINED') =
             (merge_decline_reason IS NOT NULL AND btrim(merge_decline_reason) <> '')));

ALTER TABLE design.design_project_quote_request_line
    ADD COLUMN on_existing varchar(8),
    ADD CONSTRAINT ck_dpqr_line_on_existing CHECK (on_existing IS NULL OR on_existing IN ('REPLACE', 'ADD'));

DROP INDEX design.uk_design_project_quote_request_open_address;
CREATE UNIQUE INDEX uk_design_project_quote_request_open_address ON design.design_project_quote_request
    (project_id, address_key) WHERE status = 'OPEN' AND (merge_quote_id IS NULL OR merge_outcome IS NOT NULL);
CREATE UNIQUE INDEX uk_design_project_quote_request_merge_pending ON design.design_project_quote_request
    (merge_quote_id) WHERE status = 'OPEN' AND merge_quote_id IS NOT NULL AND merge_outcome IS NULL;
CREATE INDEX ix_dpqr_merged_into_quote ON design.design_project_quote_request (merged_into_quote_id)
    WHERE merged_into_quote_id IS NOT NULL;

COMMENT ON COLUMN design.design_project_quote_request.merge_quote_id IS 'Flow audit 2026-12-03 §4: the STANDARD quote of the project the customer asked to merge this request into; NULL on an ordinary request. Never changes.';
COMMENT ON COLUMN design.design_project_quote_request.merged_into_quote_id IS 'Flow audit 2026-12-03 §4.4: the quote that took the lines (the quote itself, or the supplementary quote of its order); set exactly when merge_outcome = ABSORBED.';
COMMENT ON COLUMN design.design_project_quote_request.merge_outcome IS 'Flow audit 2026-12-03 §4.1: NULL while waiting; ABSORBED, DECLINED (with merge_decline_reason) or WITHDRAWN once decided.';
COMMENT ON COLUMN design.design_project_quote_request.merge_decided_by IS 'Who decided the merge ask: the salesperson, the customer withdrawing it, or NULL when the system did (its quote cancelled or expired).';
COMMENT ON COLUMN design.design_project_quote_request_line.on_existing IS 'Flow audit 2026-12-03 §4.1: on a merge ask, what to do with a design already on the quote - REPLACE its cartons or ADD to them; NULL for a design new to it.';

-- The quote a merge ask names is a quote of its project and of its customer, and the ask keeps it; the quote that took
-- the lines is one of the project too.
CREATE FUNCTION design.check_quote_request_merge_target() RETURNS trigger
    LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'UPDATE' AND NEW.merge_quote_id IS DISTINCT FROM OLD.merge_quote_id THEN
        RAISE EXCEPTION 'tg_dpqr_merge_target: request % keeps the quote it asked to merge into', OLD.id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_dpqr_merge_target';
    END IF;
    IF TG_OP = 'INSERT' AND NEW.merge_quote_id IS NOT NULL AND NOT EXISTS (
            SELECT 1 FROM ordering.quote q JOIN design.design_project p ON p.id = NEW.project_id
             WHERE q.id = NEW.merge_quote_id AND q.project_id = p.id AND q.customer_id = p.customer_id) THEN
        RAISE EXCEPTION 'tg_dpqr_merge_target: quote % is not a quote of project % and its customer',
                NEW.merge_quote_id, NEW.project_id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_dpqr_merge_target';
    END IF;
    IF NEW.merged_into_quote_id IS NOT NULL
       AND (TG_OP = 'INSERT' OR NEW.merged_into_quote_id IS DISTINCT FROM OLD.merged_into_quote_id)
       AND NOT EXISTS (SELECT 1 FROM ordering.quote q JOIN design.design_project p ON p.id = NEW.project_id
                        WHERE q.id = NEW.merged_into_quote_id AND q.project_id = p.id
                          AND q.customer_id = p.customer_id) THEN
        RAISE EXCEPTION 'tg_dpqr_merge_target: quote % that took the lines is not a quote of project %',
                NEW.merged_into_quote_id, NEW.project_id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_dpqr_merge_target';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_dpqr_merge_target
    BEFORE INSERT OR UPDATE OF merge_quote_id, merged_into_quote_id ON design.design_project_quote_request
    FOR EACH ROW EXECUTE FUNCTION design.check_quote_request_merge_target();

-- on_existing only on a merge ask's lines; checked at commit, since a request and its lines are written in one go.
CREATE FUNCTION design.check_quote_request_line_on_existing() RETURNS trigger
    LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.on_existing IS NOT NULL AND NOT EXISTS (
            SELECT 1 FROM design.design_project_quote_request r
             WHERE r.id = NEW.request_id AND r.merge_quote_id IS NOT NULL) THEN
        RAISE EXCEPTION 'tg_dpqr_line_on_existing: request % is not a merge ask, its lines say nothing of a quote',
                NEW.request_id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_dpqr_line_on_existing';
    END IF;
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER tg_dpqr_line_on_existing
    AFTER INSERT OR UPDATE OF on_existing ON design.design_project_quote_request_line
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION design.check_quote_request_line_on_existing();
