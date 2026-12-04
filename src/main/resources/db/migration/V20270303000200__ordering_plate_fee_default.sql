-- =============================================================================
-- Default plate (mould) fees, kept by the Sales Manager (pricing plan 2026-12-03 section 3; kltn-docs 14 BR-17).
-- Module: order.
--
-- A SKU printed for the first time carries a plate-fee line Sales price by hand. This table is what that line will
-- start from: an amount per catalogue product and number of print colours, the most specific row winning
--   (product, colours) -> (product, any colours) -> (every product, colours) -> (every product, any colours).
-- Sales may still change the amount on the quote. Whether the business wants this table at all is the owner's open
-- question 4 of the plan; nothing reads it yet but its own lookup endpoint.
--
-- tax_rate: the plate fee's own VAT rate (plan, VAT section: Luat 48/2024/QH15 art. 9.3 gives 10 % by inference, and
-- the 8 % reduction of Nghi quyet 204/2025/QH15 may or may not reach paper cups). Null follows the STANDARD class rate
-- in force on the day (ordering.tax_rate / tax_rate_period), so no rate is written into code or here.
--
-- Each create, change and removal is one row of plate_fee_default_change, append-only; that log names the product and
-- colours itself and has no key to the row, so a removed default keeps its history. No row is seeded: the owner has
-- not set any amount.
-- =============================================================================

CREATE TABLE ordering.plate_fee_default (
    id               UUID          NOT NULL,
    product_id       UUID,
    colour_count     SMALLINT,
    amount           NUMERIC(19,4) NOT NULL,
    tax_rate         NUMERIC(5,2),
    updated_by       UUID          NOT NULL,
    version          BIGINT        NOT NULL DEFAULT 0,
    created_at       TIMESTAMPTZ   NOT NULL DEFAULT NOW(),
    created_by       VARCHAR(100),
    last_modified_at TIMESTAMPTZ,
    last_modified_by VARCHAR(100),
    CONSTRAINT pk_plate_fee_default PRIMARY KEY (id),
    CONSTRAINT ck_plate_fee_default_amount CHECK (amount >= 0 AND amount = trunc(amount)),
    CONSTRAINT ck_plate_fee_default_colours CHECK (colour_count IS NULL OR colour_count BETWEEN 1 AND 12),
    CONSTRAINT ck_plate_fee_default_tax_rate CHECK (tax_rate IS NULL OR (tax_rate >= 0 AND tax_rate < 100)),
    CONSTRAINT fk_plate_fee_default_product FOREIGN KEY (product_id) REFERENCES product.products (id) ON DELETE CASCADE,
    CONSTRAINT fk_plate_fee_default_updated_by FOREIGN KEY (updated_by) REFERENCES identity.app_user (id)
);
-- One row per (product or every product, colours or any): a NULL here is a value of its own, not "unknown".
CREATE UNIQUE INDEX uk_plate_fee_default_key ON ordering.plate_fee_default
    (COALESCE(product_id, '00000000-0000-0000-0000-000000000000'::uuid), COALESCE(colour_count, 0));
CREATE INDEX ix_plate_fee_default_product ON ordering.plate_fee_default (product_id);

COMMENT ON TABLE ordering.plate_fee_default IS 'Pricing plan 2026-12-03 section 3: the plate fee a first-time SKU''s fee line starts from, by catalogue product (null = every product) and print colours (null = any); the most specific row wins. Kept by the Sales Manager (sales-pricing-settings:UPDATE).';
COMMENT ON COLUMN ordering.plate_fee_default.amount IS 'VND excl. VAT, whole dong; 0 allowed (no plate fee for that product).';
COMMENT ON COLUMN ordering.plate_fee_default.tax_rate IS 'The plate fee''s own VAT percent; null = the STANDARD class rate in force on the day (ordering.tax_rate, tax_rate_period).';

CREATE TABLE ordering.plate_fee_default_change (
    id                   UUID          NOT NULL,
    plate_fee_default_id UUID          NOT NULL,
    action               VARCHAR(8)    NOT NULL,
    product_id           UUID,
    colour_count         SMALLINT,
    amount_before        NUMERIC(19,4),
    amount_after         NUMERIC(19,4),
    tax_rate_before      NUMERIC(5,2),
    tax_rate_after       NUMERIC(5,2),
    changed_at           TIMESTAMPTZ   NOT NULL,
    changed_by           UUID          NOT NULL,
    note                 VARCHAR(500),
    created_at           TIMESTAMPTZ   NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_plate_fee_default_change PRIMARY KEY (id),
    CONSTRAINT ck_plate_fee_default_change_action CHECK (action IN ('CREATE', 'UPDATE', 'DELETE')),
    CONSTRAINT ck_plate_fee_default_change_shape CHECK (
        (action = 'CREATE' AND amount_before IS NULL AND tax_rate_before IS NULL AND amount_after IS NOT NULL)
        OR (action = 'DELETE' AND amount_before IS NOT NULL AND amount_after IS NULL AND tax_rate_after IS NULL)
        OR (action = 'UPDATE' AND amount_before IS NOT NULL AND amount_after IS NOT NULL
            AND (amount_before <> amount_after OR tax_rate_before IS DISTINCT FROM tax_rate_after))),
    CONSTRAINT ck_plate_fee_default_change_values CHECK ((amount_before IS NULL OR amount_before >= 0)
        AND (amount_after IS NULL OR amount_after >= 0)
        AND (tax_rate_before IS NULL OR (tax_rate_before >= 0 AND tax_rate_before < 100))
        AND (tax_rate_after IS NULL OR (tax_rate_after >= 0 AND tax_rate_after < 100))),
    CONSTRAINT ck_plate_fee_default_change_note CHECK (note IS NULL OR btrim(note) <> ''),
    CONSTRAINT fk_plate_fee_default_change_by FOREIGN KEY (changed_by) REFERENCES identity.app_user (id)
);
CREATE INDEX ix_plate_fee_default_change_at ON ordering.plate_fee_default_change (changed_at DESC, id DESC);
CREATE TRIGGER tg_plate_fee_default_change_append_only BEFORE DELETE OR UPDATE
    ON ordering.plate_fee_default_change FOR EACH ROW EXECUTE FUNCTION platform.append_only();

COMMENT ON TABLE ordering.plate_fee_default_change IS 'Pricing plan 2026-12-03 section 3: every create, change and removal of a default plate fee, with who and why. No key to the row, so a removed default keeps its history. Append-only.';
