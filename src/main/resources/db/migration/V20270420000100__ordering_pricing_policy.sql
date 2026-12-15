-- =============================================================================
-- The margin policy (quote rework 2026-12-15, ADR-0021; plan THIET-KE-DU-LIEU c.1, c.2, c.6). Module: order.
--
-- A quote's floor and suggested price are worked out when they are read, never stored until a quote is sent or held
-- for approval: the cost of the price break (ordering.sku_cost_sheet, the Accountant's) times a markup pair taken from
-- three layers, the most specific winning:
--
--   (a) pricing_policy                the company default, one row (id 1), always there;
--   (b) margin_policy_product_type    one pair per print product type (product.print_product_types), optional;
--   (c) sku_margin_override           one pair per cost sheet in force, optional, with a reason (next migration).
--
--   floor     = ceil(cost x (1 + min_markup_percent / 100))                     to 1 VND
--   suggested = ceil(cost x (1 + target_markup_percent / 100)) to suggested_price_step
--
-- 0 <= min <= target <= 1000 everywhere (equal is allowed: there is then no "Sales decide" zone). The same row keeps the
-- settings of the flow: the default validity of a cost sheet, how many days before its end the Accountant is told, the
-- hour of the Sales Manager's daily digest, and the due times of a pricing request and of a price review, in working
-- hours of common BusinessHours.standard().
--
-- margin_policy_change is the one append-only history of the three layers (who, when, before, after, why). Its ids name
-- rows that may be gone (a product type layer removed, a superseded sheet), so they carry no FK; tools/db/orphan_check.sql
-- lists them as reviewed.
--
-- ordering.price_approval_setting stays: QuoteService reads its threshold until B2.3 (the corrected plan drops it in the
-- price review migration, with the classes that map it).
-- =============================================================================

CREATE TABLE ordering.pricing_policy (
    id                      SMALLINT     NOT NULL DEFAULT 1,
    min_markup_percent      NUMERIC(6,2) NOT NULL,
    target_markup_percent   NUMERIC(6,2) NOT NULL,
    suggested_price_step    INTEGER      NOT NULL,
    cost_validity_days      SMALLINT     NOT NULL,
    cost_expiry_notice_days SMALLINT     NOT NULL,
    cost_digest_time        TIME         NOT NULL,
    cost_request_due_hours  SMALLINT     NOT NULL,
    price_review_due_hours  SMALLINT     NOT NULL,
    updated_by              UUID,
    version                 BIGINT       NOT NULL DEFAULT 0,
    created_at              TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    created_by              VARCHAR(100),
    last_modified_at        TIMESTAMPTZ,
    last_modified_by        VARCHAR(100),
    CONSTRAINT pk_pricing_policy PRIMARY KEY (id),
    CONSTRAINT ck_pricing_policy_single CHECK (id = 1),
    CONSTRAINT ck_pricing_policy_markup CHECK (min_markup_percent >= 0 AND target_markup_percent >= min_markup_percent
        AND target_markup_percent <= 1000),
    CONSTRAINT ck_pricing_policy_price_step CHECK (suggested_price_step IN (1, 10, 50, 100, 500, 1000)),
    CONSTRAINT ck_pricing_policy_validity CHECK (cost_validity_days BETWEEN 1 AND 365),
    CONSTRAINT ck_pricing_policy_notice CHECK (cost_expiry_notice_days BETWEEN 1 AND 60),
    CONSTRAINT ck_pricing_policy_due_hours CHECK (cost_request_due_hours BETWEEN 1 AND 240
        AND price_review_due_hours BETWEEN 1 AND 240),
    CONSTRAINT fk_pricing_policy_updated_by FOREIGN KEY (updated_by) REFERENCES identity.app_user (id)
);
INSERT INTO ordering.pricing_policy (id, min_markup_percent, target_markup_percent, suggested_price_step,
                                     cost_validity_days, cost_expiry_notice_days, cost_digest_time,
                                     cost_request_due_hours, price_review_due_hours, created_by)
VALUES (1, 10.00, 30.00, 1, 30, 7, TIME '08:00', 8, 8, 'flyway');

COMMENT ON TABLE ordering.pricing_policy IS 'ADR-0021 layer (a): the company default markup pair and the settings of the cost and price review flow, one row (id 1), kept by the Sales Manager (sales-margin-policies:UPDATE). Each change is logged in margin_policy_change.';
COMMENT ON COLUMN ordering.pricing_policy.min_markup_percent IS 'Markup on cost giving the floor: floor = ceil(cost x (1 + this / 100)) to 1 VND.';
COMMENT ON COLUMN ordering.pricing_policy.target_markup_percent IS 'Markup on cost giving the suggested price, rounded up to suggested_price_step.';
COMMENT ON COLUMN ordering.pricing_policy.suggested_price_step IS 'VND step the suggested price of one unit is rounded up to; the floor is always rounded to 1 VND.';
COMMENT ON COLUMN ordering.pricing_policy.cost_validity_days IS 'Default validity of a new or extended cost sheet, in days.';
COMMENT ON COLUMN ordering.pricing_policy.cost_expiry_notice_days IS 'T1: the Accountant is told of cost sheets ending within this many days.';
COMMENT ON COLUMN ordering.pricing_policy.cost_digest_time IS 'T4: Vietnam time of the Sales Manager''s daily digest of new cost sheets, on working days.';
COMMENT ON COLUMN ordering.pricing_policy.cost_request_due_hours IS 'A pricing request is due this many working hours after it opens.';
COMMENT ON COLUMN ordering.pricing_policy.price_review_due_hours IS 'A price review is due this many working hours after it is submitted.';
COMMENT ON COLUMN ordering.pricing_policy.updated_by IS 'Who last changed it; null while it holds the seeded values.';

CREATE TABLE ordering.margin_policy_product_type (
    id                    UUID         NOT NULL,
    print_product_type_id UUID         NOT NULL,
    min_markup_percent    NUMERIC(6,2) NOT NULL,
    target_markup_percent NUMERIC(6,2) NOT NULL,
    version               BIGINT       NOT NULL DEFAULT 0,
    created_at            TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    created_by            VARCHAR(100),
    last_modified_at      TIMESTAMPTZ,
    last_modified_by      VARCHAR(100),
    CONSTRAINT pk_margin_policy_product_type PRIMARY KEY (id),
    CONSTRAINT uk_margin_policy_product_type UNIQUE (print_product_type_id),
    CONSTRAINT ck_margin_policy_product_type_markup CHECK (min_markup_percent >= 0
        AND target_markup_percent >= min_markup_percent AND target_markup_percent <= 1000),
    CONSTRAINT fk_margin_policy_product_type_type FOREIGN KEY (print_product_type_id)
        REFERENCES product.print_product_types (id) ON DELETE RESTRICT
);

COMMENT ON TABLE ordering.margin_policy_product_type IS 'ADR-0021 layer (b): the markup pair of one print product type. No row = the company default; back to the default = the row deleted (logged first). An INACTIVE type does not apply (read through product :: api).';

CREATE TABLE ordering.margin_policy_change (
    id                    UUID         NOT NULL,
    layer                 VARCHAR(16)  NOT NULL,
    print_product_type_id UUID,
    cost_sheet_id         UUID,
    min_cartons           INTEGER,
    field                 VARCHAR(32)  NOT NULL,
    min_before            NUMERIC(6,2),
    target_before         NUMERIC(6,2),
    min_after             NUMERIC(6,2),
    target_after          NUMERIC(6,2),
    value_before          INTEGER,
    value_after           INTEGER,
    note                  VARCHAR(500),
    quote_price_review_id UUID,
    changed_by            UUID         NOT NULL,
    changed_at            TIMESTAMPTZ  NOT NULL,
    created_at            TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_margin_policy_change PRIMARY KEY (id),
    CONSTRAINT ck_margin_policy_change_layer CHECK (layer IN ('DEFAULT', 'PRODUCT_TYPE', 'SKU')),
    CONSTRAINT ck_margin_policy_change_field CHECK (field IN ('MARKUP', 'SUGGESTED_PRICE_STEP', 'COST_VALIDITY_DAYS',
        'COST_EXPIRY_NOTICE_DAYS', 'COST_DIGEST_TIME', 'COST_REQUEST_DUE_HOURS', 'PRICE_REVIEW_DUE_HOURS')),
    -- What each layer names: the default names nothing, a product type layer its type, a SKU layer its cost sheet and,
    -- for a pair of one carton break, that break. Only the default carries the settings that are not a pair.
    CONSTRAINT ck_margin_policy_change_target CHECK (
        (layer = 'DEFAULT' AND print_product_type_id IS NULL AND cost_sheet_id IS NULL AND min_cartons IS NULL)
        OR (layer = 'PRODUCT_TYPE' AND print_product_type_id IS NOT NULL AND cost_sheet_id IS NULL
            AND min_cartons IS NULL AND field = 'MARKUP')
        OR (layer = 'SKU' AND print_product_type_id IS NULL AND cost_sheet_id IS NOT NULL
            AND (min_cartons IS NULL OR min_cartons >= 1) AND field = 'MARKUP')),
    -- A pair moves as a pair, inside 0 <= min <= target <= 1000; a null side is a layer set or removed (the default is
    -- never removed); a setting has both values and no pair.
    CONSTRAINT ck_margin_policy_change_values CHECK (
        (field = 'MARKUP'
            AND value_before IS NULL AND value_after IS NULL
            AND (min_before IS NULL) = (target_before IS NULL) AND (min_after IS NULL) = (target_after IS NULL)
            AND (min_before IS NOT NULL OR min_after IS NOT NULL)
            AND (min_before IS NULL OR (min_before >= 0 AND target_before >= min_before AND target_before <= 1000))
            AND (min_after IS NULL OR (min_after >= 0 AND target_after >= min_after AND target_after <= 1000))
            AND (layer <> 'DEFAULT' OR (min_before IS NOT NULL AND min_after IS NOT NULL)))
        OR (field <> 'MARKUP'
            AND min_before IS NULL AND target_before IS NULL AND min_after IS NULL AND target_after IS NULL
            AND value_before IS NOT NULL AND value_after IS NOT NULL)),
    CONSTRAINT ck_margin_policy_change_note CHECK ((note IS NULL OR btrim(note) <> '')
        AND (layer <> 'SKU' OR note IS NOT NULL)),
    CONSTRAINT ck_margin_policy_change_review CHECK (quote_price_review_id IS NULL OR layer = 'SKU'),
    CONSTRAINT fk_margin_policy_change_by FOREIGN KEY (changed_by) REFERENCES identity.app_user (id)
);
CREATE INDEX ix_margin_policy_change_at ON ordering.margin_policy_change (changed_at DESC, id DESC);
CREATE INDEX ix_margin_policy_change_sheet ON ordering.margin_policy_change (cost_sheet_id, changed_at DESC)
    WHERE cost_sheet_id IS NOT NULL;
CREATE INDEX ix_margin_policy_change_type ON ordering.margin_policy_change (print_product_type_id, changed_at DESC)
    WHERE print_product_type_id IS NOT NULL;
CREATE TRIGGER tg_margin_policy_change_append_only BEFORE DELETE OR UPDATE
    ON ordering.margin_policy_change FOR EACH ROW EXECUTE FUNCTION platform.append_only();

COMMENT ON TABLE ordering.margin_policy_change IS 'ADR-0021: the history of the three margin layers and of the policy settings - who, when, before, after, why. Append-only; its ids name rows that may be gone, so no FK.';
COMMENT ON COLUMN ordering.margin_policy_change.min_cartons IS 'SKU layer: the carton break whose own pair changed; null = the pair of every other break.';
COMMENT ON COLUMN ordering.margin_policy_change.value_before IS 'A setting other than a pair; COST_DIGEST_TIME as minutes after midnight.';
COMMENT ON COLUMN ordering.margin_policy_change.quote_price_review_id IS 'The price review the SKU band came from ("approve and keep as the SKU''s band"); no FK, as the log outlives it.';
