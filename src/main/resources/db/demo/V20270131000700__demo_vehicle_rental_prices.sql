-- =============================================================================
-- Demo: a rental price per trip for every preset vehicle type (BE-2 re-review N-Q1). Demo only (db/demo).
--
-- No migration and no demo seed set fulfillment.vehicle_type.rental_price: the baseline column is nullable and the ten
-- preset types are inserted without it. On any freshly built database - the laptop's and the VPS demo's - no option
-- of the quote's shipping estimate was priced, so its "Đề xuất - chi phí thấp nhất" never appeared and candidates
-- ranked by their lower bound only.
--
-- THESE ARE DEMO VALUES, not a carrier's quote: one in-city / short-haul trip in Ho Chi Minh City (about 10-15 km,
-- truck and driver, loading and tolls not included), in VND, rounded from the public reference price lists below,
-- read on 2026-11-30. The sources disagree (some include VAT, some not; some price the first 10 km, some the trip),
-- so each figure is a round value inside the ranges they give, not any one firm's tariff. Fleet settings may change
-- them at any time; a price already set there is kept (only NULL is filled).
--
--   PICKUP      800 kg     400 000   500 kg-1 t in HCMC 400 000-600 000/trip (Tuấn Kiệt, Dịch Vụ Vận Tải);
--                                    500 kg 300 000, 1 t 500 000 (Hùng Vương)
--   TRUCK-1T25  1.25 t     550 000   1 t 500 000, 1.5 t 600 000 (Hùng Vương); 1.25 t 320 000 for 10 km /
--                                    "from 400 000" (Trung Tín)
--   TRUCK-2T5   2.5 t      800 000   750 000 (Hùng Vương); 700 000-900 000 (Tuấn Kiệt; Thành Hưng, 1.8-2.5 t)
--   TRUCK-5T    5 t      1 300 000   1 500 000 (Hùng Vương); 1 200 000-1 500 000 (Tuấn Kiệt);
--                                    800 000-1 200 000 under 15 km (Dịch Vụ Vận Tải)
--   TRUCK-8T    8 t      1 900 000   8-10 t 1 500 000-2 200 000 (Dịch Vụ Vận Tải); 8-15 t 1 700 000-2 000 000
--                                    (Thành Hưng)
--   TRUCK-15T   15 t     2 500 000   12-15 t 2 000 000-3 000 000 (Dịch Vụ Vận Tải); 8-15 t up to 2 000 000
--                                    (Thành Hưng)
--   20DC        20'      2 700 000   20' in HCMC 2 150 000-3 150 000 (Bason); 2 200 000-3 200 000 excl. VAT (Options)
--   40DC        40'      2 900 000   40' in HCMC 2 350 000-3 450 000 (Bason); 2 400 000-3 500 000 excl. VAT (Options)
--   40HC        40' HC   2 900 000   no source prices a high cube apart: hauled by the same tractor and chassis as a
--                                    40', priced as the 40DC
--   45HC        45' HC   3 500 000   no source prices a 45' at all: the top of the 40' ranges above (Options)
--
-- Sources (public price pages, read 2026-11-30):
--   Hùng Vương     https://vantaihungvuong.com/gia-thue-xe-tai-cho-hang-tai-tp-hcm.html ("cập nhật năm 2025")
--   Trung Tín      https://vantaitrungtin.com/cho-thue-xe-tai/ (Hà Nội and HCMC in-city table)
--   Tuấn Kiệt      https://tuankietlogistics.com/bang-gia-cuoc-van-chuyen-xe-tai/ (published 08/06/2025)
--   Dịch Vụ Vận Tải https://dichvuvantai.vn/bang-gia-thue-xe-tai-theo-chuyen/ ("cập nhật mới nhất 2026")
--   Thành Hưng     https://xetaithanhhung.vn/dich-vu/thue-xe-tai-cho-hang ("mới nhất 2026", VAT included)
--   Bason          https://bason.vn/en/gia-van-chuyen-container-noi-thanh-tphcm/
--   Options        https://logistics.options.vn/bang-gia-cuoc/gia-cuoc-van-tai-container/ (to/from the HCMC port)
-- =============================================================================

UPDATE fulfillment.vehicle_type t
   SET rental_price = p.price, version = t.version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
  FROM (VALUES ('PICKUP', 400000), ('TRUCK-1T25', 550000), ('TRUCK-2T5', 800000), ('TRUCK-5T', 1300000),
               ('TRUCK-8T', 1900000), ('TRUCK-15T', 2500000), ('20DC', 2700000), ('40DC', 2900000),
               ('40HC', 2900000), ('45HC', 3500000)) AS p (code, price)
 WHERE t.code = p.code AND t.rental_price IS NULL;
