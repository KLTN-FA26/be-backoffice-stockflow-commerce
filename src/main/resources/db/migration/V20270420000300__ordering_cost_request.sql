-- =============================================================================
-- Pricing requests: the Accountant's queue "waiting for a cost" (quote rework 2026-12-15, ADR-0021; plan
-- THIET-KE-DU-LIEU c.8, KE-HOACH 3.6). Module: order.
--
-- A cost_request asks for a cost sheet of one customer's SKU covering some carton counts. At most one is OPEN per SKU:
-- a second source adds its cartons to it (BR-Q20). It is FULFILLED by the sheet saved for it, in the same transaction,
-- or CANCELLED when no source is left (the quote request closed with no quote drawn from it, the SKU retired, or Sales
-- cancelling with a reason). It is due cost_request_due_hours working hours after it opened (pricing_policy); the
-- reminder job stamps reminded_at / overdue_notified_at so nobody is told twice.
--
-- Its sources (cost_request_source): a customer's quote request (QUOTE_REQUEST, opened by the system; it may later name
-- the quote Sales drew from that request too - drawing a quote closes the request, and the source moves to the quote
-- rather than being withdrawn), Sales asking from a draft or not (SALES_ASK), a quote drawn up again (REQUOTE, the
-- system), or Sales adding cartons of a quote request (MERGE_ASK). Each carries the carton counts it needs.
--
-- A SKU whose design revises another names the older SKU (revision_of_*), for the queue's "revision of <SKU>" mark: it
-- must be the SKU of the parent of its approved snapshot.
-- =============================================================================

CREATE TABLE ordering.cost_request (
    id                          UUID         NOT NULL,
    customer_sku_id             UUID         NOT NULL,
    sku                         VARCHAR(64)  NOT NULL,
    customer_id                 UUID         NOT NULL,
    status                      VARCHAR(16)  NOT NULL,
    opened_at                   TIMESTAMPTZ  NOT NULL,
    due_at                      TIMESTAMPTZ  NOT NULL,
    reminded_at                 TIMESTAMPTZ,
    overdue_notified_at         TIMESTAMPTZ,
    fulfilled_by_sheet_id       UUID,
    fulfilled_at                TIMESTAMPTZ,
    cancelled_at                TIMESTAMPTZ,
    cancel_kind                 VARCHAR(24),
    cancel_reason               VARCHAR(500),
    revision_of_customer_sku_id UUID,
    revision_of_sku             VARCHAR(64),
    version                     BIGINT       NOT NULL DEFAULT 0,
    created_at                  TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    created_by                  VARCHAR(100),
    last_modified_at            TIMESTAMPTZ,
    last_modified_by            VARCHAR(100),
    CONSTRAINT pk_cost_request PRIMARY KEY (id),
    CONSTRAINT ck_cost_request_status CHECK (status IN ('OPEN', 'FULFILLED', 'CANCELLED')),
    CONSTRAINT ck_cost_request_due CHECK (due_at > opened_at),
    CONSTRAINT ck_cost_request_fulfilled CHECK ((status = 'FULFILLED') = (fulfilled_by_sheet_id IS NOT NULL)
        AND (fulfilled_by_sheet_id IS NULL) = (fulfilled_at IS NULL)),
    CONSTRAINT ck_cost_request_cancelled CHECK ((status = 'CANCELLED') = (cancelled_at IS NOT NULL)
        AND (cancelled_at IS NULL) = (cancel_kind IS NULL)
        AND (cancel_kind IS NULL OR cancel_kind IN ('BY_SALES', 'REQUEST_CLOSED', 'SKU_RETIRED'))
        AND (cancel_kind IS DISTINCT FROM 'BY_SALES' OR cancel_reason IS NOT NULL)
        AND (cancel_reason IS NULL OR (cancel_kind IS NOT NULL AND btrim(cancel_reason) <> ''))),
    CONSTRAINT ck_cost_request_revision_of CHECK ((revision_of_customer_sku_id IS NULL) = (revision_of_sku IS NULL)
        AND (revision_of_customer_sku_id IS NULL
             OR (revision_of_customer_sku_id <> customer_sku_id AND revision_of_sku <> sku))),
    CONSTRAINT fk_cost_request_customer_sku FOREIGN KEY (customer_sku_id) REFERENCES product.customer_skus (id)
        ON DELETE RESTRICT,
    CONSTRAINT fk_cost_request_sku FOREIGN KEY (sku) REFERENCES product.customer_skus (sku) ON DELETE RESTRICT,
    CONSTRAINT fk_cost_request_customer FOREIGN KEY (customer_id) REFERENCES customer.customer (id) ON DELETE RESTRICT,
    CONSTRAINT fk_cost_request_sheet FOREIGN KEY (fulfilled_by_sheet_id) REFERENCES ordering.sku_cost_sheet (id)
        ON DELETE RESTRICT,
    CONSTRAINT fk_cost_request_revision_of FOREIGN KEY (revision_of_customer_sku_id)
        REFERENCES product.customer_skus (id) ON DELETE RESTRICT,
    CONSTRAINT fk_cost_request_revision_of_sku FOREIGN KEY (revision_of_sku) REFERENCES product.customer_skus (sku)
        ON DELETE RESTRICT
);
CREATE UNIQUE INDEX uk_cost_request_open ON ordering.cost_request (customer_sku_id) WHERE status = 'OPEN';
CREATE INDEX ix_cost_request_due ON ordering.cost_request (due_at) WHERE status = 'OPEN';
CREATE INDEX ix_cost_request_customer ON ordering.cost_request (customer_id, opened_at DESC);
CREATE INDEX ix_cost_request_sheet ON ordering.cost_request (fulfilled_by_sheet_id)
    WHERE fulfilled_by_sheet_id IS NOT NULL;

COMMENT ON TABLE ordering.cost_request IS 'ADR-0021 (BR-Q20, BR-Q21): a request for a cost sheet of one customer''s SKU covering some carton counts - the Accountant''s queue. At most one OPEN per SKU; FULFILLED by the sheet saved for it, CANCELLED when no source is left.';
COMMENT ON COLUMN ordering.cost_request.due_at IS 'opened_at + pricing_policy.cost_request_due_hours working hours (BusinessHours.standard()).';
COMMENT ON COLUMN ordering.cost_request.reminded_at IS 'When the reminder before the due time was sent; null until then, so it is sent once.';
COMMENT ON COLUMN ordering.cost_request.overdue_notified_at IS 'When the overdue notice was sent; null until then, so it is sent once.';
COMMENT ON COLUMN ordering.cost_request.cancel_kind IS 'BY_SALES (with a reason), REQUEST_CLOSED (its quote request closed with no quote drawn from it), SKU_RETIRED.';
COMMENT ON COLUMN ordering.cost_request.revision_of_sku IS 'The SKU whose design this SKU''s design revises (the parent of its approved snapshot), set when it opens; "revision of <SKU>" in the queue.';

CREATE TRIGGER tg_cost_request_sku_matches BEFORE INSERT ON ordering.cost_request
    FOR EACH ROW EXECUTE FUNCTION ordering.check_customer_sku_matches('tg_cost_request_sku_matches');

CREATE TRIGGER tg_cost_request_immutable BEFORE UPDATE ON ordering.cost_request
    FOR EACH ROW EXECUTE FUNCTION platform.forbid_update_of('customer_sku_id', 'sku', 'customer_id', 'opened_at',
        'revision_of_customer_sku_id', 'revision_of_sku', 'fulfilled_by_sheet_id', 'fulfilled_at', 'cancelled_at',
        'cancel_kind', 'cancel_reason', 'reminded_at', 'overdue_notified_at');

-- OPEN -> FULFILLED or CANCELLED, once; the revision named is the SKU of the parent of the SKU's approved snapshot.
CREATE FUNCTION ordering.check_cost_request() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF TG_OP = 'UPDATE' AND OLD.status <> 'OPEN' AND NEW.status IS DISTINCT FROM OLD.status THEN
        RAISE EXCEPTION 'pricing request % is %: it does not move again', OLD.id, OLD.status
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_cost_request_check';
    END IF;
    IF TG_OP = 'INSERT' AND NEW.status <> 'OPEN' THEN
        RAISE EXCEPTION 'pricing request %: it opens OPEN', NEW.id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_cost_request_check';
    END IF;
    -- A half-named revision or the SKU itself is ck_cost_request_revision_of's to refuse.
    IF TG_OP = 'INSERT' AND NEW.revision_of_customer_sku_id IS NOT NULL AND NEW.revision_of_sku IS NOT NULL
       AND NEW.revision_of_customer_sku_id <> NEW.customer_sku_id AND NOT EXISTS (
            SELECT 1 FROM product.customer_skus c
              JOIN design.design_snapshot s ON s.id = c.design_snapshot_id
              JOIN design.design_draft d ON d.id = s.draft_id
              JOIN product.customer_skus p ON p.design_snapshot_id = d.parent_snapshot_id
             WHERE c.id = NEW.customer_sku_id AND p.id = NEW.revision_of_customer_sku_id
               AND p.sku = NEW.revision_of_sku) THEN
        RAISE EXCEPTION 'pricing request %: SKU % is not the one whose design SKU % revises', NEW.id,
            NEW.revision_of_sku, NEW.sku USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_cost_request_check';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_cost_request_check BEFORE INSERT OR UPDATE ON ordering.cost_request
    FOR EACH ROW EXECUTE FUNCTION ordering.check_cost_request();

-- A list of carton counts: at least one, each a count of 1 or more (a CHECK cannot read an array element by element).
CREATE FUNCTION ordering.is_carton_counts(counts INTEGER[]) RETURNS BOOLEAN
    LANGUAGE sql IMMUTABLE
    AS $$
    SELECT counts IS NOT NULL AND cardinality(counts) >= 1 AND array_ndims(counts) = 1
       AND NOT EXISTS (SELECT 1 FROM unnest(counts) AS c(n) WHERE n IS NULL OR n < 1)
$$;

CREATE TABLE ordering.cost_request_source (
    id               UUID         NOT NULL,
    cost_request_id  UUID         NOT NULL,
    kind             VARCHAR(16)  NOT NULL,
    quote_request_id UUID,
    quote_id         UUID,
    cartons          INTEGER[]    NOT NULL,
    requested_by     UUID,
    requested_at     TIMESTAMPTZ  NOT NULL,
    withdrawn_at     TIMESTAMPTZ,
    version          BIGINT       NOT NULL DEFAULT 0,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    created_by       VARCHAR(100),
    last_modified_at TIMESTAMPTZ,
    last_modified_by VARCHAR(100),
    CONSTRAINT pk_cost_request_source PRIMARY KEY (id),
    CONSTRAINT ck_cost_request_source_kind CHECK (kind IN ('QUOTE_REQUEST', 'SALES_ASK', 'REQUOTE', 'MERGE_ASK')),
    -- What each kind names: a quote request (which may later name the quote drawn from it), Sales' ask (from a draft
    -- or not), a quote drawn up again, or Sales adding cartons of a quote request. Sales' asks have who asked; the
    -- system's have nobody.
    CONSTRAINT ck_cost_request_source_shape CHECK (
        (kind = 'QUOTE_REQUEST' AND quote_request_id IS NOT NULL)
        OR (kind = 'MERGE_ASK' AND quote_request_id IS NOT NULL AND quote_id IS NULL AND requested_by IS NOT NULL)
        OR (kind = 'SALES_ASK' AND quote_request_id IS NULL AND requested_by IS NOT NULL)
        OR (kind = 'REQUOTE' AND quote_request_id IS NULL AND quote_id IS NOT NULL)),
    CONSTRAINT ck_cost_request_source_cartons CHECK (ordering.is_carton_counts(cartons)),
    CONSTRAINT ck_cost_request_source_withdrawn CHECK (withdrawn_at IS NULL OR withdrawn_at >= requested_at),
    CONSTRAINT fk_cost_request_source_request FOREIGN KEY (cost_request_id) REFERENCES ordering.cost_request (id)
        ON DELETE CASCADE,
    CONSTRAINT fk_cost_request_source_quote_request FOREIGN KEY (quote_request_id)
        REFERENCES design.design_project_quote_request (id) ON DELETE RESTRICT,
    CONSTRAINT fk_cost_request_source_quote FOREIGN KEY (quote_id) REFERENCES ordering.quote (id) ON DELETE RESTRICT,
    CONSTRAINT fk_cost_request_source_requested_by FOREIGN KEY (requested_by) REFERENCES identity.app_user (id)
);
CREATE UNIQUE INDEX uk_cost_request_source_request ON ordering.cost_request_source (cost_request_id, quote_request_id)
    WHERE quote_request_id IS NOT NULL;
CREATE INDEX ix_cost_request_source_cost_request ON ordering.cost_request_source (cost_request_id);
CREATE INDEX ix_cost_request_source_quote_request ON ordering.cost_request_source (quote_request_id)
    WHERE quote_request_id IS NOT NULL;
CREATE INDEX ix_cost_request_source_quote ON ordering.cost_request_source (quote_id) WHERE quote_id IS NOT NULL;

CREATE TRIGGER tg_cost_request_source_immutable BEFORE UPDATE ON ordering.cost_request_source
    FOR EACH ROW EXECUTE FUNCTION platform.forbid_update_of('cost_request_id', 'kind', 'quote_request_id', 'quote_id',
        'requested_by', 'requested_at', 'withdrawn_at');

COMMENT ON TABLE ordering.cost_request_source IS 'ADR-0021: why a pricing request is open and for which carton counts - a quote request, Sales asking, a quote drawn up again, or Sales adding a quote request''s cartons. A request with no source left that is not withdrawn is cancelled.';
COMMENT ON COLUMN ordering.cost_request_source.quote_id IS 'SALES_ASK from a draft, REQUOTE, or the quote Sales drew from the QUOTE_REQUEST source''s request (set once: drawing the quote closes the request without withdrawing the source).';
COMMENT ON COLUMN ordering.cost_request_source.cartons IS 'The carton counts this source needs priced: at least one, each 1 or more.';
COMMENT ON COLUMN ordering.cost_request_source.requested_by IS 'Who asked; null for a source the system opened (QUOTE_REQUEST, REQUOTE).';
