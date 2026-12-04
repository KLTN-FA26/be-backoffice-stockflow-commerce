-- =============================================================================
-- The price-approval threshold, kept by the Sales Manager on screen (pricing plan 2026-12-03 section 1, owner decision
-- Q6; kltn-docs 14 BR-10, D40, D111). Until now it was stockflow.order.quote.price-approval-percent, a figure in the
-- configuration file that nobody on the business side could change. Module: order.
--
--   threshold_percent  a quote line priced more than this percent below its reference (the customer's own price, else
--                      the variant's standard price) waits for the Sales Manager before the customer sees it; the
--                      floor Sales may price at without asking is reference x (1 - this / 100).
--
-- One row (id = 1), seeded with the 10 % the configuration defaulted to; each change is one row of
-- price_approval_setting_change, append-only: who, when, from, to and why. The price review already keeps the
-- threshold it was decided at (quote_price_review.threshold_percent), so a later change moves no decision taken.
-- [0, 100): at 100 % a price of 0 would pass, and QuotePriceCheck refuses such a threshold as a value.
-- =============================================================================

CREATE TABLE ordering.price_approval_setting (
    id                SMALLINT     NOT NULL DEFAULT 1,
    threshold_percent NUMERIC(5,2) NOT NULL,
    updated_by        UUID,
    version           BIGINT       NOT NULL DEFAULT 0,
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    created_by        VARCHAR(100),
    last_modified_at  TIMESTAMPTZ,
    last_modified_by  VARCHAR(100),
    CONSTRAINT pk_price_approval_setting PRIMARY KEY (id),
    CONSTRAINT ck_price_approval_setting_single CHECK (id = 1),
    CONSTRAINT ck_price_approval_setting_threshold CHECK (threshold_percent >= 0 AND threshold_percent < 100),
    CONSTRAINT fk_price_approval_setting_updated_by FOREIGN KEY (updated_by) REFERENCES identity.app_user (id)
);
INSERT INTO ordering.price_approval_setting (id, threshold_percent, created_by) VALUES (1, 10.00, 'flyway');

COMMENT ON TABLE ordering.price_approval_setting IS '14 BR-10 (pricing plan 2026-12-03, Q6): the one row of the price-approval threshold, kept by the Sales Manager (sales-pricing-settings:UPDATE), read by Sales. Each change is logged in price_approval_setting_change.';
COMMENT ON COLUMN ordering.price_approval_setting.threshold_percent IS '14 BR-10: a price more than this percent below its reference waits for the Sales Manager; the floor is reference x (1 - this / 100). [0, 100), 2 decimals.';
COMMENT ON COLUMN ordering.price_approval_setting.updated_by IS 'Who last changed it; null while it holds the seeded value.';

CREATE TABLE ordering.price_approval_setting_change (
    id               UUID         NOT NULL,
    changed_at       TIMESTAMPTZ  NOT NULL,
    changed_by       UUID         NOT NULL,
    threshold_before NUMERIC(5,2) NOT NULL,
    threshold_after  NUMERIC(5,2) NOT NULL,
    note             VARCHAR(500),
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_price_approval_setting_change PRIMARY KEY (id),
    CONSTRAINT ck_price_approval_setting_change_range CHECK (threshold_before >= 0 AND threshold_before < 100
        AND threshold_after >= 0 AND threshold_after < 100),
    CONSTRAINT ck_price_approval_setting_change_changed CHECK (threshold_before <> threshold_after),
    CONSTRAINT ck_price_approval_setting_change_note CHECK (note IS NULL OR btrim(note) <> ''),
    CONSTRAINT fk_price_approval_setting_change_by FOREIGN KEY (changed_by) REFERENCES identity.app_user (id)
);
CREATE INDEX ix_price_approval_setting_change_at ON ordering.price_approval_setting_change (changed_at DESC, id DESC);
CREATE TRIGGER tg_price_approval_setting_change_append_only BEFORE DELETE OR UPDATE
    ON ordering.price_approval_setting_change FOR EACH ROW EXECUTE FUNCTION platform.append_only();

COMMENT ON TABLE ordering.price_approval_setting_change IS 'Q6 (pricing plan 2026-12-03): the change log of the price-approval threshold - who, when, from, to, why. One row per save that moved it. Append-only.';
