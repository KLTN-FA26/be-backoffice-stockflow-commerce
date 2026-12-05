-- Owner decision 2026-12-05: Sales may let one batch leave before payment; debt remains unchanged.
CREATE TABLE payment.handover_grant (
    id uuid PRIMARY KEY,
    order_id uuid NOT NULL REFERENCES ordering.customer_order(id),
    batch_id uuid NOT NULL REFERENCES ordering.delivery_batch(id),
    reason varchar(500) NOT NULL,
    granted_by uuid NOT NULL REFERENCES identity.app_user(id),
    granted_at timestamptz NOT NULL,
    revoked_by uuid REFERENCES identity.app_user(id),
    revoked_at timestamptz,
    version bigint NOT NULL DEFAULT 0,
    created_at timestamptz NOT NULL DEFAULT now(),
    created_by varchar(255),
    last_modified_at timestamptz,
    last_modified_by varchar(255),
    CONSTRAINT ck_handover_grant_reason CHECK (length(reason) BETWEEN 1 AND 500 AND reason ~ '[^[:space:]]'),
    CONSTRAINT ck_handover_grant_revocation CHECK (
        (revoked_by IS NULL) = (revoked_at IS NULL) AND (revoked_at IS NULL OR revoked_at >= granted_at))
);
CREATE UNIQUE INDEX uk_handover_grant_live_batch ON payment.handover_grant(batch_id) WHERE revoked_at IS NULL;
CREATE INDEX ix_handover_grant_order ON payment.handover_grant(order_id, granted_at DESC);
COMMENT ON TABLE payment.handover_grant IS
    'Sales exception for one batch handover only; never a receipt, debt reduction or credit approval. Reuses sales-contracts:UPDATE.';
