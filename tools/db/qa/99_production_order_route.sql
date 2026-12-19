-- =============================================================================
-- Adversarial checks: a production order of an order born from a pricing request names the producer the request's
-- current route gives its lines (quote rework 18/12, decision 7; V20270421003100, tg_production_order_route_producer
-- and tg_production_order_line_route_producer, both judged at commit). Refused: another producer on insert, the
-- producer changed to another, a routed line added to an order of another producer. Allowed: the route's producer, a
-- line that names no pricing request line (an order of before), a production order cancelled, an order saved again
-- with its producer unchanged after the route moved on (V20270421009100).
-- Needs the demo seed. Rolled back at the end.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;

CREATE FUNCTION pg_temp.expect_fail_by(label TEXT, rule TEXT, stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    BEGIN
        EXECUTE stmt;
        SET CONSTRAINTS ALL IMMEDIATE;
        SET CONSTRAINTS ALL DEFERRED;
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM NOT LIKE '%' || rule || '%' AND SQLERRM NOT LIKE '%by the locked route%' THEN
            RAISE EXCEPTION 'FAIL  %: refused, but not by %: %', label, rule, SQLERRM;
        END IF;
        RAISE NOTICE 'ok    %  [%]', label, rule;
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
EXCEPTION WHEN OTHERS THEN
    RAISE EXCEPTION 'FAIL  %: %', label, SQLERRM;
END $$;

-- The plate set a line prints with: the SKU's live one, else one made here (as 21_production_orders does).
CREATE FUNCTION pg_temp.qa_plate_set(sku_code TEXT) RETURNS UUID LANGUAGE plpgsql AS $f$
DECLARE
    found UUID;
BEGIN
    SELECT p.plate_set_id INTO found
      FROM ordering.plate_set_sku p JOIN ordering.plate_set s ON s.id = p.plate_set_id
     WHERE p.sku = sku_code AND s.status <> 'RETIRED' ORDER BY s.entered_at, s.id LIMIT 1;
    IF found IS NULL THEN
        found := md5('qa:por:plate-set:' || sku_code)::uuid;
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
$f$;

-- Fixtures: the first customer's own SKU in cartons of 50, a COSTED pricing request of 20 cartons routed from HCM to
-- producer A, and the order born from it: a line that is the request's line, and a second line of the same SKU that
-- names no request line (as an order line of before the rework); signed, confirmed, shipping from HCM.
INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, created_at)
SELECT md5('qa:por:project')::uuid, c.id, COALESCE(c.user_id, (SELECT u.id FROM identity.app_user u ORDER BY u.id
       LIMIT 1)), 'QA project', 'ACTIVE', NOW()
  FROM customer.customer c ORDER BY c.id LIMIT 1;
INSERT INTO product.products (id, code, name, status, kind, tax_class, version, created_at)
VALUES (md5('qa:por:product')::uuid, 'QAPOR', 'QA ly dot', 'DRAFT', 'CUSTOMIZABLE', 'STANDARD', 0, NOW());
INSERT INTO product.variants (id, product_id, sku, name, status, is_default, attribute_signature, position, version,
                              created_at)
VALUES (md5('qa:por:blank')::uuid, md5('qa:por:product')::uuid, 'QA-POR-BLANK', 'QA ly', 'DRAFT', TRUE, 'DEFAULT', 0,
        0, NOW());
INSERT INTO design.design_draft (id, customer_id, product_id, status, created_at, current_artifacts, project_id)
SELECT md5('qa:por:draft')::uuid, c.id, md5('qa:por:product')::uuid, 'DRAFT', NOW(), '{}'::jsonb,
       md5('qa:por:project')::uuid
  FROM customer.customer c ORDER BY c.id LIMIT 1;
INSERT INTO design.design_snapshot (id, draft_id, checksum, artifact_url, confirmed_at, created_at, artifact_manifest,
                                    print_method_code, print_layout, colour_count, plate_count, print_rule)
VALUES (md5('qa:por:snap')::uuid, md5('qa:por:draft')::uuid, repeat('c', 64), 'https://example.com/c.pdf', NOW(), NOW(),
        '[]'::jsonb, 'SCREEN', 'ONE_SIDE', 2, 2,
        product.effective_print_rule(md5('demo:wf02:template:LY-GIAY-DEMO-12OZ')::uuid, 'SCREEN', 'ONE_SIDE'));
INSERT INTO product.customer_skus (id, product_id, sku, name, status, version, created_at, customer_id,
                                  design_snapshot_id, variant_id)
SELECT md5('qa:por:own')::uuid, md5('qa:por:product')::uuid, 'QA-POR-OWN', 'QA ly in logo', 'ACTIVE', 0, NOW(),
       c.id, md5('qa:por:snap')::uuid, md5('qa:por:blank')::uuid
  FROM customer.customer c ORDER BY c.id LIMIT 1;
INSERT INTO inventory.uom_conversions (id, variant_id, unit_of_measure, factor, active, version, created_at)
VALUES (md5('qa:por:carton')::uuid, md5('qa:por:blank')::uuid, 'CARTON', 50, TRUE, 0, NOW());

INSERT INTO ordering.producer (id, code, name, channel, status, address)
VALUES (md5('qa:por:producer-a')::uuid, 'QA-POR-A', 'QA xuong A', 'PDF', 'ACTIVE', 'KCN Tan Binh'),
       (md5('qa:por:producer-b')::uuid, 'QA-POR-B', 'QA xuong B', 'PDF', 'ACTIVE', 'KCN Song Than');

INSERT INTO ordering.pricing_request (id, request_number, revision_no, root_id, customer_id, source, status,
    batch_count, delivery_recipient_name, delivery_phone, delivery_line1, delivery_ward_code, delivery_ward_name,
    delivery_province_code, delivery_province_name, delivery_country_code, confirmed_by, confirmed_at, route_due_at)
SELECT md5('qa:por:req')::uuid, 'YCG-20261221-9301', 1, md5('qa:por:req')::uuid, c.id, 'REORDER', 'AWAITING_ROUTE', 1,
       'Nguyen Van QA', '0900000099', '1 QA', '26734', 'Phuong Ben Nghe', '79', 'TP. Ho Chi Minh', 'VN',
       (SELECT id FROM identity.app_user ORDER BY id LIMIT 1), NOW(), NOW() + interval '8 hours'
  FROM customer.customer c ORDER BY c.id LIMIT 1;
INSERT INTO ordering.pricing_request_line (id, pricing_request_id, line_no, customer_sku_id, sku, design_snapshot_id,
                                           uom_conversion_id, units_per_carton, cartons, batch_cartons)
VALUES (md5('qa:por:req:line')::uuid, md5('qa:por:req')::uuid, 1, md5('qa:por:own')::uuid, 'QA-POR-OWN',
        md5('qa:por:snap')::uuid, md5('qa:por:carton')::uuid, 50, 20, ARRAY[20]);
INSERT INTO ordering.pricing_request_route (id, pricing_request_id, route_no, warehouse_id, cause, locked_by, locked_at)
VALUES (md5('qa:por:route')::uuid, md5('qa:por:req')::uuid, 1, md5('demo:wh:HCM')::uuid, 'INITIAL',
        (SELECT id FROM identity.app_user ORDER BY id LIMIT 1), NOW());
INSERT INTO ordering.pricing_request_route_line (route_id, pricing_request_line_id, producer_id)
VALUES (md5('qa:por:route')::uuid, md5('qa:por:req:line')::uuid, md5('qa:por:producer-a')::uuid);
UPDATE ordering.pricing_request SET status = 'AWAITING_COST', current_route_id = md5('qa:por:route')::uuid,
       fingerprint = md5('qa:por') || md5('qa:por'), cost_due_at = NOW() + interval '8 hours'
 WHERE id = md5('qa:por:req')::uuid;
UPDATE ordering.pricing_request SET status = 'COSTED', costed_at = NOW(),
       costed_by = (SELECT id FROM identity.app_user ORDER BY id LIMIT 1)
 WHERE id = md5('qa:por:req')::uuid;

INSERT INTO ordering.customer_order (id, order_number, customer_id, request_id, status, total_amount, tax_amount,
                                     currency, placed_at, created_at, pricing_request_id)
SELECT md5('qa:por:order')::uuid, 'SO-QA-POR', c.id, gen_random_uuid(), 'DRAFT', 4400000, 400000, 'VND', NOW(), NOW(),
       md5('qa:por:req')::uuid
  FROM customer.customer c ORDER BY c.id LIMIT 1;
INSERT INTO ordering.order_line (id, order_id, sku, quantity, unit_price, currency, uom_conversion_id, cartons,
                                 units_per_carton, tax_rate, tax_amount, pricing_request_line_id)
VALUES (md5('qa:por:line')::uuid, md5('qa:por:order')::uuid, 'QA-POR-OWN', 1000, 2000, 'VND',
        md5('qa:por:carton')::uuid, 20, 50, 10, 200000, md5('qa:por:req:line')::uuid),
       (md5('qa:por:free-line')::uuid, md5('qa:por:order')::uuid, 'QA-POR-OWN', 1000, 2000, 'VND',
        md5('qa:por:carton')::uuid, 20, 50, 10, 200000, NULL);
INSERT INTO ordering.sales_contract (id, contract_number, order_id, status, seller_name, seller_tax_code, seller_address,
                                     seller_representative, seller_representative_title, buyer_name, buyer_address,
                                     buyer_representative, buyer_representative_title, free_sample_rounds)
VALUES (md5('qa:por:contract')::uuid, 'HD-QA-POR-1', md5('qa:por:order')::uuid, 'DRAFT', 'Seller', '0101', 'A St',
        'Ms A', 'Director', 'Buyer', '1 Le Loi', 'Tran Van B', 'Director', 0);
INSERT INTO ordering.delivery_batch (id, contract_id, seq, window_start, window_end)
VALUES (md5('qa:por:b1')::uuid, md5('qa:por:contract')::uuid, 1, CURRENT_DATE + 30, CURRENT_DATE + 32);
INSERT INTO ordering.delivery_batch_line (id, delivery_batch_id, order_line_id, cartons)
VALUES (gen_random_uuid(), md5('qa:por:b1')::uuid, md5('qa:por:line')::uuid, 20),
       (gen_random_uuid(), md5('qa:por:b1')::uuid, md5('qa:por:free-line')::uuid, 20);
INSERT INTO ordering.contract_payment_installment (id, contract_id, seq, name, milestone, percent, amount, due_days,
                                                   delivery_batch_id)
VALUES (md5('qa:por:i1')::uuid, md5('qa:por:contract')::uuid, 1, 'Before delivery', 'BEFORE_DELIVERY', 100, 4400000,
        NULL, NULL);
SET CONSTRAINTS ALL IMMEDIATE;
SET CONSTRAINTS ALL DEFERRED;
SET LOCAL session_replication_role = replica;
UPDATE ordering.sales_contract SET status = 'SIGNED', sent_at = NOW() - INTERVAL '2 days',
       sent_by = md5('demo:user:editor')::uuid, sent_document_key = 'documents/hd-qa-por-1.pdf', signed_at = NOW(),
       signed_by = md5('demo:user:editor')::uuid, signed_on = CURRENT_DATE, signed_file_key = 'documents/s.pdf',
       signed_file_name = 's.pdf'
 WHERE id = md5('qa:por:contract')::uuid;
UPDATE ordering.customer_order o SET status = 'CONFIRMED', contract_signed_at = NOW(), shipping_warehouse_id = w.id,
       shipping_warehouse_chosen_at = NOW(), shipping_warehouse_chosen_by = md5('demo:user:editor')::uuid
  FROM warehouse.warehouse w WHERE w.prefix = 'HCM' AND o.id = md5('qa:por:order')::uuid;
SET LOCAL session_replication_role = origin;
SET CONSTRAINTS ALL IMMEDIATE;
SET CONSTRAINTS ALL DEFERRED;

-- A DRAFT production order of the order's batch to `producer_key`'s producer, with no line.
CREATE FUNCTION pg_temp.draft(po_key TEXT, producer_key TEXT, po_code TEXT) RETURNS void LANGUAGE sql AS $$
    INSERT INTO ordering.production_order (id, code, sales_order_id, delivery_batch_id, customer_id, producer_id,
                                           receiving_warehouse_id, need_by_date, status, sample_approval_required,
                                           sample_required_by_default, sample_waiver_reason, drawn_up_by)
    SELECT md5(po_key)::uuid, po_code, o.id, md5('qa:por:b1')::uuid, o.customer_id, md5(producer_key)::uuid,
           o.shipping_warehouse_id, CURRENT_DATE + 25, 'DRAFT', FALSE, FALSE, 'Khach da duyet ban in',
           md5('demo:user:editor')::uuid
      FROM ordering.customer_order o WHERE o.id = md5('qa:por:order')::uuid
$$;

-- A line of `cartons` cartons of order line `line_key` on production order `po_key`.
CREATE FUNCTION pg_temp.line(po_key TEXT, line_key TEXT, cartons INT) RETURNS void LANGUAGE sql AS $$
    INSERT INTO ordering.production_order_line (id, production_order_id, order_line_id, sku, cartons, units_per_carton,
                                                design_snapshot_id, print_file_checksum, plate_set_id)
    VALUES (gen_random_uuid(), md5(po_key)::uuid, md5(line_key)::uuid, 'QA-POR-OWN', cartons, 50,
            md5('qa:por:snap')::uuid, repeat('c', 64), pg_temp.qa_plate_set('QA-POR-OWN'))
$$;

\echo '--- refused: a producer the route does not give the line'
SELECT pg_temp.expect_fail_by('POR1 a production order of a routed line to another producer',
    'tg_production_order_route_producer', $q$
    SELECT pg_temp.draft('qa:por:po-b', 'qa:por:producer-b', 'PRD-20261221-9301');
    SELECT pg_temp.line('qa:por:po-b', 'qa:por:line', 5) $q$);

\echo '--- allowed: the route''s producer'
SELECT pg_temp.expect_ok('POR2 a production order of the routed line to the route''s producer', $q$
    SELECT pg_temp.draft('qa:por:po-a', 'qa:por:producer-a', 'PRD-20261221-9302');
    SELECT pg_temp.line('qa:por:po-a', 'qa:por:line', 5) $q$);

\echo '--- refused: the producer changed to another'
SELECT pg_temp.expect_fail_by('POR3 the producer of a routed production order changed to another',
    'tg_production_order_route_producer', $q$
    UPDATE ordering.production_order SET producer_id = md5('qa:por:producer-b')::uuid
     WHERE id = md5('qa:por:po-a')::uuid $q$);

\echo '--- allowed: a line that names no pricing request line is free'
SELECT pg_temp.expect_ok('POR4 a production order to producer B of a line naming no request line (as before)', $q$
    SELECT pg_temp.draft('qa:por:po-free', 'qa:por:producer-b', 'PRD-20261221-9303');
    SELECT pg_temp.line('qa:por:po-free', 'qa:por:free-line', 5) $q$);

\echo '--- refused: a routed line added to a production order of another producer'
SELECT pg_temp.expect_fail_by('POR5 a routed line added to producer B''s production order',
    'tg_production_order_route_producer', $q$
    SELECT pg_temp.line('qa:por:po-free', 'qa:por:line', 5) $q$);

\echo '--- allowed: a cancelled production order is not judged'
SELECT pg_temp.expect_ok('POR6 a production order of the routed line to producer B, cancelled in the same transaction',
    $q$
    SELECT pg_temp.draft('qa:por:po-cancelled', 'qa:por:producer-b', 'PRD-20261221-9304');
    SELECT pg_temp.line('qa:por:po-cancelled', 'qa:por:line', 5);
    UPDATE ordering.production_order SET status = 'CANCELLED', cancelled_at = NOW(),
           cancelled_by = md5('demo:user:editor')::uuid, cancellation_reason = 'ROUTE_CHANGED qa'
     WHERE id = md5('qa:por:po-cancelled')::uuid $q$);

-- V20270421009100: judged on insert and when the producer really changes, never on a save that leaves it alone. A
-- route change may move a line whose production order is RECEIVED or CLOSED; Hibernate writes every column, so the
-- next save of that order (closing it) must not be judged against the new route.
SET LOCAL session_replication_role = replica;
UPDATE ordering.pricing_request_route_line SET producer_id = md5('qa:por:producer-b')::uuid
 WHERE route_id = md5('qa:por:route')::uuid AND pricing_request_line_id = md5('qa:por:req:line')::uuid;
SET LOCAL session_replication_role = origin;
INSERT INTO ordering.producer (id, code, name, channel, status, address)
VALUES (md5('qa:por:producer-c')::uuid, 'QA-POR-C', 'QA xuong C', 'PDF', 'ACTIVE', 'KCN Hiep Phuoc');

\echo '--- allowed: the route moved on, the order saved again with its producer as it was'
SELECT pg_temp.expect_ok('POR7 producer A''s order saved again (producer written unchanged) after the route moved the '
    || 'line to B', $q$
    UPDATE ordering.production_order SET producer_id = producer_id, need_by_date = need_by_date + 1
     WHERE id = md5('qa:por:po-a')::uuid $q$);

\echo '--- refused: the producer changed against the route'
SELECT pg_temp.expect_fail_by('POR8 producer A''s order changed to producer C while the route gives the line to B',
    'tg_production_order_route_producer', $q$
    UPDATE ordering.production_order SET producer_id = md5('qa:por:producer-c')::uuid
     WHERE id = md5('qa:por:po-a')::uuid $q$);

ROLLBACK;
