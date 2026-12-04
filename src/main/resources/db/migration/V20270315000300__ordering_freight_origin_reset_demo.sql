-- =============================================================================
-- The one-time reset of the two demo warehouses' freight origins (owner decision 2026-12-04). Module: order.
--
-- Why: V20270306000200__demo_freight_origins gave the HCM demo warehouse and the Dong Nai one an approximate point
-- ("near the warehouses' addresses") so a quote priced by road distance out of the box. The origin is now set once
-- (V20270315000100), so an approximate point would stay for good: the owner pins these two on the map himself once
-- this ships, through the normal first set (PUT /api/v1/freight-settings/origins/{warehouseId}).
--
-- What changes, for each of those two warehouses, and only while its row still holds exactly what the demo seed wrote
-- (created_by flyway, GOONG, the seed's address and point) - a point someone set by hand is never wiped, and a
-- database without the demo seed has nothing to delete:
--   * its ordering.freight_origin row is deleted. tg_freight_origin_set_once guards UPDATE only, so the DELETE passes;
--     the application has no delete path;
--   * the seed's own freight_origin_change row for it (its id, before null, the same point after) is deleted too, so
--     the log starts with the owner's real first set. The log is append-only (tg_freight_origin_change_append_only),
--     so that trigger is disabled around this one statement and enabled again in the same transaction.
-- Until the owner sets them the two warehouses have no origin: a budget estimate answers NO_ORIGIN and Sales choose
-- the band by hand, as for any warehouse without a point.
-- =============================================================================

CREATE TEMP TABLE freight_origin_demo_seed ON COMMIT DROP AS
SELECT s.warehouse_id, s.address, s.latitude::numeric(9, 6) AS latitude, s.longitude::numeric(9, 6) AS longitude
  FROM (VALUES ('d99123fd-2997-4751-6bb9-e10a2e6d9949'::uuid,
                '12 Đường Demo, Phường Tân Thuận, TP. Hồ Chí Minh', 10.753000, 106.729000),
               (md5('demo:history:wh:DNI')::uuid,
                'Lô C5, KCN Nhơn Trạch 2, Xã Nhơn Trạch, Tỉnh Đồng Nai', 10.765000, 106.917000))
       AS s (warehouse_id, address, latitude, longitude);

CREATE TEMP TABLE freight_origin_demo_reset ON COMMIT DROP AS
WITH gone AS (
    DELETE FROM ordering.freight_origin o
     USING freight_origin_demo_seed seed
     WHERE o.warehouse_id = seed.warehouse_id
       AND o.created_by = 'flyway'
       AND o.geo_source = 'GOONG'
       AND o.address = seed.address
       AND o.latitude = seed.latitude
       AND o.longitude = seed.longitude
    RETURNING o.warehouse_id)
SELECT warehouse_id FROM gone;

ALTER TABLE ordering.freight_origin_change DISABLE TRIGGER tg_freight_origin_change_append_only;

DELETE FROM ordering.freight_origin_change c
 USING freight_origin_demo_seed seed
 WHERE c.warehouse_id = seed.warehouse_id
   AND c.warehouse_id IN (SELECT warehouse_id FROM freight_origin_demo_reset)
   AND c.id = md5('demo:freight-origin-change:' || seed.warehouse_id)::uuid
   AND c.latitude_before IS NULL
   AND c.address_after = seed.address
   AND c.latitude_after = seed.latitude
   AND c.longitude_after = seed.longitude;

ALTER TABLE ordering.freight_origin_change ENABLE TRIGGER tg_freight_origin_change_append_only;
