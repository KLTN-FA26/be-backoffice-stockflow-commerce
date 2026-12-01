-- =============================================================================
-- The consolidation switch (VC-13; HOP-DONG-API §1.11, §2.1): whether one load plan may carry the goods of several
-- customers or several addresses. Off by default: a plan then carries one customer's goods to one address ("một chuyến,
-- một khách, một địa chỉ"). The switch is the System Admin's (fulfillment-consolidation-settings:UPDATE); each plan
-- keeps the value it was created under (load_plan.consolidation_allowed), so switching applies to new plans only.
-- One row (id = 1), seeded here and never deleted; each change is one append-only row of
-- fulfillment.consolidation_setting_change.
-- =============================================================================

CREATE TABLE fulfillment.consolidation_setting (
    id                    SMALLINT    NOT NULL DEFAULT 1,
    consolidation_allowed BOOLEAN     NOT NULL,
    updated_by            UUID,
    version               BIGINT      NOT NULL DEFAULT 0,
    created_at            TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    created_by            VARCHAR(100),
    last_modified_at      TIMESTAMPTZ,
    last_modified_by      VARCHAR(100),
    CONSTRAINT pk_consolidation_setting PRIMARY KEY (id),
    CONSTRAINT ck_consolidation_setting_single CHECK (id = 1),
    CONSTRAINT fk_consolidation_setting_updated_by FOREIGN KEY (updated_by) REFERENCES identity.app_user (id)
);
INSERT INTO fulfillment.consolidation_setting (id, consolidation_allowed, created_by) VALUES (1, FALSE, 'flyway');

COMMENT ON TABLE fulfillment.consolidation_setting IS 'VC-13: the one row of the consolidation switch, the System Admin''s; each change is logged in consolidation_setting_change.';
COMMENT ON COLUMN fulfillment.consolidation_setting.consolidation_allowed IS 'VC-13: true = a load plan may carry several customers'' goods or several addresses (as before the switch); false (default) = one customer to one address per plan. Snapshotted on each plan when it is created.';
COMMENT ON COLUMN fulfillment.consolidation_setting.updated_by IS 'VC-13: who last switched it; null while it holds the seeded value.';

CREATE TABLE fulfillment.consolidation_setting_change (
    id             UUID         NOT NULL,
    changed_at     TIMESTAMPTZ  NOT NULL,
    changed_by     UUID         NOT NULL,
    allowed_before BOOLEAN      NOT NULL,
    allowed_after  BOOLEAN      NOT NULL,
    note           VARCHAR(500),
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_consolidation_setting_change PRIMARY KEY (id),
    CONSTRAINT ck_consolidation_setting_change_changed CHECK (allowed_before <> allowed_after),
    CONSTRAINT ck_consolidation_setting_change_note CHECK (note IS NULL OR btrim(note) <> ''),
    CONSTRAINT fk_consolidation_setting_change_by FOREIGN KEY (changed_by) REFERENCES identity.app_user (id)
);
CREATE INDEX ix_consolidation_setting_change_at ON fulfillment.consolidation_setting_change (changed_at DESC, id DESC);
CREATE TRIGGER tg_consolidation_setting_change_append_only BEFORE DELETE OR UPDATE
    ON fulfillment.consolidation_setting_change FOR EACH ROW EXECUTE FUNCTION platform.append_only();

COMMENT ON TABLE fulfillment.consolidation_setting_change IS 'VC-13: the change log of the consolidation switch, one row per switch (a save that changes nothing writes none). Append-only.';
COMMENT ON COLUMN fulfillment.consolidation_setting_change.note IS 'VC-13: why it was switched, as the System Admin wrote it; optional, never blank.';
