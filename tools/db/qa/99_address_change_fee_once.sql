-- =============================================================================
-- Adversarial checks + happy paths: an address-change surcharge is invoiced at most once
-- (tg_einvoice_address_change_fee_once, V20270131000500; HOP-DONG-API-2 §C3.2; BE-2 review m4). Order Q has three
-- address changes after signing: surcharges of 15,005 (8 %), 1,000,005 (10 %) and 15,005 again (8 %). Its originals in
-- force may carry one ADDRESS_CHANGE_FEE line per change, matched by amount - two of 15,005, one of 1,000,005 - and no
-- more; a voided draft carries nothing. Needs the demo seed (a customer, demo.editor). Rolled back at the end.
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

CREATE FUNCTION pg_temp.expect_ok(label TEXT, stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    EXECUTE stmt;
    SET CONSTRAINTS ALL IMMEDIATE;
    SET CONSTRAINTS ALL DEFERRED;
    RAISE NOTICE 'ok    %', label;
EXCEPTION WHEN OTHERS THEN
    RAISE EXCEPTION 'FAIL  %: %', label, SQLERRM;
END $$;

-- The invoices' totals are another script's rule (91_einvoices.sql): here a line is written alone, so the commit-time
-- checks that totals add up are set aside for this transaction - it is rolled back.
ALTER TABLE invoicing.einvoice_line DISABLE TRIGGER tg_einvoice_line_totals;
ALTER TABLE invoicing.einvoice DISABLE TRIGGER tg_einvoice_totals;

-- Fixtures, written with triggers and foreign keys off: order Q, its three changes (each with a fee item id of its
-- own, as the CHECKs want), two shipments of it, and three original drafts - one of each shipment and the rest
-- invoice.
SET session_replication_role = replica;
INSERT INTO ordering.customer_order (id, order_number, customer_id, request_id, status, total_amount, currency, placed_at,
                                     created_at)
SELECT md5('qa99acf:order')::uuid, 'SO-QA99-ACF', c.id, gen_random_uuid(), 'PICKING', 1000, 'VND', NOW(), NOW()
  FROM customer.customer c ORDER BY c.id LIMIT 1;
INSERT INTO ordering.order_address_change (id, order_id, order_status, new_recipient_name, new_phone, new_line1,
    new_ward_code, new_ward_name, new_province_code, new_province_name, new_country_code, changed_by, changed_at,
    contract_signed, note, evidence_message_id, surcharge, surcharge_tax_rate, surcharge_tax_amount,
    fee_installment_id, surcharge_entered_at, surcharge_entered_by)
VALUES (md5('qa99acf:c1')::uuid, md5('qa99acf:order')::uuid, 'PICKING', 'Kho B', '0901111222', '5 Pasteur', '26737',
        'Da Kao', '79', 'Ho Chi Minh', 'VN', md5('demo:user:editor')::uuid, NOW(), TRUE, 'Khach dong y',
        gen_random_uuid(), 15005, 8, 1200, gen_random_uuid(), NOW(), md5('demo:user:editor')::uuid),
       (md5('qa99acf:c2')::uuid, md5('qa99acf:order')::uuid, 'PICKING', 'Kho C', '0901111222', '9 Hai Ba Trung',
        '26737', 'Da Kao', '79', 'Ho Chi Minh', 'VN', md5('demo:user:editor')::uuid, NOW(), TRUE, 'Khach dong y',
        gen_random_uuid(), 1000005, 10, 100001, gen_random_uuid(), NOW(), md5('demo:user:editor')::uuid),
       (md5('qa99acf:c3')::uuid, md5('qa99acf:order')::uuid, 'PICKING', 'Kho D', '0901111222', '1 Le Loi', '26737',
        'Da Kao', '79', 'Ho Chi Minh', 'VN', md5('demo:user:editor')::uuid, NOW(), TRUE, 'Khach dong y',
        gen_random_uuid(), 15005, 8, 1200, gen_random_uuid(), NOW(), md5('demo:user:editor')::uuid);
-- The two shipments the drafts A and B are of (the order module's rows, as 91_einvoices.sql writes them).
INSERT INTO ordering.order_shipment (id, order_id, status, amount, handed_over_at)
VALUES (md5('qa99acf:s:a')::uuid, md5('qa99acf:order')::uuid, 'HANDED_OVER', 1000, NOW()),
       (md5('qa99acf:s:b')::uuid, md5('qa99acf:order')::uuid, 'HANDED_OVER', 1000, NOW());
INSERT INTO invoicing.einvoice (id, code, type, status, order_id, order_number, shipment_id, customer_id, issue_date,
                                issue_due_at, seller_name, seller_tax_code, seller_address, buyer_name, buyer_tax_code,
                                buyer_address, buyer_email, currency, payment_method, subtotal, tax_total, grand_total,
                                amount_in_words)
SELECT md5('qa99acf:' || tag)::uuid, 'EINV-QA99ACF-' || tag, 'ORIGINAL', 'DRAFT', o.id, o.order_number,
       CASE WHEN tag = 'rest' THEN NULL ELSE md5('qa99acf:s:' || tag)::uuid END, o.customer_id, DATE '2026-11-30',
       TIMESTAMPTZ '2026-12-01 17:00:00+00', 'CONG TY BAN', '0312345678', '1 Le Loi', 'CONG TY MUA', '0398765432',
       '12 Nguyen Hue', 'kt@mua.example.com', 'VND', 'BANK_TRANSFER', 0, 0, 0, 'khong dong'
  FROM ordering.customer_order o, unnest(ARRAY['a', 'b', 'rest']) AS tag
 WHERE o.id = md5('qa99acf:order')::uuid;
SET session_replication_role = DEFAULT;

-- A surcharge line of amount at rate on draft tag, as a statement.
CREATE FUNCTION pg_temp.surcharge(key TEXT, tag TEXT, line_no INT, amount NUMERIC, rate NUMERIC) RETURNS TEXT
    LANGUAGE sql AS $$
    SELECT format($f$
        INSERT INTO invoicing.einvoice_line (id, einvoice_id, line_no, kind, fee_kind, item_name, unit, quantity,
                                             unit_price, tax_rate, amount, tax_amount)
        VALUES (md5(%L)::uuid, md5(%L)::uuid, %s, 'FEE', 'ADDRESS_CHANGE_FEE',
                'Phu phi van chuyen do doi dia diem giao hang', 'Lan', 1, %s, %s, %s, round(%s::numeric * %s / 100, 0))$f$,
        'qa99acf:' || key, 'qa99acf:' || tag, line_no, amount, rate, amount, amount, rate)
$$;

\echo '--- one line per change, matched by amount (tg_einvoice_address_change_fee_once)'
SELECT pg_temp.expect_ok('ACF1 draft A carries the changes of 15 005 and 1 000 005, a line each',
    pg_temp.surcharge('a1', 'a', 1, 15005, 8) || ';' || pg_temp.surcharge('a2', 'a', 2, 1000005, 10));
SELECT pg_temp.expect_fail('ACF2 draft B carries 1 000 005 again: one change of it, already on A',
    pg_temp.surcharge('b1', 'b', 1, 1000005, 10));
SELECT pg_temp.expect_fail('ACF3 the rest invoice carries 1 000 005 again',
    pg_temp.surcharge('r1', 'rest', 1, 1000005, 10));
SELECT pg_temp.expect_fail('ACF4 a surcharge no change of the order has (2 000 000)',
    pg_temp.surcharge('b2', 'b', 1, 2000000, 10));
SELECT pg_temp.expect_ok('ACF5 the second change of 15 005 on draft B: two changes of it, one line on A',
    pg_temp.surcharge('b3', 'b', 1, 15005, 8));
SELECT pg_temp.expect_fail('ACF6 a third line of 15 005, on the rest invoice: two changes of it, two lines in force',
    pg_temp.surcharge('r2', 'rest', 1, 15005, 8));
SELECT pg_temp.expect_fail('ACF7 a line of A turned into another 15 005',
    $q$ UPDATE invoicing.einvoice_line SET amount = 15005, unit_price = 15005, tax_rate = 8, tax_amount = 1200
         WHERE id = md5('qa99acf:a2')::uuid $q$);

\echo '--- a voided draft carries nothing: what it carried goes on the next one'
SELECT pg_temp.expect_ok('ACF8 draft A voided', $q$
    UPDATE invoicing.einvoice SET status = 'VOIDED_DRAFT', voided_at = NOW(), void_reason = 'drawn up again'
     WHERE id = md5('qa99acf:a')::uuid $q$);
SELECT pg_temp.expect_ok('ACF9 the rest invoice now carries 1 000 005 and the other 15 005',
    pg_temp.surcharge('r3', 'rest', 1, 1000005, 10) || ';' || pg_temp.surcharge('r4', 'rest', 2, 15005, 8));
SELECT pg_temp.expect_fail('ACF10 and no more of 15 005 anywhere',
    pg_temp.surcharge('b4', 'b', 2, 15005, 8));

\echo '--- other lines are not this rule''s'
SELECT pg_temp.expect_ok('ACF11 a shipping fee line on draft B', $q$
    INSERT INTO invoicing.einvoice_line (id, einvoice_id, line_no, kind, fee_kind, item_name, unit, quantity,
                                         unit_price, tax_rate, amount, tax_amount)
    VALUES (md5('qa99acf:b5')::uuid, md5('qa99acf:b')::uuid, 3, 'FEE', 'SHIPPING_FEE', 'Phi van chuyen', 'Lan', 1,
            1000005, 10, 1000005, 100001) $q$);

ROLLBACK;
\echo 'PASS 99_address_change_fee_once'
