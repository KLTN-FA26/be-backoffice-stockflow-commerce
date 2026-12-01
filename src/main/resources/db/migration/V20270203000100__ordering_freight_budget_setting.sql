-- =============================================================================
-- The two figures of the vehicle budget (shipping fee plan 2026-12-01, HOP-DONG-API §2.1):
--   contingency_percent        VC-4: the budget of a quote is the price of its vehicles, excl. VAT, plus this much,
--                              because Ahamove keeps no price and its price moves (weather, holidays; VC-5);
--   overrun_threshold_percent  VC-12: a booked price this much or more above the trip's budget waits for the Sales
--                              Manager's approval.
-- One row (id = 1), kept by the Sales Manager, read by Sales (VC-14: who keeps a parameter is not who uses it). Each
-- change is one row of ordering.freight_budget_setting_change, append-only; the estimates and bookings snapshot the
-- value they used, so a later change moves nothing already reckoned. The row is seeded here and never deleted.
-- =============================================================================

CREATE TABLE ordering.freight_budget_setting (
    id                        SMALLINT     NOT NULL DEFAULT 1,
    contingency_percent       NUMERIC(5,2) NOT NULL,
    overrun_threshold_percent NUMERIC(5,2) NOT NULL,
    updated_by                UUID,
    version                   BIGINT       NOT NULL DEFAULT 0,
    created_at                TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    created_by                VARCHAR(100),
    last_modified_at          TIMESTAMPTZ,
    last_modified_by          VARCHAR(100),
    CONSTRAINT pk_freight_budget_setting PRIMARY KEY (id),
    CONSTRAINT ck_freight_budget_setting_single CHECK (id = 1),
    CONSTRAINT ck_freight_budget_setting_contingency CHECK (contingency_percent BETWEEN 0 AND 100),
    CONSTRAINT ck_freight_budget_setting_threshold CHECK (overrun_threshold_percent BETWEEN 0 AND 100),
    CONSTRAINT fk_freight_budget_setting_updated_by FOREIGN KEY (updated_by) REFERENCES identity.app_user (id)
);
INSERT INTO ordering.freight_budget_setting (id, contingency_percent, overrun_threshold_percent, created_by)
VALUES (1, 10.00, 10.00, 'flyway');

COMMENT ON TABLE ordering.freight_budget_setting IS 'VC-14: the one row of the vehicle budget parameters, kept by the Sales Manager (sales-freight-budget-settings:UPDATE) and read by Sales. Each change is logged in freight_budget_setting_change.';
COMMENT ON COLUMN ordering.freight_budget_setting.contingency_percent IS 'VC-4: the budget of a quote = sum over its delivery batches of (vehicle price excl. VAT x vehicles) x (1 + this / 100). 0..100, 2 decimals; snapshotted on every estimate.';
COMMENT ON COLUMN ordering.freight_budget_setting.overrun_threshold_percent IS 'VC-12: a booked price at or above the trip budget x (1 + this / 100) waits for the Sales Manager''s approval. 0..100, 2 decimals; 0 = every price at or above the budget. Snapshotted on the booking or the review.';
COMMENT ON COLUMN ordering.freight_budget_setting.updated_by IS 'VC-14: who last changed it; null while it holds the seeded values.';

CREATE TABLE ordering.freight_budget_setting_change (
    id                 UUID         NOT NULL,
    changed_at         TIMESTAMPTZ  NOT NULL,
    changed_by         UUID         NOT NULL,
    contingency_before NUMERIC(5,2) NOT NULL,
    contingency_after  NUMERIC(5,2) NOT NULL,
    threshold_before   NUMERIC(5,2) NOT NULL,
    threshold_after    NUMERIC(5,2) NOT NULL,
    note               VARCHAR(500),
    created_at         TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_freight_budget_setting_change PRIMARY KEY (id),
    CONSTRAINT ck_freight_budget_setting_change_ranges CHECK (contingency_before BETWEEN 0 AND 100
        AND contingency_after BETWEEN 0 AND 100 AND threshold_before BETWEEN 0 AND 100 AND threshold_after BETWEEN 0 AND 100),
    CONSTRAINT ck_freight_budget_setting_change_changed CHECK (contingency_before <> contingency_after
        OR threshold_before <> threshold_after),
    CONSTRAINT ck_freight_budget_setting_change_note CHECK (note IS NULL OR btrim(note) <> ''),
    CONSTRAINT fk_freight_budget_setting_change_by FOREIGN KEY (changed_by) REFERENCES identity.app_user (id)
);
CREATE INDEX ix_freight_budget_setting_change_at ON ordering.freight_budget_setting_change (changed_at DESC, id DESC);
CREATE TRIGGER tg_freight_budget_setting_change_append_only BEFORE DELETE OR UPDATE
    ON ordering.freight_budget_setting_change FOR EACH ROW EXECUTE FUNCTION platform.append_only();

COMMENT ON TABLE ordering.freight_budget_setting_change IS 'VC-14: the change log of the vehicle budget parameters, one row per save that moved a value (a save that changes nothing writes none). Append-only.';
COMMENT ON COLUMN ordering.freight_budget_setting_change.contingency_before IS 'VC-4: the contingency percent before the change.';
COMMENT ON COLUMN ordering.freight_budget_setting_change.threshold_before IS 'VC-12: the overrun threshold percent before the change.';
COMMENT ON COLUMN ordering.freight_budget_setting_change.note IS 'VC-14: why it changed, as the Sales Manager wrote it; optional, never blank.';
