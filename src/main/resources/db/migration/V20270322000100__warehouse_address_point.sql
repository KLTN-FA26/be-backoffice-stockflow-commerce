-- =============================================================================
-- One address per warehouse, set once (owner decision 2026-12-05, kltn-docs D146). Module: warehouse.
--
-- Why: a warehouse had two addresses - the catalogue text (warehouse.warehouse.address, printed on labels, the dispatch
-- report, the delivery note, the goods issue, the return receipt and the mails) and, apart, the point its trucks leave
-- from (ordering.freight_origin, the start of the road distance a shipping fee is priced on). The two could disagree.
-- Now the warehouse has one: its text and its point, chosen with Goong, set once and never changed.
--
-- What changes:
--   * latitude, longitude, geo_source on warehouse.warehouse: numeric(9,6) like every point kept, all three or none,
--     GOONG (a Goong suggestion picked) or PIN (the map pin dragged), inside Vietnam - ck_warehouse_address_geo, the
--     same rule as ck_address_geo and ck_freight_origin_geo and as com.stockflow.common.domain.GeoPoint. Nullable: a
--     warehouse registered before has none until it is set once; a new one is refused without one by the API.
--   * Every warehouse with a freight origin takes the origin's Goong text (when it has one; else the catalogue text
--     stays) and its point, copied exactly: numeric(9,6) to numeric(9,6), so the origin key an estimate kept
--     ("lat,lng" at 6 decimals) is the same string read from the warehouse, and no unsent estimate goes stale, and
--     every road distance kept per point pair (ordering.freight_road_distance) is still found. Its version moves on, so
--     a screen holding the old row is told to read it again.
--   * tg_warehouse_address_set_once, created after the copy: once a warehouse has a point, an UPDATE that changes its
--     address, latitude, longitude or geo_source is refused; while it has none, its text changes only together with a
--     whole point (the one-time "set address"). Other columns stay free. Stated twice: Warehouse.updateDetails and
--     Warehouse.setAddressOnce answer 409 WAREHOUSE_ADDRESS_LOCKED.
--   ordering.freight_origin and freight_origin_change are dropped by V20270322000200, once nothing reads them.
-- =============================================================================

ALTER TABLE warehouse.warehouse
    ADD COLUMN latitude   NUMERIC(9,6),
    ADD COLUMN longitude  NUMERIC(9,6),
    ADD COLUMN geo_source VARCHAR(16),
    ADD CONSTRAINT ck_warehouse_address_geo CHECK (
        (latitude IS NULL AND longitude IS NULL AND geo_source IS NULL)
        OR (latitude IS NOT NULL AND longitude IS NOT NULL AND geo_source IS NOT NULL AND geo_source IN ('GOONG', 'PIN')
            AND latitude BETWEEN 6 AND 24 AND longitude BETWEEN 102 AND 118));

UPDATE warehouse.warehouse w
   SET address = COALESCE(o.address, w.address),
       latitude = o.latitude,
       longitude = o.longitude,
       geo_source = o.geo_source,
       version = w.version + 1,
       last_modified_at = NOW(),
       last_modified_by = 'flyway'
  FROM ordering.freight_origin o
 WHERE o.warehouse_id = w.id;

CREATE FUNCTION warehouse.guard_address_set_once() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF OLD.latitude IS NOT NULL THEN
        IF NEW.address IS DISTINCT FROM OLD.address
           OR NEW.latitude IS DISTINCT FROM OLD.latitude
           OR NEW.longitude IS DISTINCT FROM OLD.longitude
           OR NEW.geo_source IS DISTINCT FROM OLD.geo_source THEN
            RAISE EXCEPTION 'tg_warehouse_address_set_once: the address of warehouse % is set once and never changes',
                OLD.prefix USING ERRCODE = 'check_violation';
        END IF;
    ELSIF NEW.latitude IS NULL AND NEW.address IS DISTINCT FROM OLD.address THEN
        RAISE EXCEPTION 'tg_warehouse_address_set_once: the address of warehouse % is set once, with its point',
            OLD.prefix USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER tg_warehouse_address_set_once BEFORE UPDATE ON warehouse.warehouse
    FOR EACH ROW EXECUTE FUNCTION warehouse.guard_address_set_once();

COMMENT ON COLUMN warehouse.warehouse.address IS 'The warehouse''s one address (D146): printed on its documents; set once with its point (tg_warehouse_address_set_once).';
COMMENT ON COLUMN warehouse.warehouse.latitude IS 'The address''s point, where the road distance of a shipping fee starts (D146); null until set once. All three or none (ck_warehouse_address_geo).';
COMMENT ON COLUMN warehouse.warehouse.geo_source IS 'GOONG: a Goong suggestion picked; PIN: the map pin dragged by hand.';
