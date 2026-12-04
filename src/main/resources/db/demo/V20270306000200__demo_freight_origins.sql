-- =============================================================================
-- Demo: the departure point of the demo warehouses (pricing round 2 item 9), so a quote's shipping fee is priced by
-- road distance out of the box instead of answering NO_ORIGIN. Points as a Goong suggestion would give them (GOONG),
-- near the warehouses' addresses; set by the demo administrator, each with its change log row. A warehouse that is
-- not there, or already has a point, is left alone.
-- =============================================================================

INSERT INTO ordering.freight_origin (warehouse_id, address, latitude, longitude, geo_source, updated_by, version,
                                     created_at, created_by)
SELECT w.id, o.address, o.latitude, o.longitude, 'GOONG', md5('demo:wf05:user:demo.admin')::uuid, 0, NOW(), 'flyway'
  FROM (VALUES ('d99123fd-2997-4751-6bb9-e10a2e6d9949'::uuid,
                '12 Đường Demo, Phường Tân Thuận, TP. Hồ Chí Minh', 10.753000, 106.729000),
               (md5('demo:history:wh:DNI')::uuid,
                'Lô C5, KCN Nhơn Trạch 2, Xã Nhơn Trạch, Tỉnh Đồng Nai', 10.765000, 106.917000))
       AS o (warehouse_id, address, latitude, longitude)
  JOIN warehouse.warehouse w ON w.id = o.warehouse_id
 WHERE EXISTS (SELECT 1 FROM identity.app_user u WHERE u.id = md5('demo:wf05:user:demo.admin')::uuid)
ON CONFLICT (warehouse_id) DO NOTHING;

INSERT INTO ordering.freight_origin_change (id, warehouse_id, address_before, latitude_before, longitude_before,
                                            address_after, latitude_after, longitude_after, changed_by, changed_at)
SELECT md5('demo:freight-origin-change:' || o.warehouse_id)::uuid, o.warehouse_id, NULL, NULL, NULL, o.address,
       o.latitude, o.longitude, o.updated_by, o.created_at
  FROM ordering.freight_origin o
 WHERE o.created_by = 'flyway'
   AND NOT EXISTS (SELECT 1 FROM ordering.freight_origin_change c WHERE c.warehouse_id = o.warehouse_id);
