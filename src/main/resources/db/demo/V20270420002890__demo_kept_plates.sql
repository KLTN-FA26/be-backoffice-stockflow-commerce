-- =============================================================================
-- Demo: kept plates for the cups produced before (QUYET-DINH-16-12 C4 B-1 (a); SOAT-LUONG-B B-1 and its table of
-- rows). Runs after V20270420002800-2820 (fee state, the makings of a plate fee, the borne-for columns) and before
-- V20270420002900, whose quotes must see these plates: a reorder of a cup printed with kept plates carries no plate
-- fee.
--
-- Until now every demo design was SCREEN (V20270411000200), a method whose plates are made for every run, so the
-- backfill (V20270420000800) gave every demo SKU a PER_RUN set and every demo reorder asked a plate fee, against the
-- WF02 story "produced before, a reorder has no plate fee" (V20261203000100). The demo changes, not the story:
--
-- 1. Trà Sữa Mây (TSM), Bánh Mì Việt (BMV), Cà Phê Sáng (CPS) and Nước Ép Xanh (NEX) - the four cups whose first order
--    was produced months ago and paid a plate fee of 1,500,000 đ - print by FLEXO all round (the paper cup's cell
--    FLEXO x CUP_PAPER_WHITE x FULL_WRAP), a method that keeps its plates 18 idle months. The approved snapshot is
--    frozen (immutable_design_snapshot): the trigger is off for exactly the one UPDATE, as V20270411000200 does.
-- 2. Their backfilled PER_RUN set is retired REPLACED, and each gets the kept set the approval would have written
--    (NEW_DESIGN, born NOT_MADE and owed), carried by the order its first quote became (FEE_RECORDED at the
--    conversion: that order paid the fee) and made by that order's first production order at its producer on the
--    day it went into production (MADE). Every move with its history row, as PlateSetService writes them; no
--    trigger is turned off for a plate set.
-- 3. Cà Phê Sáng moved to Nhà in Đồng Nai for its second order (O07 of the demo history): the company paid for the
--    plates made there
--    (REMAKE_PRODUCER of the kept set, company-borne), so the margin report's "borne by the company" has a row.
-- 4. The cups still printed by screen keep their PER_RUN set and a plate fee on every order: XANH and MOC as they
--    are, DO and LA with the cost the backfill could not find (NULL since V20270420002800) entered by the
--    coordinator, so no demo quote waits for a plate cost.
--
-- What is left as it was: the production order lines already in production keep naming the retired PER_RUN set (a
-- line's set is frozen once its order goes into production, tg_production_order_line_plate_set); the kept set's
-- MADE row names the production order that made it.
--
-- The demo history (V20261128000200) dates its orders back from the day the database is built, and their numbers
-- carry that day (QT-<day>-9101, PRD-<day>-9107): a row of it is found by its id, md5('demo:history:<kind>:<key>'),
-- never by a number, which is another one on every other day.
-- =============================================================================

-- ---------------------------------------------------------------------------------------------
-- 1. The four cups print by FLEXO all round
-- ---------------------------------------------------------------------------------------------

UPDATE design.design_draft d
   SET print_method_code = 'FLEXO', print_layout = 'FULL_WRAP', last_modified_by = 'flyway'
  FROM product.customer_skus c
  JOIN design.design_snapshot s ON s.id = c.design_snapshot_id
 WHERE s.draft_id = d.id
   AND c.sku IN ('LY-GIAY-DEMO-12OZ-TSM', 'LY-GIAY-DEMO-12OZ-BMV', 'LY-GIAY-DEMO-12OZ-CPS', 'LY-GIAY-DEMO-12OZ-NEX');

ALTER TABLE design.design_snapshot DISABLE TRIGGER immutable_design_snapshot;

UPDATE design.design_snapshot s
   SET print_method_code = 'FLEXO', print_layout = 'FULL_WRAP',
       print_rule = product.effective_print_rule(d.template_id, 'FLEXO', 'FULL_WRAP')
  FROM product.customer_skus c, design.design_draft d
 WHERE c.design_snapshot_id = s.id AND d.id = s.draft_id
   AND c.sku IN ('LY-GIAY-DEMO-12OZ-TSM', 'LY-GIAY-DEMO-12OZ-BMV', 'LY-GIAY-DEMO-12OZ-CPS', 'LY-GIAY-DEMO-12OZ-NEX');

ALTER TABLE design.design_snapshot ENABLE TRIGGER immutable_design_snapshot;

-- ---------------------------------------------------------------------------------------------
-- 2. Their kept sets: the PER_RUN set retired, the FLEXO set born, carried by the first order, made by its production
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    coordinator UUID := (SELECT id FROM identity.app_user WHERE username = 'demo.dieuphoi');
    cup RECORD;
    old_set UUID;
    new_set UUID;
BEGIN
    FOR cup IN
        SELECT c.id AS customer_sku_id, c.sku, s.id AS snapshot_id, s.plate_count, s.confirmed_at,
               q.converted_order_id AS order_id, q.converted_at, q.sales_owner_id,
               po.id AS production_order_id, po.producer_id, po.production_started_at
          -- Each cup's first order of the demo history (h_order of V20261128000200: O01, O03, O06, O05).
          FROM (VALUES ('LY-GIAY-DEMO-12OZ-TSM', 'O01'), ('LY-GIAY-DEMO-12OZ-BMV', 'O03'),
                       ('LY-GIAY-DEMO-12OZ-CPS', 'O06'), ('LY-GIAY-DEMO-12OZ-NEX', 'O05')) v (sku, order_key)
          JOIN product.customer_skus c ON c.sku = v.sku
          JOIN design.design_snapshot s ON s.id = c.design_snapshot_id
          JOIN ordering.quote q ON q.id = md5('demo:history:quote:' || v.order_key)::uuid AND q.status = 'CONVERTED'
          JOIN ordering.production_order po ON po.id = md5('demo:history:po:' || v.order_key)::uuid
                                           AND po.sales_order_id = q.converted_order_id
         ORDER BY c.sku
    LOOP
        -- The backfilled set made for every run gives way to the kept one (PlateSetService.retire, REPLACED).
        SELECT p.id INTO STRICT old_set FROM ordering.plate_set p JOIN ordering.plate_set_sku k ON k.plate_set_id = p.id
         WHERE k.sku = cup.sku AND p.plate_reuse = 'PER_RUN' AND p.status <> 'RETIRED';
        INSERT INTO ordering.plate_set_change (id, plate_set_id, action, note, changed_by, changed_at)
        VALUES (md5('demo:plate-change:retired:' || cup.sku)::uuid, old_set, 'RETIRED',
                'Thay bằng bộ bản flexo giữ tại nhà in (in flexo từ đơn đầu)', coordinator, now());
        UPDATE ordering.plate_set
           SET status = 'RETIRED', retired_kind = 'REPLACED', retired_at = now(), version = version + 1,
               last_modified_at = now(), last_modified_by = coordinator::text
         WHERE id = old_set;

        -- The set the approval writes for a FLEXO design: a new design's plates, not made yet, owed.
        new_set := md5('demo:plate-set:flexo:' || cup.sku)::uuid;
        INSERT INTO ordering.plate_set (id, method_code, plate_reuse, plate_count, cost, cause, company_borne,
                                        origin_snapshot_id, status, entered_by, entered_at, created_at, created_by)
        VALUES (new_set, 'FLEXO', 'REUSABLE', cup.plate_count, 1500000, 'NEW_DESIGN', FALSE, cup.snapshot_id,
                'NOT_MADE', coordinator, cup.confirmed_at, cup.confirmed_at, coordinator::text);
        INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku)
        VALUES (new_set, cup.customer_sku_id, cup.sku);
        INSERT INTO ordering.plate_set_change (id, plate_set_id, action, cost_after, changed_by, changed_at)
        VALUES (md5('demo:plate-change:created:' || cup.sku)::uuid, new_set, 'CREATED', 1500000, coordinator,
                cup.confirmed_at);

        -- The order the first quote became carries its fee (QuoteService.recordPlateFees at the conversion).
        INSERT INTO ordering.plate_set_change (id, plate_set_id, action, changed_by, changed_at)
        VALUES (md5('demo:plate-change:fee:' || cup.sku)::uuid, new_set, 'FEE_RECORDED', cup.sales_owner_id,
                cup.converted_at);
        UPDATE ordering.plate_set
           SET fee_order_id = cup.order_id, fee_state = 'CARRIED', version = version + 1,
               last_modified_at = cup.converted_at, last_modified_by = cup.sales_owner_id::text
         WHERE id = new_set;

        -- Made by that order's first production order, at its producer, on the day it went into production.
        INSERT INTO ordering.plate_set_change (id, plate_set_id, action, holder_after, production_order_id, changed_by,
                                               changed_at)
        VALUES (md5('demo:plate-change:made:' || cup.sku)::uuid, new_set, 'MADE', cup.producer_id,
                cup.production_order_id, coordinator, cup.production_started_at);
        UPDATE ordering.plate_set
           SET status = 'IN_USE', holder_producer_id = cup.producer_id,
               made_on = (cup.production_started_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date, version = version + 1,
               last_modified_at = cup.production_started_at, last_modified_by = coordinator::text
         WHERE id = new_set;
    END LOOP;
END
$$;

-- ---------------------------------------------------------------------------------------------
-- 3. Cà Phê Sáng at Nhà in Đồng Nai: new plates there, borne by the company
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    coordinator UUID := (SELECT id FROM identity.app_user WHERE username = 'demo.dieuphoi');
    kept UUID := md5('demo:plate-set:flexo:LY-GIAY-DEMO-12OZ-CPS')::uuid;
    remake UUID := md5('demo:plate-set:producer:LY-GIAY-DEMO-12OZ-CPS')::uuid;
    po ordering.production_order%ROWTYPE;
BEGIN
    -- Cà Phê Sáng's second order (O07 of the demo history), printed at Nhà in Đồng Nai.
    SELECT * INTO STRICT po FROM ordering.production_order WHERE id = md5('demo:history:po:O07')::uuid;
    -- Chosen when the production order was drawn up for the other producer (PlateSetService.remakeAtProducer).
    INSERT INTO ordering.plate_set (id, method_code, plate_reuse, plate_count, cost, cause, company_borne,
                                    based_on_set_id, status, note, entered_by, entered_at, created_at, created_by)
    SELECT remake, k.method_code, 'REUSABLE', k.plate_count, 1500000, 'REMAKE_PRODUCER', TRUE, k.id, 'NOT_MADE',
           'Chuyển đơn sang Nhà in Đồng Nai cho kịp lịch giao: công ty chịu bộ bản mới', coordinator, po.created_at,
           po.created_at, coordinator::text
      FROM ordering.plate_set k WHERE k.id = kept;
    INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku)
    SELECT remake, c.id, c.sku FROM product.customer_skus c WHERE c.sku = 'LY-GIAY-DEMO-12OZ-CPS';
    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, cost_after, note, changed_by, changed_at)
    VALUES (md5('demo:plate-change:created:producer:CPS')::uuid, remake, 'CREATED', 1500000,
            'Chuyển đơn sang Nhà in Đồng Nai cho kịp lịch giao: công ty chịu bộ bản mới', coordinator, po.created_at);
    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, holder_after, production_order_id, changed_by,
                                           changed_at)
    VALUES (md5('demo:plate-change:made:producer:CPS')::uuid, remake, 'MADE', po.producer_id, po.id, coordinator,
            po.production_started_at);
    UPDATE ordering.plate_set
       SET status = 'IN_USE', holder_producer_id = po.producer_id,
           made_on = (po.production_started_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::date, version = version + 1,
           last_modified_at = po.production_started_at, last_modified_by = coordinator::text
     WHERE id = remake;
END
$$;

-- ---------------------------------------------------------------------------------------------
-- 4. The screen-printed cups the backfill found no cost for: the coordinator enters it (PlateSetService.correctCost)
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    coordinator UUID := (SELECT id FROM identity.app_user WHERE username = 'demo.dieuphoi');
    cup RECORD;
BEGIN
    FOR cup IN
        SELECT p.id, v.sku, v.cost
          FROM (VALUES ('LY-GIAY-DEMO-12OZ-DO', 1200000), ('LY-GIAY-DEMO-12OZ-LA', 1500000)) v (sku, cost)
          JOIN ordering.plate_set_sku k ON k.sku = v.sku
          JOIN ordering.plate_set p ON p.id = k.plate_set_id AND p.status <> 'RETIRED' AND p.cost IS NULL
         ORDER BY v.sku
    LOOP
        INSERT INTO ordering.plate_set_change (id, plate_set_id, action, cost_before, cost_after, note, changed_by,
                                               changed_at)
        VALUES (md5('demo:plate-change:cost:' || cup.sku)::uuid, cup.id, 'COST_CORRECTED', NULL, cup.cost,
                'Giá khung lụa 2 màu theo báo giá xưởng', coordinator, now());
        UPDATE ordering.plate_set
           SET cost = cup.cost, version = version + 1, last_modified_at = now(), last_modified_by = coordinator::text
         WHERE id = cup.id;
    END LOOP;
END
$$;

DO $$
DECLARE
    stray TEXT;
BEGIN
    -- Every live set of the demo cups has a cost; each of the four cups prints with one kept set carried by its first
    -- order.
    SELECT k.sku INTO stray FROM ordering.plate_set p JOIN ordering.plate_set_sku k ON k.plate_set_id = p.id
     WHERE p.status <> 'RETIRED' AND p.cost IS NULL AND k.sku LIKE 'LY-GIAY-DEMO-12OZ-%' LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'demo plate set of % has no cost', stray;
    END IF;
    IF (SELECT count(*) FROM ordering.plate_set p JOIN ordering.plate_set_sku k ON k.plate_set_id = p.id
         WHERE p.method_code = 'FLEXO' AND p.cause = 'NEW_DESIGN' AND p.status = 'IN_USE' AND p.fee_state = 'CARRIED'
           AND k.sku IN ('LY-GIAY-DEMO-12OZ-TSM', 'LY-GIAY-DEMO-12OZ-BMV', 'LY-GIAY-DEMO-12OZ-CPS',
                         'LY-GIAY-DEMO-12OZ-NEX')) <> 4 THEN
        RAISE EXCEPTION 'the four demo cups produced before do not each print with a kept set carried by its order';
    END IF;
END
$$;
