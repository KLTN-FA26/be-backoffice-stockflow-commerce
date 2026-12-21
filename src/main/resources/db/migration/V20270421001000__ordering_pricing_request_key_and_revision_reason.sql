-- Quote rework 18/12, lane L1 (HOP-DONG-API §2.5): the client's key of a pricing request confirmed by Sales. The same
-- key sent again answers the request it created, whoever's tab sent it twice; one request per key and one key per
-- request. A side table, not a column of the request: only the confirmation writes it, a revision or a merge has none,
-- and the request's own row stays as the domain writes it. Written once, never changed (platform.append_only).

CREATE TABLE ordering.pricing_request_key (
    request_key         UUID        NOT NULL,
    pricing_request_id  UUID        NOT NULL,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_pricing_request_key PRIMARY KEY (request_key),
    CONSTRAINT uk_pricing_request_key_request UNIQUE (pricing_request_id),
    CONSTRAINT fk_pricing_request_key_request FOREIGN KEY (pricing_request_id)
        REFERENCES ordering.pricing_request (id)
);

COMMENT ON TABLE ordering.pricing_request_key IS 'Quote rework 18/12: the client key (requestId) Sales confirmed a pricing request with; a repeated key answers the same request. Append-only.';

CREATE TRIGGER tg_pricing_request_key_append_only
    BEFORE UPDATE OR DELETE ON ordering.pricing_request_key
    FOR EACH ROW EXECUTE FUNCTION platform.append_only();

-- Why Sales sent a revision again (HOP-DONG-API §2.6 revisionReason): every revision after the first says why, the
-- first says nothing; written with the revision and never changed.
ALTER TABLE ordering.pricing_request
    ADD COLUMN revision_reason VARCHAR(500),
    ADD CONSTRAINT ck_pricing_request_revision_reason CHECK ((revision_no = 1) = (revision_reason IS NULL)
        AND (revision_reason IS NULL OR btrim(revision_reason) <> ''));

COMMENT ON COLUMN ordering.pricing_request.revision_reason IS 'Quote rework 18/12: why Sales revised the request (revision 2 on); NULL on the first revision. Never changes.';

CREATE TRIGGER tg_pricing_request_revision_reason_frozen BEFORE UPDATE ON ordering.pricing_request
    FOR EACH ROW EXECUTE FUNCTION ordering.forbid_any_update_of('revision_reason');
