-- =============================================================================
-- Adversarial checks + happy paths: receiving against a production order (V20261108002800, team plan 4A-5;
-- kltn-docs 03 §4.1, BR-01..BR-15 and edge cases; 17 §4.3 step 11, §5.3), and the production handover
-- (V20270422000500). Needs the demo seed (demo.editor draws up
-- sends and receives, V20261213000100; the HCM warehouse and its RECEIVING area HCM-RCV01). Rolled back at the end.
-- =============================================================================
\set ON_ERROR_STOP on
-- A production order line names the plate set it prints with (V20270420000800): the SKU's live set - every demo SKU
-- has one - or, for a SKU this script makes up, a set made for every run written for it here, as an approval would.
CREATE FUNCTION pg_temp.qa_plate_set(sku_code TEXT) RETURNS UUID LANGUAGE plpgsql AS $qa_plate_set$
DECLARE
    found UUID;
BEGIN
    SELECT p.plate_set_id INTO found
      FROM ordering.plate_set_sku p JOIN ordering.plate_set s ON s.id = p.plate_set_id
     WHERE p.sku = sku_code AND s.status <> 'RETIRED'
     ORDER BY s.entered_at, s.id LIMIT 1;
    IF found IS NULL THEN
        found := md5('qa:plate-set:' || sku_code)::uuid;
        INSERT INTO ordering.plate_set (id, method_code, plate_reuse, plate_count, cost, cause, company_borne,
                                        origin_snapshot_id, status, entered_by, entered_at)
        SELECT found, 'SCREEN', 'PER_RUN', 2, 400000, 'PER_RUN', FALSE, c.design_snapshot_id, 'IN_USE',
               (SELECT u.id FROM identity.app_user u ORDER BY u.created_at, u.id LIMIT 1), NOW()
          FROM product.customer_skus c WHERE c.sku = sku_code;
        INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku)
        SELECT found, c.id, c.sku FROM product.customer_skus c WHERE c.sku = sku_code;
    END IF;
    RETURN found;
END
$qa_plate_set$;

BEGIN;

-- Every design is in a design project (kltn-docs 12 BR-23.1, V20270203000100): a design row below is written into
-- its customer's QA project, made here once per customer.
CREATE FUNCTION pg_temp.qa_design_project(p_customer UUID) RETURNS UUID LANGUAGE sql AS $f$
    INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, created_at)
    SELECT md5('qa:design-project:' || c.id)::uuid, c.id,
           COALESCE(c.user_id, (SELECT u.id FROM identity.app_user u ORDER BY u.id LIMIT 1)), 'QA project', 'ACTIVE',
           NOW()
      FROM customer.customer c WHERE c.id = p_customer
    ON CONFLICT (id) DO NOTHING;
    SELECT md5('qa:design-project:' || p_customer)::uuid;
$f$;
CREATE FUNCTION pg_temp.expect_fail(label TEXT, stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    BEGIN
        EXECUTE stmt;
        -- Deferred constraints and constraint triggers fire here, still inside the sub-transaction.
        SET CONSTRAINTS ALL IMMEDIATE;
        SET CONSTRAINTS ALL DEFERRED;
    EXCEPTION WHEN OTHERS THEN
        RAISE NOTICE 'ok    %  [%]', label, left(SQLERRM, 110);
        RETURN;
    END;
    RAISE EXCEPTION 'FAIL  %: the database accepted it', label;
END $$;

-- Refused, and for the reason named: the message says {fragment}.
CREATE FUNCTION pg_temp.expect_fail_like(label TEXT, fragment TEXT, stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    BEGIN
        EXECUTE stmt;
        SET CONSTRAINTS ALL IMMEDIATE;
        SET CONSTRAINTS ALL DEFERRED;
    EXCEPTION WHEN OTHERS THEN
        IF position(fragment IN SQLERRM) = 0 THEN
            RAISE EXCEPTION 'FAIL  %: refused, but for another reason: %', label, SQLERRM;
        END IF;
        RAISE NOTICE 'ok    %  [%]', label, left(SQLERRM, 110);
        RETURN;
    END;
    RAISE EXCEPTION 'FAIL  %: the database accepted it', label;
END $$;

CREATE FUNCTION pg_temp.expect_ok(label TEXT, stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    EXECUTE stmt;
    SET CONSTRAINTS ALL IMMEDIATE;
    SET CONSTRAINTS ALL DEFERRED;
    RAISE NOTICE 'ok    %', label;
END $$;

CREATE FUNCTION pg_temp.expect_true(label TEXT, condition BOOLEAN) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF condition IS NOT TRUE THEN
        RAISE EXCEPTION 'FAIL  %', label;
    END IF;
    RAISE NOTICE 'ok    %', label;
END $$;

-- Fixtures: the first customer's own SKU in cartons of 50 (and a box of 25), received complete with its logistics; an
-- order of 20 cartons shipping from HCM whose contract delivers them in one batch, signed; another
-- warehouse.
INSERT INTO product.products (id, code, name, status, kind, tax_class, version, created_at)
VALUES (md5('qa22:product')::uuid, 'QAPRR', 'QA ly nhap', 'DRAFT', 'CUSTOMIZABLE', 'STANDARD', 0, NOW());
INSERT INTO product.variants (id, product_id, sku, name, status, is_default, attribute_signature, position, version,
                              created_at)
VALUES (md5('qa22:blank')::uuid, md5('qa22:product')::uuid, 'QA-PRR-BLANK', 'QA ly', 'DRAFT', TRUE, 'DEFAULT', 0, 0,
        NOW());
INSERT INTO design.design_draft (id, customer_id, product_id, status, created_at, current_artifacts, project_id)
SELECT md5('qa22:draft')::uuid, c.id, md5('qa22:product')::uuid, 'DRAFT', NOW(), '{}'::jsonb, pg_temp.qa_design_project(c.id)
  FROM customer.customer c ORDER BY c.id LIMIT 1;
INSERT INTO design.design_snapshot (id, draft_id, checksum, artifact_url, confirmed_at, created_at, artifact_manifest,
                                    print_method_code, print_layout, colour_count, plate_count, print_rule)
VALUES (md5('qa22:snap')::uuid, md5('qa22:draft')::uuid, repeat('d', 64), 'https://example.com/d.pdf', NOW(), NOW(),
        '[]'::jsonb, 'SCREEN', 'ONE_SIDE', 2, 2,
        product.effective_print_rule(md5('demo:wf02:template:LY-GIAY-DEMO-12OZ')::uuid, 'SCREEN', 'ONE_SIDE'));
INSERT INTO product.customer_skus (id, product_id, sku, name, status, version, created_at, customer_id,
                                  design_snapshot_id, variant_id)
SELECT md5('qa22:own')::uuid, md5('qa22:product')::uuid, 'QA-PRR-OWN', 'QA ly in logo', 'ACTIVE', 0, NOW(),
       c.id, md5('qa22:snap')::uuid, md5('qa22:blank')::uuid
  FROM customer.customer c ORDER BY c.id LIMIT 1;
-- Measured: a carton is received only once its spec has its size and full weight (01 BR-03, V20261215000100).
INSERT INTO inventory.uom_conversions (id, variant_id, unit_of_measure, factor, active,
                                       version, created_at, length_cm, width_cm, height_cm, weight_kg)
SELECT md5('qa22:carton')::uuid, i.variant_id, 'CARTON', 50, TRUE, 0, NOW(), 60, 40, 35, 1.2
  FROM product.customer_skus i WHERE i.sku = 'QA-PRR-OWN';
-- BOX is a retired unit: the item has one active carton (01 BR-03), the CARTON of 50. A line counted in BOX is
-- refused for its count (PR15), not for the unit being retired: that trigger asks for the factor only.
INSERT INTO inventory.uom_conversions (id, variant_id, unit_of_measure, factor, active,
                                       version, created_at, length_cm, width_cm, height_cm, weight_kg)
SELECT md5('qa22:box')::uuid, i.variant_id, 'BOX', 25, FALSE, 0, NOW(), 40, 30, 35, 0.6
  FROM product.customer_skus i WHERE i.sku = 'QA-PRR-OWN';
INSERT INTO ordering.customer_order (id, order_number, customer_id, request_id, status, total_amount, tax_amount,
                                     currency, placed_at, created_at)
SELECT md5('qa22:order')::uuid, 'SO-QA-PRR', c.id, gen_random_uuid(), 'DRAFT', 2200000, 200000, 'VND', NOW(), NOW()
  FROM customer.customer c ORDER BY c.id LIMIT 1;
INSERT INTO ordering.order_line (id, order_id, sku, quantity, unit_price, currency, uom_conversion_id, cartons,
                                 units_per_carton, tax_rate, tax_amount)
VALUES (md5('qa22:line')::uuid, md5('qa22:order')::uuid, 'QA-PRR-OWN', 1000, 2000, 'VND', md5('qa22:carton')::uuid, 20,
        50, 10, 200000);
-- The order made the SKU's inventory item (owner decision Q5, V20270105000100): what its receipt lines name.
INSERT INTO inventory.inventory_items (id, sku, variant_id)
SELECT md5('qa22:item')::uuid, sku, variant_id FROM product.customer_skus WHERE sku = 'QA-PRR-OWN';
-- Another SKU of the customer on the same cup, ordered before: a receipt line of it is not the production order's.
INSERT INTO design.design_draft (id, customer_id, product_id, status, created_at, current_artifacts, project_id)
SELECT md5('qa22:draft2')::uuid, c.id, md5('qa22:product')::uuid, 'DRAFT', NOW(), '{}'::jsonb, pg_temp.qa_design_project(c.id)
  FROM customer.customer c ORDER BY c.id LIMIT 1;
INSERT INTO design.design_snapshot (id, draft_id, checksum, artifact_url, confirmed_at, created_at, artifact_manifest,
                                    print_method_code, print_layout, colour_count, plate_count, print_rule)
VALUES (md5('qa22:snap2')::uuid, md5('qa22:draft2')::uuid, repeat('e', 64), 'https://example.com/e.pdf', NOW(), NOW(),
        '[]'::jsonb, 'SCREEN', 'ONE_SIDE', 2, 2,
        product.effective_print_rule(md5('demo:wf02:template:LY-GIAY-DEMO-12OZ')::uuid, 'SCREEN', 'ONE_SIDE'));
INSERT INTO product.customer_skus (id, product_id, variant_id, customer_id, design_snapshot_id, sku, name)
SELECT md5('qa22:other')::uuid, md5('qa22:product')::uuid, md5('qa22:blank')::uuid, d.customer_id,
       md5('qa22:snap2')::uuid, 'QA-PRR-OTHER', 'QA ly khac'
  FROM design.design_draft d WHERE d.id = md5('qa22:draft2')::uuid;
INSERT INTO inventory.inventory_items (id, sku, variant_id)
SELECT gen_random_uuid(), sku, variant_id FROM product.customer_skus WHERE sku = 'QA-PRR-OTHER';
INSERT INTO ordering.sales_contract (id, contract_number, order_id, status, seller_name, seller_tax_code, seller_address,
                                     seller_representative, seller_representative_title, buyer_name, buyer_address,
                                     buyer_representative, buyer_representative_title, free_sample_rounds)
VALUES (md5('qa22:contract')::uuid, 'HD-QA-PRR-1', md5('qa22:order')::uuid, 'DRAFT', 'Seller', '0101', 'A St', 'Ms A',
        'Director', 'Buyer', '1 Le Loi', 'Tran Van B', 'Director', 2);
INSERT INTO ordering.delivery_batch (id, contract_id, seq, window_start, window_end)
VALUES (md5('qa22:b1')::uuid, md5('qa22:contract')::uuid, 1, CURRENT_DATE + 30, CURRENT_DATE + 32);
INSERT INTO ordering.delivery_batch_line (id, delivery_batch_id, order_line_id, cartons)
VALUES (gen_random_uuid(), md5('qa22:b1')::uuid, md5('qa22:line')::uuid, 20);
INSERT INTO ordering.contract_payment_installment (id, contract_id, seq, name, milestone, percent, amount, due_days,
                                                   delivery_batch_id)
VALUES (md5('qa22:i1')::uuid, md5('qa22:contract')::uuid, 1, 'Before delivery', 'BEFORE_DELIVERY', 100, 2200000,
        NULL, NULL);
SET CONSTRAINTS ALL IMMEDIATE;
SET CONSTRAINTS ALL DEFERRED;
-- Sent and signed straight (the contract's own triggers are another script's), confirmed, shipping from HCM.
SET LOCAL session_replication_role = replica;
UPDATE ordering.sales_contract SET status = 'SIGNED', sent_at = NOW() - INTERVAL '2 days',
       sent_by = md5('demo:user:editor')::uuid, sent_document_key = 'documents/hd-qa-prr-1.pdf', signed_at = NOW(),
       signed_by = md5('demo:user:editor')::uuid, signed_on = CURRENT_DATE, signed_file_key = 'documents/s.pdf',
       signed_file_name = 's.pdf'
 WHERE id = md5('qa22:contract')::uuid;
UPDATE ordering.customer_order o SET status = 'CONFIRMED', contract_signed_at = NOW(), shipping_warehouse_id = w.id,
       shipping_warehouse_chosen_at = NOW(), shipping_warehouse_chosen_by = md5('demo:user:editor')::uuid
  FROM warehouse.warehouse w WHERE w.prefix = 'HCM' AND o.id = md5('qa22:order')::uuid;
SET LOCAL session_replication_role = origin;
INSERT INTO warehouse.warehouse (id, name, status, prefix, address, map_unit, map_width, map_height, version, created_at)
VALUES (md5('qa22:wh')::uuid, 'QA other warehouse', 'ACTIVE', 'QAW', 'Somewhere', 'M', 50, 50, 0, NOW());
SET CONSTRAINTS ALL IMMEDIATE;
SET CONSTRAINTS ALL DEFERRED;

-- A production order of the batch at HCM, drawn up and sent by the coordinator, with a line of {cartons}.
CREATE FUNCTION pg_temp.sent(po_id UUID, po_code TEXT, sample BOOLEAN, cartons INTEGER) RETURNS void
    LANGUAGE sql AS $$
    INSERT INTO ordering.production_order (id, code, sales_order_id, delivery_batch_id, customer_id,
                                           receiving_warehouse_id, workshop_id, need_by_date, status, sample_approval_required,
                                           sample_required_by_default, sample_waiver_reason, drawn_up_by)
    SELECT po_id, po_code, o.id, md5('qa22:b1')::uuid, o.customer_id,
           o.shipping_warehouse_id,
           (SELECT k.id FROM ordering.workshop k WHERE k.warehouse_id = o.shipping_warehouse_id), CURRENT_DATE + 30, 'DRAFT', sample, sample,  NULL, md5('demo:user:editor')::uuid
      FROM ordering.customer_order o WHERE o.id = md5('qa22:order')::uuid;
    INSERT INTO ordering.production_order_line (id, production_order_id, order_line_id, sku, cartons, units_per_carton,
                                                design_snapshot_id, print_file_checksum, plate_set_id)
    VALUES (md5(po_code || ':line')::uuid, po_id, md5('qa22:line')::uuid, 'QA-PRR-OWN', cartons, 50,
            md5('qa22:snap')::uuid, repeat('d', 64), pg_temp.qa_plate_set('QA-PRR-OWN'));
    UPDATE ordering.production_order SET status = 'SENT', sent_by = md5('demo:user:editor')::uuid, workshop_name = 'Xuong QA', sent_at = NOW()
     WHERE id = po_id;
$$;
-- A DRAFT receipt against a production order, into {warehouse_prefix}'s warehouse; registered with the production order unless
-- {registered} is false.
CREATE FUNCTION pg_temp.receipt(receipt_id UUID, receipt_no TEXT, po_id UUID, warehouse_prefix TEXT,
                                registered BOOLEAN) RETURNS void
    LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO procurement.goods_receipts (id, receipt_number, receipt_type, production_order_id, warehouse_id,
                                            status, received_at, received_by)
    SELECT receipt_id, receipt_no, 'PRODUCTION', po_id, w.id, 'DRAFT', NOW(), md5('demo:user:editor')::uuid
      FROM warehouse.warehouse w WHERE w.prefix = warehouse_prefix;
    IF registered THEN
        INSERT INTO ordering.production_order_receipt (production_order_id, goods_receipt_id, receipt_number, status,
                                                       opened_at)
        VALUES (po_id, receipt_id, receipt_no, 'DRAFT', NOW());
    END IF;
END $$;
-- A receipt line of {cartons} cartons of 50 of the production order line {po_code}, at HCM-RCV01, in the lot {lot}.
CREATE FUNCTION pg_temp.line(line_id UUID, receipt_id UUID, po_code TEXT, units NUMERIC, lot TEXT, unit UUID)
    RETURNS void LANGUAGE sql AS $$
    INSERT INTO procurement.goods_receipt_lines (id, receipt_id, production_order_line_id, inventory_item_id,
                                                 location_id, received_qty, lot_number, uom_conversion_id)
    SELECT line_id, receipt_id, md5(po_code || ':line')::uuid, i.id, s.id, units, lot, unit
      FROM inventory.inventory_items i, warehouse.storage_location s
     WHERE i.sku = 'QA-PRR-OWN' AND s.location_code = 'HCM-RCV01'
$$;

SELECT pg_temp.sent(md5('qa22:po1')::uuid, 'PRD-20261109-2201', FALSE, 10);
SELECT pg_temp.sent(md5('qa22:po2')::uuid, 'PRD-20261109-2202', TRUE, 4);
SET CONSTRAINTS ALL IMMEDIATE;
SET CONSTRAINTS ALL DEFERRED;

\echo '--- one receipt, one production order that can receive goods, at its warehouse (03 BR-01, BR-15)'
SELECT pg_temp.expect_fail('PR1 a receipt against a production order still a draft', $q$
    INSERT INTO ordering.production_order (id, code, sales_order_id, delivery_batch_id, customer_id,
                                           receiving_warehouse_id, workshop_id, need_by_date, status, sample_approval_required,
                                           sample_required_by_default, drawn_up_by)
    SELECT md5('qa22:po0')::uuid, 'PRD-20261109-2200', sales_order_id, delivery_batch_id, customer_id,
           receiving_warehouse_id,
           (SELECT k.id FROM ordering.workshop k WHERE k.warehouse_id = receiving_warehouse_id), need_by_date, 'DRAFT', FALSE, FALSE, drawn_up_by
      FROM ordering.production_order WHERE id = md5('qa22:po1')::uuid;
    INSERT INTO ordering.production_order_line (id, production_order_id, order_line_id, sku, cartons, units_per_carton,
                                                design_snapshot_id, print_file_checksum, plate_set_id)
    VALUES (gen_random_uuid(), md5('qa22:po0')::uuid, md5('qa22:line')::uuid, 'QA-PRR-OWN', 2, 50,
            md5('qa22:snap')::uuid, repeat('d', 64), pg_temp.qa_plate_set('QA-PRR-OWN'));
    SELECT pg_temp.receipt(md5('qa22:gr0')::uuid, 'GR-QA22-0', md5('qa22:po0')::uuid, 'HCM', TRUE) $q$);
SELECT pg_temp.expect_fail('PR2 a receipt against a SENT production order whose print sample is not approved (BR-15)', $q$
    SELECT pg_temp.receipt(md5('qa22:gr0')::uuid, 'GR-QA22-0', md5('qa22:po2')::uuid, 'HCM', TRUE) $q$);
SELECT pg_temp.expect_fail('PR3 into another warehouse than the production order is received at (BR-01)', $q$
    SELECT pg_temp.receipt(md5('qa22:gr0')::uuid, 'GR-QA22-0', md5('qa22:po1')::uuid, 'QAW', TRUE) $q$);
SELECT pg_temp.expect_fail('PR4 a PURCHASE receipt started (ck_goods_receipts_type, V20261214000100)', $q$
    INSERT INTO procurement.goods_receipts (id, receipt_number, receipt_type, warehouse_id, status, received_at,
                                            received_by)
    SELECT md5('qa22:gr0')::uuid, 'GR-QA22-0', 'PURCHASE', w.id, 'DRAFT', NOW(), md5('demo:user:editor')::uuid
      FROM warehouse.warehouse w WHERE w.prefix = 'HCM' $q$);
SELECT pg_temp.expect_fail('PR5 a PRODUCTION receipt against no production order', $q$
    INSERT INTO procurement.goods_receipts (id, receipt_number, receipt_type, warehouse_id, status, received_at,
                                            received_by)
    SELECT md5('qa22:gr0')::uuid, 'GR-QA22-0', 'PRODUCTION', w.id, 'DRAFT', NOW(), md5('demo:user:editor')::uuid
      FROM warehouse.warehouse w WHERE w.prefix = 'HCM' $q$);
SELECT pg_temp.expect_fail('PR6 a receipt that says nothing of what it is against (receipt_type has no default)', $q$
    INSERT INTO procurement.goods_receipts (id, receipt_number, warehouse_id, status, received_at, received_by)
    SELECT md5('qa22:gr0')::uuid, 'GR-QA22-0', w.id, 'DRAFT', NOW(), md5('demo:user:editor')::uuid
      FROM warehouse.warehouse w WHERE w.prefix = 'HCM' $q$);
SELECT pg_temp.expect_fail('PR7 a production receipt its production order does not know of', $q$
    SELECT pg_temp.receipt(md5('qa22:gr0')::uuid, 'GR-QA22-0', md5('qa22:po1')::uuid, 'HCM', FALSE) $q$);
SELECT pg_temp.expect_ok('PR8 a draft against the SENT production order with no sample to approve, registered', $q$
    SELECT pg_temp.receipt(md5('qa22:gr1')::uuid, 'GR-QA22-1', md5('qa22:po1')::uuid, 'HCM', TRUE) $q$);
SELECT pg_temp.expect_fail('PR9 turned into a purchase receipt', $q$
    UPDATE procurement.goods_receipts SET receipt_type = 'PURCHASE', production_order_id = NULL
     WHERE id = md5('qa22:gr1')::uuid $q$);
SELECT pg_temp.expect_fail('PR10 sent to the warehouse manager for approval (no tolerance, BR-02: PENDING_APPROVAL is gone)', $q$
    UPDATE procurement.goods_receipts SET status = 'PENDING_APPROVAL' WHERE id = md5('qa22:gr1')::uuid $q$);

\echo '--- its lines: the production order''s, in its lot, in whole cartons (BR-03, BR-06, BR-11..BR-13)'
SELECT pg_temp.expect_fail('PR11 a line of another production order', $q$
    SELECT pg_temp.line(md5('qa22:l0')::uuid, md5('qa22:gr1')::uuid, 'PRD-20261109-2202', 100, 'PRD-20261109-2202',
                        md5('qa22:carton')::uuid) $q$);
SELECT pg_temp.expect_fail('PR12 a line in a lot of its own (BR-03)', $q$
    SELECT pg_temp.line(md5('qa22:l0')::uuid, md5('qa22:gr1')::uuid, 'PRD-20261109-2201', 100, 'LOT-A',
                        md5('qa22:carton')::uuid) $q$);
SELECT pg_temp.expect_fail('PR13 a line with an expiry date (BR-06)', $q$
    SELECT pg_temp.line(md5('qa22:l0')::uuid, md5('qa22:gr1')::uuid, 'PRD-20261109-2201', 100, 'PRD-20261109-2201',
                        md5('qa22:carton')::uuid);
    UPDATE procurement.goods_receipt_lines SET expiry_date = CURRENT_DATE + 365 WHERE id = md5('qa22:l0')::uuid $q$);
SELECT pg_temp.expect_fail('PR14 120 units: not whole cartons of 50 (BR-12, BR-13)', $q$
    SELECT pg_temp.line(md5('qa22:l0')::uuid, md5('qa22:gr1')::uuid, 'PRD-20261109-2201', 120, 'PRD-20261109-2201',
                        md5('qa22:carton')::uuid) $q$);
SELECT pg_temp.expect_fail_like('PR15 counted in boxes of 25, not cartons of the line''s 50 (BR-13)',
                               'counted in cartons holding the line', $q$
    SELECT pg_temp.line(md5('qa22:l0')::uuid, md5('qa22:gr1')::uuid, 'PRD-20261109-2201', 100, 'PRD-20261109-2201',
                        md5('qa22:box')::uuid) $q$);
SELECT pg_temp.expect_fail('PR16 a line naming no production order line', $q$
    INSERT INTO procurement.goods_receipt_lines (id, receipt_id, inventory_item_id, location_id, received_qty,
                                                 lot_number, uom_conversion_id)
    SELECT md5('qa22:l0')::uuid, md5('qa22:gr1')::uuid, i.id, s.id, 100, 'PRD-20261109-2201', md5('qa22:carton')::uuid
      FROM inventory.inventory_items i, warehouse.storage_location s
     WHERE i.sku = 'QA-PRR-OWN' AND s.location_code = 'HCM-RCV01' $q$);
SELECT pg_temp.expect_fail('PR17 another SKU than the production order line''s (BR-11)', $q$
    INSERT INTO procurement.goods_receipt_lines (id, receipt_id, production_order_line_id, inventory_item_id,
                                                 location_id, received_qty, lot_number)
    SELECT md5('qa22:l0')::uuid, md5('qa22:gr1')::uuid, md5('PRD-20261109-2201:line')::uuid, i.id, s.id, 100,
           'PRD-20261109-2201'
      FROM inventory.inventory_items i, warehouse.storage_location s
     WHERE i.sku = 'QA-PRR-OTHER' AND s.location_code = 'HCM-RCV01' $q$);
-- The item carries no weight or size of its own (V20261215000100, 01 BR-03): only its carton does, and a carton
-- without them is not received.
SELECT pg_temp.expect_fail_like('PR17b a carton with no full weight on its spec (01 BR-03)', 'has no size or weight', $q$
    UPDATE inventory.uom_conversions SET weight_kg = NULL WHERE id = md5('qa22:carton')::uuid;
    SELECT pg_temp.line(md5('qa22:l1')::uuid, md5('qa22:gr1')::uuid, 'PRD-20261109-2201', 200, 'PRD-20261109-2201',
                        md5('qa22:carton')::uuid) $q$);
SELECT pg_temp.expect_ok('PR18 4 cartons of 50 on the draft', $q$
    SELECT pg_temp.line(md5('qa22:l1')::uuid, md5('qa22:gr1')::uuid, 'PRD-20261109-2201', 200, 'PRD-20261109-2201',
                        md5('qa22:carton')::uuid) $q$);
SELECT pg_temp.expect_fail('PR19 the same production order line twice on one receipt', $q$
    SELECT pg_temp.line(md5('qa22:l0')::uuid, md5('qa22:gr1')::uuid, 'PRD-20261109-2201', 50, 'PRD-20261109-2201',
                        md5('qa22:carton')::uuid) $q$);

\echo '--- never more cartons than ordered, on every receipt not cancelled, drafts included (BR-02)'
SELECT pg_temp.expect_ok('PR20 a second draft', $q$
    SELECT pg_temp.receipt(md5('qa22:gr2')::uuid, 'GR-QA22-2', md5('qa22:po1')::uuid, 'HCM', TRUE) $q$);
SELECT pg_temp.expect_fail('PR21 7 more cartons on it while the first draft holds 4 of the 10', $q$
    SELECT pg_temp.line(md5('qa22:l2')::uuid, md5('qa22:gr2')::uuid, 'PRD-20261109-2201', 350, 'PRD-20261109-2201',
                        md5('qa22:carton')::uuid) $q$);
SELECT pg_temp.expect_ok('PR22 6 more cartons: exactly the 10', $q$
    SELECT pg_temp.line(md5('qa22:l2')::uuid, md5('qa22:gr2')::uuid, 'PRD-20261109-2201', 300, 'PRD-20261109-2201',
                        md5('qa22:carton')::uuid) $q$);
SELECT pg_temp.expect_fail('PR23 recounted one carton up', $q$
    UPDATE procurement.goods_receipt_lines SET received_qty = 350 WHERE id = md5('qa22:l2')::uuid $q$);

\echo '--- a draft holds the production order open (03 edge cases)'
SELECT pg_temp.expect_fail('PR24 the production order cancelled while it has draft receipts', $q$
    UPDATE ordering.production_order SET status = 'CANCELLED', cancelled_at = NOW(),
           cancelled_by = md5('demo:user:editor')::uuid, cancellation_reason = 'customer cancelled'
     WHERE id = md5('qa22:po1')::uuid $q$);
SELECT pg_temp.expect_fail('PR25 closed while it has draft receipts', $q$
    UPDATE ordering.production_order SET status = 'IN_PRODUCTION', production_started_at = NOW()
     WHERE id = md5('qa22:po1')::uuid;
    UPDATE ordering.production_order SET status = 'CLOSED', closed_at = NOW(), closed_by = md5('demo:user:editor')::uuid,
           closing_reason = 'stopped' WHERE id = md5('qa22:po1')::uuid $q$);
SELECT pg_temp.expect_fail('PR26 a receipt registered straight as confirmed', $q$
    INSERT INTO procurement.goods_receipts (id, receipt_number, receipt_type, production_order_id, warehouse_id,
                                            status, received_at, received_by)
    SELECT md5('qa22:gr0')::uuid, 'GR-QA22-0', 'PRODUCTION', md5('qa22:po1')::uuid, w.id, 'DRAFT', NOW(),
           md5('demo:user:editor')::uuid FROM warehouse.warehouse w WHERE w.prefix = 'HCM';
    INSERT INTO ordering.production_order_receipt (production_order_id, goods_receipt_id, receipt_number, status,
                                                   opened_at, settled_at)
    VALUES (md5('qa22:po1')::uuid, md5('qa22:gr0')::uuid, 'GR-QA22-0', 'CONFIRMED', NOW(), NOW()) $q$);
SELECT pg_temp.expect_fail('PR27 registered as confirmed while the receipt is still a draft', $q$
    UPDATE ordering.production_order_receipt SET status = 'CONFIRMED', settled_at = NOW()
     WHERE goods_receipt_id = md5('qa22:gr2')::uuid $q$);
SELECT pg_temp.expect_fail('PR28 the receipt cancelled, its registration left a draft', $q$
    UPDATE procurement.goods_receipts SET status = 'CANCELLED' WHERE id = md5('qa22:gr2')::uuid $q$);
SELECT pg_temp.expect_fail('PR29 a registration removed', $q$
    DELETE FROM ordering.production_order_receipt WHERE goods_receipt_id = md5('qa22:gr2')::uuid $q$);
SELECT pg_temp.expect_ok('PR30 the second draft cancelled, and its registration with it', $q$
    UPDATE procurement.goods_receipts SET status = 'CANCELLED' WHERE id = md5('qa22:gr2')::uuid;
    UPDATE ordering.production_order_receipt SET status = 'CANCELLED', settled_at = NOW()
     WHERE goods_receipt_id = md5('qa22:gr2')::uuid $q$);
SELECT pg_temp.expect_fail('PR31 a cancelled registration settled again', $q$
    UPDATE ordering.production_order_receipt SET status = 'CONFIRMED' WHERE goods_receipt_id = md5('qa22:gr2')::uuid $q$);
SELECT pg_temp.expect_true('PR32 a cancelled receipt counts no carton: 6 are free again',
    (SELECT SUM(g.received_qty) FROM procurement.goods_receipt_lines g JOIN procurement.goods_receipts r
        ON r.id = g.receipt_id WHERE g.production_order_line_id = md5('PRD-20261109-2201:line')::uuid
       AND r.status <> 'CANCELLED') = 200);

\echo '--- posted: the lines are frozen, the lot is the production order''s (BR-03, BR-05)'
SELECT pg_temp.expect_ok('PR33 the first draft posted, registered confirmed, the production order in production', $q$
    UPDATE procurement.goods_receipts SET status = 'IN_PUTAWAY', confirmed_at = NOW(),
           confirmed_by = md5('demo:user:editor')::uuid WHERE id = md5('qa22:gr1')::uuid;
    UPDATE ordering.production_order_receipt SET status = 'CONFIRMED', settled_at = NOW()
     WHERE goods_receipt_id = md5('qa22:gr1')::uuid;
    UPDATE ordering.production_order SET status = 'IN_PRODUCTION', production_started_at = NOW()
     WHERE id = md5('qa22:po1')::uuid;
    UPDATE ordering.production_order SET status = 'PARTIALLY_RECEIVED' WHERE id = md5('qa22:po1')::uuid;
    UPDATE ordering.production_order_line SET received_cartons = 4
     WHERE id = md5('PRD-20261109-2201:line')::uuid $q$);
SELECT pg_temp.expect_fail('PR34 a posted line recounted (BR-05)', $q$
    UPDATE procurement.goods_receipt_lines SET received_qty = 150 WHERE id = md5('qa22:l1')::uuid $q$);
SELECT pg_temp.expect_fail('PR36 a production order lot whose number is not the code (BR-03)', $q$
    INSERT INTO inventory.stock_lot (id, sku, lot_number, received_at, origin_type, production_order_id,
                                     production_order_code)
    VALUES (md5('qa22:lot0')::uuid, 'QA-PRR-OWN', 'LOT-A', NOW(), 'PRODUCTION_ORDER', md5('qa22:po1')::uuid,
            'PRD-20261109-2201') $q$);
SELECT pg_temp.expect_fail('PR37 a production order lot under another code than the production order''s', $q$
    INSERT INTO inventory.stock_lot (id, sku, lot_number, received_at, origin_type, production_order_id,
                                     production_order_code)
    VALUES (md5('qa22:lot0')::uuid, 'QA-PRR-OWN', 'PRD-20261109-2202', NOW(), 'PRODUCTION_ORDER',
            md5('qa22:po1')::uuid, 'PRD-20261109-2202') $q$);
SELECT pg_temp.expect_fail('PR38 a production order lot of a SKU it does not make', $q$
    INSERT INTO inventory.stock_lot (id, sku, lot_number, received_at, origin_type, production_order_id,
                                     production_order_code)
    VALUES (md5('qa22:lot0')::uuid, 'QA-PRR-OTHER', 'PRD-20261109-2201', NOW(), 'PRODUCTION_ORDER',
            md5('qa22:po1')::uuid, 'PRD-20261109-2201') $q$);
SELECT pg_temp.expect_fail('PR39 a production order lot with an expiry date (BR-06)', $q$
    INSERT INTO inventory.stock_lot (id, sku, lot_number, expiry_date, received_at, origin_type, production_order_id,
                                     production_order_code)
    VALUES (md5('qa22:lot0')::uuid, 'QA-PRR-OWN', 'PRD-20261109-2201', CURRENT_DATE + 30, NOW(), 'PRODUCTION_ORDER',
            md5('qa22:po1')::uuid, 'PRD-20261109-2201') $q$);
SELECT pg_temp.expect_ok('PR40 the lot of the production order''s SKU', $q$
    INSERT INTO inventory.stock_lot (id, sku, lot_number, received_at, origin_type, production_order_id,
                                     production_order_code)
    VALUES (md5('qa22:lot1')::uuid, 'QA-PRR-OWN', 'PRD-20261109-2201', NOW(), 'PRODUCTION_ORDER',
            md5('qa22:po1')::uuid, 'PRD-20261109-2201') $q$);
SELECT pg_temp.expect_fail('PR41 a second lot of the same production order and SKU (one lot across receipts)', $q$
    INSERT INTO inventory.stock_lot (id, sku, lot_number, received_at, origin_type, production_order_id,
                                     production_order_code)
    VALUES (md5('qa22:lot0')::uuid, 'QA-PRR-OWN', 'PRD-20261109-2201', NOW() + INTERVAL '1 day', 'PRODUCTION_ORDER',
            md5('qa22:po1')::uuid, 'PRD-20261109-2201') $q$);
SELECT pg_temp.expect_fail('PR43 an untraced lot naming a production order', $q$
    INSERT INTO inventory.stock_lot (id, sku, lot_number, origin_type, production_order_id, production_order_code)
    VALUES (md5('qa22:lot0')::uuid, 'QA-PRR-OWN', 'PRD-20261109-2201', 'UNTRACED', md5('qa22:po1')::uuid,
            'PRD-20261109-2201') $q$);

\echo '--- settled receipts leave the production order free (BR-10: short is closed by hand)'
SELECT pg_temp.expect_ok('PR46 closed short once no receipt is a draft', $q$
    UPDATE ordering.production_order SET status = 'CLOSED', closed_at = NOW(), closed_by = md5('demo:user:editor')::uuid,
           closing_reason = 'the rest will not be printed' WHERE id = md5('qa22:po1')::uuid $q$);
SELECT pg_temp.expect_fail('PR47 a new receipt against the closed production order (BR-01)', $q$
    SELECT pg_temp.receipt(md5('qa22:gr3')::uuid, 'GR-QA22-3', md5('qa22:po1')::uuid, 'HCM', TRUE) $q$);

\echo '--- the production handover (V20270422000500): what was handed over is the most the warehouse counts'
SELECT pg_temp.sent(md5('qa22:po4')::uuid, 'PRD-20261109-2204', FALSE, 12);
CREATE FUNCTION pg_temp.hand(receipt_key TEXT, po_code TEXT, cartons INTEGER) RETURNS void LANGUAGE sql AS $$
    INSERT INTO ordering.production_order_receipt_line (goods_receipt_id, production_order_line_id, cartons)
    VALUES (md5(receipt_key)::uuid, md5(po_code || ':line')::uuid, cartons)
$$;
SELECT pg_temp.receipt(md5('qa22:h1')::uuid, 'GR-QA22-H1', md5('qa22:po4')::uuid, 'HCM', TRUE);
SELECT pg_temp.receipt(md5('qa22:h2')::uuid, 'GR-QA22-H2', md5('qa22:po4')::uuid, 'HCM', TRUE);
SELECT pg_temp.receipt(md5('qa22:old')::uuid, 'GR-QA22-OLD', md5('qa22:po4')::uuid, 'HCM', TRUE);
SELECT pg_temp.expect_fail('HO1 nothing handed over', $q$
    SELECT pg_temp.hand('qa22:h1', 'PRD-20261109-2204', 0) $q$);
SELECT pg_temp.expect_fail_like('HO2 a line of another production order', 'another production order', $q$
    SELECT pg_temp.hand('qa22:h1', 'PRD-20261109-2202', 1) $q$);
SELECT pg_temp.expect_ok('HO3 8 of 12 handed over', $q$
    SELECT pg_temp.hand('qa22:h1', 'PRD-20261109-2204', 8) $q$);
SELECT pg_temp.expect_fail_like('HO4 5 more while 8 are awaited', '13 carton(s)', $q$
    SELECT pg_temp.hand('qa22:h2', 'PRD-20261109-2204', 5) $q$);
SELECT pg_temp.expect_fail_like('HO5 the figure changed', 'not changed', $q$
    UPDATE ordering.production_order_receipt_line SET cartons = 7 WHERE goods_receipt_id = md5('qa22:h1')::uuid $q$);
SELECT pg_temp.expect_fail_like('HO6 the figure removed', 'not changed', $q$
    DELETE FROM ordering.production_order_receipt_line WHERE goods_receipt_id = md5('qa22:h1')::uuid $q$);
SELECT pg_temp.expect_fail_like('HO7 a receipt without a handover counting 5 of the 4 left', '13 carton(s)', $q$
    SELECT pg_temp.line(md5('qa22:ol')::uuid, md5('qa22:old')::uuid, 'PRD-20261109-2204', 250, 'PRD-20261109-2204',
                        md5('qa22:carton')::uuid) $q$);
SELECT pg_temp.expect_ok('HO8 it counts the 4 left', $q$
    SELECT pg_temp.line(md5('qa22:ol')::uuid, md5('qa22:old')::uuid, 'PRD-20261109-2204', 200, 'PRD-20261109-2204',
                        md5('qa22:carton')::uuid) $q$);
SELECT pg_temp.expect_fail_like('HO9 one more handed over while that draft holds 4', '13 carton(s)', $q$
    SELECT pg_temp.hand('qa22:h2', 'PRD-20261109-2204', 1) $q$);
SELECT pg_temp.expect_fail_like('HO10 handed over on a receipt already counting', 'counting has started', $q$
    SELECT pg_temp.hand('qa22:old', 'PRD-20261109-2204', 1) $q$);
SELECT pg_temp.expect_fail_like('HO11 9 cartons counted of the 8 handed over', '8 handed over', $q$
    SELECT pg_temp.line(md5('qa22:hl')::uuid, md5('qa22:h1')::uuid, 'PRD-20261109-2204', 450, 'PRD-20261109-2204',
                        md5('qa22:carton')::uuid) $q$);
SELECT pg_temp.expect_ok('HO12 6 counted', $q$
    SELECT pg_temp.line(md5('qa22:hl')::uuid, md5('qa22:h1')::uuid, 'PRD-20261109-2204', 300, 'PRD-20261109-2204',
                        md5('qa22:carton')::uuid) $q$);
SELECT pg_temp.expect_true('HO13 a draft counts for what was handed over: 8 + 4',
    ordering.production_line_committed_cartons(md5('PRD-20261109-2204:line')::uuid) = 12);
SELECT pg_temp.expect_ok('HO14 confirmed with 6', $q$
    UPDATE procurement.goods_receipts SET status = 'IN_PUTAWAY', confirmed_at = NOW(),
           confirmed_by = md5('demo:user:editor')::uuid WHERE id = md5('qa22:h1')::uuid;
    UPDATE ordering.production_order_receipt SET status = 'CONFIRMED', settled_at = NOW()
     WHERE goods_receipt_id = md5('qa22:h1')::uuid $q$);
SELECT pg_temp.expect_true('HO15 the 2 short are to be made again: 6 + 4',
    ordering.production_line_committed_cartons(md5('PRD-20261109-2204:line')::uuid) = 10);
SELECT pg_temp.expect_fail_like('HO16 handed over on a settled receipt', 'with a draft', $q$
    SELECT pg_temp.hand('qa22:h1', 'PRD-20261109-2202', 1) $q$);
SELECT pg_temp.expect_ok('HO17 the 2 handed over', $q$
    SELECT pg_temp.hand('qa22:h2', 'PRD-20261109-2204', 2) $q$);
SELECT pg_temp.expect_ok('HO18 and cancelled', $q$
    UPDATE procurement.goods_receipts SET status = 'CANCELLED' WHERE id = md5('qa22:h2')::uuid;
    UPDATE ordering.production_order_receipt SET status = 'CANCELLED', settled_at = NOW()
     WHERE goods_receipt_id = md5('qa22:h2')::uuid $q$);
SELECT pg_temp.expect_true('HO19 a cancelled handover holds nothing',
    ordering.production_line_committed_cartons(md5('PRD-20261109-2204:line')::uuid) = 10);

ROLLBACK;
