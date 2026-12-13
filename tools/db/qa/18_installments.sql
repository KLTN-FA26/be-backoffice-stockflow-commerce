-- =============================================================================
-- Adversarial checks + happy paths: a signed contract's installments and the payment receipts that pay them
-- (V20261108002400, team plan 4B-6; kltn-docs 15 §4.1-§4.4, §5.1, §5.3, BR-03..BR-05). Needs the demo seed. Rolled
-- back at the end.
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
        -- Deferred constraints and constraint triggers fire here, still inside the sub-transaction.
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
END $$;

CREATE FUNCTION pg_temp.expect_true(label TEXT, condition BOOLEAN) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF condition IS NOT TRUE THEN
        RAISE EXCEPTION 'FAIL  %', label;
    END IF;
    RAISE NOTICE 'ok    %', label;
END $$;

-- Fixtures: the first customer's own SKU in cartons of 50; an order of 20 cartons at 2,000 a piece with 10% VAT -
-- 2,200,000 with tax - whose contract, in two batches of 10 cartons, pays half on signing (due 3 days later) and half
-- before the second batch is handed over. Signed five days ago.
INSERT INTO product.products (id, code, name, status, kind, tax_class, version, created_at)
VALUES (md5('qa18:product')::uuid, 'QADOT', 'QA ly dot', 'DRAFT', 'CUSTOMIZABLE', 'STANDARD', 0, NOW());
INSERT INTO product.variants (id, product_id, sku, name, status, is_default, attribute_signature, position, version,
                              created_at)
VALUES (md5('qa18:blank')::uuid, md5('qa18:product')::uuid, 'QA-DOT-BLANK', 'QA ly', 'DRAFT', TRUE, 'DEFAULT', 0, 0,
        NOW());
INSERT INTO design.design_draft (id, customer_id, product_id, status, created_at, current_artifacts, project_id)
SELECT md5('qa18:draft')::uuid, c.id, md5('qa18:product')::uuid, 'DRAFT', NOW(), '{}'::jsonb, pg_temp.qa_design_project(c.id)
  FROM customer.customer c ORDER BY c.id LIMIT 1;
INSERT INTO design.design_snapshot (id, draft_id, checksum, artifact_url, confirmed_at, created_at, artifact_manifest,
                                    print_method_code, print_layout, colour_count, plate_count, print_rule)
VALUES (md5('qa18:snap')::uuid, md5('qa18:draft')::uuid, repeat('b', 64), 'https://example.com/b.pdf', NOW(), NOW(),
        '[]'::jsonb, 'SCREEN', 'ONE_SIDE', 2, 2,
        product.effective_print_rule(md5('demo:wf02:template:LY-GIAY-DEMO-12OZ')::uuid, 'SCREEN', 'ONE_SIDE'));
INSERT INTO product.customer_skus (id, product_id, sku, name, status, version, created_at, customer_id,
                                  design_snapshot_id, variant_id)
SELECT md5('qa18:own')::uuid, md5('qa18:product')::uuid, 'QA-DOT-OWN', 'QA ly in logo', 'ACTIVE', 0, NOW(),
       c.id, md5('qa18:snap')::uuid, md5('qa18:blank')::uuid
  FROM customer.customer c ORDER BY c.id LIMIT 1;
INSERT INTO inventory.uom_conversions (id, variant_id, unit_of_measure, factor, active,
                                       version, created_at)
SELECT md5('qa18:carton')::uuid, i.variant_id, 'CARTON', 50, TRUE, 0, NOW()
  FROM product.customer_skus i WHERE i.sku = 'QA-DOT-OWN';
INSERT INTO ordering.customer_order (id, order_number, customer_id, request_id, status, total_amount, tax_amount,
                                     currency, placed_at, created_at)
SELECT md5('qa18:order')::uuid, 'SO-QA-DOT', c.id, gen_random_uuid(), 'DRAFT', 2200000, 200000, 'VND', NOW(), NOW()
  FROM customer.customer c ORDER BY c.id LIMIT 1;
INSERT INTO ordering.order_line (id, order_id, sku, quantity, unit_price, currency, uom_conversion_id, cartons,
                                 units_per_carton, tax_rate, tax_amount)
VALUES (md5('qa18:line')::uuid, md5('qa18:order')::uuid, 'QA-DOT-OWN', 1000, 2000, 'VND', md5('qa18:carton')::uuid, 20,
        50, 10, 200000);
INSERT INTO ordering.sales_contract (id, contract_number, order_id, status, seller_name, seller_tax_code, seller_address,
                                     seller_representative, seller_representative_title, buyer_name, buyer_address,
                                     buyer_representative, buyer_representative_title, free_sample_rounds)
VALUES (md5('qa18:contract')::uuid, 'HD-QA-DOT-1', md5('qa18:order')::uuid, 'DRAFT', 'Seller', '0101', 'A St', 'Ms A',
        'Director', 'Buyer', '1 Le Loi', 'Tran Van B', 'Director', 2);
INSERT INTO ordering.delivery_batch (id, contract_id, seq, window_start, window_end)
VALUES (md5('qa18:b1')::uuid, md5('qa18:contract')::uuid, 1, CURRENT_DATE + 30, CURRENT_DATE + 32),
       (md5('qa18:b2')::uuid, md5('qa18:contract')::uuid, 2, CURRENT_DATE + 44, CURRENT_DATE + 44);
INSERT INTO ordering.delivery_batch_line (id, delivery_batch_id, order_line_id, cartons)
VALUES (gen_random_uuid(), md5('qa18:b1')::uuid, md5('qa18:line')::uuid, 10),
       (gen_random_uuid(), md5('qa18:b2')::uuid, md5('qa18:line')::uuid, 10);
INSERT INTO ordering.contract_payment_installment (id, contract_id, seq, name, milestone, percent, amount, due_days,
                                                   delivery_batch_id)
VALUES (md5('qa18:i1')::uuid, md5('qa18:contract')::uuid, 1, 'On signing', 'ON_SIGNING', 50, 1100000, 3, NULL),
       (md5('qa18:i2')::uuid, md5('qa18:contract')::uuid, 2, 'Batch 2', 'BEFORE_DELIVERY', 50, 1100000, NULL,
        md5('qa18:b2')::uuid);
SET CONSTRAINTS ALL IMMEDIATE;
SET CONSTRAINTS ALL DEFERRED;

\echo '--- installments come with the signature (15 §4.1 step 1)'
SELECT pg_temp.expect_fail('IN1 an installment of a contract not yet signed', $q$
    INSERT INTO payment.installment (id, contract_id, contract_installment_id, order_id, customer_id, contract_number,
        order_number, seq, name, milestone, amount, currency, due_days, status)
    SELECT gen_random_uuid(), md5('qa18:contract')::uuid, md5('qa18:i1')::uuid, o.id, o.customer_id, 'HD-QA-DOT-1',
           'SO-QA-DOT', 1, 'On signing', 'ON_SIGNING', 1100000, 'VND', 3, 'NOT_DUE'
      FROM ordering.customer_order o WHERE o.id = md5('qa18:order')::uuid $q$);
UPDATE ordering.sales_contract SET status = 'SENT', sent_at = NOW() - INTERVAL '6 days',
       sent_by = md5('demo:user:editor')::uuid, sent_document_key = 'documents/hd-qa-dot-1.pdf'
 WHERE id = md5('qa18:contract')::uuid;
UPDATE ordering.customer_order SET status = 'PENDING_CONTRACT' WHERE id = md5('qa18:order')::uuid;
SET CONSTRAINTS ALL IMMEDIATE;
SET CONSTRAINTS ALL DEFERRED;
UPDATE ordering.sales_contract SET status = 'SIGNED', signed_at = NOW(), signed_by = md5('demo:user:editor')::uuid,
       signed_on = CURRENT_DATE - 5, signed_file_key = 'documents/s.pdf', signed_file_name = 's.pdf'
 WHERE id = md5('qa18:contract')::uuid;
UPDATE ordering.customer_order SET status = 'PENDING_PAYMENT', contract_signed_at = NOW()
 WHERE id = md5('qa18:order')::uuid;
SET CONSTRAINTS ALL IMMEDIATE;
SET CONSTRAINTS ALL DEFERRED;

SELECT pg_temp.expect_fail('IN2 an installment that is not its plan row as signed (14 BR-14)', $q$
    INSERT INTO payment.installment (id, contract_id, contract_installment_id, order_id, customer_id, contract_number,
        order_number, seq, name, milestone, amount, currency, due_days, reached_at, due_date, status)
    SELECT gen_random_uuid(), md5('qa18:contract')::uuid, md5('qa18:i1')::uuid, o.id, o.customer_id, 'HD-QA-DOT-1',
           'SO-QA-DOT', 1, 'On signing', 'ON_SIGNING', 1000000, 'VND', 3, NOW(), CURRENT_DATE - 2, 'DUE'
      FROM ordering.customer_order o WHERE o.id = md5('qa18:order')::uuid $q$);
SELECT pg_temp.expect_fail('IN3 due without its due day', $q$
    INSERT INTO payment.installment (id, contract_id, contract_installment_id, order_id, customer_id, contract_number,
        order_number, seq, name, milestone, amount, currency, due_days, reached_at, status)
    SELECT gen_random_uuid(), md5('qa18:contract')::uuid, md5('qa18:i1')::uuid, o.id, o.customer_id, 'HD-QA-DOT-1',
           'SO-QA-DOT', 1, 'On signing', 'ON_SIGNING', 1100000, 'VND', 3, NOW(), 'DUE'
      FROM ordering.customer_order o WHERE o.id = md5('qa18:order')::uuid $q$);
SELECT pg_temp.expect_fail('IN4 paid before delivery with a due day (BR-08: it blocks the handover instead)', $q$
    INSERT INTO payment.installment (id, contract_id, contract_installment_id, order_id, customer_id, contract_number,
        order_number, seq, name, milestone, delivery_batch_id, delivery_batch_seq, amount, currency, reached_at,
        due_date, status)
    SELECT gen_random_uuid(), md5('qa18:contract')::uuid, md5('qa18:i2')::uuid, o.id, o.customer_id, 'HD-QA-DOT-1',
           'SO-QA-DOT', 2, 'Batch 2', 'BEFORE_DELIVERY', md5('qa18:b2')::uuid, 2, 1100000, 'VND', NOW(), CURRENT_DATE,
           'DUE'
      FROM ordering.customer_order o WHERE o.id = md5('qa18:order')::uuid $q$);
SELECT pg_temp.expect_ok('IN5 the signed plan''s installments: the one on signing due, the other waiting', $q$
    INSERT INTO payment.installment (id, contract_id, contract_installment_id, order_id, customer_id, contract_number,
        order_number, seq, name, milestone, delivery_batch_id, delivery_batch_seq, amount, currency, due_days,
        reached_at, due_date, status)
    SELECT md5('qa18:n1')::uuid, md5('qa18:contract')::uuid, md5('qa18:i1')::uuid, o.id, o.customer_id,
           'HD-QA-DOT-1', 'SO-QA-DOT', 1, 'On signing', 'ON_SIGNING', NULL, NULL, 1100000, 'VND', 3, NOW(),
           CURRENT_DATE - 2, 'DUE'
      FROM ordering.customer_order o WHERE o.id = md5('qa18:order')::uuid
    UNION ALL
    SELECT md5('qa18:n2')::uuid, md5('qa18:contract')::uuid, md5('qa18:i2')::uuid, o.id, o.customer_id,
           'HD-QA-DOT-1', 'SO-QA-DOT', 2, 'Batch 2', 'BEFORE_DELIVERY', md5('qa18:b2')::uuid, 2, 1100000, 'VND', NULL,
           NULL, NULL, 'NOT_DUE'
      FROM ordering.customer_order o WHERE o.id = md5('qa18:order')::uuid $q$);
SELECT pg_temp.expect_fail('IN6 a plan row opened twice', $q$
    INSERT INTO payment.installment (id, contract_id, contract_installment_id, order_id, customer_id, contract_number,
        order_number, seq, name, milestone, amount, currency, due_days, reached_at, due_date, status)
    SELECT gen_random_uuid(), md5('qa18:contract')::uuid, md5('qa18:i1')::uuid, o.id, o.customer_id, 'HD-QA-DOT-1',
           'SO-QA-DOT', 1, 'On signing', 'ON_SIGNING', 1100000, 'VND', 3, NOW(), CURRENT_DATE - 2, 'DUE'
      FROM ordering.customer_order o WHERE o.id = md5('qa18:order')::uuid $q$);

\echo '--- what an installment is never changes (15 §5.1)'
SELECT pg_temp.expect_fail('IN7 its amount changed', $q$
    UPDATE payment.installment SET amount = 1000000 WHERE id = md5('qa18:n1')::uuid $q$);
SELECT pg_temp.expect_fail('IN8 its milestone moved once it came', $q$
    UPDATE payment.installment SET reached_at = NOW() - INTERVAL '1 day', due_date = CURRENT_DATE + 10
     WHERE id = md5('qa18:n1')::uuid $q$);
SELECT pg_temp.expect_fail('IN9 PAID with nothing paid', $q$
    UPDATE payment.installment SET status = 'PAID', paid_at = NOW() WHERE id = md5('qa18:n1')::uuid $q$);
SELECT pg_temp.expect_fail('IN10 paid without a receipt (check_installment_paid)', $q$
    UPDATE payment.installment SET paid_amount = 100000, status = 'PARTIALLY_PAID' WHERE id = md5('qa18:n1')::uuid $q$);
SELECT pg_temp.expect_fail('IN11 deleted', $q$
    DELETE FROM payment.installment WHERE id = md5('qa18:n2')::uuid $q$);

\echo '--- overdue is a flag, not a status (15 §4.1 step 4; V20261121000100)'
SELECT pg_temp.expect_true('IN12 past its due day and unpaid: overdue by its due day, its status still DUE',
    (SELECT payment.installment_is_overdue(due_date, status) AND status = 'DUE'
       FROM payment.installment WHERE id = md5('qa18:n1')::uuid));
SELECT pg_temp.expect_true('IN12a the one before delivery has no due day and is never overdue',
    (SELECT due_date IS NULL AND NOT payment.installment_is_overdue(due_date, status)
       FROM payment.installment WHERE id = md5('qa18:n2')::uuid));
SELECT pg_temp.expect_fail('IN13 OVERDUE written as a status', $q$
    UPDATE payment.installment SET status = 'OVERDUE' WHERE id = md5('qa18:n1')::uuid $q$);

\echo '--- receipts (15 §4.2, BR-03..BR-05)'
SELECT pg_temp.expect_fail('IN14 a receipt with no line', $q$
    INSERT INTO payment.payment_receipt (id, customer_id, reference, received_on, amount, currency, status, recorded_by,
                                         recorded_at)
    SELECT gen_random_uuid(), c.customer_id, 'FT-QA18-0', CURRENT_DATE, 100000, 'VND', 'RECORDED',
           md5('demo:user:editor')::uuid, NOW()
      FROM ordering.customer_order c WHERE c.id = md5('qa18:order')::uuid $q$);
SELECT pg_temp.expect_fail('IN15 a receipt its lines do not add up to', $q$
    INSERT INTO payment.payment_receipt (id, customer_id, reference, received_on, amount, currency, status, recorded_by,
                                         recorded_at)
    SELECT md5('qa18:r0')::uuid, c.customer_id, 'FT-QA18-0', CURRENT_DATE, 500000, 'VND', 'RECORDED',
           md5('demo:user:editor')::uuid, NOW()
      FROM ordering.customer_order c WHERE c.id = md5('qa18:order')::uuid;
    INSERT INTO payment.payment_receipt_line (id, receipt_id, installment_id, amount)
    VALUES (gen_random_uuid(), md5('qa18:r0')::uuid, md5('qa18:n1')::uuid, 400000);
    UPDATE payment.installment SET paid_amount = 400000 WHERE id = md5('qa18:n1')::uuid $q$);
SELECT pg_temp.expect_fail('IN16 money received on a day after it was recorded', $q$
    INSERT INTO payment.payment_receipt (id, customer_id, reference, received_on, amount, currency, status, recorded_by,
                                         recorded_at)
    SELECT gen_random_uuid(), c.customer_id, 'FT-QA18-0', CURRENT_DATE + 2, 400000, 'VND', 'RECORDED',
           md5('demo:user:editor')::uuid, NOW()
      FROM ordering.customer_order c WHERE c.id = md5('qa18:order')::uuid $q$);
INSERT INTO customer.customer (id, full_name, email, status, version, created_at)
VALUES (md5('qa18:other')::uuid, 'QA cong ty khac', 'qa18-other@example.com', 'ACTIVE', 0, NOW());
SELECT pg_temp.expect_fail('IN17 another customer''s installment (BR-05)', $q$
    INSERT INTO payment.payment_receipt (id, customer_id, reference, received_on, amount, currency, status, recorded_by,
                                         recorded_at)
    VALUES (md5('qa18:rx')::uuid, md5('qa18:other')::uuid, 'FT-QA18-X', CURRENT_DATE, 400000, 'VND', 'RECORDED',
            md5('demo:user:editor')::uuid, NOW());
    INSERT INTO payment.payment_receipt_line (id, receipt_id, installment_id, amount)
    VALUES (gen_random_uuid(), md5('qa18:rx')::uuid, md5('qa18:n1')::uuid, 400000);
    UPDATE payment.installment SET paid_amount = 400000 WHERE id = md5('qa18:n1')::uuid $q$);
SELECT pg_temp.expect_ok('IN18 part of the overdue installment paid: PARTIALLY_PAID, the status says the money', $q$
    INSERT INTO payment.payment_receipt (id, customer_id, reference, received_on, amount, currency, status, recorded_by,
                                         recorded_at)
    SELECT md5('qa18:r1')::uuid, c.customer_id, 'FT-QA18-1', CURRENT_DATE, 400000, 'VND', 'RECORDED',
           md5('demo:user:editor')::uuid, NOW()
      FROM ordering.customer_order c WHERE c.id = md5('qa18:order')::uuid;
    INSERT INTO payment.payment_receipt_line (id, receipt_id, installment_id, amount)
    VALUES (gen_random_uuid(), md5('qa18:r1')::uuid, md5('qa18:n1')::uuid, 400000);
    UPDATE payment.installment SET paid_amount = 400000, status = 'PARTIALLY_PAID'
     WHERE id = md5('qa18:n1')::uuid $q$);
SELECT pg_temp.expect_true('IN18a and still overdue for what is left',
    (SELECT payment.installment_is_overdue(due_date, status) FROM payment.installment WHERE id = md5('qa18:n1')::uuid));
SELECT pg_temp.expect_fail('IN19 the same statement line recorded on a second live receipt (BR-03)', $q$
    INSERT INTO payment.payment_receipt (id, customer_id, reference, received_on, amount, currency, status, recorded_by,
                                         recorded_at)
    SELECT md5('qa18:r2')::uuid, c.customer_id, 'FT-QA18-1', CURRENT_DATE, 100000, 'VND', 'RECORDED',
           md5('demo:user:editor')::uuid, NOW()
      FROM ordering.customer_order c WHERE c.id = md5('qa18:order')::uuid;
    INSERT INTO payment.payment_receipt_line (id, receipt_id, installment_id, amount)
    VALUES (gen_random_uuid(), md5('qa18:r2')::uuid, md5('qa18:n2')::uuid, 100000);
    UPDATE payment.installment SET paid_amount = 100000, status = 'PARTIALLY_PAID'
     WHERE id = md5('qa18:n2')::uuid $q$);
SELECT pg_temp.expect_fail('IN19b the same statement line typed in lower case and with spaces (BR-03, V20261124000200)', $q$
    INSERT INTO payment.payment_receipt (id, customer_id, reference, received_on, amount, currency, status, recorded_by,
                                         recorded_at)
    SELECT md5('qa18:r2b')::uuid, c.customer_id, 'ft-qa18 -1', CURRENT_DATE, 100000, 'VND', 'RECORDED',
           md5('demo:user:editor')::uuid, NOW()
      FROM ordering.customer_order c WHERE c.id = md5('qa18:order')::uuid;
    INSERT INTO payment.payment_receipt_line (id, receipt_id, installment_id, amount)
    VALUES (gen_random_uuid(), md5('qa18:r2b')::uuid, md5('qa18:n2')::uuid, 100000);
    UPDATE payment.installment SET paid_amount = 100000, status = 'PARTIALLY_PAID'
     WHERE id = md5('qa18:n2')::uuid $q$);
SELECT pg_temp.expect_true('IN19c the reference is compared upper case without whitespace, kept as typed',
    (SELECT reference_normalized = 'FT-QA18-1' FROM payment.payment_receipt WHERE id = md5('qa18:r1')::uuid));
SELECT pg_temp.expect_fail('IN19d the normalised reference written by hand', $q$
    UPDATE payment.payment_receipt SET reference_normalized = 'X' WHERE id = md5('qa18:r1')::uuid $q$);
SELECT pg_temp.expect_fail('IN20 more paid than owed, nothing left over (BR-05)', $q$
    INSERT INTO payment.payment_receipt (id, customer_id, reference, received_on, amount, currency, status, recorded_by,
                                         recorded_at)
    SELECT md5('qa18:r3')::uuid, c.customer_id, 'FT-QA18-3', CURRENT_DATE, 800000, 'VND', 'RECORDED',
           md5('demo:user:editor')::uuid, NOW()
      FROM ordering.customer_order c WHERE c.id = md5('qa18:order')::uuid;
    INSERT INTO payment.payment_receipt_line (id, receipt_id, installment_id, amount)
    VALUES (gen_random_uuid(), md5('qa18:r3')::uuid, md5('qa18:n1')::uuid, 800000);
    UPDATE payment.installment SET paid_amount = 1200000 WHERE id = md5('qa18:n1')::uuid $q$);
SELECT pg_temp.expect_fail('IN21 a receipt edited (BR-04)', $q$
    UPDATE payment.payment_receipt SET reference = 'FT-QA18-9' WHERE id = md5('qa18:r1')::uuid $q$);
SELECT pg_temp.expect_fail('IN22 a receipt deleted (BR-04)', $q$
    DELETE FROM payment.payment_receipt WHERE id = md5('qa18:r1')::uuid $q$);
SELECT pg_temp.expect_fail('IN23 a receipt''s line taken off (BR-04)', $q$
    DELETE FROM payment.payment_receipt_line WHERE receipt_id = md5('qa18:r1')::uuid $q$);

\echo '--- a receipt voided (15 §4.4, BR-04)'
SELECT pg_temp.expect_fail('IN24 voided without saying why', $q$
    UPDATE payment.payment_receipt SET status = 'VOIDED', voided_at = NOW(), voided_by = md5('demo:user:editor')::uuid
     WHERE id = md5('qa18:r1')::uuid $q$);
SELECT pg_temp.expect_fail('IN25 voided while its installment still counts its money', $q$
    UPDATE payment.payment_receipt SET status = 'VOIDED', voided_at = NOW(), voided_by = md5('demo:user:editor')::uuid,
           void_reason = 'wrong customer'
     WHERE id = md5('qa18:r1')::uuid $q$);
SELECT pg_temp.expect_ok('IN26 voided, its installment put back: DUE again, and overdue by its due day', $q$
    UPDATE payment.payment_receipt SET status = 'VOIDED', voided_at = NOW(), voided_by = md5('demo:user:editor')::uuid,
           void_reason = 'wrong customer'
     WHERE id = md5('qa18:r1')::uuid;
    UPDATE payment.installment SET paid_amount = 0, status = 'DUE' WHERE id = md5('qa18:n1')::uuid $q$);
SELECT pg_temp.expect_fail('IN27 a voided receipt brought back', $q$
    UPDATE payment.payment_receipt SET status = 'RECORDED', voided_at = NULL, voided_by = NULL, void_reason = NULL
     WHERE id = md5('qa18:r1')::uuid $q$);
SELECT pg_temp.expect_ok('IN28 the statement line recorded again on the right receipt: the installment paid', $q$
    INSERT INTO payment.payment_receipt (id, customer_id, reference, received_on, amount, currency, status, recorded_by,
                                         recorded_at)
    SELECT md5('qa18:r4')::uuid, c.customer_id, 'FT-QA18-1', CURRENT_DATE, 1500000, 'VND', 'RECORDED',
           md5('demo:user:editor')::uuid, NOW()
      FROM ordering.customer_order c WHERE c.id = md5('qa18:order')::uuid;
    INSERT INTO payment.payment_receipt_line (id, receipt_id, installment_id, amount)
    VALUES (gen_random_uuid(), md5('qa18:r4')::uuid, md5('qa18:n1')::uuid, 1100000),
           (gen_random_uuid(), md5('qa18:r4')::uuid, md5('qa18:n2')::uuid, 400000);
    UPDATE payment.installment SET paid_amount = 1100000, status = 'PAID', paid_at = NOW()
     WHERE id = md5('qa18:n1')::uuid;
    UPDATE payment.installment SET paid_amount = 400000, status = 'PARTIALLY_PAID'
     WHERE id = md5('qa18:n2')::uuid $q$);
SELECT pg_temp.expect_true('IN28a the paid and the receipts agree',
    (SELECT paid_amount FROM payment.installment WHERE id = md5('qa18:n1')::uuid) = 1100000
    AND (SELECT status FROM payment.installment WHERE id = md5('qa18:n2')::uuid) = 'PARTIALLY_PAID');

\echo '--- the status machine, edge by edge (15 §5.1; payment.check_installment_transition, V20261121000100)'
-- Five statuses give twenty pairs: the trigger allows 14 and refuses 6. Each is tried once, from a state built for it
-- and undone afterwards, so the edges do not depend on one another and the sections below start from where IN28 left
-- the two installments: the one on signing (its milestone came) PAID, the one before delivery (its milestone not yet)
-- PARTIALLY_PAID. NOT_DUE and PARTIALLY_PAID have no refused target: each may become any of the other four.
CREATE FUNCTION pg_temp.qa18_receipt(key TEXT, installment_key TEXT, paid NUMERIC) RETURNS void LANGUAGE sql AS $$
    INSERT INTO payment.payment_receipt (id, customer_id, reference, received_on, amount, currency, status, recorded_by,
                                         recorded_at)
    SELECT md5('qa18:edge:' || key)::uuid, o.customer_id, 'FT-QA18-E-' || key, CURRENT_DATE, paid, 'VND', 'RECORDED',
           md5('demo:user:editor')::uuid, NOW()
      FROM ordering.customer_order o WHERE o.id = md5('qa18:order')::uuid;
    INSERT INTO payment.payment_receipt_line (id, receipt_id, installment_id, amount)
    VALUES (gen_random_uuid(), md5('qa18:edge:' || key)::uuid, md5('qa18:' || installment_key)::uuid, paid);
$$;
CREATE FUNCTION pg_temp.qa18_void(receipt UUID) RETURNS void LANGUAGE sql AS $$
    UPDATE payment.payment_receipt SET status = 'VOIDED', voided_at = NOW(), voided_by = md5('demo:user:editor')::uuid,
           void_reason = 'qa: wrong customer'
     WHERE id = receipt;
$$;

-- The edge is taken inside a sub-transaction that is always rolled back: a private SQLSTATE carries "it worked" out.
-- Anything else that goes wrong - the setup, the wrong starting status, the edge refused - fails the script.
CREATE FUNCTION pg_temp.expect_edge(label TEXT, target UUID, from_status TEXT, to_status TEXT, setup TEXT,
                                    step TEXT) RETURNS void LANGUAGE plpgsql AS $$
DECLARE
    found TEXT;
BEGIN
    BEGIN
        IF setup <> '' THEN
            EXECUTE setup;
            SET CONSTRAINTS ALL IMMEDIATE;
            SET CONSTRAINTS ALL DEFERRED;
        END IF;
        SELECT status INTO found FROM payment.installment WHERE id = target;
        IF found IS DISTINCT FROM from_status THEN
            RAISE EXCEPTION 'FAIL  %: the setup left it %, not %', label, found, from_status;
        END IF;
        EXECUTE step;
        SET CONSTRAINTS ALL IMMEDIATE;
        SET CONSTRAINTS ALL DEFERRED;
        SELECT status INTO found FROM payment.installment WHERE id = target;
        IF found IS DISTINCT FROM to_status THEN
            RAISE EXCEPTION 'FAIL  %: it ended %, not %', label, found, to_status;
        END IF;
        RAISE EXCEPTION USING ERRCODE = 'QA018', MESSAGE = 'undo';
    EXCEPTION WHEN SQLSTATE 'QA018' THEN
        NULL;
    END;
    RAISE NOTICE 'ok    %  [% -> %]', label, from_status, to_status;
END $$;

-- A refused edge must be refused by the transition trigger and for the reason given: a status-facts CHECK refusing the
-- same statement would hide a missing edge rule. Rolled back like expect_edge.
CREATE FUNCTION pg_temp.expect_no_edge(label TEXT, setup TEXT, step TEXT, reason TEXT) RETURNS void
    LANGUAGE plpgsql AS $$
DECLARE
    said TEXT;
BEGIN
    BEGIN
        IF setup <> '' THEN
            EXECUTE setup;
            SET CONSTRAINTS ALL IMMEDIATE;
            SET CONSTRAINTS ALL DEFERRED;
        END IF;
        BEGIN
            EXECUTE step;
            SET CONSTRAINTS ALL IMMEDIATE;
            SET CONSTRAINTS ALL DEFERRED;
        EXCEPTION WHEN OTHERS THEN
            said := SQLERRM;
        END;
        RAISE EXCEPTION USING ERRCODE = 'QA018', MESSAGE = COALESCE(said, 'accepted');
    EXCEPTION WHEN SQLSTATE 'QA018' THEN
        said := SQLERRM;
    END;
    IF said = 'accepted' THEN
        RAISE EXCEPTION 'FAIL  %: the database accepted it', label;
    END IF;
    IF position(reason IN said) = 0 THEN
        RAISE EXCEPTION 'FAIL  %: refused, but not by the edge rule: %', label, said;
    END IF;
    RAISE NOTICE 'ok    %  [%]', label, left(said, 110);
END $$;

-- The receipt of IN28 voided and both installments put back: the one on signing DUE, the one before delivery NOT_DUE.
\set unpaid 'SELECT pg_temp.qa18_void(md5(''qa18:r4'')::uuid); UPDATE payment.installment SET paid_amount = 0, status = ''DUE'', paid_at = NULL WHERE id = md5(''qa18:n1'')::uuid; UPDATE payment.installment SET paid_amount = 0, status = ''NOT_DUE'' WHERE id = md5(''qa18:n2'')::uuid;'

SELECT pg_temp.expect_edge('TR1 its milestone comes', md5('qa18:n2')::uuid, 'NOT_DUE', 'DUE', :'unpaid', $q$
    UPDATE payment.installment SET status = 'DUE', reached_at = NOW() WHERE id = md5('qa18:n2')::uuid $q$);
SELECT pg_temp.expect_edge('TR2 paid in part before its milestone', md5('qa18:n2')::uuid, 'NOT_DUE', 'PARTIALLY_PAID',
    :'unpaid', $q$
    SELECT pg_temp.qa18_receipt('tr2', 'n2', 400000);
    UPDATE payment.installment SET paid_amount = 400000, status = 'PARTIALLY_PAID' WHERE id = md5('qa18:n2')::uuid $q$);
SELECT pg_temp.expect_edge('TR3 paid in full before its milestone', md5('qa18:n2')::uuid, 'NOT_DUE', 'PAID', :'unpaid',
    $q$
    SELECT pg_temp.qa18_receipt('tr3', 'n2', 1100000);
    UPDATE payment.installment SET paid_amount = 1100000, status = 'PAID', paid_at = NOW()
     WHERE id = md5('qa18:n2')::uuid $q$);
SELECT pg_temp.expect_edge('TR4 cancelled before its milestone', md5('qa18:n2')::uuid, 'NOT_DUE', 'CANCELLED', :'unpaid',
    $q$
    UPDATE payment.installment SET status = 'CANCELLED', cancelled_at = NOW() WHERE id = md5('qa18:n2')::uuid $q$);

SELECT pg_temp.expect_edge('TR5 a due installment paid in part', md5('qa18:n1')::uuid, 'DUE', 'PARTIALLY_PAID',
    :'unpaid', $q$
    SELECT pg_temp.qa18_receipt('tr5', 'n1', 400000);
    UPDATE payment.installment SET paid_amount = 400000, status = 'PARTIALLY_PAID' WHERE id = md5('qa18:n1')::uuid $q$);
SELECT pg_temp.expect_edge('TR6 a due installment paid in full', md5('qa18:n1')::uuid, 'DUE', 'PAID', :'unpaid', $q$
    SELECT pg_temp.qa18_receipt('tr6', 'n1', 1100000);
    UPDATE payment.installment SET paid_amount = 1100000, status = 'PAID', paid_at = NOW()
     WHERE id = md5('qa18:n1')::uuid $q$);
SELECT pg_temp.expect_edge('TR7 a due installment cancelled', md5('qa18:n1')::uuid, 'DUE', 'CANCELLED', :'unpaid', $q$
    UPDATE payment.installment SET status = 'CANCELLED', cancelled_at = NOW() WHERE id = md5('qa18:n1')::uuid $q$);

SELECT pg_temp.expect_edge('TR8 the rest paid', md5('qa18:n2')::uuid, 'PARTIALLY_PAID', 'PAID', '', $q$
    SELECT pg_temp.qa18_receipt('tr8', 'n2', 700000);
    UPDATE payment.installment SET paid_amount = 1100000, status = 'PAID', paid_at = NOW()
     WHERE id = md5('qa18:n2')::uuid $q$);
SELECT pg_temp.expect_edge('TR9 cancelled, keeping what it was paid', md5('qa18:n2')::uuid, 'PARTIALLY_PAID',
    'CANCELLED', '', $q$
    UPDATE payment.installment SET status = 'CANCELLED', cancelled_at = NOW() WHERE id = md5('qa18:n2')::uuid $q$);
SELECT pg_temp.expect_edge('TR10 its only receipt voided, its milestone come', md5('qa18:n1')::uuid, 'PARTIALLY_PAID',
    'DUE', :'unpaid' || $q$
    SELECT pg_temp.qa18_receipt('tr10', 'n1', 400000);
    UPDATE payment.installment SET paid_amount = 400000, status = 'PARTIALLY_PAID' WHERE id = md5('qa18:n1')::uuid $q$,
    $q$
    SELECT pg_temp.qa18_void(md5('qa18:edge:tr10')::uuid);
    UPDATE payment.installment SET paid_amount = 0, status = 'DUE' WHERE id = md5('qa18:n1')::uuid $q$);
SELECT pg_temp.expect_edge('TR11 its only receipt voided, its milestone not yet', md5('qa18:n2')::uuid,
    'PARTIALLY_PAID', 'NOT_DUE', '', :'unpaid');

SELECT pg_temp.expect_edge('TR12 one of its two receipts voided', md5('qa18:n1')::uuid, 'PAID', 'PARTIALLY_PAID',
    :'unpaid' || $q$
    SELECT pg_temp.qa18_receipt('tr12a', 'n1', 400000);
    SELECT pg_temp.qa18_receipt('tr12b', 'n1', 700000);
    UPDATE payment.installment SET paid_amount = 1100000, status = 'PAID', paid_at = NOW()
     WHERE id = md5('qa18:n1')::uuid $q$, $q$
    SELECT pg_temp.qa18_void(md5('qa18:edge:tr12b')::uuid);
    UPDATE payment.installment SET paid_amount = 400000, status = 'PARTIALLY_PAID', paid_at = NULL
     WHERE id = md5('qa18:n1')::uuid $q$);
SELECT pg_temp.expect_edge('TR13 the receipt that paid it voided, its milestone come', md5('qa18:n1')::uuid, 'PAID',
    'DUE', '', :'unpaid');
SELECT pg_temp.expect_edge('TR14 the receipt that paid it voided, its milestone not yet', md5('qa18:n2')::uuid, 'PAID',
    'NOT_DUE', :'unpaid' || $q$
    SELECT pg_temp.qa18_receipt('tr14', 'n2', 1100000);
    UPDATE payment.installment SET paid_amount = 1100000, status = 'PAID', paid_at = NOW()
     WHERE id = md5('qa18:n2')::uuid $q$, $q$
    SELECT pg_temp.qa18_void(md5('qa18:edge:tr14')::uuid);
    UPDATE payment.installment SET paid_amount = 0, status = 'NOT_DUE', paid_at = NULL
     WHERE id = md5('qa18:n2')::uuid $q$);

-- The six pairs that are not edges. The statements change the status alone (and the stamp the facts CHECK wants), so
-- the transition trigger - a BEFORE trigger - is what answers.
SELECT pg_temp.expect_no_edge('TR15 a milestone that came does not un-come', :'unpaid', $q$
    UPDATE payment.installment SET status = 'NOT_DUE' WHERE id = md5('qa18:n1')::uuid $q$,
    'DUE -> NOT_DUE is not a transition');
SELECT pg_temp.expect_no_edge('TR16 a PAID installment is not cancelled', '', $q$
    UPDATE payment.installment SET status = 'CANCELLED', cancelled_at = NOW() WHERE id = md5('qa18:n1')::uuid $q$,
    'PAID -> CANCELLED is not a transition');
\set cancelled 'UPDATE payment.installment SET status = ''CANCELLED'', cancelled_at = NOW() WHERE id = md5(''qa18:n2'')::uuid;'
SELECT pg_temp.expect_no_edge('TR17 CANCELLED is the end: not NOT_DUE again', :'cancelled', $q$
    UPDATE payment.installment SET status = 'NOT_DUE', cancelled_at = NULL WHERE id = md5('qa18:n2')::uuid $q$,
    'a CANCELLED installment does not change');
SELECT pg_temp.expect_no_edge('TR18 CANCELLED is the end: not DUE', :'cancelled', $q$
    UPDATE payment.installment SET status = 'DUE', cancelled_at = NULL WHERE id = md5('qa18:n2')::uuid $q$,
    'a CANCELLED installment does not change');
SELECT pg_temp.expect_no_edge('TR19 CANCELLED is the end: not PARTIALLY_PAID', :'cancelled', $q$
    UPDATE payment.installment SET status = 'PARTIALLY_PAID', cancelled_at = NULL WHERE id = md5('qa18:n2')::uuid $q$,
    'a CANCELLED installment does not change');
SELECT pg_temp.expect_no_edge('TR20 CANCELLED is the end: not PAID', :'cancelled', $q$
    UPDATE payment.installment SET status = 'PAID', cancelled_at = NULL, paid_at = NOW()
     WHERE id = md5('qa18:n2')::uuid $q$,
    'a CANCELLED installment does not change');

SELECT pg_temp.expect_true('TR21 every edge was undone: the installments and receipts are as IN28 left them',
    (SELECT status = 'PAID' AND paid_amount = 1100000 FROM payment.installment WHERE id = md5('qa18:n1')::uuid)
    AND (SELECT status = 'PARTIALLY_PAID' AND paid_amount = 400000 AND reached_at IS NULL
           FROM payment.installment WHERE id = md5('qa18:n2')::uuid)
    AND (SELECT status = 'RECORDED' FROM payment.payment_receipt WHERE id = md5('qa18:r4')::uuid)
    AND NOT EXISTS (SELECT 1 FROM payment.payment_receipt WHERE reference LIKE 'FT-QA18-E-%'));

\echo '--- the order cancelled (15 §4.6 step 18)'
SELECT pg_temp.expect_ok('IN29 the unpaid installment CANCELLED, keeping what it was paid', $q$
    UPDATE payment.installment SET status = 'CANCELLED', cancelled_at = NOW() WHERE id = md5('qa18:n2')::uuid $q$);
SELECT pg_temp.expect_fail('IN30 a PAID installment cancelled with what it was paid (status facts)', $q$
    UPDATE payment.installment SET status = 'CANCELLED', cancelled_at = NOW() WHERE id = md5('qa18:n1')::uuid $q$);
SELECT pg_temp.expect_fail('IN31 a CANCELLED installment changed', $q$
    UPDATE payment.installment SET status = 'DUE', cancelled_at = NULL, reached_at = NOW()
     WHERE id = md5('qa18:n2')::uuid $q$);
SELECT pg_temp.expect_fail('IN32 a receipt for a CANCELLED installment (edge "tiền về sau khi huỷ đơn")', $q$
    INSERT INTO payment.payment_receipt (id, customer_id, reference, received_on, amount, currency, status, recorded_by,
                                         recorded_at)
    SELECT md5('qa18:r5')::uuid, c.customer_id, 'FT-QA18-5', CURRENT_DATE, 100000, 'VND', 'RECORDED',
           md5('demo:user:editor')::uuid, NOW()
      FROM ordering.customer_order c WHERE c.id = md5('qa18:order')::uuid;
    INSERT INTO payment.payment_receipt_line (id, receipt_id, installment_id, amount)
    VALUES (gen_random_uuid(), md5('qa18:r5')::uuid, md5('qa18:n2')::uuid, 100000) $q$);

\echo '--- who works on installments and receipts'
CREATE FUNCTION pg_temp.grants(role_code TEXT, permission_code TEXT) RETURNS BOOLEAN LANGUAGE sql AS $$
    SELECT EXISTS (SELECT 1 FROM identity.role_permission rp
                     JOIN identity.app_role r ON r.id = rp.role_id
                     JOIN identity.permission p ON p.id = rp.permission_id
                    WHERE r.code = role_code AND p.code = permission_code)
$$;
SELECT pg_temp.expect_true('IN33 the accountant records and voids; Sales and the customer read installments only',
    pg_temp.grants('ACCOUNTANT', 'payment-receipts:CREATE')
    AND pg_temp.grants('ACCOUNTANT', 'payment-receipts:UPDATE')
    AND pg_temp.grants('ACCOUNTANT', 'payment-installments:READ')
    AND pg_temp.grants('SALES_STAFF', 'payment-installments:READ')
    AND NOT pg_temp.grants('SALES_STAFF', 'payment-receipts:CREATE')
    AND pg_temp.grants('CUSTOMER', 'payment-installments:READ')
    AND NOT pg_temp.grants('CUSTOMER', 'payment-receipts:READ')
    AND NOT pg_temp.grants('WAREHOUSE_STAFF', 'payment-installments:READ'));

ROLLBACK;
