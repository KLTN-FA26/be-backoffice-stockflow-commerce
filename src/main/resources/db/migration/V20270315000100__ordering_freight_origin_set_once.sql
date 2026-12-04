-- =============================================================================
-- A warehouse's freight origin is set once (owner decision 2026-12-04). Module: order.
--
-- Why: every road distance kept in freight_road_distance and every budget estimate (freight_origin_key) was priced
-- from the point a warehouse's trucks leave. Moving that point afterwards made those figures quietly wrong, so the
-- point is chosen with care once - when the warehouse is registered, or by the Sales Manager for a warehouse that has
-- none - and then never changes.
--
-- What changes:
--   * tg_freight_origin_set_once: an UPDATE that changes address, latitude, longitude or geo_source of a row of
--     ordering.freight_origin is refused (check_violation, the message names the trigger). Other columns (version,
--     the audit columns, updated_by) are not guarded: they say nothing of where the trucks leave.
--     Stated twice: FreightDistanceService.setOrigin answers 409 FREIGHT_ORIGIN_LOCKED for a warehouse that has one.
--   * ck_freight_origin_geo also admits geo_source PIN: a point the user dragged the map pin to (beside GOONG, a Goong
--     suggestion picked). Same bounds as before, as com.stockflow.common.domain.GeoPoint.
--
-- The one-time reset: only UPDATE is guarded, on purpose. V20270315000300__ordering_freight_origin_reset_demo deletes
-- the approximate demo points of the 2 demo/VPS warehouses (from V20270306000200__demo_freight_origins) so the owner
-- sets them once on the map. The application has no delete path, so outside a migration a point stays as first set.
-- =============================================================================

CREATE OR REPLACE FUNCTION ordering.guard_freight_origin_set_once() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF NEW.address IS DISTINCT FROM OLD.address
       OR NEW.latitude IS DISTINCT FROM OLD.latitude
       OR NEW.longitude IS DISTINCT FROM OLD.longitude
       OR NEW.geo_source IS DISTINCT FROM OLD.geo_source THEN
        RAISE EXCEPTION 'tg_freight_origin_set_once: the freight origin of warehouse % is set once and never changes',
            OLD.warehouse_id USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER tg_freight_origin_set_once BEFORE UPDATE ON ordering.freight_origin
    FOR EACH ROW EXECUTE FUNCTION ordering.guard_freight_origin_set_once();

ALTER TABLE ordering.freight_origin
    DROP CONSTRAINT ck_freight_origin_geo,
    ADD CONSTRAINT ck_freight_origin_geo CHECK (geo_source IN ('GOONG', 'PIN') AND latitude BETWEEN 6 AND 24
        AND longitude BETWEEN 102 AND 118);

COMMENT ON TABLE ordering.freight_origin IS 'Pricing plan 2026-12-03 section 2.2: the point a warehouse''s trucks leave from, a Goong suggestion (GOONG) or a dragged pin (PIN), for the road distance a shipping fee is priced on. Set once (owner decision 2026-12-04, tg_freight_origin_set_once refuses an UPDATE of the point); a migration may reset one by DELETE + INSERT.';
COMMENT ON COLUMN ordering.freight_origin.geo_source IS 'GOONG: a Goong suggestion picked; PIN: the map pin dragged by hand.';
