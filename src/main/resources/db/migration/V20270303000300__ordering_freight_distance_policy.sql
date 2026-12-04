-- =============================================================================
-- The shipping fee by distance band x m3 (pricing plan 2026-12-03 section 2; owner decisions Q1, Q3). Module: order.
--
-- For each delivery batch k (one trip each):
--   d    road distance in km from the warehouse the goods leave to the delivery address
--   V_k  m3 of the batch's cartons
--   band the band holding d: the first is [0, to], every later one (from, to], the last has no upper bound
--   fee_k = max(minimum_fee, drop_fee(band) + price_per_m3(band) x V_k [+ price_per_extra_km x (d - from_km), last band
--           only]), rounded up to rounding_step
-- The shipping fee is the sum of the batches' fees, excl. VAT. The customer sees km, band, m3 and the fee per batch.
--
-- Tables:
--   freight_distance_policy  one row per saved version, append-only: the minimum fee, the rounding step, who saved it,
--                            when and why. The highest version_no is in force. A quote will keep the version it priced
--                            with, so a later change moves nothing already sent. Version 1 is the plan's example
--                            figures, saved by no one; every later one names its author and a reason.
--   freight_distance_band    the bands of one version, append-only. Within a row: bounds and amounts in range, the
--                            per-km rate on an open band only. Across the rows of a version (ck_freight_distance_policy_
--                            bands, a deferred constraint trigger): bands numbered 1..n, the first from 0, each from where
--                            the previous one ends, only the last open - no gap, no overlap, no ceiling.
--   freight_origin           the point each warehouse's trucks leave from, picked from a Goong suggestion (the plan
--                            assumed warehouses had coordinates; they have none since V20270206000120 dropped the carrier
--                            pickup points). Kept here, with the policy, until the owner decides it belongs to warehouse.
--   freight_road_distance    each road distance Goong answered, per (origin, destination) point pair (plan 2.2: asked
--                            once, kept), in metres as Goong gives it.
-- =============================================================================

CREATE TABLE ordering.freight_distance_policy (
    id            UUID          NOT NULL,
    version_no    INTEGER       NOT NULL,
    minimum_fee   NUMERIC(19,4) NOT NULL,
    rounding_step NUMERIC(19,4) NOT NULL,
    note          VARCHAR(500),
    saved_at      TIMESTAMPTZ   NOT NULL DEFAULT NOW(),
    saved_by      UUID,
    CONSTRAINT pk_freight_distance_policy PRIMARY KEY (id),
    CONSTRAINT uk_freight_distance_policy_version UNIQUE (version_no),
    CONSTRAINT ck_freight_distance_policy_version CHECK (version_no >= 1),
    CONSTRAINT ck_freight_distance_policy_minimum CHECK (minimum_fee >= 0 AND minimum_fee = trunc(minimum_fee)),
    CONSTRAINT ck_freight_distance_policy_rounding CHECK (rounding_step >= 1 AND rounding_step <= 1000000
        AND rounding_step = trunc(rounding_step)),
    CONSTRAINT ck_freight_distance_policy_author CHECK (version_no = 1 OR (saved_by IS NOT NULL AND note IS NOT NULL)),
    CONSTRAINT ck_freight_distance_policy_note CHECK (note IS NULL OR btrim(note) <> ''),
    CONSTRAINT fk_freight_distance_policy_saved_by FOREIGN KEY (saved_by) REFERENCES identity.app_user (id)
);

CREATE TABLE ordering.freight_distance_band (
    id                 UUID          NOT NULL,
    policy_id          UUID          NOT NULL,
    band_no            SMALLINT      NOT NULL,
    code               VARCHAR(10)   NOT NULL,
    from_km            NUMERIC(6,1)  NOT NULL,
    to_km              NUMERIC(6,1),
    drop_fee           NUMERIC(19,4) NOT NULL,
    price_per_m3       NUMERIC(19,4) NOT NULL,
    price_per_extra_km NUMERIC(19,4),
    CONSTRAINT pk_freight_distance_band PRIMARY KEY (id),
    CONSTRAINT uk_freight_distance_band_no UNIQUE (policy_id, band_no),
    CONSTRAINT uk_freight_distance_band_code UNIQUE (policy_id, code),
    CONSTRAINT fk_freight_distance_band_policy FOREIGN KEY (policy_id) REFERENCES ordering.freight_distance_policy (id),
    CONSTRAINT ck_freight_distance_band_no CHECK (band_no BETWEEN 1 AND 10),
    CONSTRAINT ck_freight_distance_band_code CHECK (code ~ '^[A-Z0-9]{1,10}$'),
    CONSTRAINT ck_freight_distance_band_range CHECK (from_km >= 0 AND (to_km IS NULL OR (to_km > from_km
        AND to_km <= 2000))),
    CONSTRAINT ck_freight_distance_band_first CHECK (band_no <> 1 OR from_km = 0),
    CONSTRAINT ck_freight_distance_band_amounts CHECK (drop_fee >= 0 AND drop_fee = trunc(drop_fee)
        AND price_per_m3 >= 0 AND price_per_m3 = trunc(price_per_m3)
        AND (price_per_extra_km IS NULL OR (price_per_extra_km >= 0 AND price_per_extra_km = trunc(price_per_extra_km)))),
    CONSTRAINT ck_freight_distance_band_extra_km CHECK (price_per_extra_km IS NULL OR to_km IS NULL)
);
CREATE INDEX ix_freight_distance_band_policy ON ordering.freight_distance_band (policy_id);

-- The rule across the rows of one version: 1..n, from 0, contiguous, only the last open. Deferred to the commit, so a
-- version and its bands are written in any order within one transaction and judged whole.
CREATE FUNCTION ordering.check_freight_distance_policy_bands() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    target UUID;
    bands INTEGER;
    broken INTEGER;
BEGIN
    -- Two assignments, not one CASE: PL/pgSQL plans a whole expression at once, and NEW of a policy row has no
    -- policy_id, so a CASE naming both fields fails on the branch it would never take.
    IF TG_TABLE_NAME = 'freight_distance_policy' THEN
        target := NEW.id;
    ELSE
        target := NEW.policy_id;
    END IF;
    SELECT count(*) INTO bands FROM ordering.freight_distance_band WHERE policy_id = target;
    IF bands = 0 THEN
        RAISE EXCEPTION 'ck_freight_distance_policy_bands: policy % has no band', target
            USING ERRCODE = 'check_violation';
    END IF;
    SELECT count(*) INTO broken
      FROM (SELECT band_no, from_km, to_km,
                   lag(to_km) OVER (ORDER BY band_no) AS previous_to,
                   row_number() OVER (ORDER BY band_no) AS position
              FROM ordering.freight_distance_band WHERE policy_id = target) b
     WHERE b.band_no <> b.position
        OR (b.position = 1 AND b.from_km <> 0)
        OR (b.position > 1 AND b.from_km IS DISTINCT FROM b.previous_to)
        OR (b.position < bands AND b.to_km IS NULL)
        OR (b.position = bands AND b.to_km IS NOT NULL);
    IF broken > 0 THEN
        RAISE EXCEPTION 'ck_freight_distance_policy_bands: the bands of policy % run 1..n from 0 km, contiguous, only the last open',
            target
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END $$;

CREATE CONSTRAINT TRIGGER tg_freight_distance_policy_bands AFTER INSERT ON ordering.freight_distance_policy
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ordering.check_freight_distance_policy_bands();
CREATE CONSTRAINT TRIGGER tg_freight_distance_band_bands AFTER INSERT ON ordering.freight_distance_band
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ordering.check_freight_distance_policy_bands();
CREATE TRIGGER tg_freight_distance_policy_append_only BEFORE DELETE OR UPDATE
    ON ordering.freight_distance_policy FOR EACH ROW EXECUTE FUNCTION platform.append_only();
CREATE TRIGGER tg_freight_distance_band_append_only BEFORE DELETE OR UPDATE
    ON ordering.freight_distance_band FOR EACH ROW EXECUTE FUNCTION platform.append_only();

-- Version 1: the example of the plan (section 2.1), to be replaced by the Sales Manager's real figures.
INSERT INTO ordering.freight_distance_policy (id, version_no, minimum_fee, rounding_step, note, saved_at, saved_by)
VALUES (md5('freight-distance-policy:1')::uuid, 1, 50000, 1000,
        'Example figures of the pricing plan of 2026-12-03; the Sales Manager sets the real ones', NOW(), NULL);
INSERT INTO ordering.freight_distance_band (id, policy_id, band_no, code, from_km, to_km, drop_fee, price_per_m3,
                                            price_per_extra_km)
VALUES (md5('freight-distance-band:1:A')::uuid, md5('freight-distance-policy:1')::uuid, 1, 'A', 0, 10, 30000, 120000,
        NULL),
       (md5('freight-distance-band:1:B')::uuid, md5('freight-distance-policy:1')::uuid, 2, 'B', 10, 20, 50000, 150000,
        NULL),
       (md5('freight-distance-band:1:C')::uuid, md5('freight-distance-policy:1')::uuid, 3, 'C', 20, NULL, 80000,
        180000, 4000);

COMMENT ON TABLE ordering.freight_distance_policy IS 'Pricing plan 2026-12-03 section 2: one saved version of the shipping fee policy (distance band x m3, per delivery batch); the highest version_no is in force. Kept by the Sales Manager (sales-freight-budget-settings:UPDATE). Append-only: the versions are the change log.';
COMMENT ON COLUMN ordering.freight_distance_policy.minimum_fee IS 'VND excl. VAT: no batch costs less (plan 2.1).';
COMMENT ON COLUMN ordering.freight_distance_policy.rounding_step IS 'VND: each batch''s fee is rounded up to a multiple of this.';
COMMENT ON TABLE ordering.freight_distance_band IS 'Pricing plan 2026-12-03 section 2.1: one distance band of a policy version: the first [0, to_km], every later one (from_km, to_km], the last open. Append-only.';
COMMENT ON COLUMN ordering.freight_distance_band.price_per_extra_km IS 'VND per km beyond from_km, per batch; the last (open) band only, optional.';

CREATE TABLE ordering.freight_origin (
    warehouse_id     UUID         NOT NULL,
    address          VARCHAR(500),
    latitude         NUMERIC(9,6) NOT NULL,
    longitude        NUMERIC(9,6) NOT NULL,
    geo_source       VARCHAR(16)  NOT NULL,
    updated_by       UUID         NOT NULL,
    version          BIGINT       NOT NULL DEFAULT 0,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    created_by       VARCHAR(100),
    last_modified_at TIMESTAMPTZ,
    last_modified_by VARCHAR(100),
    CONSTRAINT pk_freight_origin PRIMARY KEY (warehouse_id),
    CONSTRAINT fk_freight_origin_warehouse FOREIGN KEY (warehouse_id) REFERENCES warehouse.warehouse (id),
    CONSTRAINT fk_freight_origin_updated_by FOREIGN KEY (updated_by) REFERENCES identity.app_user (id),
    CONSTRAINT ck_freight_origin_geo CHECK (geo_source = 'GOONG' AND latitude BETWEEN 6 AND 24
        AND longitude BETWEEN 102 AND 118),
    CONSTRAINT ck_freight_origin_address CHECK (address IS NULL OR btrim(address) <> '')
);
COMMENT ON TABLE ordering.freight_origin IS 'Pricing plan 2026-12-03 section 2.2: the point a warehouse''s trucks leave from, picked from a Goong suggestion (GeoPoint rules, as ck_address_geo), for the road distance a shipping fee is priced on.';

CREATE TABLE ordering.freight_road_distance (
    id                    UUID         NOT NULL,
    origin_latitude       NUMERIC(9,6) NOT NULL,
    origin_longitude      NUMERIC(9,6) NOT NULL,
    destination_latitude  NUMERIC(9,6) NOT NULL,
    destination_longitude NUMERIC(9,6) NOT NULL,
    distance_m            INTEGER      NOT NULL,
    source                VARCHAR(16)  NOT NULL,
    fetched_at            TIMESTAMPTZ  NOT NULL,
    CONSTRAINT pk_freight_road_distance PRIMARY KEY (id),
    CONSTRAINT uk_freight_road_distance_pair UNIQUE (origin_latitude, origin_longitude, destination_latitude,
                                                     destination_longitude),
    CONSTRAINT ck_freight_road_distance_m CHECK (distance_m >= 0 AND distance_m <= 3000000),
    CONSTRAINT ck_freight_road_distance_source CHECK (source = 'GOONG'),
    CONSTRAINT ck_freight_road_distance_points CHECK (origin_latitude BETWEEN 6 AND 24
        AND destination_latitude BETWEEN 6 AND 24 AND origin_longitude BETWEEN 102 AND 118
        AND destination_longitude BETWEEN 102 AND 118)
);
COMMENT ON TABLE ordering.freight_road_distance IS 'Pricing plan 2026-12-03 section 2.2: each road distance Goong''s distance matrix answered, per point pair, kept so the same pair is never asked twice. A failed call is not kept.';
