-- =============================================================================
-- Demo (ADR-0021, B2.1 / B2.1b; THIET-KE-DU-LIEU h, phần 1-2): giá vốn cho mọi SKU riêng của khách trong dữ liệu
-- demo, để báo giá demo và báo giá trong test vẫn gửi được khi việc gửi bắt đầu đòi giá vốn (B2.3).
--
-- - Chính sách công ty (tầng a) giữ như V20270420000100 đã gieo: 10 % / 30 %, bước giá 1 đ.
-- - Một cặp riêng cho loại sản phẩm in "ly giấy trắng" CUP_PAPER_WHITE (tầng b): 15 % / 40 %, do Trưởng kinh doanh
--   demo đặt, có dòng lịch sử.
-- - Mỗi SKU riêng (product.customer_skus) một bảng giá vốn ACTIVE, id md5('cost-sheet:' || sku), hiệu lực
--   01/11/2026 - 31/12/2027, do Kế toán demo nhập, một mốc từ 1 thùng: giá vốn một cái = floor(P / 1,5), với P là
--   đơn giá thấp nhất của SKU trên các bậc giá báo giá demo và bảng giá riêng của khách; không có thì giá chuẩn thấp
--   nhất của quy cách nguồn; không có nữa thì P = 1.500 đ (giá vốn 1.000 đ). Nhờ vậy giá đã báo nằm trên giá đề xuất.
-- =============================================================================

INSERT INTO ordering.margin_policy_product_type (id, print_product_type_id, min_markup_percent, target_markup_percent,
                                                 version, created_at, created_by)
SELECT md5('margin-policy-product-type:CUP_PAPER_WHITE')::uuid, t.id, 15.00, 40.00, 0,
       TIMESTAMPTZ '2026-11-01 08:00+07', 'demo.truongkd'
  FROM product.print_product_types t
 WHERE t.code = 'CUP_PAPER_WHITE';

INSERT INTO ordering.margin_policy_change (id, layer, print_product_type_id, field, min_after, target_after, note,
                                           changed_by, changed_at, created_at)
SELECT md5('margin-policy-change:CUP_PAPER_WHITE')::uuid, 'PRODUCT_TYPE', t.id, 'MARKUP', 15.00, 40.00,
       'Ly giấy trắng in nhiều màu, biên cao hơn mặc định', u.id,
       TIMESTAMPTZ '2026-11-01 08:00+07', TIMESTAMPTZ '2026-11-01 08:00+07'
  FROM product.print_product_types t
  JOIN identity.app_user u ON u.username = 'demo.truongkd'
 WHERE t.code = 'CUP_PAPER_WHITE';

CREATE TEMPORARY TABLE demo_cost_sheet ON COMMIT DROP AS
SELECT md5('cost-sheet:' || c.sku)::uuid AS id, c.id AS customer_sku_id, c.sku, c.customer_id,
       floor(coalesce(
           (SELECT min(p.unit_price)
              FROM (SELECT t.unit_price
                      FROM ordering.quote_line l
                      JOIN ordering.quote_price_tier t ON t.quote_line_id = l.id
                     WHERE l.sku = c.sku
                    UNION ALL
                    SELECT ct.unit_price
                      FROM catalog.customer_price cp
                      JOIN catalog.customer_price_tier ct ON ct.customer_price_id = cp.id
                     WHERE cp.sku = c.sku) p),
           (SELECT min(st.unit_price)
              FROM catalog.standard_price sp
              JOIN catalog.standard_price_tier st ON st.standard_price_id = sp.id
              JOIN product.variants v ON v.sku = sp.sku
             WHERE v.id = c.variant_id),
           1500) / 1.5) AS unit_cost
  FROM product.customer_skus c
 WHERE c.status = 'ACTIVE';

INSERT INTO ordering.sku_cost_sheet (id, customer_sku_id, sku, customer_id, status, valid_from, valid_until, origin,
                                     entered_by, entered_at, note, version, created_at, created_by)
SELECT d.id, d.customer_sku_id, d.sku, d.customer_id, 'ACTIVE', DATE '2026-11-01', DATE '2027-12-31', 'ENTERED',
       u.id, TIMESTAMPTZ '2026-11-01 08:00+07', 'Giá vốn demo', 0, TIMESTAMPTZ '2026-11-01 08:00+07', 'demo.ketoan'
  FROM demo_cost_sheet d
  JOIN identity.app_user u ON u.username = 'demo.ketoan';

INSERT INTO ordering.sku_cost_break (cost_sheet_id, min_cartons, unit_cost)
SELECT d.id, 1, greatest(d.unit_cost, 1)
  FROM demo_cost_sheet d;

INSERT INTO ordering.sku_cost_sheet_change (id, cost_sheet_id, sku, action, changed_by, changed_at, note, created_at)
SELECT md5('cost-sheet-change:' || d.sku)::uuid, d.id, d.sku, 'ENTERED', u.id, TIMESTAMPTZ '2026-11-01 08:00+07',
       'Giá vốn demo', TIMESTAMPTZ '2026-11-01 08:00+07'
  FROM demo_cost_sheet d
  JOIN identity.app_user u ON u.username = 'demo.ketoan';
