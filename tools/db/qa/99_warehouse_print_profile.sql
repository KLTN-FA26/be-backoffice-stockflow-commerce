-- =============================================================================
-- What each warehouse prints (V20270422000400, ADR-0023): only the methods it declares; a production order is sent
-- only to a warehouse printing its lines, a pricing request confirmed feasible only while one warehouse prints them all. Needs the demo seed and the starting print methods; rolled back.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;
CREATE FUNCTION pg_temp.expect_fail(label TEXT, stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    BEGIN
        EXECUTE stmt;
        SET CONSTRAINTS ALL IMMEDIATE;
        SET CONSTRAINTS ALL DEFERRED;
    EXCEPTION WHEN OTHERS THEN
        RAISE NOTICE 'ok    %  [%]', label, left(SQLERRM, 110);
        RETURN;
    END;
    RAISE EXCEPTION 'FAIL  %: the database accepted it', label;
END $$;

-- Refused, and by {rule}: its message or its constraint name says so.
CREATE FUNCTION pg_temp.expect_fail_by(label TEXT, rule TEXT, stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
DECLARE
    refused_by TEXT;
BEGIN
    BEGIN
        EXECUTE stmt;
        SET CONSTRAINTS ALL IMMEDIATE;
        SET CONSTRAINTS ALL DEFERRED;
    EXCEPTION WHEN OTHERS THEN
        GET STACKED DIAGNOSTICS refused_by = CONSTRAINT_NAME;
        IF position(rule IN refused_by || ' ' || SQLERRM) = 0 THEN
            RAISE EXCEPTION 'FAIL  %: refused by % instead of % (%)', label, refused_by, rule, SQLERRM;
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

-- Two warehouses of our own, one declaring screen, the other dry offset; the demo's print every method.
INSERT INTO warehouse.warehouse (id, name, status, prefix, address, map_unit, map_width, map_height, version, created_at)
VALUES (md5('qa-wp:a')::uuid, 'QA prints screen', 'ACTIVE', 'QWA', 'Somewhere', 'M', 50, 50, 0, NOW()),
       (md5('qa-wp:b')::uuid, 'QA prints dry offset', 'ACTIVE', 'QWB', 'Somewhere', 'M', 50, 50, 0, NOW());

\echo '--- what a warehouse declares'
SELECT pg_temp.expect_true('W0 a warehouse nobody declared anything for prints no method, only a design with none',
    NOT ordering.warehouse_prints(md5('qa-wp:a')::uuid, 'SCREEN') AND ordering.warehouse_prints(md5('qa-wp:a')::uuid, NULL));
SELECT pg_temp.expect_fail('W1 a method declared without a profile', $q$
    INSERT INTO ordering.warehouse_print_method (warehouse_id, print_method_id)
    VALUES (md5('qa-wp:a')::uuid, md5('print-method:SCREEN')::uuid) $q$);
SELECT pg_temp.expect_ok('W2 each declares one method', $q$
    INSERT INTO ordering.warehouse_print_profile (warehouse_id, created_at)
    VALUES (md5('qa-wp:a')::uuid, NOW()), (md5('qa-wp:b')::uuid, NOW());
    INSERT INTO ordering.warehouse_print_method (warehouse_id, print_method_id)
    VALUES (md5('qa-wp:a')::uuid, md5('print-method:SCREEN')::uuid),
           (md5('qa-wp:b')::uuid, md5('print-method:DRY_OFFSET')::uuid) $q$);
SELECT pg_temp.expect_true('W2b ... and prints that one only',
    ordering.warehouse_prints(md5('qa-wp:a')::uuid, 'SCREEN')
    AND NOT ordering.warehouse_prints(md5('qa-wp:a')::uuid, 'DRY_OFFSET'));
SELECT pg_temp.expect_fail('W3 a second profile of one warehouse', $q$
    INSERT INTO ordering.warehouse_print_profile (warehouse_id, created_at) VALUES (md5('qa-wp:a')::uuid, NOW()) $q$);
SELECT pg_temp.expect_fail('W4 the same method twice for one warehouse', $q$
    INSERT INTO ordering.warehouse_print_method (warehouse_id, print_method_id)
    VALUES (md5('qa-wp:a')::uuid, md5('print-method:SCREEN')::uuid) $q$);
SELECT pg_temp.expect_fail('W5 a print method that does not exist', $q$
    INSERT INTO ordering.warehouse_print_method (warehouse_id, print_method_id)
    VALUES (md5('qa-wp:a')::uuid, md5('qa:no-such-method')::uuid) $q$);
SELECT pg_temp.expect_fail('W6 a warehouse that does not exist', $q$
    INSERT INTO ordering.warehouse_print_profile (warehouse_id, created_at) VALUES (md5('qa:no-such')::uuid, NOW()) $q$);
SELECT pg_temp.expect_fail('W7 a standard lead time of 0 days', $q$
    UPDATE ordering.warehouse_print_profile SET standard_lead_days = 0 WHERE warehouse_id = md5('qa-wp:a')::uuid $q$);
SELECT pg_temp.expect_fail('W8 a standard lead time over a year', $q$
    UPDATE ordering.warehouse_print_profile SET standard_lead_days = 366 WHERE warehouse_id = md5('qa-wp:a')::uuid $q$);

\echo '--- a production order is sent only to a warehouse that prints its lines (tg_production_order_printable)'
-- A DRAFT copy of the demo's production order that has a line with a print method, at the warehouse its order ships from.
CREATE TEMP TABLE qa_po ON COMMIT DROP AS
SELECT p.*, l.order_line_id, l.sku, l.units_per_carton, l.design_snapshot_id, l.print_file_checksum, l.plate_set_id,
       s.print_method_code
  FROM ordering.production_order p
  JOIN ordering.production_order_line l ON l.production_order_id = p.id
  JOIN design.design_snapshot s ON s.id = l.design_snapshot_id
 WHERE s.print_method_code IS NOT NULL
 ORDER BY p.code LIMIT 1;
SELECT pg_temp.expect_true('W9 the demo has a production order of a design with a print method',
    EXISTS (SELECT 1 FROM qa_po));
SET LOCAL session_replication_role = replica;
INSERT INTO ordering.production_order (id, code, sales_order_id, delivery_batch_id, customer_id, receiving_warehouse_id,
                                       need_by_date, status, sample_approval_required, sample_required_by_default,
                                       drawn_up_by)
SELECT md5('qa-wp:po')::uuid, 'PRD-20261222-9901', sales_order_id, delivery_batch_id, customer_id,
       receiving_warehouse_id, need_by_date, 'DRAFT', FALSE, FALSE, drawn_up_by FROM qa_po;
INSERT INTO ordering.production_order_line (id, production_order_id, order_line_id, sku, cartons, units_per_carton,
                                            design_snapshot_id, print_file_checksum, plate_set_id)
SELECT md5('qa-wp:pol')::uuid, md5('qa-wp:po')::uuid, order_line_id, sku, 1, units_per_carton, design_snapshot_id,
       print_file_checksum, plate_set_id FROM qa_po;
SET LOCAL session_replication_role = origin;

SELECT pg_temp.expect_fail_by('W10 sent while the warehouse no longer prints the line''s method',
    'tg_production_order_printable', $q$
    DELETE FROM ordering.warehouse_print_method m USING product.print_methods pm, qa_po q
     WHERE pm.id = m.print_method_id AND pm.code = q.print_method_code AND m.warehouse_id = q.receiving_warehouse_id;
    UPDATE ordering.production_order SET status = 'SENT', sent_by = drawn_up_by, sent_at = NOW()
     WHERE id = md5('qa-wp:po')::uuid $q$);
SELECT pg_temp.expect_true('W11 the warehouse prints it again (the refusal rolled back)', (SELECT
    ordering.warehouse_prints(receiving_warehouse_id, print_method_code) FROM qa_po));
SELECT pg_temp.expect_fail_by('W11b sent to a warehouse closed since it was chosen', 'tg_production_order_printable', $q$
    UPDATE warehouse.warehouse SET status = 'INACTIVE' WHERE id = (SELECT receiving_warehouse_id FROM qa_po);
    UPDATE ordering.production_order SET status = 'SENT', sent_by = drawn_up_by, sent_at = NOW()
     WHERE id = md5('qa-wp:po')::uuid $q$);

\echo '--- a request mixing two methods needs one warehouse printing both (tg_pricing_request_producible)'
-- Two lines, one printed by screen and one by flexo (DO's design and TSM's, put together with the triggers off), while
-- warehouse A prints screen, B flexo, and no other warehouse prints anything.
DELETE FROM ordering.warehouse_print_method;
INSERT INTO ordering.warehouse_print_method (warehouse_id, print_method_id)
VALUES (md5('qa-wp:a')::uuid, md5('print-method:SCREEN')::uuid), (md5('qa-wp:b')::uuid, md5('print-method:FLEXO')::uuid);
SET LOCAL session_replication_role = replica;
INSERT INTO ordering.pricing_request (id, request_number, revision_no, root_id, customer_id, source, status, batch_count,
    delivery_recipient_name, delivery_phone, delivery_line1, delivery_ward_code, delivery_ward_name,
    delivery_province_code, delivery_province_name, delivery_country_code, confirmed_by, confirmed_at, route_due_at)
SELECT md5('qa-wp:req')::uuid, 'YCG-20261222-9901', 1, md5('qa-wp:req')::uuid, c.customer_id, 'REORDER',
       'AWAITING_ROUTE', 1, 'Nguyen Van QA', '0900000099', '1 QA', '26734', 'Phuong Ben Nghe', '79',
       'TP. Ho Chi Minh', 'VN', md5('demo:user:editor')::uuid, NOW(), NOW() + interval '8 hours'
  FROM product.customer_skus c WHERE c.sku = 'LY-GIAY-DEMO-12OZ-DO';
INSERT INTO ordering.pricing_request_line (id, pricing_request_id, line_no, customer_sku_id, sku, design_snapshot_id,
    uom_conversion_id, units_per_carton, cartons, batch_cartons)
SELECT gen_random_uuid(), md5('qa-wp:req')::uuid, row_number() OVER (ORDER BY c.sku), c.id, c.sku, c.design_snapshot_id,
       (SELECT u.id FROM inventory.uom_conversions u WHERE u.variant_id = c.variant_id AND u.active LIMIT 1), 50, 10, '{10}'
  FROM product.customer_skus c WHERE c.sku IN ('LY-GIAY-DEMO-12OZ-DO', 'LY-GIAY-DEMO-12OZ-TSM');
SET LOCAL session_replication_role = origin;
SELECT pg_temp.expect_true('W12 the two lines are printed by two methods', (SELECT count(DISTINCT s.print_method_code) = 2
    FROM ordering.pricing_request_line l JOIN design.design_snapshot s ON s.id = l.design_snapshot_id
   WHERE l.pricing_request_id = md5('qa-wp:req')::uuid));
CREATE FUNCTION pg_temp.feasible() RETURNS TEXT LANGUAGE sql AS $$
    SELECT $f$ UPDATE ordering.pricing_request SET status = 'AWAITING_COST', feasibility_confirmed_at = NOW(),
        feasibility_confirmed_by = md5('demo:user:editor')::uuid, fingerprint = repeat('a', 64),
        cost_due_at = NOW() + interval '8 hours' WHERE id = md5('qa-wp:req')::uuid $f$
$$;
SELECT pg_temp.expect_fail_by('W13 confirmed while each line is printed somewhere, but by no one warehouse',
    'tg_pricing_request_producible', pg_temp.feasible());
SELECT pg_temp.expect_fail_by('W14 confirmed while the warehouse printing both is out of use',
    'tg_pricing_request_producible', $q$
    INSERT INTO ordering.warehouse_print_method (warehouse_id, print_method_id)
    VALUES (md5('qa-wp:a')::uuid, md5('print-method:FLEXO')::uuid);
    UPDATE warehouse.warehouse SET status = 'INACTIVE' WHERE id = md5('qa-wp:a')::uuid; $q$ || pg_temp.feasible());
SELECT pg_temp.expect_ok('W15 confirmed once one active warehouse prints both', $q$
    INSERT INTO ordering.warehouse_print_method (warehouse_id, print_method_id)
    VALUES (md5('qa-wp:a')::uuid, md5('print-method:FLEXO')::uuid); $q$ || pg_temp.feasible());

ROLLBACK;
\echo 'PASS 99_warehouse_print_profile'
