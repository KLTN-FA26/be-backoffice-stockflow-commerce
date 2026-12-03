-- =============================================================================
-- A load plan calculation shown before it is stored (owner decision XEP-THU, 04/12/2026): "tính thử rồi mới lưu".
-- On a plan that already has a layout, calculating the whole plan, calculating one vehicle again, changing the vehicle
-- types / mode of the whole plan and putting a parcel from the tray back into a vehicle no longer replace the stored
-- layout at once: the planner's answer is kept here, shown to the dispatcher beside the saved one, and applied only when
-- they accept it (POST /load-plans/{id}/previews/{previewId}/acceptance).
--
-- Why a row and not a client-held layout or a cache entry: the layout accepted must be byte-for-byte the one shown, and
-- it can be a megabyte; Redis here evicts under memory pressure and holds nothing across a restart, so a preview could
-- vanish before "Lưu". base_version is the plan's version when it was calculated; every change to a plan moves the
-- version, so a preview whose base_version is not the plan's now describes a plan that no longer exists.
--
-- One live preview per plan and creator (a new one deletes the creator's older ones); a preview is accepted or discarded
-- by its creator only; rows live stockflow.fulfillment.load-planning.preview-ttl (30 minutes) and an hourly job deletes
-- the expired ones. Nothing here is a plan: a preview never changes a plan, a vehicle or a parcel.
-- =============================================================================

CREATE TABLE fulfillment.load_plan_preview (
    id           UUID         NOT NULL,
    load_plan_id UUID         NOT NULL,
    kind         VARCHAR(24)  NOT NULL,
    vehicle_seq  INTEGER,
    base_version BIGINT       NOT NULL,
    inputs       JSONB,
    result       JSONB        NOT NULL,
    created_by   UUID         NOT NULL,
    created_at   TIMESTAMPTZ  NOT NULL,
    expires_at   TIMESTAMPTZ  NOT NULL,
    CONSTRAINT pk_load_plan_preview PRIMARY KEY (id),
    CONSTRAINT fk_load_plan_preview_plan FOREIGN KEY (load_plan_id) REFERENCES fulfillment.load_plan (id)
        ON DELETE CASCADE,
    CONSTRAINT fk_load_plan_preview_created_by FOREIGN KEY (created_by) REFERENCES identity.app_user (id),
    CONSTRAINT ck_load_plan_preview_kind CHECK (kind IN ('PLAN', 'PLAN_WITH_INPUTS', 'VEHICLE')),
    CONSTRAINT ck_load_plan_preview_vehicle CHECK ((kind = 'VEHICLE') = (vehicle_seq IS NOT NULL)),
    CONSTRAINT ck_load_plan_preview_inputs CHECK ((kind = 'PLAN_WITH_INPUTS') = (inputs IS NOT NULL)),
    CONSTRAINT ck_load_plan_preview_result CHECK (jsonb_typeof(result) = 'object'),
    CONSTRAINT ck_load_plan_preview_expiry CHECK (expires_at > created_at)
);
CREATE INDEX ix_load_plan_preview_plan_creator ON fulfillment.load_plan_preview (load_plan_id, created_by);
CREATE INDEX ix_load_plan_preview_expires ON fulfillment.load_plan_preview (expires_at);

COMMENT ON TABLE fulfillment.load_plan_preview IS 'XEP-THU: a load plan calculation shown before it is stored. Holds the planner''s exact answer until the creator accepts it (applied through the plan''s own methods), discards it, or it expires. Never part of a plan.';
COMMENT ON COLUMN fulfillment.load_plan_preview.kind IS 'PLAN: the whole plan recalculated as it is. PLAN_WITH_INPUTS: shipments, vehicle types and mode changed too (inputs). VEHICLE: one vehicle solved again (vehicle_seq), optionally with parcels from the tray.';
COMMENT ON COLUMN fulfillment.load_plan_preview.vehicle_seq IS 'The vehicle recalculated; set exactly for kind VEHICLE.';
COMMENT ON COLUMN fulfillment.load_plan_preview.base_version IS 'The plan''s version when it was calculated; accepting it needs the plan to be at exactly this version.';
COMMENT ON COLUMN fulfillment.load_plan_preview.inputs IS 'The shipment ids, vehicle type ids, selection mode and filler order lines to apply together with the layout; set exactly for kind PLAN_WITH_INPUTS.';
COMMENT ON COLUMN fulfillment.load_plan_preview.result IS 'The planner''s answer as the service stored it (StoredPreview): the result, the vehicle specs it was solved against and, for a vehicle, the parcels it was given.';
COMMENT ON COLUMN fulfillment.load_plan_preview.created_by IS 'Who asked for it; only this user accepts or discards it.';
COMMENT ON COLUMN fulfillment.load_plan_preview.expires_at IS 'After this moment it can no longer be accepted; the purge job deletes the row.';
