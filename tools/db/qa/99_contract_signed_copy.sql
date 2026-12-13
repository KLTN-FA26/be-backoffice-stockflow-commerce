-- =============================================================================
-- The stamped copy of a signed contract (V20270321000100; owner decision of 2026-12-05, option A):
--   SC  ordering.sales_contract_signed_copy: one copy per contract revision, naming a file no other copy names; the
--       file of a copy never moves; a copy may be deleted (to be made again) and leaves with its contract
--       (V20270321000200) a copy keeps its SHA-256; a row with neither file nor digest says the revision gets no copy
-- Needs the migrations only (its own customer, order and contract) and one account of identity.app_user. Rolled back at
-- the end.
-- =============================================================================
\set ON_ERROR_STOP on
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
        SET CONSTRAINTS ALL IMMEDIATE;
        SET CONSTRAINTS ALL DEFERRED;
    EXCEPTION WHEN OTHERS THEN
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
EXCEPTION WHEN OTHERS THEN
    RAISE EXCEPTION 'FAIL  %: %', label, SQLERRM;
END $$;

CREATE FUNCTION pg_temp.expect_true(label TEXT, condition BOOLEAN) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF condition IS NOT TRUE THEN
        RAISE EXCEPTION 'FAIL  %', label;
    END IF;
    RAISE NOTICE 'ok    %', label;
END $$;

-- Fixtures of the script's own: a customer, their SKU in cartons of 50, a DRAFT order of 20 cartons and its contract.
INSERT INTO customer.customer (id, full_name, email, status, version, created_at)
VALUES (md5('qasc:customer')::uuid, 'QA signed copy customer', 'qasc@example.com', 'ACTIVE', 0, NOW());
INSERT INTO product.products (id, code, name, status, kind, tax_class, version, created_at)
VALUES (md5('qasc:product')::uuid, 'QASC', 'QA ly bang chung chu ky', 'DRAFT', 'CUSTOMIZABLE', 'STANDARD', 0, NOW());
INSERT INTO product.variants (id, product_id, sku, name, status, is_default, attribute_signature, position, version,
                              created_at)
VALUES (md5('qasc:blank')::uuid, md5('qasc:product')::uuid, 'QA-SC-BLANK', 'QA ly', 'DRAFT', TRUE, 'DEFAULT', 0, 0,
        NOW());
INSERT INTO design.design_draft (id, customer_id, product_id, status, created_at, current_artifacts, project_id)
VALUES (md5('qasc:draft')::uuid, md5('qasc:customer')::uuid, md5('qasc:product')::uuid, 'DRAFT', NOW(), '{}'::jsonb, pg_temp.qa_design_project(md5('qasc:customer')::uuid));
INSERT INTO design.design_snapshot (id, draft_id, checksum, artifact_url, confirmed_at, created_at, artifact_manifest,
                                    print_method_code, print_layout, colour_count, plate_count, print_rule)
VALUES (md5('qasc:snap')::uuid, md5('qasc:draft')::uuid, repeat('d', 64), 'https://example.com/d.pdf', NOW(), NOW(),
        '[]'::jsonb, 'SCREEN', 'ONE_SIDE', 2, 2,
        product.effective_print_rule(md5('demo:wf02:template:LY-GIAY-DEMO-12OZ')::uuid, 'SCREEN', 'ONE_SIDE'));
INSERT INTO product.customer_skus (id, product_id, sku, name, status, version, created_at, customer_id,
                                  design_snapshot_id, variant_id)
VALUES (md5('qasc:own')::uuid, md5('qasc:product')::uuid, 'QA-SC-OWN', 'QA ly in logo', 'ACTIVE', 0, NOW(),
        md5('qasc:customer')::uuid, md5('qasc:snap')::uuid, md5('qasc:blank')::uuid);
INSERT INTO inventory.uom_conversions (id, variant_id, unit_of_measure, factor, active, version, created_at)
VALUES (md5('qasc:carton')::uuid, md5('qasc:blank')::uuid, 'CARTON', 50, TRUE, 0, NOW());
INSERT INTO ordering.customer_order (id, order_number, customer_id, request_id, status, total_amount, tax_amount,
                                     currency, placed_at, created_at)
VALUES (md5('qasc:order')::uuid, 'SO-QA-SC', md5('qasc:customer')::uuid, gen_random_uuid(), 'DRAFT', 2200000, 200000,
        'VND', NOW(), NOW());
INSERT INTO ordering.order_line (id, order_id, sku, quantity, unit_price, currency, uom_conversion_id, cartons,
                                 units_per_carton, tax_rate, tax_amount)
VALUES (md5('qasc:line')::uuid, md5('qasc:order')::uuid, 'QA-SC-OWN', 1000, 2000, 'VND', md5('qasc:carton')::uuid, 20,
        50, 10, 200000);

CREATE TEMP TABLE qasc_people AS
SELECT (SELECT id FROM identity.app_user ORDER BY id LIMIT 1) AS account;

INSERT INTO ordering.sales_contract (id, contract_number, order_id, status, seller_name, seller_tax_code,
    seller_address, seller_representative, seller_representative_title, buyer_name, buyer_address,
    buyer_representative, buyer_representative_title, free_sample_rounds, drawn_up_by)
VALUES (md5('qasc:contract')::uuid, 'HD-QA-SC-1', md5('qasc:order')::uuid, 'DRAFT', 'Seller', '0101', 'A St', 'Ms A',
        'Director', 'Buyer', '1 Le Loi', 'Tran Van B', 'Director', 2, (SELECT account FROM qasc_people));

INSERT INTO ordering.delivery_batch (id, contract_id, seq, window_start, window_end)
VALUES (md5('qasc:b1')::uuid, md5('qasc:contract')::uuid, 1, CURRENT_DATE + 30, CURRENT_DATE + 32);
INSERT INTO ordering.delivery_batch_line (id, delivery_batch_id, order_line_id, cartons)
VALUES (md5('qasc:b1l')::uuid, md5('qasc:b1')::uuid, md5('qasc:line')::uuid, 20);
INSERT INTO ordering.contract_payment_installment (id, contract_id, seq, name, milestone, percent, amount, due_days)
VALUES (md5('qasc:i1')::uuid, md5('qasc:contract')::uuid, 1, 'On signing', 'ON_SIGNING', 100, 2200000, 0);

\echo '--- SC: the stamped copy'
SELECT pg_temp.expect_ok('SC1 a copy of a revision', $q$
    INSERT INTO ordering.sales_contract_signed_copy (contract_id, revision, file_key, sha256)
    VALUES (md5('qasc:contract')::uuid, 1, 'documents/qa/copy-1.pdf', repeat('a', 64)) $q$);
SELECT pg_temp.expect_fail('SC2 a second copy of the same revision', $q$
    INSERT INTO ordering.sales_contract_signed_copy (contract_id, revision, file_key, sha256)
    VALUES (md5('qasc:contract')::uuid, 1, 'documents/qa/copy-2.pdf', repeat('b', 64)) $q$);
SELECT pg_temp.expect_fail('SC3 two copies naming one file', $q$
    INSERT INTO ordering.sales_contract_signed_copy (contract_id, revision, file_key, sha256)
    VALUES (md5('qasc:contract')::uuid, 2, 'documents/qa/copy-1.pdf', repeat('b', 64)) $q$);
SELECT pg_temp.expect_fail('SC4 a revision below 1', $q$
    INSERT INTO ordering.sales_contract_signed_copy (contract_id, revision, file_key, sha256)
    VALUES (md5('qasc:contract')::uuid, 0, 'documents/qa/copy-0.pdf', repeat('b', 64)) $q$);
SELECT pg_temp.expect_fail('SC5 a blank file key', $q$
    INSERT INTO ordering.sales_contract_signed_copy (contract_id, revision, file_key, sha256)
    VALUES (md5('qasc:contract')::uuid, 3, '  ', repeat('b', 64)) $q$);
SELECT pg_temp.expect_fail('SC6 a copy of no contract', $q$
    INSERT INTO ordering.sales_contract_signed_copy (contract_id, revision, file_key, sha256)
    VALUES (gen_random_uuid(), 1, 'documents/qa/copy-x.pdf', repeat('b', 64)) $q$);
SELECT pg_temp.expect_fail('SC7 the file of a copy never moves', $q$
    UPDATE ordering.sales_contract_signed_copy SET file_key = 'documents/qa/other.pdf'
     WHERE contract_id = md5('qasc:contract')::uuid $q$);
SELECT pg_temp.expect_ok('SC8 a copy may be deleted, to be made again', $q$
    DELETE FROM ordering.sales_contract_signed_copy WHERE contract_id = md5('qasc:contract')::uuid $q$);
SELECT pg_temp.expect_ok('SC9 made again after it', $q$
    INSERT INTO ordering.sales_contract_signed_copy (contract_id, revision, file_key, sha256)
    VALUES (md5('qasc:contract')::uuid, 1, 'documents/qa/copy-3.pdf', repeat('b', 64)) $q$);
SELECT pg_temp.expect_fail('SC11 a copy without its digest', $q$
    INSERT INTO ordering.sales_contract_signed_copy (contract_id, revision, file_key)
    VALUES (md5('qasc:contract')::uuid, 4, 'documents/qa/copy-4.pdf') $q$);
SELECT pg_temp.expect_fail('SC12 a digest without a copy', $q$
    INSERT INTO ordering.sales_contract_signed_copy (contract_id, revision, sha256)
    VALUES (md5('qasc:contract')::uuid, 4, repeat('c', 64)) $q$);
SELECT pg_temp.expect_fail('SC13 a digest that is not lower-case SHA-256 hex', $q$
    INSERT INTO ordering.sales_contract_signed_copy (contract_id, revision, file_key, sha256)
    VALUES (md5('qasc:contract')::uuid, 4, 'documents/qa/copy-4.pdf', repeat('C', 64)) $q$);
SELECT pg_temp.expect_ok('SC14 a revision that gets no copy: neither file nor digest', $q$
    INSERT INTO ordering.sales_contract_signed_copy (contract_id, revision)
    VALUES (md5('qasc:contract')::uuid, 5) $q$);
SELECT pg_temp.expect_fail('SC15 "no copy" is not turned into a copy afterwards', $q$
    UPDATE ordering.sales_contract_signed_copy SET file_key = 'documents/qa/copy-5.pdf', sha256 = repeat('d', 64)
     WHERE contract_id = md5('qasc:contract')::uuid AND revision = 5 $q$);
SELECT pg_temp.expect_true('SC10 a copy leaves with its contract',
    EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'fk_sales_contract_signed_copy_contract'
                                          AND contype = 'f' AND confdeltype = 'c'));

ROLLBACK;
