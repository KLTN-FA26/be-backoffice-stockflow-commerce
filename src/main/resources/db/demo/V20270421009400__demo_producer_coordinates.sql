-- =============================================================================
-- Demo: the point of each demo producer's address (V20270421009300, owner decision 2026-12-19).
--
-- The two demo producers got their address text with V20270421009000; a producer's address is now picked with Goong
-- and kept with its coordinates, so they get the point of that text too, as Goong would have placed it (near enough:
-- the industrial park / the ward, not the gate).
--   INDN  Lô C5, KCN Amata, Phường Long Bình, Đồng Nai        10.957000, 106.874000
--   INLX  Số 12 Trần Hưng Đạo, Phường Mỹ Long, An Giang        10.384000, 105.441000
-- =============================================================================

UPDATE ordering.producer p
   SET latitude = x.latitude, longitude = x.longitude, version = p.version + 1,
       last_modified_at = NOW(), last_modified_by = 'flyway'
  FROM (VALUES ('INDN', 10.957000::numeric(9, 6), 106.874000::numeric(9, 6)),
               ('INLX', 10.384000::numeric(9, 6), 105.441000::numeric(9, 6))) AS x(code, latitude, longitude)
 WHERE p.code = x.code AND p.address IS NOT NULL AND p.latitude IS NULL;
