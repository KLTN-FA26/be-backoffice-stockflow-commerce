-- =============================================================================
-- Demo: yêu cầu báo giá (pricing request) ở mọi bước của luồng báo giá mới (18/12/2026)
-- =============================================================================
-- Sau khi nạp lại dữ liệu demo, mỗi vai có việc trong hàng đợi của mình mà không phải chuẩn bị gì:
--
--   Xưởng in (ordering.producer): hai xưởng demo có địa chỉ (tuyến sản xuất bắt buộc xưởng có địa chỉ).
--   Mỗi yêu cầu sinh từ một yêu cầu báo giá của khách trong dự án thiết kế (đã duyệt), Sale xác nhận rồi đóng nó:
--     YCG ... Quán cà phê Mộc     CHỜ ĐIỀU PHỐI: 50 thùng, 2 đợt; điều phối demo.dieuphoi khoá tuyến
--     YCG ... Cà Phê Sáng          CHỜ GIÁ VỐN: tuyến Kho HCM, xưởng Đồng Nai; hạn nhập giá vốn chiều nay
--     YCG ... Khách hàng demo      CHỜ GIÁ VỐN: 2 dòng, 2 đợt, XANH in ở Đồng Nai, DO in ở Long Xuyên; XANH 6 thùng
--                                  dưới MOQ (10 thùng) nên Sale ghi chú vì sao (below_moq_note)
--     YCG ... Bánh Mì Việt         TRẢ VỀ: Kế toán trả lại từ bước giá vốn, thiếu kích thước thùng
--     YCG ... Nước Ép Xanh         ĐÃ CÓ GIÁ VỐN: 60 thùng, 2 đợt, giá vốn 720 đ, Sale (demo.sales3) lập báo giá được
--     YCG ... Bánh Mì Việt         ĐÃ BÁO GIÁ, báo giá NHÁP dưới giá sàn đang chờ Trưởng KD duyệt
--     YCG ... Cà Phê Sáng          ĐÃ BÁO GIÁ, báo giá ĐÃ GỬI, khách (demo.kh.caphesang) chấp nhận được
--     YCG ... Nước Ép Xanh         đi trọn luồng: báo giá chấp nhận -> đơn -> hợp đồng ký -> đơn ĐÃ XÁC NHẬN, kho giao
--                                  là kho của tuyến; điều phối xin đổi xưởng (route change REQUESTED, chờ Kế toán)
--   Không có báo giá nào của luồng mới mang phí vận chuyển (QUYET-DINH 18/12): đơn giá đã gồm giao hàng.
--
-- Không làm: đơn nháp SO-...-970001 .. 970003 giữ phí vận chuyển của báo giá cũ đã chuyển thành chúng (dòng đơn
-- khớp với báo giá nguồn; mã chỉ bỏ phụ phí khi báo giá có yêu cầu báo giá); không có ca giao thất bại hay đổi địa
-- chỉ sau ký nào trong demo để gắn phí chờ Kế toán nhập.
--
-- Nạp với mọi trigger bật, từng bước theo thứ tự ứng dụng ghi. Hạn (điều phối, giá vốn, duyệt giá) tính từ lúc nạp,
-- để không việc nào quá hạn ngay ngày đầu.
-- =============================================================================

-- ---------------------------------------------------------------------------------------------
-- 0. Helpers (session-local, dropped at the end)
-- ---------------------------------------------------------------------------------------------
CREATE FUNCTION pg_temp.pr_did(key TEXT) RETURNS UUID LANGUAGE sql IMMUTABLE AS
$$ SELECT md5('demo:pricing:' || key)::uuid $$;

CREATE FUNCTION pg_temp.pr_today() RETURNS DATE LANGUAGE sql STABLE AS
$$ SELECT (now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date $$;

CREATE FUNCTION pg_temp.pr_at(days_ago INTEGER, hhmi TEXT) RETURNS TIMESTAMPTZ LANGUAGE sql STABLE AS
$$ SELECT ((pg_temp.pr_today() - days_ago) + hhmi::time) AT TIME ZONE 'Asia/Ho_Chi_Minh' $$;

CREATE FUNCTION pg_temp.pr_day(days_ago INTEGER) RETURNS DATE LANGUAGE sql STABLE AS
$$ SELECT pg_temp.pr_today() - days_ago $$;

CREATE FUNCTION pg_temp.pr_vn_day(moment TIMESTAMPTZ) RETURNS DATE LANGUAGE sql IMMUTABLE AS
$$ SELECT (moment AT TIME ZONE 'Asia/Ho_Chi_Minh')::date $$;

CREATE FUNCTION pg_temp.pr_usr(username TEXT) RETURNS UUID LANGUAGE sql STABLE AS
$$ SELECT id FROM identity.app_user WHERE username = $1 $$;

CREATE FUNCTION pg_temp.pr_vat(tax_class TEXT, on_day DATE) RETURNS NUMERIC LANGUAGE sql STABLE AS
$$ SELECT coalesce((SELECT p.rate FROM ordering.tax_rate_period p
                     WHERE p.tax_class = $1 AND p.valid_from <= $2 AND (p.valid_to IS NULL OR p.valid_to >= $2)
                     ORDER BY p.valid_from DESC LIMIT 1),
                   (SELECT r.rate FROM ordering.tax_rate r WHERE r.tax_class = $1)) $$;

-- PricingDeliveryAddress.norm: null -> '', stripped, whitespace collapsed, lower case.
CREATE FUNCTION pg_temp.pr_norm(value TEXT) RETURNS TEXT LANGUAGE sql IMMUTABLE AS
$$ SELECT coalesce(lower(regexp_replace(btrim(value), '\s+', ' ', 'g')), '') $$;

-- ---------------------------------------------------------------------------------------------
-- 1. Producers: an address each (a route takes only a producer with one)
-- ---------------------------------------------------------------------------------------------
UPDATE ordering.producer p
   SET address = x.address, version = p.version + 1, last_modified_at = pg_temp.pr_at(20, '09:00'),
       last_modified_by = pg_temp.pr_usr('demo.dieuphoi')::text
  FROM (VALUES ('INDN', 'Lô C5, Khu công nghiệp Amata, Phường Long Bình, Đồng Nai'),
               ('INLX', 'Số 12 Trần Hưng Đạo, Phường Mỹ Long, An Giang')) AS x(code, address)
 WHERE p.code = x.code AND p.status = 'ACTIVE' AND p.address IS NULL;

-- ---------------------------------------------------------------------------------------------
-- 2. What each service writes, step by step
-- ---------------------------------------------------------------------------------------------

-- The customer asks for a quote in the project of their approved design(s) (DesignProjectQuoteRequestService), and
-- Sales confirm a pricing request from it (PricingRequestService.confirm): the request AWAITING_ROUTE with the
-- customer's default shipping address frozen, its lines (the customer's SKUs, cartons per batch), the customer's
-- request closed by the Sales who confirmed it. skus[i] goes with batches[i] (cartons per delivery batch).
CREATE FUNCTION pg_temp.pr_request(key TEXT, skus TEXT[], batches INTEGER[][], dates DATE[], asked TIMESTAMPTZ,
                                   confirmed TIMESTAMPTZ, sales_name TEXT, route_due TIMESTAMPTZ,
                                   note TEXT DEFAULT NULL, below_moq TEXT DEFAULT NULL) RETURNS UUID
LANGUAGE plpgsql AS
$$
DECLARE
    r UUID := pg_temp.pr_did('request:' || key);
    dq UUID := pg_temp.pr_did('design-request:' || key);
    first_sku product.customer_skus%ROWTYPE;
    buyer customer.customer%ROWTYPE;
    addr customer.address%ROWTYPE;
    project UUID;
    sales UUID := pg_temp.pr_usr(sales_name);
    n INTEGER := array_length(batches, 2);
    i INTEGER;
    sku_row product.customer_skus%ROWTYPE;
    draft UUID;
    unit inventory.uom_conversions%ROWTYPE;
    cartons INTEGER;
BEGIN
    SELECT * INTO STRICT first_sku FROM product.customer_skus WHERE sku = skus[1];
    SELECT * INTO STRICT buyer FROM customer.customer WHERE id = first_sku.customer_id;
    SELECT * INTO STRICT addr FROM customer.address
     WHERE customer_id = buyer.id AND type = 'SHIPPING' AND is_default;
    SELECT d.project_id INTO STRICT project FROM design.design_snapshot s JOIN design.design_draft d ON d.id = s.draft_id
     WHERE s.id = first_sku.design_snapshot_id;

    INSERT INTO design.design_project_quote_request (id, project_id, requested_by, desired_delivery_date, version,
                                                      created_at, created_by, status, delivery_address_id, address_key,
                                                      desired_delivery_dates, desired_batch_count)
    VALUES (dq, project, buyer.user_id, dates[1], 0, asked, buyer.user_id::text, 'OPEN', addr.id, addr.id, dates, n);
    FOR i IN 1 .. array_length(skus, 1) LOOP
        SELECT * INTO STRICT sku_row FROM product.customer_skus WHERE sku = skus[i];
        SELECT s.draft_id INTO STRICT draft FROM design.design_snapshot s WHERE s.id = sku_row.design_snapshot_id;
        SELECT sum(b) INTO cartons FROM unnest(batches[i:i][1:n]) b;
        INSERT INTO design.design_project_quote_request_line (request_id, draft_id, cartons)
        VALUES (dq, draft, cartons);
    END LOOP;

    INSERT INTO ordering.pricing_request (id, request_number, revision_no, root_id, customer_id, project_id, source,
                                          source_quote_request_id, status, batch_count, requested_delivery_date,
                                          delivery_dates, delivery_address_id, delivery_recipient_name, delivery_phone,
                                          delivery_line1, delivery_line2, delivery_ward_code, delivery_ward_name,
                                          delivery_province_code, delivery_province_name, delivery_country_code,
                                          delivery_postal_code, sales_note, confirmed_by, confirmed_at, route_due_at,
                                          below_moq_note, version, created_at, created_by)
    VALUES (r, 'YCG-' || to_char(pg_temp.pr_vn_day(confirmed), 'YYYYMMDD') || '-'
                   || lpad(nextval('ordering.pricing_request_number_seq')::text, 4, '0'),
            1, r, buyer.id, project, 'QUOTE_REQUEST', dq, 'AWAITING_ROUTE', n, dates[1], dates, addr.id,
            addr.recipient_name, addr.phone, addr.line1, addr.line2, addr.ward_code, addr.ward, addr.province_code,
            addr.province, addr.country, addr.postal_code, note, sales, confirmed, route_due, below_moq, 0, confirmed,
            sales::text);
    FOR i IN 1 .. array_length(skus, 1) LOOP
        SELECT * INTO STRICT sku_row FROM product.customer_skus WHERE sku = skus[i];
        SELECT * INTO STRICT unit FROM inventory.uom_conversions WHERE variant_id = sku_row.variant_id AND active;
        SELECT s.draft_id INTO STRICT draft FROM design.design_snapshot s WHERE s.id = sku_row.design_snapshot_id;
        SELECT sum(b) INTO cartons FROM unnest(batches[i:i][1:n]) b;
        INSERT INTO ordering.pricing_request_line (id, pricing_request_id, line_no, customer_sku_id, sku,
                                                   design_snapshot_id, design_id, uom_conversion_id, units_per_carton,
                                                   cartons, batch_cartons)
        VALUES (pg_temp.pr_did('request-line:' || key || ':' || i), r, i, sku_row.id, sku_row.sku,
                sku_row.design_snapshot_id, draft, unit.id, unit.factor, cartons,
                ARRAY(SELECT b FROM unnest(batches[i:i][1:n]) b));
    END LOOP;

    UPDATE design.design_project_quote_request
       SET status = 'CLOSED', closed_at = confirmed, closed_by = sales, version = version + 1,
           last_modified_at = confirmed, last_modified_by = sales::text
     WHERE id = dq;
    RETURN r;
END
$$;

-- PricingFingerprint.of over a route: batches, address, warehouse, then every line by SKU with its producer.
CREATE FUNCTION pg_temp.pr_fingerprint(r UUID, warehouse UUID, route UUID) RETURNS TEXT LANGUAGE sql STABLE AS
$$
    SELECT encode(sha256(convert_to(
               'v1' || E'\n'
               || 'batches=' || p.batch_count || E'\n'
               || 'address=' || pg_temp.pr_norm(p.delivery_line1) || '|' || pg_temp.pr_norm(p.delivery_line2) || '|'
               || pg_temp.pr_norm(p.delivery_ward_code) || '|' || pg_temp.pr_norm(p.delivery_province_code) || '|'
               || pg_temp.pr_norm(p.delivery_country_code) || E'\n'
               || 'warehouse=' || warehouse || E'\n'
               || (SELECT string_agg('line=' || l.sku || '|' || l.cartons || '|' || array_to_string(l.batch_cartons, ',')
                                     || '|' || rl.producer_id || E'\n', '' ORDER BY l.sku COLLATE "C")
                     FROM ordering.pricing_request_line l
                     JOIN ordering.pricing_request_route_line rl
                       ON rl.pricing_request_line_id = l.id AND rl.route_id = route
                    WHERE l.pricing_request_id = r), 'UTF8')), 'hex')
      FROM ordering.pricing_request p WHERE p.id = r
$$;

-- The coordinator locks the route (PricingRouteService.lock): the warehouse goods land in, one producer per line
-- (producers[i] for line i, by code), the request AWAITING_COST with its fingerprint and the Accountant's deadline.
CREATE FUNCTION pg_temp.pr_route(key TEXT, warehouse UUID, producers TEXT[], at TIMESTAMPTZ, by_name TEXT,
                                 cost_due TIMESTAMPTZ, note TEXT DEFAULT NULL) RETURNS VOID LANGUAGE plpgsql AS
$$
DECLARE
    r UUID := pg_temp.pr_did('request:' || key);
    route UUID := pg_temp.pr_did('route:' || key || ':1');
    who UUID := pg_temp.pr_usr(by_name);
BEGIN
    INSERT INTO ordering.pricing_request_route (id, pricing_request_id, route_no, warehouse_id, production_note, cause,
                                                locked_by, locked_at)
    VALUES (route, r, 1, warehouse, note, 'INITIAL', who, at);
    INSERT INTO ordering.pricing_request_route_line (route_id, pricing_request_line_id, producer_id)
    SELECT route, l.id, p.id
      FROM ordering.pricing_request_line l
      JOIN ordering.producer p ON p.code = producers[l.line_no]
     WHERE l.pricing_request_id = r;
    UPDATE ordering.pricing_request
       SET status = 'AWAITING_COST', current_route_id = route, fingerprint = pg_temp.pr_fingerprint(r, warehouse, route),
           cost_due_at = cost_due, version = version + 1, last_modified_at = at, last_modified_by = who::text
     WHERE id = r;
END
$$;

-- The Accountant enters one cost per line on the route (CostSheet.enterForRequest): the request COSTED, then a sheet
-- of that request and route per SKU with its single break at 1 carton, valid for the policy's days, and its history.
CREATE FUNCTION pg_temp.pr_cost(key TEXT, unit_costs INTEGER[], at TIMESTAMPTZ, by_name TEXT, note TEXT)
RETURNS VOID LANGUAGE plpgsql AS
$$
DECLARE
    r ordering.pricing_request%ROWTYPE;
    who UUID := pg_temp.pr_usr(by_name);
    days INTEGER;
BEGIN
    SELECT * INTO STRICT r FROM ordering.pricing_request WHERE id = pg_temp.pr_did('request:' || key);
    SELECT cost_validity_days INTO STRICT days FROM ordering.pricing_policy;
    UPDATE ordering.pricing_request
       SET status = 'COSTED', costed_at = at, costed_by = who, version = version + 1, last_modified_at = at,
           last_modified_by = who::text
     WHERE id = r.id;
    INSERT INTO ordering.sku_cost_sheet (id, customer_sku_id, sku, customer_id, status, valid_from, valid_until, origin,
                                         entered_by, entered_at, note, version, created_at, created_by,
                                         pricing_request_id, pricing_request_route_id)
    SELECT pg_temp.pr_did('sheet:' || key || ':' || l.line_no), l.customer_sku_id, l.sku, r.customer_id, 'ACTIVE',
           pg_temp.pr_vn_day(at), pg_temp.pr_vn_day(at) + days, 'ENTERED', who, at, note, 0, at, who::text, r.id,
           r.current_route_id
      FROM ordering.pricing_request_line l WHERE l.pricing_request_id = r.id;
    INSERT INTO ordering.sku_cost_break (cost_sheet_id, min_cartons, unit_cost)
    SELECT pg_temp.pr_did('sheet:' || key || ':' || l.line_no), 1, unit_costs[l.line_no]
      FROM ordering.pricing_request_line l WHERE l.pricing_request_id = r.id;
    INSERT INTO ordering.sku_cost_sheet_change (id, cost_sheet_id, sku, action, changed_by, changed_at, note, created_at)
    SELECT pg_temp.pr_did('sheet-change:' || key || ':' || l.line_no), pg_temp.pr_did('sheet:' || key || ':' || l.line_no),
           l.sku, 'ENTERED', who, at, note, at
      FROM ordering.pricing_request_line l WHERE l.pricing_request_id = r.id;
END
$$;

-- Sales draw the quote from the COSTED request (QuoteFromPricingRequestService.draw, QuoteService.drawUp) and price
-- it: its lines, cartons, batches, address and project as the request froze them, one price per line at its cartons
-- (prices[i] per piece for line i), banded on the request's own sheet as PriceBand does (SKU, product type or
-- company band); no origin warehouse, no shipping surcharge, no shipping fee. The request QUOTED.
CREATE FUNCTION pg_temp.pr_draw(key TEXT, seq INTEGER, prices INTEGER[], at TIMESTAMPTZ, by_name TEXT,
                                valid_until TIMESTAMPTZ, terms TEXT) RETURNS VOID LANGUAGE plpgsql AS
$$
DECLARE
    r ordering.pricing_request%ROWTYPE;
    q UUID := pg_temp.pr_did('quote:' || key);
    who UUID := pg_temp.pr_usr(by_name);
    rate NUMERIC := pg_temp.pr_vat('STANDARD', pg_temp.pr_vn_day(at));
BEGIN
    SELECT * INTO STRICT r FROM ordering.pricing_request WHERE id = pg_temp.pr_did('request:' || key);
    INSERT INTO ordering.quote (id, quote_number, request_id, customer_id, status, revision, valid_until, terms, version,
                                created_at, created_by, last_modified_at, last_modified_by, requested_delivery_date,
                                price_review, sales_owner_id, planned_delivery_batches, delivery_province_code,
                                delivery_province_name, delivery_address_id, delivery_recipient_name, delivery_phone,
                                delivery_line1, delivery_line2, delivery_ward_code, delivery_ward_name,
                                delivery_country_code, delivery_postal_code, project_id, pricing_request_id)
    SELECT q, 'QT-' || to_char(pg_temp.pr_vn_day(at), 'YYYYMMDD') || '-' || seq, pg_temp.pr_did('quote-request:' || key),
           r.customer_id, 'DRAFT', 1, valid_until, terms, 0, at, who::text, at, who::text, r.requested_delivery_date,
           'NONE', c.sales_owner_id, r.batch_count, r.delivery_province_code, r.delivery_province_name,
           r.delivery_address_id, r.delivery_recipient_name, r.delivery_phone, r.delivery_line1, r.delivery_line2,
           r.delivery_ward_code, r.delivery_ward_name, r.delivery_country_code, r.delivery_postal_code, r.project_id,
           r.id
      FROM customer.customer c WHERE c.id = r.customer_id;
    INSERT INTO ordering.quote_line (id, quote_id, line_no, sku, uom_conversion_id, cartons, units_per_carton, tax_class,
                                     tax_rate, batch_cartons, pricing_request_line_id)
    SELECT pg_temp.pr_did('quote-line:' || key || ':' || l.line_no), q, l.line_no, l.sku, l.uom_conversion_id,
           l.cartons, l.units_per_carton, 'STANDARD', rate, l.batch_cartons, l.id
      FROM ordering.pricing_request_line l WHERE l.pricing_request_id = r.id;
    WITH banded AS (
        SELECT l.id AS line_id, l.cartons, prices[l.line_no] AS price, s.id AS sheet_id, b.min_cartons, b.unit_cost,
               pt.id AS type_id,
               CASE WHEN ob.override_id IS NOT NULL THEN 'SKU_BREAK' WHEN o.id IS NOT NULL THEN 'SKU'
                    WHEN mp.id IS NOT NULL THEN 'PRODUCT_TYPE' ELSE 'DEFAULT' END AS layer,
               coalesce(ob.min_markup_percent, o.min_markup_percent, mp.min_markup_percent, pp.min_markup_percent)
                   AS min_pct,
               coalesce(ob.target_markup_percent, o.target_markup_percent, mp.target_markup_percent,
                        pp.target_markup_percent) AS target_pct,
               pp.suggested_price_step AS step
          FROM ordering.quote_line l
          JOIN ordering.sku_cost_sheet s ON s.pricing_request_id = r.id AND s.sku = l.sku AND s.status = 'ACTIVE'
          JOIN ordering.sku_cost_break b ON b.cost_sheet_id = s.id AND b.min_cartons = 1
          JOIN product.customer_skus k ON k.sku = l.sku
          LEFT JOIN product.customization_templates ct ON ct.variant_id = k.variant_id AND ct.is_active
          LEFT JOIN product.print_product_type_materials ptm ON ptm.material = ct.model_params_json ->> 'material'
          LEFT JOIN product.print_product_types pt ON pt.id = ptm.print_product_type_id
          LEFT JOIN ordering.margin_policy_product_type mp ON mp.print_product_type_id = pt.id
          LEFT JOIN ordering.sku_margin_override o ON o.cost_sheet_id = s.id
          LEFT JOIN ordering.sku_margin_override_break ob ON ob.override_id = o.id AND ob.min_cartons = b.min_cartons
          CROSS JOIN ordering.pricing_policy pp
         WHERE l.quote_id = q
    )
    INSERT INTO ordering.quote_price_tier (quote_line_id, min_quantity, unit_price, cost_sheet_id, cost_break_cartons,
                                           unit_cost, min_markup_percent, target_markup_percent, floor_unit_price,
                                           suggested_unit_price, suggested_price_step, band_layer,
                                           print_product_type_id, price_zone, band_snapshot_at)
    SELECT x.line_id, x.cartons, x.price, x.sheet_id, x.min_cartons, x.unit_cost, x.min_pct, x.target_pct,
           ceil(x.unit_cost * (100 + x.min_pct) / 100),
           ceil(x.unit_cost * (100 + x.target_pct) / 100 / x.step) * x.step, x.step, x.layer, x.type_id,
           ordering.price_zone_of(x.price, x.unit_cost, ceil(x.unit_cost * (100 + x.min_pct) / 100),
                                  ceil(x.unit_cost * (100 + x.target_pct) / 100 / x.step) * x.step),
           at
      FROM banded x;
    INSERT INTO ordering.quote_status_history (id, quote_id, revision, from_status, to_status, changed_at, changed_by)
    VALUES (pg_temp.pr_did('quote-history:draft:' || key), q, 1, NULL, 'DRAFT', at, who);
    UPDATE ordering.pricing_request
       SET status = 'QUOTED', quoted_at = at, version = version + 1, last_modified_at = at, last_modified_by = who::text
     WHERE id = r.id;
END
$$;

-- The figures a price review holds at one stage (QuoteService.measuredLines): every banded break.
CREATE FUNCTION pg_temp.pr_review_lines(key TEXT, stage TEXT, at TIMESTAMPTZ) RETURNS VOID LANGUAGE sql AS
$$
    INSERT INTO ordering.quote_price_review_line (id, review_id, kind, line_no, sku, min_cartons, price, unit_cost,
                                                  floor_price, suggested_price, min_markup_percent,
                                                  target_markup_percent, band_layer, cost_sheet_id, price_zone,
                                                  created_at, stage)
    SELECT pg_temp.pr_did('review-line:' || stage || ':' || key || ':' || l.line_no || ':' || t.min_quantity),
           pg_temp.pr_did('review:' || key), 'GOODS', l.line_no, l.sku, t.min_quantity, t.unit_price, t.unit_cost,
           t.floor_unit_price, t.suggested_unit_price, t.min_markup_percent, t.target_markup_percent, t.band_layer,
           t.cost_sheet_id, t.price_zone, at, stage
      FROM ordering.quote_line l JOIN ordering.quote_price_tier t ON t.quote_line_id = l.id
     WHERE l.quote_id = pg_temp.pr_did('quote:' || key)
$$;

-- Sent for the Sales Manager's review (QuoteService.send, BR-Q11): priced below the floor, the draft waits.
CREATE FUNCTION pg_temp.pr_submit(key TEXT, at TIMESTAMPTZ, by_name TEXT, due TIMESTAMPTZ) RETURNS VOID
LANGUAGE plpgsql AS
$$
BEGIN
    UPDATE ordering.quote SET price_review = 'PENDING', version = version + 1, last_modified_at = at,
                              last_modified_by = pg_temp.pr_usr(by_name)::text
     WHERE id = pg_temp.pr_did('quote:' || key);
    INSERT INTO ordering.quote_price_review (id, quote_id, revision, outcome, submitted_at, submitted_by, due_at,
                                             below_cost, note_to_sales, version, created_at, created_by)
    SELECT pg_temp.pr_did('review:' || key), q.id, q.revision, 'PENDING', at, pg_temp.pr_usr(by_name), due,
           EXISTS (SELECT 1 FROM ordering.quote_line l JOIN ordering.quote_price_tier t ON t.quote_line_id = l.id
                    WHERE l.quote_id = q.id AND t.price_zone = 'BELOW_COST'), FALSE, 0, at,
           pg_temp.pr_usr(by_name)::text
      FROM ordering.quote q WHERE q.id = pg_temp.pr_did('quote:' || key);
    PERFORM pg_temp.pr_review_lines(key, 'SUBMITTED', at);
END
$$;

-- Sent to the customer (every price inside its band), through ordering.quote_send_ready, with the offer as sent.
CREATE FUNCTION pg_temp.pr_send(key TEXT, at TIMESTAMPTZ, by_name TEXT) RETURNS VOID LANGUAGE plpgsql AS
$$
DECLARE
    q UUID := pg_temp.pr_did('quote:' || key);
BEGIN
    UPDATE ordering.quote SET status = 'SENT', sent_at = at, sent_by = pg_temp.pr_usr(by_name), version = version + 1,
                              last_modified_at = at, last_modified_by = pg_temp.pr_usr(by_name)::text
     WHERE id = q;
    INSERT INTO ordering.quote_status_history (id, quote_id, revision, from_status, to_status, offer, changed_at,
                                               changed_by)
    SELECT pg_temp.pr_did('quote-history:sent:' || key), q, x.revision, 'DRAFT', 'SENT',
           jsonb_build_object(
               'revision', x.revision, 'validUntil', to_char(x.valid_until AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"'),
               'terms', x.terms, 'requestedDeliveryDate', x.requested_delivery_date,
               'plannedDeliveryBatches', x.planned_delivery_batches, 'deliveryProvinceCode', x.delivery_province_code,
               'deliveryProvinceName', x.delivery_province_name,
               'deliveryAddress', jsonb_build_object('recipientName', x.delivery_recipient_name,
                   'phone', x.delivery_phone, 'line1', x.delivery_line1, 'line2', x.delivery_line2,
                   'wardCode', x.delivery_ward_code, 'wardName', x.delivery_ward_name,
                   'provinceCode', x.delivery_province_code, 'provinceName', x.delivery_province_name,
                   'countryCode', x.delivery_country_code, 'postalCode', x.delivery_postal_code, 'latitude', NULL,
                   'longitude', NULL, 'geoSource', NULL),
               'lines', (SELECT jsonb_agg(jsonb_build_object('lineNo', l.line_no, 'sku', l.sku,
                             'uomConversionId', l.uom_conversion_id, 'cartons', l.cartons,
                             'unitsPerCarton', l.units_per_carton, 'taxClass', l.tax_class, 'taxRate', l.tax_rate,
                             'batchCartons', to_jsonb(l.batch_cartons),
                             'tiers', (SELECT jsonb_agg(jsonb_build_object('minQuantity', t.min_quantity,
                                                                           'unitPrice', t.unit_price)
                                                        ORDER BY t.min_quantity)
                                         FROM ordering.quote_price_tier t WHERE t.quote_line_id = l.id))
                                         ORDER BY l.line_no)
                           FROM ordering.quote_line l WHERE l.quote_id = q),
               'fees', '[]'::jsonb),
           at, pg_temp.pr_usr(by_name)
      FROM ordering.quote x WHERE x.id = q;
END
$$;

-- The customer accepts it on the portal (QuoteService.accept): what each line takes, at its one price.
CREATE FUNCTION pg_temp.pr_accept(key TEXT, at TIMESTAMPTZ) RETURNS VOID LANGUAGE plpgsql AS
$$
DECLARE
    q UUID := pg_temp.pr_did('quote:' || key);
    customer_user UUID;
BEGIN
    SELECT c.user_id INTO STRICT customer_user FROM ordering.quote x JOIN customer.customer c ON c.id = x.customer_id
     WHERE x.id = q;
    UPDATE ordering.quote_line l
       SET accepted_cartons = l.cartons,
           accepted_unit_price = (SELECT t.unit_price FROM ordering.quote_price_tier t WHERE t.quote_line_id = l.id)
     WHERE l.quote_id = q;
    UPDATE ordering.quote SET status = 'ACCEPTED', responded_at = at, responded_by = customer_user,
                              version = version + 1, last_modified_at = at, last_modified_by = customer_user::text
     WHERE id = q;
    INSERT INTO ordering.quote_status_history (id, quote_id, revision, from_status, to_status, changed_at, changed_by)
    VALUES (pg_temp.pr_did('quote-history:accepted:' || key), q, 1, 'SENT', 'ACCEPTED', at, customer_user);
END
$$;

-- Sales convert it (QuoteService.convert -> OrderServiceImpl.placeQuotedOrder): a DRAFT order of the request, its
-- lines the request's lines at the accepted price, no shipping surcharge (D8: the price includes delivery) and no fee
-- line; the quote CONVERTED.
CREATE FUNCTION pg_temp.pr_convert(key TEXT, at TIMESTAMPTZ, by_name TEXT, seq INTEGER) RETURNS VOID
LANGUAGE plpgsql AS
$$
DECLARE
    q ordering.quote%ROWTYPE;
    o UUID := pg_temp.pr_did('order:' || key);
    who UUID := pg_temp.pr_usr(by_name);
    buyer customer.customer%ROWTYPE;
    bill customer.address%ROWTYPE;
    number TEXT;
BEGIN
    SELECT * INTO STRICT q FROM ordering.quote WHERE id = pg_temp.pr_did('quote:' || key) AND status = 'ACCEPTED';
    SELECT * INTO STRICT buyer FROM customer.customer WHERE id = q.customer_id;
    SELECT * INTO STRICT bill FROM customer.address WHERE customer_id = q.customer_id AND type = 'BILLING' AND is_default;
    number := 'SO-' || to_char(pg_temp.pr_vn_day(at), 'YYYYMMDD') || '-' || seq;
    INSERT INTO ordering.customer_order (id, order_number, customer_id, request_id, status, total_amount, tax_amount,
                                         currency, placed_at, contact_name, contact_email, contact_phone,
                                         shipping_recipient_name, shipping_phone, shipping_line1, shipping_line2,
                                         shipping_ward_code, shipping_ward_name, shipping_province_code,
                                         shipping_province_name, shipping_country_code, shipping_postal_code,
                                         billing_recipient_name, billing_phone, billing_line1, billing_line2,
                                         billing_ward_code, billing_ward_name, billing_province_code,
                                         billing_province_name, billing_country_code, version, created_at, created_by,
                                         pricing_request_id)
    VALUES (o, number, q.customer_id, pg_temp.pr_did('order-request:' || key), 'DRAFT', 0, 0, 'VND', at,
            buyer.full_name, buyer.email, buyer.phone, q.delivery_recipient_name, q.delivery_phone, q.delivery_line1,
            q.delivery_line2, q.delivery_ward_code, q.delivery_ward_name, q.delivery_province_code,
            q.delivery_province_name, q.delivery_country_code, q.delivery_postal_code, bill.recipient_name, bill.phone,
            bill.line1, bill.line2, bill.ward_code, bill.ward, bill.province_code, bill.province, bill.country, 0, at,
            who::text, q.pricing_request_id);
    INSERT INTO ordering.order_line (id, order_id, sku, quantity, unit_price, currency, requested_delivery_date,
                                     uom_conversion_id, cartons, units_per_carton, tax_rate, tax_amount, batch_cartons,
                                     shipping_surcharge_per_carton, pricing_request_line_id)
    SELECT pg_temp.pr_did('order-line:' || key || ':' || l.line_no), o, l.sku, l.accepted_cartons * l.units_per_carton,
           l.accepted_unit_price, 'VND', q.requested_delivery_date, l.uom_conversion_id, l.accepted_cartons,
           l.units_per_carton, l.tax_rate,
           round(l.accepted_cartons * l.units_per_carton * l.accepted_unit_price * l.tax_rate / 100, 0),
           l.batch_cartons, 0, l.pricing_request_line_id
      FROM ordering.quote_line l WHERE l.quote_id = q.id;
    UPDATE ordering.customer_order x
       SET tax_amount = t.tax, total_amount = t.net + t.tax
      FROM (SELECT sum(l.quantity * l.unit_price) AS net, sum(l.tax_amount) AS tax
              FROM ordering.order_line l WHERE l.order_id = o) t
     WHERE x.id = o;
    INSERT INTO ordering.order_status_history (id, order_id, from_status, to_status, reason, actor_id, occurred_at,
                                               created_at, created_by)
    VALUES (pg_temp.pr_did('order-history:draft:' || key), o, NULL, 'DRAFT', 'Chuyển từ báo giá ' || q.quote_number,
            who, at, at, who::text);
    UPDATE ordering.quote SET status = 'CONVERTED', converted_order_id = o, converted_at = at, version = version + 1,
                              last_modified_at = at, last_modified_by = who::text
     WHERE id = q.id;
    INSERT INTO ordering.quote_status_history (id, quote_id, revision, from_status, to_status, reason, changed_at,
                                               changed_by)
    VALUES (pg_temp.pr_did('quote-history:converted:' || key), q.id, q.revision, 'ACCEPTED', 'CONVERTED', number, at,
            who);
END
$$;

-- ---------------------------------------------------------------------------------------------
-- 3. The full chain: Nước Ép Xanh, 80 cartons in 2 batches, from the request to a CONFIRMED order
-- ---------------------------------------------------------------------------------------------
SELECT pg_temp.pr_request('chain', ARRAY['LY-GIAY-DEMO-12OZ-NEX'], ARRAY[[40, 40]],
                          ARRAY[pg_temp.pr_day(-14), pg_temp.pr_day(-28)], pg_temp.pr_at(13, '15:00'),
                          pg_temp.pr_at(12, '09:30'), 'demo.sales3', pg_temp.pr_at(12, '17:30'),
                          'Khách lấy đều hai đợt, cách nhau hai tuần.');
SELECT pg_temp.pr_route('chain', 'd99123fd-2997-4751-6bb9-e10a2e6d9949', ARRAY['INDN'], pg_temp.pr_at(12, '14:00'),
                        'demo.dieuphoi', pg_temp.pr_at(11, '14:00'), 'Xưởng Đồng Nai đang giữ khuôn của mẫu này.');
SELECT pg_temp.pr_cost('chain', ARRAY[720], pg_temp.pr_at(11, '10:00'), 'demo.ketoan',
                       'Giá xưởng Đồng Nai cho 80 thùng, giao về Kho HCM');
SELECT pg_temp.pr_draw('chain', 9801, ARRAY[1000], pg_temp.pr_at(11, '14:00'), 'demo.sales3',
                       pg_temp.pr_at(-3, '17:00'), 'Giá đã gồm in theo mẫu đã duyệt và giao hàng; giao hai đợt.');
SELECT pg_temp.pr_send('chain', pg_temp.pr_at(11, '15:00'), 'demo.sales3');
SELECT pg_temp.pr_accept('chain', pg_temp.pr_at(10, '09:30'));
SELECT pg_temp.pr_convert('chain', pg_temp.pr_at(10, '11:00'), 'demo.sales3', 980001);

-- The contract Sales draw up (SalesContracts): the two batches of the request, a payment before each delivery (nothing
-- due at signing, no credit asked), the terms of a contract of today; sent, then signed by both sides.
INSERT INTO ordering.sales_contract (id, contract_number, order_id, status, seller_name, seller_tax_code,
                                     seller_address, seller_representative, seller_representative_title, buyer_name,
                                     buyer_tax_code, buyer_address, buyer_representative, buyer_representative_title,
                                     free_sample_rounds, return_window_days, sales_owner_id, quantity_tolerance_percent,
                                     failed_delivery_reply_days, shortfall_choice_days, failed_delivery_fee_clause,
                                     drawn_up_by, version, created_at, created_by)
SELECT pg_temp.pr_did('contract:chain'), 'HD-' || substr(o.order_number, 4) || '-1', o.id, 'DRAFT', s.seller_name,
       s.seller_tax_code, s.seller_address, s.seller_representative, s.seller_representative_title, b.buyer_name,
       b.buyer_tax_code, b.buyer_address, b.buyer_representative, b.buyer_representative_title, 2, 7,
       pg_temp.pr_usr('demo.sales3'), 2, 3, 7, TRUE, pg_temp.pr_usr('demo.sales3'), 0, pg_temp.pr_at(9, '10:00'),
       pg_temp.pr_usr('demo.sales3')::text
  FROM ordering.customer_order o
  -- The seller as every demo contract prints it; the buyer as Nước Ép Xanh's last contract does.
  CROSS JOIN LATERAL (SELECT * FROM ordering.sales_contract x ORDER BY x.created_at DESC LIMIT 1) s
  CROSS JOIN LATERAL (SELECT x.* FROM ordering.sales_contract x JOIN ordering.customer_order y ON y.id = x.order_id
                       WHERE y.customer_id = o.customer_id AND x.id <> pg_temp.pr_did('contract:chain')
                       ORDER BY x.created_at DESC LIMIT 1) b
 WHERE o.id = pg_temp.pr_did('order:chain');

INSERT INTO ordering.delivery_batch (id, contract_id, seq, window_start, window_end)
SELECT pg_temp.pr_did('batch:chain:' || i), pg_temp.pr_did('contract:chain'), i, r.delivery_dates[i],
       r.delivery_dates[i] + 2
  FROM ordering.pricing_request r, generate_series(1, 2) i
 WHERE r.id = pg_temp.pr_did('request:chain');

INSERT INTO ordering.delivery_batch_line (id, delivery_batch_id, order_line_id, cartons)
SELECT pg_temp.pr_did('batch-line:chain:' || i || ':' || l.id), pg_temp.pr_did('batch:chain:' || i), l.id,
       l.batch_cartons[i]
  FROM ordering.order_line l, generate_series(1, 2) i
 WHERE l.order_id = pg_temp.pr_did('order:chain');

INSERT INTO ordering.contract_payment_installment (id, contract_id, seq, name, milestone, percent, amount, due_days,
                                                   delivery_batch_id)
SELECT pg_temp.pr_did('contract-installment:chain:' || i), pg_temp.pr_did('contract:chain'), i,
       'Thanh toán trước khi giao đợt ' || i, 'BEFORE_DELIVERY', 50.00,
       CASE WHEN i = 1 THEN round(o.total_amount / 2, 0) ELSE o.total_amount - round(o.total_amount / 2, 0) END, NULL,
       pg_temp.pr_did('batch:chain:' || i)
  FROM ordering.customer_order o, generate_series(1, 2) i
 WHERE o.id = pg_temp.pr_did('order:chain');

UPDATE ordering.sales_contract
   SET status = 'SENT', sent_at = pg_temp.pr_at(9, '15:00'), sent_by = pg_temp.pr_usr('demo.sales3'),
       sent_document_key = 'documents/demo/' || contract_number || '.pdf', version = version + 1,
       last_modified_at = pg_temp.pr_at(9, '15:00'), last_modified_by = pg_temp.pr_usr('demo.sales3')::text
 WHERE id = pg_temp.pr_did('contract:chain');

INSERT INTO ordering.sales_contract_revision (contract_id, revision, sent_document_key, sent_at, sent_by, created_at,
                                              created_by)
SELECT c.id, 1, c.sent_document_key, c.sent_at, c.sent_by, c.sent_at, c.sent_by::text
  FROM ordering.sales_contract c WHERE c.id = pg_temp.pr_did('contract:chain');

UPDATE ordering.customer_order
   SET status = 'PENDING_CONTRACT', version = version + 1, last_modified_at = pg_temp.pr_at(9, '15:00'),
       last_modified_by = pg_temp.pr_usr('demo.sales3')::text
 WHERE id = pg_temp.pr_did('order:chain');

INSERT INTO ordering.order_status_history (id, order_id, from_status, to_status, reason, actor_id, occurred_at,
                                           created_at, created_by)
VALUES (pg_temp.pr_did('order-history:contract-sent:chain'), pg_temp.pr_did('order:chain'), 'DRAFT',
        'PENDING_CONTRACT', 'CONTRACT_SENT', pg_temp.pr_usr('demo.sales3'), pg_temp.pr_at(9, '15:00'),
        pg_temp.pr_at(9, '15:00'), pg_temp.pr_usr('demo.sales3')::text);

-- Signed: nothing is due at signing, so the order is CONFIRMED at once (Order.contractSigned), and the shipping
-- warehouse is the route's, chosen as the coordinator who locked it (ShippingWarehouseService.chooseFirst). Nothing of
-- this SKU is in stock: nothing is held, the batches wait for production.
UPDATE ordering.sales_contract
   SET status = 'SIGNED', signed_on = pg_temp.pr_day(7), signed_at = pg_temp.pr_at(7, '10:00'),
       signed_by = pg_temp.pr_usr('demo.sales3'), signed_file_key = 'documents/demo/' || contract_number || '-ky.pdf',
       signed_file_name = contract_number || '-da-ky.pdf', version = version + 1,
       last_modified_at = pg_temp.pr_at(7, '10:00'), last_modified_by = pg_temp.pr_usr('demo.sales3')::text
 WHERE id = pg_temp.pr_did('contract:chain');

INSERT INTO payment.installment (id, contract_id, contract_installment_id, order_id, customer_id, contract_number,
                                 order_number, seq, name, milestone, delivery_batch_id, delivery_batch_seq, amount,
                                 paid_amount, currency, due_days, status, version, created_at, created_by)
SELECT pg_temp.pr_did('installment:chain:' || i.seq), c.id, i.id, o.id, o.customer_id, c.contract_number,
       o.order_number, i.seq, i.name, i.milestone, i.delivery_batch_id, b.seq, i.amount, 0, 'VND', i.due_days,
       'NOT_DUE', 0, c.signed_at, c.signed_by::text
  FROM ordering.contract_payment_installment i
  JOIN ordering.sales_contract c ON c.id = i.contract_id
  JOIN ordering.customer_order o ON o.id = c.order_id
  JOIN ordering.delivery_batch b ON b.id = i.delivery_batch_id
 WHERE c.id = pg_temp.pr_did('contract:chain');

UPDATE ordering.customer_order o
   SET status = 'CONFIRMED', contract_signed_at = pg_temp.pr_at(7, '10:00'),
       shipping_warehouse_id = rt.warehouse_id, shipping_warehouse_chosen_at = pg_temp.pr_at(7, '10:00'),
       shipping_warehouse_chosen_by = rt.locked_by, version = o.version + 1,
       last_modified_at = pg_temp.pr_at(7, '10:00'), last_modified_by = pg_temp.pr_usr('demo.sales3')::text
  FROM ordering.pricing_request r
  JOIN ordering.pricing_request_route rt ON rt.id = r.current_route_id
 WHERE o.id = pg_temp.pr_did('order:chain') AND r.id = o.pricing_request_id;

INSERT INTO ordering.order_status_history (id, order_id, from_status, to_status, reason, actor_id, occurred_at,
                                           created_at, created_by)
VALUES (pg_temp.pr_did('order-history:confirmed:chain'), pg_temp.pr_did('order:chain'), 'PENDING_CONTRACT',
        'CONFIRMED', 'CONTRACT_SIGNED', pg_temp.pr_usr('demo.sales3'), pg_temp.pr_at(7, '10:00'),
        pg_temp.pr_at(7, '10:00'), pg_temp.pr_usr('demo.sales3')::text);

-- "Xin đổi phương án": the coordinator asks to print it at Long Xuyên instead (Đồng Nai's press is booked); it waits
-- for the Accountant's new cost (RouteChangeService.request).
INSERT INTO ordering.route_change_request (id, pricing_request_id, status, from_route_id, warehouse_id, reason,
                                           requested_by, requested_at, version, created_at, created_by)
SELECT pg_temp.pr_did('route-change:chain'), r.id, 'REQUESTED', r.current_route_id, NULL,
       'Xưởng Đồng Nai kín lịch máy in hai tuần tới; chuyển sang xưởng Long Xuyên để kịp đợt 1.',
       pg_temp.pr_usr('demo.dieuphoi'), pg_temp.pr_at(1, '16:00'), 0, pg_temp.pr_at(1, '16:00'),
       pg_temp.pr_usr('demo.dieuphoi')::text
  FROM ordering.pricing_request r WHERE r.id = pg_temp.pr_did('request:chain');

INSERT INTO ordering.route_change_request_line (route_change_request_id, pricing_request_line_id, producer_id)
SELECT pg_temp.pr_did('route-change:chain'), l.id, p.id
  FROM ordering.pricing_request_line l, ordering.producer p
 WHERE l.pricing_request_id = pg_temp.pr_did('request:chain') AND p.code = 'INLX';

-- ---------------------------------------------------------------------------------------------
-- 4. A quote SENT to Cà Phê Sáng, which the customer may accept
-- ---------------------------------------------------------------------------------------------
SELECT pg_temp.pr_request('sent', ARRAY['LY-GIAY-DEMO-12OZ-CPS'], ARRAY[[50]], ARRAY[pg_temp.pr_day(-18)],
                          pg_temp.pr_at(6, '10:00'), pg_temp.pr_at(5, '09:00'), 'demo.sales',
                          pg_temp.pr_at(5, '17:00'));
SELECT pg_temp.pr_route('sent', 'd99123fd-2997-4751-6bb9-e10a2e6d9949', ARRAY['INDN'], pg_temp.pr_at(5, '11:00'),
                        'demo.dieuphoi', pg_temp.pr_at(4, '11:00'));
SELECT pg_temp.pr_cost('sent', ARRAY[690], pg_temp.pr_at(4, '09:30'), 'demo.ketoan', 'Giá xưởng Đồng Nai tháng này');
SELECT pg_temp.pr_draw('sent', 9802, ARRAY[950], pg_temp.pr_at(4, '14:00'), 'demo.sales',
                       pg_temp.pr_at(-10, '17:00'), 'Giá đã gồm in theo mẫu đã duyệt và giao hàng; giao một đợt.');
SELECT pg_temp.pr_send('sent', pg_temp.pr_at(4, '16:00'), 'demo.sales');

-- ---------------------------------------------------------------------------------------------
-- 5. A DRAFT quote for Bánh Mì Việt priced below its floor, waiting for the Sales Manager
-- ---------------------------------------------------------------------------------------------
SELECT pg_temp.pr_request('draft', ARRAY['LY-GIAY-DEMO-12OZ-BMV'], ARRAY[[40]], ARRAY[pg_temp.pr_day(-20)],
                          pg_temp.pr_at(4, '08:30'), pg_temp.pr_at(3, '09:00'), 'demo.sales',
                          pg_temp.pr_at(3, '17:00'));
SELECT pg_temp.pr_route('draft', 'd99123fd-2997-4751-6bb9-e10a2e6d9949', ARRAY['INDN'], pg_temp.pr_at(3, '10:30'),
                        'demo.dieuphoi', pg_temp.pr_at(2, '10:30'));
SELECT pg_temp.pr_cost('draft', ARRAY[700], pg_temp.pr_at(2, '09:00'), 'demo.ketoan', 'Giá xưởng Đồng Nai');
SELECT pg_temp.pr_draw('draft', 9803, ARRAY[780], pg_temp.pr_at(2, '14:00'), 'demo.sales',
                       pg_temp.pr_at(-12, '17:00'), 'Giá ưu đãi khách mở chi nhánh mới; giao một đợt.');
SELECT pg_temp.pr_submit('draft', pg_temp.pr_at(1, '16:30'), 'demo.sales', now() + interval '8 hours');

-- ---------------------------------------------------------------------------------------------
-- 6. Returned from costing (Bánh Mì Việt, a new cup)
-- ---------------------------------------------------------------------------------------------
SELECT pg_temp.pr_request('returned', ARRAY['LY-GIAY-DEMO-12OZ-BMV'], ARRAY[[30]], ARRAY[pg_temp.pr_day(-25)],
                          pg_temp.pr_at(3, '15:00'), pg_temp.pr_at(2, '10:00'), 'demo.sales',
                          pg_temp.pr_at(2, '17:30'), 'Khách hỏi thêm cho cửa hàng mới.');
SELECT pg_temp.pr_route('returned', 'd99123fd-2997-4751-6bb9-e10a2e6d9949', ARRAY['INDN'], pg_temp.pr_at(2, '15:00'),
                        'demo.dieuphoi', pg_temp.pr_at(1, '15:00'));
UPDATE ordering.pricing_request
   SET status = 'RETURNED', returned_at = pg_temp.pr_at(1, '10:00'), returned_by = pg_temp.pr_usr('demo.ketoan'),
       returned_from = 'COSTING',
       return_reason = 'Thiếu kích thước thùng của đơn này, xưởng cần để báo giá; Sale bổ sung giúp.',
       version = version + 1, last_modified_at = pg_temp.pr_at(1, '10:00'),
       last_modified_by = pg_temp.pr_usr('demo.ketoan')::text
 WHERE id = pg_temp.pr_did('request:returned');

-- ---------------------------------------------------------------------------------------------
-- 7. COSTED, ready for Sales to quote (Nước Ép Xanh, demo.sales3)
-- ---------------------------------------------------------------------------------------------
SELECT pg_temp.pr_request('costed', ARRAY['LY-GIAY-DEMO-12OZ-NEX'], ARRAY[[30, 30]],
                          ARRAY[pg_temp.pr_day(-21), pg_temp.pr_day(-35)], pg_temp.pr_at(2, '16:00'),
                          pg_temp.pr_at(1, '08:30'), 'demo.sales3', pg_temp.pr_at(1, '16:30'));
SELECT pg_temp.pr_route('costed', 'd99123fd-2997-4751-6bb9-e10a2e6d9949', ARRAY['INDN'], pg_temp.pr_at(1, '09:30'),
                        'demo.dieuphoi', pg_temp.pr_at(1, '17:30'));
SELECT pg_temp.pr_cost('costed', ARRAY[720], pg_temp.pr_at(1, '14:00'), 'demo.ketoan',
                       'Giá xưởng Đồng Nai, giữ như đơn trước');

-- ---------------------------------------------------------------------------------------------
-- 8. Waiting for the Accountant's costs: Khách hàng demo (2 lines, 2 producers, one line below MOQ), Cà Phê Sáng
--    (due this afternoon)
-- ---------------------------------------------------------------------------------------------
SELECT pg_temp.pr_request('cost-moq', ARRAY['LY-GIAY-DEMO-12OZ-XANH', 'LY-GIAY-DEMO-12OZ-DO'],
                          ARRAY[[3, 3], [10, 10]], ARRAY[pg_temp.pr_day(-20), pg_temp.pr_day(-34)],
                          pg_temp.pr_at(2, '09:00'), pg_temp.pr_at(1, '09:30'), 'demo.sales',
                          pg_temp.pr_at(1, '17:30'), 'Hai mẫu giao cùng chuyến mỗi đợt.',
                          'Khách thử mẫu xanh ở hai cửa hàng trước, chỉ lấy 6 thùng; đã báo khách giá cao hơn đơn đủ MOQ.');
SELECT pg_temp.pr_route('cost-moq', 'd99123fd-2997-4751-6bb9-e10a2e6d9949', ARRAY['INDN', 'INLX'],
                        pg_temp.pr_at(1, '14:30'), 'demo.dieuphoi', now() + interval '1 day',
                        'Mẫu đỏ in lụa ở Long Xuyên, mẫu xanh ở Đồng Nai.');

SELECT pg_temp.pr_request('cost-cps', ARRAY['LY-GIAY-DEMO-12OZ-CPS'], ARRAY[[40]], ARRAY[pg_temp.pr_day(-24)],
                          pg_temp.pr_at(2, '11:00'), pg_temp.pr_at(1, '10:00'), 'demo.sales',
                          pg_temp.pr_at(1, '18:00'));
SELECT pg_temp.pr_route('cost-cps', 'd99123fd-2997-4751-6bb9-e10a2e6d9949', ARRAY['INDN'], pg_temp.pr_at(1, '15:30'),
                        'demo.dieuphoi', now() + interval '4 hours');

-- ---------------------------------------------------------------------------------------------
-- 9. Waiting for the coordinator (Quán cà phê Mộc, 2 batches)
-- ---------------------------------------------------------------------------------------------
SELECT pg_temp.pr_request('route', ARRAY['LY-GIAY-DEMO-12OZ-MOC'], ARRAY[[25, 25]],
                          ARRAY[pg_temp.pr_day(-21), pg_temp.pr_day(-35)], pg_temp.pr_at(1, '08:00'),
                          pg_temp.pr_at(1, '16:30'), 'demo.sales', now() + interval '6 hours',
                          'Khách muốn nhận trước Tết, chia hai đợt.');

DROP FUNCTION pg_temp.pr_request(TEXT, TEXT[], INTEGER[], DATE[], TIMESTAMPTZ, TIMESTAMPTZ, TEXT, TIMESTAMPTZ, TEXT,
                                 TEXT);
DROP FUNCTION pg_temp.pr_route(TEXT, UUID, TEXT[], TIMESTAMPTZ, TEXT, TIMESTAMPTZ, TEXT);
DROP FUNCTION pg_temp.pr_cost(TEXT, INTEGER[], TIMESTAMPTZ, TEXT, TEXT);
DROP FUNCTION pg_temp.pr_draw(TEXT, INTEGER, INTEGER[], TIMESTAMPTZ, TEXT, TIMESTAMPTZ, TEXT);
DROP FUNCTION pg_temp.pr_submit(TEXT, TIMESTAMPTZ, TEXT, TIMESTAMPTZ);
DROP FUNCTION pg_temp.pr_review_lines(TEXT, TEXT, TIMESTAMPTZ);
DROP FUNCTION pg_temp.pr_send(TEXT, TIMESTAMPTZ, TEXT);
DROP FUNCTION pg_temp.pr_accept(TEXT, TIMESTAMPTZ);
DROP FUNCTION pg_temp.pr_convert(TEXT, TIMESTAMPTZ, TEXT, INTEGER);
DROP FUNCTION pg_temp.pr_fingerprint(UUID, UUID, UUID);
DROP FUNCTION pg_temp.pr_norm(TEXT);
DROP FUNCTION pg_temp.pr_vat(TEXT, DATE);
DROP FUNCTION pg_temp.pr_usr(TEXT);
DROP FUNCTION pg_temp.pr_vn_day(TIMESTAMPTZ);
DROP FUNCTION pg_temp.pr_day(INTEGER);
DROP FUNCTION pg_temp.pr_at(INTEGER, TEXT);
DROP FUNCTION pg_temp.pr_today();
DROP FUNCTION pg_temp.pr_did(TEXT);
