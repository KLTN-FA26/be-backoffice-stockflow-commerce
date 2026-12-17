-- =============================================================================
-- Demo (B2.7; THIET-KE-DU-LIEU h, phần 3-6; QUYET-DINH-16-12): báo giá theo giá vốn và khung biên, để màn giá vốn,
-- hàng đợi yêu cầu giá vốn của Kế toán, duyệt giá của Trưởng kinh doanh và báo cáo biên đều có số mà không ai phải
-- bấm trước. Id là md5('demo:quote-costs:...')::uuid; mọi ngày đếm lùi từ ngày Việt Nam dựng cơ sở dữ liệu (như
-- V20261128000200), nên tuổi của mỗi việc giống nhau mỗi lần dựng lại.
--
-- Có gì (ngày là "số ngày trước ngày dựng"):
--   * thêm nhân viên kinh doanh demo.sales3 (Lê Thu Hà), nhận Công ty TNHH Nước Ép Xanh (chia lại khách, có dòng
--     lịch sử phụ trách), để báo cáo biên chia được theo người bán;
--   * giá vốn (mỗi bảng thay bảng đang dùng của SKU như Kế toán lưu: bảng cũ SUPERSEDED, có dòng lịch sử):
--       - NEX: bảng hai mốc (từ 1 thùng 766 đ, từ 50 thùng 720 đ), nhập ngày 40, dùng tới ngày -150; Trưởng kinh
--         doanh đặt khung riêng của SKU 12 % / 35 % có lý do (tầng c, có dòng lịch sử);
--       - CPS: giá giấy tăng, bảng 690 đ nhập ngày 25 cho 30 ngày, HẾT HẠN SAU 5 NGÀY (tin nhắc giá vốn sắp hết hạn,
--         SKU có nháp đang chờ gửi); "Gia hạn" một chấm của Kế toán làm bảng mới tới hôm nay + 30 ngày;
--       - MOC: xưởng giảm còn 780 đ, nhập ngày 20, dùng tới ngày -160;
--       - LA: giữ 800 đ, nhập ngày 45, dùng tới ngày -150 (hai báo giá LA đã chuyển thành đơn dùng bảng này);
--       - BMV: bảng 720 đ nhập ngày 44 cho 30 ngày, đã hết hạn từ ngày 14: SKU KHÔNG CÒN GIÁ VỐN; Sale hỏi giá vốn từ
--         hai ngày trước cho một nháp 50 thùng, yêu cầu đang mở và QUÁ HẠN trong hàng đợi Kế toán;
--   * báo giá (Nước Ép Xanh do demo.sales3, còn lại do demo.sales; giao một đợt từ Kho Hồ Chí Minh, phí vận chuyển
--     theo khoảng cách chọn tay vùng A, chia theo thùng, thành một dòng phí vận chuyển; phí khuôn: ly in lụa (MOC,
--     LA) mỗi báo giá một dòng theo giá bộ khuôn, ly in flexo có khuôn giữ tại nhà in (NEX, BMV, CPS -
--     V20270420002890) không phí khuôn):
--       - QT-...-9701 Nước Ép Xanh, ĐÃ CHUYỂN THÀNH ĐƠN NHÁP (ngày 26): 60 thùng, giá 20 thùng 1.080 đ / 50 thùng
--         1.000 đ - bậc tính tiền rơi vào mốc giá vốn thứ hai (720 đ), vùng "đạt đề xuất";
--       - QT-...-9702 Bánh Mì Việt, HẾT HẠN sau khi gửi: 800 đ dưới sàn 828 đ, Trưởng kinh doanh duyệt có lý do;
--       - QT-...-9703 Cà Phê Sáng, ĐÃ HUỶ sau khi gửi: 650 đ dưới giá vốn 690 đ, duyệt "dưới giá vốn" có lý do;
--       - QT-...-9704 Quán cà phê Mộc, ĐÃ GỬI chờ khách: 1.000 đ, vùng "tuỳ quyết" (sàn 897 đ, đề xuất 1.092 đ);
--       - QT-...-9705 Cà Phê Sáng, ĐÃ GỬI chờ khách: 1.050 đ, vùng "đạt đề xuất";
--       - QT-...-9706 Nước Ép Xanh, NHÁP CHỜ DUYỆT GIÁ: 830 đ dưới sàn 858 đ, demo.sales3 xin duyệt, chờ demo.truongkd;
--       - QT-...-9707 Cà Phê Sáng, NHÁP gửi được ngay (giá trong khung, đã ước phí vận chuyển); giá vốn của SKU hết
--         hạn sau 5 ngày;
--       - QT-...-9708 Quán cà phê Mộc, NHÁP BÁO GIÁ LẠI từ QT-...-9501 (80 thùng, 1.200 đ), gửi được ngay;
--       - QT-...-9709 Bánh Mì Việt, NHÁP CHỜ GIÁ VỐN: dòng 50 thùng chưa có giá, gửi được khi Kế toán nhập giá vốn;
--       - QT-...-9710 Quán trà Lá, ĐÃ CHUYỂN THÀNH ĐƠN NHÁP (gửi ngày 40, đơn ngày 38): 20 thùng 1.200 đ, phí khuôn;
--       - QT-...-9711 Quán trà Lá, ĐÃ CHUYỂN THÀNH ĐƠN NHÁP (gửi ngày 3, đơn ngày 2): 30 thùng 1.150 đ, phí khuôn.
--     Ba đơn nháp (SO-...-970001 .. 970003) cách nhau hơn một tháng: báo cáo biên theo đơn có số ở hai tháng.
-- Không đụng: SKU LY-GIAY-DEMO-12OZ-TSM (luồng báo giá lại QT-20261202-9002), XANH và DO (khách demo của WF02,
-- các test và SQL kiểm tra dùng), ordering.plate_set*, cách in của thiết kế (V20270420002890 lo).
--
-- Nạp với mọi trigger bật, từng bước theo thứ tự ứng dụng ghi: báo giá sinh ra là nháp cùng dòng và bậc giá; khung
-- và phí khuôn được chụp khi còn là nháp; lần xin duyệt mở trước, lần duyệt ghi số đo của nó rồi mới gửi; trạng thái
-- chuyển qua ordering.quote_send_ready như khi Sale bấm gửi.
-- =============================================================================

-- ---------------------------------------------------------------------------------------------
-- 0. Helpers (session-local, dropped at the end of the session)
-- ---------------------------------------------------------------------------------------------
CREATE FUNCTION pg_temp.qc_did(key TEXT) RETURNS UUID LANGUAGE sql IMMUTABLE AS
$$ SELECT md5('demo:quote-costs:' || key)::uuid $$;

CREATE FUNCTION pg_temp.qc_today() RETURNS DATE LANGUAGE sql STABLE AS
$$ SELECT (now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date $$;

CREATE FUNCTION pg_temp.qc_at(days_ago INTEGER, hhmi TEXT) RETURNS TIMESTAMPTZ LANGUAGE sql STABLE AS
$$ SELECT ((pg_temp.qc_today() - days_ago) + hhmi::time) AT TIME ZONE 'Asia/Ho_Chi_Minh' $$;

CREATE FUNCTION pg_temp.qc_day(days_ago INTEGER) RETURNS DATE LANGUAGE sql STABLE AS
$$ SELECT pg_temp.qc_today() - days_ago $$;

CREATE FUNCTION pg_temp.qc_vn_day(moment TIMESTAMPTZ) RETURNS DATE LANGUAGE sql IMMUTABLE AS
$$ SELECT (moment AT TIME ZONE 'Asia/Ho_Chi_Minh')::date $$;

CREATE FUNCTION pg_temp.qc_usr(username TEXT) RETURNS UUID LANGUAGE sql STABLE AS
$$ SELECT id FROM identity.app_user WHERE username = $1 $$;

-- The VAT rate of a class on a Vietnam day: the period in force, else the class's rate.
CREATE FUNCTION pg_temp.qc_vat(tax_class TEXT, on_day DATE) RETURNS NUMERIC LANGUAGE sql STABLE AS
$$ SELECT coalesce((SELECT p.rate FROM ordering.tax_rate_period p
                     WHERE p.tax_class = $1 AND p.valid_from <= $2 AND (p.valid_to IS NULL OR p.valid_to >= $2)
                     ORDER BY p.valid_from DESC LIMIT 1),
                   (SELECT r.rate FROM ordering.tax_rate r WHERE r.tax_class = $1)) $$;

-- ---------------------------------------------------------------------------------------------
-- 1. One more salesperson (demo-wf05 has its own demo.sales2), who now looks after Nước Ép Xanh
-- ---------------------------------------------------------------------------------------------
INSERT INTO identity.app_user (id, username, email, password_hash, full_name, status, version, created_at, created_by)
VALUES (pg_temp.qc_did('user:demo.sales3'), 'demo.sales3', 'demo.sales3@stockflow.local',
        '{bcrypt}$2a$10$pJyMk7pxJnqmYnhXEyDxMO37YZy2oSDSBtAY40vsZuDmfN6kLvg6y', 'Lê Thu Hà (demo)', 'ACTIVE', 0,
        pg_temp.qc_at(60, '08:00'), 'flyway');

INSERT INTO identity.user_role (id, user_id, role_id, version, created_at, created_by)
SELECT pg_temp.qc_did('user-role:demo.sales3'), pg_temp.qc_did('user:demo.sales3'), r.id, 0, pg_temp.qc_at(60, '08:00'),
       'flyway'
  FROM identity.app_role r WHERE r.code = 'SALES_STAFF';

INSERT INTO customer.customer_sales_owner_history (id, customer_id, from_user_id, to_user_id, to_state, reason, note,
                                                  changed_by, changed_at, version, created_at, created_by)
SELECT pg_temp.qc_did('owner-history:NEX'), c.id, c.sales_owner_id, pg_temp.qc_did('user:demo.sales3'), 'ASSIGNED',
       'WORKLOAD', 'Chia lại khách cho nhân viên mới; chị Hà chăm sóc khách từ tháng trước.',
       pg_temp.qc_usr('demo.truongkd'), now(), 0, now(), pg_temp.qc_usr('demo.truongkd')::text
  FROM customer.customer c JOIN product.customer_skus k ON k.customer_id = c.id
 WHERE k.sku = 'LY-GIAY-DEMO-12OZ-NEX';

UPDATE customer.customer c
   SET sales_owner_id = pg_temp.qc_did('user:demo.sales3'), sales_owner_since = now(), sales_owner_state = 'ASSIGNED',
       version = c.version + 1, last_modified_at = now(), last_modified_by = pg_temp.qc_usr('demo.truongkd')::text
  FROM product.customer_skus k
 WHERE k.customer_id = c.id AND k.sku = 'LY-GIAY-DEMO-12OZ-NEX';

-- ---------------------------------------------------------------------------------------------
-- 2. Cost sheets: each new one supersedes the SKU's sheet in force, as CostSheetService.save does
-- ---------------------------------------------------------------------------------------------
CREATE TEMP TABLE c_sheet (key TEXT PRIMARY KEY, sku TEXT, entered_at TIMESTAMPTZ, valid_from DATE, valid_until DATE,
                           breaks INTEGER[][], note TEXT) ON COMMIT DROP;
INSERT INTO c_sheet VALUES
    ('sheet:NEX', 'LY-GIAY-DEMO-12OZ-NEX', pg_temp.qc_at(40, '09:00'), pg_temp.qc_day(40), pg_temp.qc_day(-150),
     ARRAY[[1, 766], [50, 720]], 'Giá xưởng theo lô: từ 50 thùng rẻ hơn'),
    ('sheet:CPS', 'LY-GIAY-DEMO-12OZ-CPS', pg_temp.qc_at(25, '09:00'), pg_temp.qc_day(25), pg_temp.qc_day(-5),
     ARRAY[[1, 690]], 'Giá giấy tăng tháng này'),
    ('sheet:BMV', 'LY-GIAY-DEMO-12OZ-BMV', pg_temp.qc_at(44, '09:00'), pg_temp.qc_day(44), pg_temp.qc_day(14),
     ARRAY[[1, 720]], 'Giá tạm 30 ngày, chờ báo giá mới của xưởng'),
    ('sheet:MOC', 'LY-GIAY-DEMO-12OZ-MOC', pg_temp.qc_at(20, '09:00'), pg_temp.qc_day(20), pg_temp.qc_day(-160),
     ARRAY[[1, 780]], 'Xưởng giảm giá cho khách đặt đều hằng tháng'),
    ('sheet:LA', 'LY-GIAY-DEMO-12OZ-LA', pg_temp.qc_at(45, '09:00'), pg_temp.qc_day(45), pg_temp.qc_day(-150),
     ARRAY[[1, 800]], 'Giá xưởng quý này, giữ như quý trước');

INSERT INTO ordering.sku_cost_sheet (id, customer_sku_id, sku, customer_id, status, valid_from, valid_until, origin,
                                     entered_by, entered_at, note, version, created_at, created_by)
SELECT pg_temp.qc_did(s.key), k.id, k.sku, k.customer_id, 'ACTIVE', s.valid_from, s.valid_until, 'ENTERED',
       pg_temp.qc_usr('demo.ketoan'), s.entered_at, s.note, 0, s.entered_at, pg_temp.qc_usr('demo.ketoan')::text
  FROM c_sheet s JOIN product.customer_skus k ON k.sku = s.sku;

INSERT INTO ordering.sku_cost_break (cost_sheet_id, min_cartons, unit_cost)
SELECT pg_temp.qc_did(s.key), s.breaks[i][1], s.breaks[i][2]
  FROM c_sheet s, generate_subscripts(s.breaks, 1) i;

INSERT INTO ordering.sku_cost_sheet_change (id, cost_sheet_id, sku, action, changed_by, changed_at, note, created_at)
SELECT pg_temp.qc_did('sheet-change:' || s.key), pg_temp.qc_did(s.key), s.sku, 'ENTERED', pg_temp.qc_usr('demo.ketoan'),
       s.entered_at, s.note, s.entered_at
  FROM c_sheet s;

INSERT INTO ordering.sku_cost_sheet_change (id, cost_sheet_id, sku, action, changed_by, changed_at, note, created_at)
SELECT pg_temp.qc_did('sheet-change:superseded:' || s.key), old.id, s.sku, 'SUPERSEDED', pg_temp.qc_usr('demo.ketoan'),
       s.entered_at, NULL, s.entered_at
  FROM c_sheet s
  JOIN ordering.sku_cost_sheet old ON old.sku = s.sku AND old.status = 'ACTIVE' AND old.id <> pg_temp.qc_did(s.key);

UPDATE ordering.sku_cost_sheet old
   SET status = 'SUPERSEDED', superseded_at = s.entered_at, superseded_by_id = pg_temp.qc_did(s.key),
       version = old.version + 1, last_modified_at = s.entered_at, last_modified_by = pg_temp.qc_usr('demo.ketoan')::text
  FROM c_sheet s
 WHERE old.sku = s.sku AND old.status = 'ACTIVE' AND old.id <> pg_temp.qc_did(s.key);

-- The third layer of the margin policy: the Sales Manager's own band for one SKU, with its reason and history row.
INSERT INTO ordering.sku_margin_override (id, cost_sheet_id, min_markup_percent, target_markup_percent, reason, set_by,
                                          set_at, version, created_at, created_by)
VALUES (pg_temp.qc_did('band:NEX'), pg_temp.qc_did('sheet:NEX'), 12.00, 35.00,
        'Khách mua đều mỗi tháng, đơn từ 50 thùng: hạ biên tối thiểu để giữ khách',
        pg_temp.qc_usr('demo.truongkd'), pg_temp.qc_at(39, '14:00'), 0, pg_temp.qc_at(39, '14:00'),
        pg_temp.qc_usr('demo.truongkd')::text);

INSERT INTO ordering.margin_policy_change (id, layer, cost_sheet_id, field, min_after, target_after, note, changed_by,
                                           changed_at, created_at)
VALUES (pg_temp.qc_did('band-change:NEX'), 'SKU', pg_temp.qc_did('sheet:NEX'), 'MARKUP', 12.00, 35.00,
        'Khách mua đều mỗi tháng, đơn từ 50 thùng: hạ biên tối thiểu để giữ khách', pg_temp.qc_usr('demo.truongkd'),
        pg_temp.qc_at(39, '14:00'), pg_temp.qc_at(39, '14:00'));

-- ---------------------------------------------------------------------------------------------
-- 3. Quote helpers: what QuoteService writes at each step
-- ---------------------------------------------------------------------------------------------

-- A draft of one carton line of the customer's SKU, delivered in one batch to the customer's default shipping address
-- from Kho Hồ Chí Minh, with its tiers (min cartons, price; none = not priced yet), the plate fee the plate-fee rule
-- requires prefilled at the set's cost and left so (amount_prefilled; every demo SKU used here has a PER_RUN set),
-- and the line's shipping surcharge per carton: the distance fee of band A (chosen by hand: the demo addresses have
-- no map point) shared by carton.
CREATE FUNCTION pg_temp.qc_draft(key TEXT, seq INTEGER, sku_code TEXT, owner_name TEXT, created TIMESTAMPTZ,
                              valid_until TIMESTAMPTZ, cartons INTEGER, tiers INTEGER[][], terms TEXT,
                              requoted_from TEXT DEFAULT NULL) RETURNS UUID LANGUAGE plpgsql AS
$$
DECLARE
    q UUID := pg_temp.qc_did('quote:' || key);
    line UUID := pg_temp.qc_did('quote-line:' || key);
    sku_row product.customer_skus%ROWTYPE;
    addr customer.address%ROWTYPE;
    owner UUID := pg_temp.qc_usr(owner_name);
    project UUID;
    unit inventory.uom_conversions%ROWTYPE;
    rate NUMERIC := pg_temp.qc_vat('STANDARD', pg_temp.qc_vn_day(created));
    surcharge NUMERIC;
    plate_cost NUMERIC;
BEGIN
    SELECT * INTO STRICT sku_row FROM product.customer_skus WHERE sku = sku_code;
    SELECT * INTO STRICT addr FROM customer.address
     WHERE customer_id = sku_row.customer_id AND type = 'SHIPPING' AND is_default;
    SELECT d.project_id INTO STRICT project FROM design.design_snapshot s JOIN design.design_draft d ON d.id = s.draft_id
     WHERE s.id = sku_row.design_snapshot_id;
    SELECT * INTO STRICT unit FROM inventory.uom_conversions WHERE variant_id = sku_row.variant_id AND active;
    surcharge := ceil(pg_temp.qc_band_a_fee(cartons * pg_temp.qc_carton_m3(unit)) / cartons);
    INSERT INTO ordering.quote (id, quote_number, request_id, customer_id, status, revision, valid_until, terms,
                                version, created_at, created_by, last_modified_at, last_modified_by,
                                requested_delivery_date, price_review, sales_owner_id, planned_delivery_batches,
                                delivery_province_code, delivery_province_name, delivery_address_id,
                                delivery_recipient_name, delivery_phone, delivery_line1, delivery_ward_code,
                                delivery_ward_name, delivery_country_code, origin_warehouse_id, project_id,
                                requoted_from_quote_id)
    VALUES (q, 'QT-' || to_char(pg_temp.qc_vn_day(created), 'YYYYMMDD') || '-' || seq, pg_temp.qc_did('quote-request:' || key),
            sku_row.customer_id, 'DRAFT', 1, valid_until, terms, 0, created, owner::text, created, owner::text,
            pg_temp.qc_vn_day(created) + 21, 'NONE', owner, 1, addr.province_code, addr.province, addr.id,
            addr.recipient_name, addr.phone, addr.line1, addr.ward_code, addr.ward, addr.country,
            'd99123fd-2997-4751-6bb9-e10a2e6d9949', project,
            CASE WHEN requoted_from IS NULL THEN NULL
                 ELSE (SELECT id FROM ordering.quote WHERE quote_number = requoted_from) END);
    INSERT INTO ordering.quote_line (id, quote_id, line_no, sku, uom_conversion_id, cartons, units_per_carton,
                                     tax_class, tax_rate, batch_cartons, shipping_surcharge_per_carton)
    VALUES (line, q, 1, sku_code, unit.id, cartons, unit.factor, 'STANDARD', rate, ARRAY[cartons], surcharge);
    IF tiers IS NOT NULL THEN
        INSERT INTO ordering.quote_price_tier (quote_line_id, min_quantity, unit_price)
        SELECT line, tiers[i][1], tiers[i][2] FROM generate_subscripts(tiers, 1) i;
    END IF;
    SELECT p.cost INTO plate_cost FROM ordering.plate_set p JOIN ordering.plate_set_sku k ON k.plate_set_id = p.id
     WHERE k.sku = sku_code AND p.plate_reuse = 'PER_RUN' AND p.status <> 'RETIRED';
    IF plate_cost IS NOT NULL THEN
        INSERT INTO ordering.quote_fee_line (id, quote_id, kind, sku, amount, tax_class, tax_rate, amount_prefilled)
        VALUES (pg_temp.qc_did('quote-plate-fee:' || key), q, 'PLATE_FEE', sku_code, plate_cost, 'STANDARD', rate,
                TRUE);
    END IF;
    -- The shipping fee the system derives from the lines' surcharges (QuoteService.fees, VC-1), STANDARD rate.
    INSERT INTO ordering.quote_fee_line (id, quote_id, kind, sku, amount, tax_class, tax_rate)
    VALUES (pg_temp.qc_did('quote-shipping-fee:' || key), q, 'SHIPPING_FEE', NULL, surcharge * cartons, 'STANDARD',
            rate);
    INSERT INTO ordering.quote_status_history (id, quote_id, revision, from_status, to_status, changed_at, changed_by)
    VALUES (pg_temp.qc_did('quote-history:draft:' || key), q, 1, NULL, 'DRAFT', created, owner);
    RETURN q;
END
$$;

-- One carton of the SKU's carton unit, in m3 (CartonMeasures: cm x cm x cm / 10^6).
CREATE FUNCTION pg_temp.qc_carton_m3(unit inventory.uom_conversions) RETURNS NUMERIC LANGUAGE sql IMMUTABLE AS
$$ SELECT unit.length_cm * unit.width_cm * unit.height_cm / 1000000 $$;

-- One batch priced at band A of the shipping fee policy in force (FreightDistancePricing, no extra km by hand):
-- drop + m3 x price, at least the minimum, rounded up to the step.
CREATE FUNCTION pg_temp.qc_band_a_fee(m3 NUMERIC) RETURNS NUMERIC LANGUAGE sql STABLE AS
$$ SELECT greatest(p.minimum_fee, ceil((b.drop_fee + b.price_per_m3 * m3) / p.rounding_step) * p.rounding_step)
     FROM ordering.freight_distance_policy p
     JOIN ordering.freight_distance_band b ON b.policy_id = p.id AND b.code = 'A'
    ORDER BY p.version_no DESC LIMIT 1 $$;

-- The shipping estimate Sales ask for (QuoteShippingFeeEstimateService.estimate): a DISTANCE row of exactly the
-- offer, its v3 fingerprint (QuoteShippingEstimateService.budgetFingerprint), band A chosen by hand. kind SENT is the
-- copy the send keeps (recordShippingSnapshot), with the fee and surcharges sent.
CREATE FUNCTION pg_temp.qc_estimate(key TEXT, kind TEXT, at TIMESTAMPTZ, by_name TEXT) RETURNS VOID LANGUAGE plpgsql AS
$$
DECLARE
    q ordering.quote%ROWTYPE;
    l ordering.quote_line%ROWTYPE;
    unit inventory.uom_conversions%ROWTYPE;
    policy ordering.freight_distance_policy%ROWTYPE;
    band ordering.freight_distance_band%ROWTYPE;
    m3 NUMERIC;
    fee NUMERIC;
    fingerprint TEXT;
BEGIN
    SELECT * INTO STRICT q FROM ordering.quote WHERE id = pg_temp.qc_did('quote:' || key);
    SELECT * INTO STRICT l FROM ordering.quote_line WHERE quote_id = q.id;
    SELECT * INTO STRICT unit FROM inventory.uom_conversions WHERE id = l.uom_conversion_id;
    SELECT * INTO STRICT policy FROM ordering.freight_distance_policy ORDER BY version_no DESC LIMIT 1;
    SELECT * INTO STRICT band FROM ordering.freight_distance_band WHERE policy_id = policy.id AND code = 'A';
    m3 := l.cartons * pg_temp.qc_carton_m3(unit);
    fee := pg_temp.qc_band_a_fee(m3);
    fingerprint := encode(sha256(convert_to(
        'v3' || E'\n' || q.origin_warehouse_id || E'\n'
        || 'addr:' || q.delivery_province_code || '|' || q.delivery_ward_code || '|'
        || lower(regexp_replace(btrim(q.delivery_line1), '\s+', ' ', 'g')) || '|'
        || coalesce(lower(regexp_replace(btrim(q.delivery_line2), '\s+', ' ', 'g')), '') || '||'
        || E'\n' || q.planned_delivery_batches
        || E'\n' || l.sku || '|' || l.cartons || '|' || array_to_string(l.batch_cartons, ','), 'UTF8')), 'hex');
    INSERT INTO ordering.quote_shipping_estimate (id, quote_id, revision, kind, lines_fingerprint,
                                                  planned_delivery_batches, cartons, volume_m3, weight_kg, missing,
                                                  computed_by, computed_at, created_at, method, origin_warehouse_id,
                                                  delivery_province_code, line_budgets, shipping_fee, surcharges,
                                                  freight_policy_id, freight_policy_version, freight_status,
                                                  freight_band_code, freight_batches, freight_fee, freight_origin_key)
    VALUES (pg_temp.qc_did('quote-estimate:' || kind || ':' || key), q.id, q.revision, kind, fingerprint,
            q.planned_delivery_batches, l.cartons, round(m3, 3), round(l.cartons * unit.weight_kg, 1), '[]'::jsonb,
            pg_temp.qc_usr(by_name), at, at, 'DISTANCE', q.origin_warehouse_id, q.delivery_province_code,
            jsonb_build_array(jsonb_build_object('sku', l.sku, 'cartons', l.cartons, 'batchCartons',
                to_jsonb(l.batch_cartons), 'cartonVolumeM3', pg_temp.qc_carton_m3(unit), 'volumeM3', m3,
                'estimable', TRUE, 'missingReason', NULL, 'suggestedSurchargePerCarton', NULL)),
            CASE WHEN kind = 'SENT' THEN 0 END,
            CASE WHEN kind = 'SENT' THEN jsonb_build_array(jsonb_build_object('sku', l.sku, 'cartons', l.cartons,
                'surchargePerCarton', l.shipping_surcharge_per_carton,
                'lineFee', l.shipping_surcharge_per_carton * l.cartons)) END,
            policy.id, policy.version_no, 'BAND_BY_HAND', band.code,
            jsonb_build_array(jsonb_build_object('batchNo', 1, 'volumeM3', m3, 'dropFee', band.drop_fee,
                'volumeFee', band.price_per_m3 * m3, 'extraKmFee', 0, 'subtotal', band.drop_fee + band.price_per_m3 * m3,
                'minimumApplied', band.drop_fee + band.price_per_m3 * m3 < policy.minimum_fee, 'fee', fee)),
            fee, 'none');
END
$$;

-- The band each break is sent with (QuoteFloorCheck, KE-HOACH 3.7): the charged break - the largest first carton
-- not above the SKU's cartons - read at those cartons, every other break at its own first carton; the cost of the
-- sheet in force's largest break not above that; the pair of that break (SKU band per break, SKU band, print product
-- type, company); floor and suggested price rounded as PriceBand does. With it, each plate fee and the set it is
-- charged for (c.13).
CREATE FUNCTION pg_temp.qc_take_bands(key TEXT, at TIMESTAMPTZ) RETURNS VOID LANGUAGE plpgsql AS
$$
DECLARE
    q UUID := pg_temp.qc_did('quote:' || key);
BEGIN
    IF EXISTS (SELECT 1 FROM ordering.quote_line l
                 JOIN ordering.sku_cost_sheet s ON s.sku = l.sku AND s.status = 'ACTIVE'
                WHERE l.quote_id = q AND NOT (s.valid_from <= pg_temp.qc_vn_day(at)
                                              AND s.valid_until >= pg_temp.qc_vn_day(at))) THEN
        RAISE EXCEPTION 'demo quote %: no cost in force on %', key, pg_temp.qc_vn_day(at);
    END IF;
    WITH tot AS (
        SELECT l.sku, sum(l.cartons) AS cartons FROM ordering.quote_line l WHERE l.quote_id = q GROUP BY l.sku
    ), r AS (
        SELECT t.quote_line_id, t.min_quantity, t.unit_price, l.sku,
               CASE WHEN t.min_quantity = max(t.min_quantity) FILTER (WHERE t.min_quantity <= tot.cartons)
                                              OVER (PARTITION BY t.quote_line_id)
                    THEN tot.cartons ELSE t.min_quantity END AS read_at
          FROM ordering.quote_price_tier t
          JOIN ordering.quote_line l ON l.id = t.quote_line_id
          JOIN tot ON tot.sku = l.sku
         WHERE l.quote_id = q
    ), banded AS (
        SELECT r.quote_line_id, r.min_quantity, s.id AS sheet_id, b.min_cartons, b.unit_cost, pt.id AS type_id,
               CASE WHEN ob.override_id IS NOT NULL THEN 'SKU_BREAK' WHEN o.id IS NOT NULL THEN 'SKU'
                    WHEN mp.id IS NOT NULL THEN 'PRODUCT_TYPE' ELSE 'DEFAULT' END AS layer,
               coalesce(ob.min_markup_percent, o.min_markup_percent, mp.min_markup_percent, pp.min_markup_percent)
                   AS min_pct,
               coalesce(ob.target_markup_percent, o.target_markup_percent, mp.target_markup_percent,
                        pp.target_markup_percent) AS target_pct,
               pp.suggested_price_step AS step
          FROM r
          JOIN ordering.sku_cost_sheet s ON s.sku = r.sku AND s.status = 'ACTIVE'
          JOIN LATERAL (SELECT * FROM ordering.sku_cost_break cb
                         WHERE cb.cost_sheet_id = s.id AND cb.min_cartons <= r.read_at
                         ORDER BY cb.min_cartons DESC LIMIT 1) b ON TRUE
          JOIN product.customer_skus k ON k.sku = r.sku
          -- Every demo SKU is printed on a template whose material names its print product type.
          LEFT JOIN product.customization_templates ct ON ct.variant_id = k.variant_id AND ct.is_active
          LEFT JOIN product.print_product_type_materials ptm ON ptm.material = ct.model_params_json ->> 'material'
          LEFT JOIN product.print_product_types pt ON pt.id = ptm.print_product_type_id
          LEFT JOIN ordering.margin_policy_product_type mp ON mp.print_product_type_id = pt.id
          LEFT JOIN ordering.sku_margin_override o ON o.cost_sheet_id = s.id
          LEFT JOIN ordering.sku_margin_override_break ob ON ob.override_id = o.id AND ob.min_cartons = b.min_cartons
          CROSS JOIN ordering.pricing_policy pp
    )
    UPDATE ordering.quote_price_tier t
       SET cost_sheet_id = x.sheet_id, cost_break_cartons = x.min_cartons, unit_cost = x.unit_cost,
           min_markup_percent = x.min_pct, target_markup_percent = x.target_pct,
           floor_unit_price = ceil(x.unit_cost * (100 + x.min_pct) / 100),
           suggested_unit_price = ceil(x.unit_cost * (100 + x.target_pct) / 100 / x.step) * x.step,
           suggested_price_step = x.step, band_layer = x.layer, print_product_type_id = x.type_id,
           price_zone = ordering.price_zone_of(t.unit_price, x.unit_cost, ceil(x.unit_cost * (100 + x.min_pct) / 100),
                                               ceil(x.unit_cost * (100 + x.target_pct) / 100 / x.step) * x.step),
           band_snapshot_at = at
      FROM banded x
     WHERE t.quote_line_id = x.quote_line_id AND t.min_quantity = x.min_quantity;
    UPDATE ordering.quote_fee_line f
       SET plate_set_id = p.id, plate_cause = p.cause, plate_cost = p.cost, plate_floor = p.cost,
           price_zone = CASE WHEN f.amount >= p.cost THEN 'AT_OR_ABOVE_SUGGESTED' ELSE 'BELOW_FLOOR' END
      FROM ordering.plate_set_sku k JOIN ordering.plate_set p ON p.id = k.plate_set_id
     WHERE f.quote_id = q AND f.kind = 'PLATE_FEE' AND k.sku = f.sku AND p.plate_reuse = 'PER_RUN'
       AND p.status <> 'RETIRED';
    -- The making each charged plate fee is for (QuoteService.recordPlateFees, V20270420002810): a PER_RUN set's run,
    -- seq 0, the set and cause the line names, at its cost - the line's floor.
    INSERT INTO ordering.quote_fee_line_making (quote_fee_line_id, seq, plate_set_id, plate_cause, plate_cost)
    SELECT f.id, 0, f.plate_set_id, f.plate_cause, f.plate_cost
      FROM ordering.quote_fee_line f
     WHERE f.quote_id = q AND f.kind = 'PLATE_FEE' AND f.plate_set_id IS NOT NULL;
END
$$;

-- The figures a price review holds of the quote at one stage (QuoteService.measuredLines): every banded break, then
-- every charged plate fee at its set's cost, numbered by its SKU's line.
CREATE FUNCTION pg_temp.qc_review_lines(key TEXT, stage TEXT, at TIMESTAMPTZ) RETURNS VOID LANGUAGE sql AS
$$
    INSERT INTO ordering.quote_price_review_line (id, review_id, kind, line_no, sku, min_cartons, price, unit_cost,
                                                  floor_price, suggested_price, min_markup_percent,
                                                  target_markup_percent, band_layer, cost_sheet_id, price_zone,
                                                  created_at, stage)
    SELECT pg_temp.qc_did('review-line:' || stage || ':' || key || ':' || l.line_no || ':' || t.min_quantity),
           pg_temp.qc_did('review:' || key), 'GOODS', l.line_no, l.sku, t.min_quantity, t.unit_price, t.unit_cost,
           t.floor_unit_price, t.suggested_unit_price, t.min_markup_percent, t.target_markup_percent, t.band_layer,
           t.cost_sheet_id, t.price_zone, at, stage
      FROM ordering.quote_line l JOIN ordering.quote_price_tier t ON t.quote_line_id = l.id
     WHERE l.quote_id = pg_temp.qc_did('quote:' || key)
    UNION ALL
    SELECT pg_temp.qc_did('review-line:' || stage || ':' || key || ':plate:' || l.line_no),
           pg_temp.qc_did('review:' || key), 'PLATE_FEE', l.line_no, f.sku, NULL, f.amount, f.plate_cost, f.plate_cost,
           NULL, NULL, NULL, NULL, NULL, f.price_zone, at, stage
      FROM ordering.quote_fee_line f JOIN ordering.quote_line l ON l.quote_id = f.quote_id AND l.sku = f.sku
     WHERE f.quote_id = pg_temp.qc_did('quote:' || key) AND f.plate_set_id IS NOT NULL
$$;

-- Sent for review (QuoteService.send, BR-Q11): the bands taken, the draft waits for the Sales Manager.
CREATE FUNCTION pg_temp.qc_submit(key TEXT, at TIMESTAMPTZ, by_name TEXT, due TIMESTAMPTZ) RETURNS VOID
LANGUAGE plpgsql AS
$$
BEGIN
    PERFORM pg_temp.qc_take_bands(key, at);
    UPDATE ordering.quote SET price_review = 'PENDING', version = version + 1, last_modified_at = at,
                              last_modified_by = pg_temp.qc_usr(by_name)::text
     WHERE id = pg_temp.qc_did('quote:' || key);
    INSERT INTO ordering.quote_price_review (id, quote_id, revision, outcome, submitted_at, submitted_by, due_at,
                                             below_cost, note_to_sales, version, created_at, created_by)
    SELECT pg_temp.qc_did('review:' || key), q.id, q.revision, 'PENDING', at, pg_temp.qc_usr(by_name), due,
           EXISTS (SELECT 1 FROM ordering.quote_line l JOIN ordering.quote_price_tier t ON t.quote_line_id = l.id
                    WHERE l.quote_id = q.id AND t.price_zone = 'BELOW_COST'), FALSE, 0, at,
           pg_temp.qc_usr(by_name)::text
      FROM ordering.quote q WHERE q.id = pg_temp.qc_did('quote:' || key);
    PERFORM pg_temp.qc_review_lines(key, 'SUBMITTED', at);
END
$$;

-- The status move to SENT with its history row (the offer as sent, QuoteService.offerJson) and the estimate kept.
CREATE FUNCTION pg_temp.qc_mark_sent(key TEXT, at TIMESTAMPTZ, by_name TEXT) RETURNS VOID LANGUAGE plpgsql AS
$$
DECLARE
    q UUID := pg_temp.qc_did('quote:' || key);
BEGIN
    UPDATE ordering.quote SET price_review = 'NONE', status = 'SENT', sent_at = at, sent_by = pg_temp.qc_usr(by_name),
                              version = version + 1, last_modified_at = at,
                              last_modified_by = pg_temp.qc_usr(by_name)::text
     WHERE id = q;
    PERFORM pg_temp.qc_estimate(key, 'SENT', at, by_name);
    INSERT INTO ordering.quote_status_history (id, quote_id, revision, from_status, to_status, offer, changed_at,
                                               changed_by)
    SELECT pg_temp.qc_did('quote-history:sent:' || key), q, x.revision, 'DRAFT', 'SENT',
           jsonb_build_object(
               'revision', x.revision, 'validUntil', to_char(x.valid_until AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"'),
               'terms', x.terms, 'requestedDeliveryDate', x.requested_delivery_date,
               'plannedDeliveryBatches', x.planned_delivery_batches, 'deliveryProvinceCode', x.delivery_province_code,
               'deliveryProvinceName', x.delivery_province_name,
               'deliveryAddress', jsonb_build_object('recipientName', x.delivery_recipient_name,
                   'phone', x.delivery_phone, 'line1', x.delivery_line1, 'line2', x.delivery_line2,
                   'wardCode', x.delivery_ward_code, 'wardName', x.delivery_ward_name,
                   'provinceCode', x.delivery_province_code, 'provinceName', x.delivery_province_name,
                   'countryCode', x.delivery_country_code, 'postalCode', NULL, 'latitude', NULL, 'longitude', NULL,
                   'geoSource', NULL),
               'lines', (SELECT jsonb_agg(jsonb_build_object('lineNo', l.line_no, 'sku', l.sku,
                             'uomConversionId', l.uom_conversion_id, 'cartons', l.cartons,
                             'unitsPerCarton', l.units_per_carton, 'taxClass', l.tax_class, 'taxRate', l.tax_rate,
                             'tiers', (SELECT jsonb_agg(jsonb_build_object('minQuantity', t.min_quantity,
                                                                           'unitPrice', t.unit_price)
                                                        ORDER BY t.min_quantity)
                                         FROM ordering.quote_price_tier t WHERE t.quote_line_id = l.id))
                                         ORDER BY l.line_no)
                           FROM ordering.quote_line l WHERE l.quote_id = q),
               'fees', coalesce((SELECT jsonb_agg(jsonb_build_object('kind', f.kind, 'sku', f.sku, 'amount', f.amount,
                                                                     'taxClass', f.tax_class, 'taxRate', f.tax_rate)
                                                  ORDER BY f.kind, f.sku)
                                   FROM ordering.quote_fee_line f WHERE f.quote_id = q), '[]'::jsonb)),
           at, pg_temp.qc_usr(by_name)
      FROM ordering.quote x WHERE x.id = q;
END
$$;

-- Sent straight away: everything inside its band (QuoteService.send).
CREATE FUNCTION pg_temp.qc_send(key TEXT, at TIMESTAMPTZ, by_name TEXT) RETURNS VOID LANGUAGE plpgsql AS
$$
BEGIN
    PERFORM pg_temp.qc_take_bands(key, at);
    PERFORM pg_temp.qc_mark_sent(key, at, by_name);
END
$$;

-- The Sales Manager approves (QuoteService.approvePrice, D1): the figures measured again - the same here, nothing
-- changed while it waited - kept as the APPROVED stage, the review decided, then sent as the Sales account that asked.
CREATE FUNCTION pg_temp.qc_approve(key TEXT, at TIMESTAMPTZ, by_name TEXT, reason TEXT) RETURNS VOID LANGUAGE plpgsql AS
$$
DECLARE
    submitter TEXT;
BEGIN
    SELECT u.username INTO STRICT submitter FROM ordering.quote_price_review r
      JOIN identity.app_user u ON u.id = r.submitted_by WHERE r.id = pg_temp.qc_did('review:' || key);
    UPDATE ordering.quote_price_tier t SET band_snapshot_at = at
      FROM ordering.quote_line l WHERE l.id = t.quote_line_id AND l.quote_id = pg_temp.qc_did('quote:' || key);
    PERFORM pg_temp.qc_review_lines(key, 'APPROVED', at);
    UPDATE ordering.quote_price_review
       SET outcome = 'APPROVED', decided_at = at, decided_by = pg_temp.qc_usr(by_name), reason = qc_approve.reason,
           version = version + 1, last_modified_at = at, last_modified_by = pg_temp.qc_usr(by_name)::text
     WHERE id = pg_temp.qc_did('review:' || key);
    PERFORM pg_temp.qc_mark_sent(key, at, submitter);
END
$$;

-- What happens to a sent quote afterwards: the customer accepts it, the validity runs out, or Sales cancel it.
CREATE FUNCTION pg_temp.qc_accept(key TEXT, at TIMESTAMPTZ) RETURNS VOID LANGUAGE plpgsql AS
$$
DECLARE
    q UUID := pg_temp.qc_did('quote:' || key);
    customer_user UUID;
BEGIN
    SELECT c.user_id INTO STRICT customer_user FROM ordering.quote x JOIN customer.customer c ON c.id = x.customer_id
     WHERE x.id = q;
    UPDATE ordering.quote_line l
       SET accepted_cartons = l.cartons,
           accepted_unit_price = (SELECT t.unit_price FROM ordering.quote_price_tier t
                                   WHERE t.quote_line_id = l.id AND t.min_quantity <= l.cartons
                                   ORDER BY t.min_quantity DESC LIMIT 1)
     WHERE l.quote_id = q;
    UPDATE ordering.quote SET status = 'ACCEPTED', responded_at = at, responded_by = customer_user,
                              version = version + 1, last_modified_at = at, last_modified_by = customer_user::text
     WHERE id = q;
    INSERT INTO ordering.quote_status_history (id, quote_id, revision, from_status, to_status, changed_at, changed_by)
    VALUES (pg_temp.qc_did('quote-history:accepted:' || key), q, 1, 'SENT', 'ACCEPTED', at, customer_user);
END
$$;

CREATE FUNCTION pg_temp.qc_expire(key TEXT, at TIMESTAMPTZ) RETURNS VOID LANGUAGE plpgsql AS
$$
BEGIN
    UPDATE ordering.quote SET status = 'EXPIRED', version = version + 1, last_modified_at = at,
                              last_modified_by = 'system'
     WHERE id = pg_temp.qc_did('quote:' || key);
    INSERT INTO ordering.quote_status_history (id, quote_id, revision, from_status, to_status, changed_at, changed_by)
    VALUES (pg_temp.qc_did('quote-history:expired:' || key), pg_temp.qc_did('quote:' || key), 1, 'SENT', 'EXPIRED', at,
            NULL);
END
$$;

CREATE FUNCTION pg_temp.qc_cancel(key TEXT, at TIMESTAMPTZ, by_name TEXT, reason TEXT) RETURNS VOID LANGUAGE plpgsql AS
$$
BEGIN
    UPDATE ordering.quote SET status = 'CANCELLED', cancellation_reason = reason, version = version + 1,
                              last_modified_at = at, last_modified_by = pg_temp.qc_usr(by_name)::text
     WHERE id = pg_temp.qc_did('quote:' || key);
    INSERT INTO ordering.quote_status_history (id, quote_id, revision, from_status, to_status, reason, changed_at,
                                               changed_by)
    VALUES (pg_temp.qc_did('quote-history:cancelled:' || key), pg_temp.qc_did('quote:' || key), 1, 'SENT', 'CANCELLED',
            reason, at, pg_temp.qc_usr(by_name));
END
$$;

-- Sales convert an accepted quote (QuoteService.convert -> OrderServiceImpl.placeQuotedOrder): a DRAFT order holding
-- nothing, numbered on the Vietnamese day, its lines what was accepted (pieces, price of one, cartons, delivery plan,
-- surcharge, the quote's VAT rate), the quote's fee lines with their VAT, the total the lines and fees make; the
-- addresses as the quote agreed the delivery one and the customer's default billing one; then the quote CONVERTED.
-- A PER_RUN plate fee names no making an order carries (recordPlateFees skips it), so no plate set moves.
CREATE FUNCTION pg_temp.qc_convert(key TEXT, at TIMESTAMPTZ, by_name TEXT, seq INTEGER) RETURNS VOID LANGUAGE plpgsql AS
$$
DECLARE
    q ordering.quote%ROWTYPE;
    o UUID := pg_temp.qc_did('order:' || key);
    who UUID := pg_temp.qc_usr(by_name);
    buyer customer.customer%ROWTYPE;
    bill customer.address%ROWTYPE;
    number TEXT;
BEGIN
    SELECT * INTO STRICT q FROM ordering.quote WHERE id = pg_temp.qc_did('quote:' || key) AND status = 'ACCEPTED';
    SELECT * INTO STRICT buyer FROM customer.customer WHERE id = q.customer_id;
    SELECT * INTO STRICT bill FROM customer.address WHERE customer_id = q.customer_id AND type = 'BILLING' AND is_default;
    number := 'SO-' || to_char(pg_temp.qc_vn_day(at), 'YYYYMMDD') || '-' || seq;
    INSERT INTO ordering.customer_order (id, order_number, customer_id, request_id, status, total_amount, tax_amount,
                                         currency, placed_at, contact_name, contact_email, contact_phone,
                                         shipping_recipient_name, shipping_phone, shipping_line1, shipping_line2,
                                         shipping_ward_code, shipping_ward_name, shipping_province_code,
                                         shipping_province_name, shipping_country_code, billing_recipient_name,
                                         billing_phone, billing_line1, billing_line2, billing_ward_code,
                                         billing_ward_name, billing_province_code, billing_province_name,
                                         billing_country_code, version, created_at, created_by)
    VALUES (o, number, q.customer_id, pg_temp.qc_did('order-request:' || key), 'DRAFT', 0, 0, 'VND', at,
            buyer.full_name, buyer.email, buyer.phone, q.delivery_recipient_name, q.delivery_phone, q.delivery_line1,
            q.delivery_line2, q.delivery_ward_code, q.delivery_ward_name, q.delivery_province_code,
            q.delivery_province_name, q.delivery_country_code, bill.recipient_name, bill.phone, bill.line1, bill.line2,
            bill.ward_code, bill.ward, bill.province_code, bill.province, bill.country, 0, at, who::text);
    INSERT INTO ordering.order_line (id, order_id, sku, quantity, unit_price, currency, requested_delivery_date,
                                     uom_conversion_id, cartons, units_per_carton, tax_rate, tax_amount, batch_cartons,
                                     shipping_surcharge_per_carton)
    SELECT pg_temp.qc_did('order-line:' || key || ':' || l.line_no), o, l.sku, l.accepted_cartons * l.units_per_carton,
           l.accepted_unit_price, 'VND', q.requested_delivery_date, l.uom_conversion_id, l.accepted_cartons,
           l.units_per_carton, l.tax_rate,
           round(l.accepted_cartons * l.units_per_carton * l.accepted_unit_price * l.tax_rate / 100, 0),
           l.batch_cartons, l.shipping_surcharge_per_carton
      FROM ordering.quote_line l WHERE l.quote_id = q.id;
    INSERT INTO ordering.order_fee_line (id, order_id, kind, sku, amount, tax_rate, tax_amount, currency)
    SELECT pg_temp.qc_did('order-fee:' || f.kind || ':' || coalesce(f.sku, '') || ':' || key), o, f.kind, f.sku,
           f.amount, f.tax_rate, round(f.amount * f.tax_rate / 100, 0), 'VND'
      FROM ordering.quote_fee_line f WHERE f.quote_id = q.id;
    UPDATE ordering.customer_order x
       SET tax_amount = t.tax, total_amount = t.net + t.tax
      FROM (SELECT sum(net) AS net, sum(tax) AS tax FROM (
                SELECT l.quantity * l.unit_price AS net, l.tax_amount AS tax FROM ordering.order_line l
                 WHERE l.order_id = o
                UNION ALL
                SELECT f.amount, f.tax_amount FROM ordering.order_fee_line f WHERE f.order_id = o) a) t
     WHERE x.id = o;
    INSERT INTO ordering.order_status_history (id, order_id, from_status, to_status, reason, actor_id, occurred_at,
                                               created_at, created_by)
    VALUES (pg_temp.qc_did('order-history:draft:' || key), o, NULL, 'DRAFT', 'Chuyển từ báo giá ' || q.quote_number,
            who, at, at, who::text);
    UPDATE ordering.quote SET status = 'CONVERTED', converted_order_id = o, converted_at = at, version = version + 1,
                              last_modified_at = at, last_modified_by = who::text
     WHERE id = q.id;
    INSERT INTO ordering.quote_status_history (id, quote_id, revision, from_status, to_status, reason, changed_at,
                                               changed_by)
    VALUES (pg_temp.qc_did('quote-history:converted:' || key), q.id, q.revision, 'ACCEPTED', 'CONVERTED', number, at,
            who);
END
$$;

-- ---------------------------------------------------------------------------------------------
-- 4. Sent quotes, one in every price zone, over the last weeks
-- ---------------------------------------------------------------------------------------------

-- 9701 Nước Ép Xanh, 60 cartons: the break from 50 is charged and read at 60, on the sheet's second break (720 đ,
-- SKU band 12 % / 35 %: floor 807, suggested 972) - AT_OR_ABOVE_SUGGESTED; accepted by the customer and converted
-- into a DRAFT order. Its cup prints with kept plates (V20270420002890): no plate fee.
SELECT pg_temp.qc_draft('S1', 9701, 'LY-GIAY-DEMO-12OZ-NEX', 'demo.sales3', pg_temp.qc_at(29, '09:00'),
                     pg_temp.qc_at(15, '17:00'), 60, ARRAY[[20, 1080], [50, 1000]],
                     'Giá đã gồm in theo mẫu đã duyệt; giao một đợt.');
SELECT pg_temp.qc_estimate('S1', 'ON_DEMAND', pg_temp.qc_at(29, '09:20'), 'demo.sales3');
SELECT pg_temp.qc_send('S1', pg_temp.qc_at(29, '10:00'), 'demo.sales3');
SELECT pg_temp.qc_accept('S1', pg_temp.qc_at(27, '15:30'));
SELECT pg_temp.qc_convert('S1', pg_temp.qc_at(26, '10:00'), 'demo.sales3', 970002);

-- 9702 Bánh Mì Việt, 40 cartons at 800 đ on the sheet then in force (720 đ, paper-cup band 15 % / 40 %: floor 828):
-- BELOW_FLOOR, approved with a reason; the customer never answered and it expired.
SELECT pg_temp.qc_draft('S2', 9702, 'LY-GIAY-DEMO-12OZ-BMV', 'demo.sales', pg_temp.qc_at(37, '09:00'),
                     pg_temp.qc_at(23, '17:00'), 40, ARRAY[[20, 800]],
                     'Giá ưu đãi mở thêm chi nhánh; giao một đợt.');
SELECT pg_temp.qc_estimate('S2', 'ON_DEMAND', pg_temp.qc_at(37, '09:15'), 'demo.sales');
SELECT pg_temp.qc_submit('S2', pg_temp.qc_at(37, '10:00'), 'demo.sales', pg_temp.qc_at(37, '17:30'));
SELECT pg_temp.qc_approve('S2', pg_temp.qc_at(37, '15:00'), 'demo.truongkd',
                       'Khách mở thêm 3 chi nhánh, giữ giá cũ để giữ khách');
SELECT pg_temp.qc_expire('S2', pg_temp.qc_at(22, '00:05'));

-- 9703 Cà Phê Sáng, 30 cartons at 650 đ against a cost of 690 đ: BELOW_COST, approved with the reason the database asks
-- for; Sales cancelled it afterwards.
SELECT pg_temp.qc_draft('S4', 9703, 'LY-GIAY-DEMO-12OZ-CPS', 'demo.sales', pg_temp.qc_at(18, '09:00'),
                     pg_temp.qc_at(4, '17:00'), 30, ARRAY[[20, 650]],
                     'Giá bù cho đợt giao trễ tháng trước; giao một đợt.');
SELECT pg_temp.qc_estimate('S4', 'ON_DEMAND', pg_temp.qc_at(18, '09:10'), 'demo.sales');
SELECT pg_temp.qc_submit('S4', pg_temp.qc_at(18, '09:30'), 'demo.sales', pg_temp.qc_at(18, '17:00'));
SELECT pg_temp.qc_approve('S4', pg_temp.qc_at(18, '14:00'), 'demo.truongkd',
                       'Bù cho đợt giao trễ tháng trước, giám đốc đã đồng ý bán dưới giá vốn một lần');
SELECT pg_temp.qc_cancel('S4', pg_temp.qc_at(16, '10:00'), 'demo.sales', 'Khách gộp vào đơn tháng sau');

-- 9704 Quán cà phê Mộc, 30 cartons at 1,000 đ (cost 780 đ: floor 897, suggested 1,092): DISCRETION, waiting for the
-- customer.
SELECT pg_temp.qc_draft('S3', 9704, 'LY-GIAY-DEMO-12OZ-MOC', 'demo.sales', pg_temp.qc_at(6, '09:00'),
                     pg_temp.qc_at(-8, '17:00'), 30, ARRAY[[20, 1000]],
                     'Giá đã gồm in lụa theo mẫu đã duyệt; giao một đợt.');
SELECT pg_temp.qc_estimate('S3', 'ON_DEMAND', pg_temp.qc_at(6, '09:10'), 'demo.sales');
SELECT pg_temp.qc_send('S3', pg_temp.qc_at(6, '09:30'), 'demo.sales');

-- 9705 Cà Phê Sáng, 40 cartons at 1,050 đ (cost 690 đ: floor 794, suggested 966): AT_OR_ABOVE_SUGGESTED, waiting.
SELECT pg_temp.qc_draft('S5', 9705, 'LY-GIAY-DEMO-12OZ-CPS', 'demo.sales', pg_temp.qc_at(2, '09:00'),
                     pg_temp.qc_at(-12, '17:00'), 40, ARRAY[[20, 1050]],
                     'Giá đã gồm in flexo theo mẫu đã duyệt; giao một đợt.');
SELECT pg_temp.qc_estimate('S5', 'ON_DEMAND', pg_temp.qc_at(2, '09:10'), 'demo.sales');
SELECT pg_temp.qc_send('S5', pg_temp.qc_at(2, '09:30'), 'demo.sales');

-- 9710 Quán trà Lá, 20 cartons at 1,200 đ (cost 800 đ, paper-cup band 15 % / 40 %: floor 920, suggested 1,120):
-- AT_OR_ABOVE_SUGGESTED, its screen plate fee at the frames' cost; accepted and converted into a DRAFT order more than
-- a month before 9711, so the margin report by orders has rows in two months.
SELECT pg_temp.qc_draft('S6', 9710, 'LY-GIAY-DEMO-12OZ-LA', 'demo.sales', pg_temp.qc_at(40, '09:00'),
                     pg_temp.qc_at(26, '17:00'), 20, ARRAY[[20, 1200]],
                     'Giá đã gồm in lụa theo mẫu đã duyệt; giao một đợt.');
SELECT pg_temp.qc_estimate('S6', 'ON_DEMAND', pg_temp.qc_at(40, '09:10'), 'demo.sales');
SELECT pg_temp.qc_send('S6', pg_temp.qc_at(40, '09:30'), 'demo.sales');
SELECT pg_temp.qc_accept('S6', pg_temp.qc_at(39, '16:00'));
SELECT pg_temp.qc_convert('S6', pg_temp.qc_at(38, '10:00'), 'demo.sales', 970001);

-- 9711 Quán trà Lá, 30 cartons at 1,150 đ: AT_OR_ABOVE_SUGGESTED, a plate fee again (screen plates are made for every
-- run); accepted and converted into a DRAFT order two days before the build.
SELECT pg_temp.qc_draft('S7', 9711, 'LY-GIAY-DEMO-12OZ-LA', 'demo.sales', pg_temp.qc_at(3, '09:00'),
                     pg_temp.qc_at(-11, '17:00'), 30, ARRAY[[20, 1150]],
                     'Giá đã gồm in lụa theo mẫu đã duyệt; giao một đợt.');
SELECT pg_temp.qc_estimate('S7', 'ON_DEMAND', pg_temp.qc_at(3, '09:10'), 'demo.sales');
SELECT pg_temp.qc_send('S7', pg_temp.qc_at(3, '09:30'), 'demo.sales');
SELECT pg_temp.qc_accept('S7', pg_temp.qc_at(3, '15:00'));
SELECT pg_temp.qc_convert('S7', pg_temp.qc_at(2, '10:00'), 'demo.sales', 970003);

-- ---------------------------------------------------------------------------------------------
-- 5. Drafts
-- ---------------------------------------------------------------------------------------------

-- 9706 Nước Ép Xanh, 30 cartons at 830 đ (cost 766 đ from 1 carton, SKU band 12 % / 35 %: floor 858): below the floor,
-- sent for review two hours before the build by demo.sales3; demo.truongkd approves or rejects it.
SELECT pg_temp.qc_draft('P1', 9706, 'LY-GIAY-DEMO-12OZ-NEX', 'demo.sales3', now() - INTERVAL '3 hours',
                     now() + INTERVAL '14 days', 30, ARRAY[[20, 830]],
                     'Giá thử cho mẫu ly mùa hè; giao một đợt.');
SELECT pg_temp.qc_estimate('P1', 'ON_DEMAND', now() - INTERVAL '2 hours 30 minutes', 'demo.sales3');
SELECT pg_temp.qc_submit('P1', now() - INTERVAL '2 hours', 'demo.sales3', now() + INTERVAL '6 hours');

-- 9707 Cà Phê Sáng, 50 cartons at 1,050 đ: inside the band, estimated, ready to send; the SKU's cost ends in 5 days.
SELECT pg_temp.qc_draft('D1', 9707, 'LY-GIAY-DEMO-12OZ-CPS', 'demo.sales', now() - INTERVAL '1 day',
                     now() + INTERVAL '14 days', 50, ARRAY[[20, 1050]],
                     'Giá đã gồm in flexo theo mẫu đã duyệt; giao một đợt.');
SELECT pg_temp.qc_estimate('D1', 'ON_DEMAND', now() - INTERVAL '23 hours', 'demo.sales');

-- 9708 Quán cà phê Mộc, drawn up again from QT-...-9501 (its 80 cartons from 20 at 1,200 đ: above the suggested
-- 1,092 đ), the address and warehouse set and the shipping estimated: ready to send.
SELECT pg_temp.qc_draft('D3', 9708, 'LY-GIAY-DEMO-12OZ-MOC', 'demo.sales', now() - INTERVAL '5 hours',
                     now() + INTERVAL '14 days', 80, ARRAY[[20, 1200]],
                     'Giá đã gồm in 2 màu; giao theo đợt trong hợp đồng.',
                     (SELECT quote_number FROM ordering.quote WHERE id = md5('demo:wf05:quote:WF5-A')::uuid));
SELECT pg_temp.qc_estimate('D3', 'ON_DEMAND', now() - INTERVAL '4 hours', 'demo.sales');

-- 9709 Bánh Mì Việt, 50 cartons not priced: the SKU has had no cost since its sheet ended 14 days ago. Sales asked
-- the Accountant two days ago; the request is overdue (cost_request_due_hours = 8). Entering a cost fulfils it, the
-- line takes its suggested price, and the draft can be sent.
SELECT pg_temp.qc_draft('D2', 9709, 'LY-GIAY-DEMO-12OZ-BMV', 'demo.sales', now() - INTERVAL '2 days 1 hour',
                     now() + INTERVAL '14 days', 50, NULL,
                     'Đơn tháng sau cho 3 chi nhánh mới; giao một đợt.');

INSERT INTO ordering.cost_request (id, customer_sku_id, sku, customer_id, status, opened_at, due_at, version,
                                   created_at, created_by)
SELECT pg_temp.qc_did('cost-request:BMV'), k.id, k.sku, k.customer_id, 'OPEN', now() - INTERVAL '2 days',
       now() - INTERVAL '2 days' + INTERVAL '8 hours', 0, now() - INTERVAL '2 days', pg_temp.qc_usr('demo.sales')::text
  FROM product.customer_skus k WHERE k.sku = 'LY-GIAY-DEMO-12OZ-BMV';

INSERT INTO ordering.cost_request_source (id, cost_request_id, kind, quote_id, cartons, requested_by, requested_at,
                                          version, created_at, created_by)
VALUES (pg_temp.qc_did('cost-request-source:BMV'), pg_temp.qc_did('cost-request:BMV'), 'SALES_ASK', pg_temp.qc_did('quote:D2'),
        ARRAY[50], pg_temp.qc_usr('demo.sales'), now() - INTERVAL '2 days', 0, now() - INTERVAL '2 days',
        pg_temp.qc_usr('demo.sales')::text);

-- ---------------------------------------------------------------------------------------------
-- The helpers go with this migration: Flyway may run the next one on the same connection.
-- ---------------------------------------------------------------------------------------------
DROP FUNCTION pg_temp.qc_convert(TEXT, TIMESTAMPTZ, TEXT, INTEGER);
DROP FUNCTION pg_temp.qc_cancel(TEXT, TIMESTAMPTZ, TEXT, TEXT);
DROP FUNCTION pg_temp.qc_expire(TEXT, TIMESTAMPTZ);
DROP FUNCTION pg_temp.qc_accept(TEXT, TIMESTAMPTZ);
DROP FUNCTION pg_temp.qc_approve(TEXT, TIMESTAMPTZ, TEXT, TEXT);
DROP FUNCTION pg_temp.qc_send(TEXT, TIMESTAMPTZ, TEXT);
DROP FUNCTION pg_temp.qc_mark_sent(TEXT, TIMESTAMPTZ, TEXT);
DROP FUNCTION pg_temp.qc_submit(TEXT, TIMESTAMPTZ, TEXT, TIMESTAMPTZ);
DROP FUNCTION pg_temp.qc_review_lines(TEXT, TEXT, TIMESTAMPTZ);
DROP FUNCTION pg_temp.qc_take_bands(TEXT, TIMESTAMPTZ);
DROP FUNCTION pg_temp.qc_estimate(TEXT, TEXT, TIMESTAMPTZ, TEXT);
DROP FUNCTION pg_temp.qc_draft(TEXT, INTEGER, TEXT, TEXT, TIMESTAMPTZ, TIMESTAMPTZ, INTEGER, INTEGER[], TEXT, TEXT);
DROP FUNCTION pg_temp.qc_band_a_fee(NUMERIC);
DROP FUNCTION pg_temp.qc_carton_m3(inventory.uom_conversions);
DROP FUNCTION pg_temp.qc_vat(TEXT, DATE);
DROP FUNCTION pg_temp.qc_usr(TEXT);
DROP FUNCTION pg_temp.qc_vn_day(TIMESTAMPTZ);
DROP FUNCTION pg_temp.qc_day(INTEGER);
DROP FUNCTION pg_temp.qc_at(INTEGER, TEXT);
DROP FUNCTION pg_temp.qc_today();
DROP FUNCTION pg_temp.qc_did(TEXT);
