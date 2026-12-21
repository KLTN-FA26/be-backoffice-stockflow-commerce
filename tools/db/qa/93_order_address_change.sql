-- =============================================================================
-- Adversarial checks + happy paths: an order's delivery address changed by Sales before the first label (WF04 G2,
-- V20261204006110; kltn-docs 17 §4.7 steps 23-24, BR-16; 08 BR-04). ordering.order_address_change keeps every change
-- (append-only, a VN address, an OrderStatus-shaped status, a real order and a real user), and tg_order_label_lock
-- (baseline) refuses an address change once a carton is labelled. Needs the demo seed (demo.editor). Rolled back at the
-- end.
--
-- HOP-DONG-API-2 AC (V20270131000310): a change after signing carries a note, exactly one evidence and the surcharge
-- before VAT; one before signing carries neither evidence nor surcharge; a surcharge above 0 has its VAT as the
-- shipping fee line's (rate and tax, round(surcharge x rate / 100)) and its fee item, and nothing else has either; an
-- ADDRESS_CHANGE_FEE installment is, at commit, the surcharge + VAT of a change of its own order.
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
END $$;

-- One change of order O, as a statement: the status, the new country and line 1 and the actor vary.
CREATE FUNCTION pg_temp.change(key TEXT, order_key TEXT, status TEXT, country TEXT, line1 TEXT,
                               actor UUID DEFAULT md5('demo:user:editor')::uuid) RETURNS TEXT
    LANGUAGE sql AS $$
    SELECT format($f$
        INSERT INTO ordering.order_address_change (id, order_id, order_status, previous_recipient_name, previous_phone,
            previous_line1, previous_ward_code, previous_ward_name, previous_province_code, previous_province_name,
            previous_country_code, new_recipient_name, new_phone, new_line1, new_ward_code, new_ward_name,
            new_province_code, new_province_name, new_country_code, changed_by, changed_at)
        VALUES (md5(%L)::uuid, md5(%L)::uuid, %L, 'Kho A', '0901234567', '1 Le Loi', '26734', 'Ben Nghe', '79',
                'Ho Chi Minh', 'VN', 'Kho B', '0907654321', %L, '26737', 'Da Kao', '79', 'Ho Chi Minh', %L, %L, NOW())$f$,
        key, order_key, status, line1, country, actor)
$$;

-- Fixtures, written with triggers and foreign keys off: order O picking, not labelled; order L labelled.
SET session_replication_role = replica;
INSERT INTO ordering.customer_order (id, order_number, customer_id, request_id, status, total_amount, currency, placed_at,
                                     created_at, shipping_recipient_name, shipping_phone, shipping_line1,
                                     shipping_ward_code, shipping_ward_name, shipping_province_code,
                                     shipping_province_name, shipping_country_code, first_labeled_at)
VALUES (md5('qa93:o')::uuid, 'SO-QA93-O', 'c0000000-0000-4000-8000-000000000001', gen_random_uuid(), 'PICKING', 1000,
        'VND', NOW(), NOW(), 'Kho A', '0901234567', '1 Le Loi', '26734', 'Ben Nghe', '79', 'Ho Chi Minh', 'VN', NULL),
       (md5('qa93:l')::uuid, 'SO-QA93-L', 'c0000000-0000-4000-8000-000000000001', gen_random_uuid(), 'PICKING', 1000,
        'VND', NOW(), NOW(), 'Kho A', '0901234567', '1 Le Loi', '26734', 'Ben Nghe', '79', 'Ho Chi Minh', 'VN', NOW());
SET session_replication_role = DEFAULT;

\echo '--- a change is a VN address of a real order by a real user, with an OrderStatus-shaped status'
SELECT pg_temp.expect_fail('AC1 a new address outside Vietnam',
    pg_temp.change('qa93:x1', 'qa93:o', 'PICKING', 'TH', '9 Hai Ba Trung'));
SELECT pg_temp.expect_fail('AC2 a status that is no OrderStatus name',
    pg_temp.change('qa93:x2', 'qa93:o', 'picking; drop', 'VN', '9 Hai Ba Trung'));
SELECT pg_temp.expect_fail('AC3 a new address without its first line',
    pg_temp.change('qa93:x3', 'qa93:o', 'PICKING', 'VN', NULL));
SELECT pg_temp.expect_fail('AC4 a change of an order that does not exist',
    pg_temp.change('qa93:x4', 'qa93:nope', 'PICKING', 'VN', '9 Hai Ba Trung'));
SELECT pg_temp.expect_fail('AC5 a change by a user that does not exist',
    pg_temp.change('qa93:x5', 'qa93:o', 'PICKING', 'VN', '9 Hai Ba Trung', gen_random_uuid()));
SELECT pg_temp.expect_ok('AC6 the change of order O, before its first label',
    pg_temp.change('qa93:c1', 'qa93:o', 'PICKING', 'VN', '9 Hai Ba Trung'));

\echo '--- the history is kept as written'
SELECT pg_temp.expect_fail('AC7 a change rewritten', $q$
    UPDATE ordering.order_address_change SET new_line1 = 'elsewhere' WHERE id = md5('qa93:c1')::uuid $q$);
SELECT pg_temp.expect_fail('AC8 a change deleted while its order exists', $q$
    DELETE FROM ordering.order_address_change WHERE id = md5('qa93:c1')::uuid $q$);

\echo '--- the order''s address changes until its first label, never after (tg_order_label_lock, 08 BR-04)'
SELECT pg_temp.expect_ok('AC9 order O, not labelled, takes the new address', $q$
    UPDATE ordering.customer_order SET shipping_line1 = '9 Hai Ba Trung' WHERE id = md5('qa93:o')::uuid $q$);

\echo '--- after signing: consent, note and surcharge; before: neither (V20270131000310)'
-- One change of order O with the AC columns, as a statement. The fee item, when named, is a real installment of the
-- demo seed: the CHECKs are about this row; payment.check_address_change_fee_item is about the installment's side.
CREATE FUNCTION pg_temp.consent(key TEXT, signed BOOLEAN, note TEXT, file_key TEXT, file_name TEXT, message UUID,
                                surcharge NUMERIC, rate NUMERIC, tax NUMERIC, fee UUID) RETURNS TEXT
    LANGUAGE sql AS $$
    SELECT format($f$
        INSERT INTO ordering.order_address_change (id, order_id, order_status, new_recipient_name, new_phone, new_line1,
            new_ward_code, new_ward_name, new_province_code, new_province_name, new_country_code, changed_by, changed_at,
            contract_signed, note, evidence_file_key, evidence_file_name, evidence_message_id, surcharge,
            surcharge_tax_rate, surcharge_tax_amount, fee_installment_id, surcharge_entered_at, surcharge_entered_by)
        VALUES (md5(%L)::uuid, md5('qa93:o')::uuid, 'PICKING', 'Kho C', '0901111222', '5 Pasteur', '26737', 'Da Kao',
                '79', 'Ho Chi Minh', 'VN', md5('demo:user:editor')::uuid, NOW(), %L, %L, %L, %L, %L, %L, %L, %L, %L,
                %L, %L)$f$,
        key, signed, note, file_key, file_name, message, surcharge, rate, tax, fee,
        -- V20270421006200: a surcharge is always one the Accountant entered (who and when).
        CASE WHEN surcharge IS NOT NULL THEN NOW() END,
        CASE WHEN surcharge IS NOT NULL THEN md5('demo:user:editor')::uuid END)
$$;
-- A message of the demo chat: the FK to chat.message holds; whose it is, the service checks.
CREATE FUNCTION pg_temp.message() RETURNS UUID LANGUAGE sql AS $$
    SELECT id FROM chat.message ORDER BY id LIMIT 1
$$;
CREATE FUNCTION pg_temp.fee_item() RETURNS UUID LANGUAGE sql AS $$
    SELECT id FROM payment.installment ORDER BY id LIMIT 1
$$;

SELECT pg_temp.expect_fail('AC11 signed without a note',
    pg_temp.consent('qa93:x11', TRUE, NULL, NULL, NULL, pg_temp.message(), 0, NULL, NULL, NULL));
SELECT pg_temp.expect_fail('AC12 signed with a blank note',
    pg_temp.consent('qa93:x12', TRUE, '   ', NULL, NULL, pg_temp.message(), 0, NULL, NULL, NULL));
SELECT pg_temp.expect_fail('AC13 signed without evidence',
    pg_temp.consent('qa93:x13', TRUE, 'Khach dong y', NULL, NULL, NULL, 0, NULL, NULL, NULL));
SELECT pg_temp.expect_fail('AC14 signed with a file and a message both',
    pg_temp.consent('qa93:x14', TRUE, 'Khach dong y', 'evidence/x.pdf', 'x.pdf', pg_temp.message(), 0, NULL, NULL,
                    NULL));
-- V20270421006200 (owner 18/12/2026): a change after signing is recorded with its surcharge still to enter.
SELECT pg_temp.expect_ok('AC15 signed, its surcharge still for the Accountant to enter',
    pg_temp.consent('qa93:x15', TRUE, 'Khach dong y', NULL, NULL, pg_temp.message(), NULL, NULL, NULL, NULL));
SELECT pg_temp.expect_fail('AC16 before signing with evidence',
    pg_temp.consent('qa93:x16', FALSE, NULL, NULL, NULL, pg_temp.message(), NULL, NULL, NULL, NULL));
SELECT pg_temp.expect_fail('AC17 before signing with a surcharge',
    pg_temp.consent('qa93:x17', FALSE, NULL, NULL, NULL, NULL, 0, NULL, NULL, NULL));
SELECT pg_temp.expect_fail('AC18 an evidence file without its name',
    pg_temp.consent('qa93:x18', TRUE, 'Khach dong y', 'evidence/x.pdf', NULL, NULL, 0, NULL, NULL, NULL));
SELECT pg_temp.expect_fail('AC19 a negative surcharge',
    pg_temp.consent('qa93:x19', TRUE, 'Khach dong y', NULL, NULL, pg_temp.message(), -1000, NULL, NULL, NULL));
SELECT pg_temp.expect_fail('AC20 a surcharge with a fraction of a dong',
    pg_temp.consent('qa93:x20', TRUE, 'Khach dong y', NULL, NULL, pg_temp.message(), 1000.5, 10, 100,
                    pg_temp.fee_item()));
SELECT pg_temp.expect_ok('AC21 signed, consent by message, no surcharge: no rate, no tax, no fee item',
    pg_temp.consent('qa93:c21', TRUE, 'Khach dong y qua chat', NULL, NULL, pg_temp.message(), 0, NULL, NULL, NULL));
SELECT pg_temp.expect_ok('AC22 before signing, a note and nothing else',
    pg_temp.consent('qa93:c22', FALSE, 'Sai phuong', NULL, NULL, NULL, NULL, NULL, NULL, NULL));

\echo '--- the surcharge is taxed as the shipping fee line, and a fee item collects it (V20270131000310)'
SELECT pg_temp.expect_fail('AC23 a tax rate without a surcharge',
    pg_temp.consent('qa93:x23', TRUE, 'Khach dong y', NULL, NULL, pg_temp.message(), 0, 10, 0, NULL));
SELECT pg_temp.expect_fail('AC24 a rate without its tax',
    pg_temp.consent('qa93:x24', TRUE, 'Khach dong y', NULL, NULL, pg_temp.message(), 1000000, 10, NULL,
                    pg_temp.fee_item()));
SELECT pg_temp.expect_fail('AC25 a tax that is not round(surcharge x rate / 100)',
    pg_temp.consent('qa93:x25', TRUE, 'Khach dong y', NULL, NULL, pg_temp.message(), 1000005, 10, 100000,
                    pg_temp.fee_item()));
SELECT pg_temp.expect_fail('AC26 a surcharge above 0 without its rate',
    pg_temp.consent('qa93:x26', TRUE, 'Khach dong y', NULL, NULL, pg_temp.message(), 1000000, NULL, NULL,
                    pg_temp.fee_item()));
SELECT pg_temp.expect_fail('AC27 a rate of 100 or more',
    pg_temp.consent('qa93:x27', TRUE, 'Khach dong y', NULL, NULL, pg_temp.message(), 1000000, 100, 1000000,
                    pg_temp.fee_item()));
SELECT pg_temp.expect_fail('AC28 a surcharge above 0 without its fee item',
    pg_temp.consent('qa93:x28', TRUE, 'Khach dong y', NULL, NULL, pg_temp.message(), 1000000, 10, 100000, NULL));
SELECT pg_temp.expect_fail('AC29 a fee item for no surcharge',
    pg_temp.consent('qa93:x29', TRUE, 'Khach dong y', NULL, NULL, pg_temp.message(), 0, NULL, NULL,
                    pg_temp.fee_item()));
SELECT pg_temp.expect_fail('AC30 a fee item that is no installment',
    pg_temp.consent('qa93:x30', TRUE, 'Khach dong y', NULL, NULL, pg_temp.message(), 1000000, 10, 100000,
                    gen_random_uuid()));
SELECT pg_temp.expect_fail('AC34 consent by a message that is no chat message',
    pg_temp.consent('qa93:x34', TRUE, 'Khach dong y', NULL, NULL, gen_random_uuid(), 0, NULL, NULL, NULL));
SELECT pg_temp.expect_ok('AC31 1 000 005 before VAT at 10%: 100 001 of VAT, half up, with its fee item',
    pg_temp.consent('qa93:c31', TRUE, 'Khach dong y bang van ban', 'evidence/c31.pdf', 'c31.pdf', NULL, 1000005, 10,
                    100001, pg_temp.fee_item()));
SELECT pg_temp.expect_ok('AC32 1 000 000 at the reduced 8%: 80 000',
    pg_temp.consent('qa93:c32', TRUE, 'Khach dong y', NULL, NULL, pg_temp.message(), 1000000, 8, 80000,
                    pg_temp.fee_item()));
SELECT pg_temp.expect_fail('AC33 a consented change rewritten', $q$
    UPDATE ordering.order_address_change SET surcharge = 0 WHERE id = md5('qa93:c31')::uuid $q$);

\echo '--- the fee item is the surcharge with its VAT of an address change of its order (payment.check_address_change_fee_item)'
-- An order of a signed contract of the demo seed with no fee item yet; its fee item and its change are written with
-- triggers on, so the commit-time check runs (SET CONSTRAINTS ALL IMMEDIATE in the helpers).
SELECT i.order_id AS fee_ord, i.contract_id AS fee_con, i.customer_id AS fee_cust, i.order_number AS fee_ord_number,
       i.contract_number AS fee_con_number, i.currency AS fee_cur
  FROM payment.installment i
  JOIN ordering.sales_contract c ON c.id = i.contract_id AND c.status = 'SIGNED'
 WHERE NOT EXISTS (SELECT 1 FROM payment.installment f WHERE f.contract_id = i.contract_id AND f.seq > 20)
 ORDER BY i.order_id LIMIT 1 \gset
CREATE TEMP TABLE qa93fee (stmt TEXT);
INSERT INTO qa93fee VALUES (format($q$
    INSERT INTO payment.installment (id, contract_id, contract_installment_id, order_id, customer_id, contract_number,
        order_number, seq, name, milestone, amount, paid_amount, currency, due_days, reached_at, due_date, status)
    VALUES (md5('qa93:fee')::uuid, %L, NULL, %L, %L, %L, %L, 21, 'Address change fee', 'ADDRESS_CHANGE_FEE',
            @amount@, 0, %L, 0, NOW(), CURRENT_DATE, 'DUE')$q$, :'fee_con', :'fee_ord', :'fee_cust', :'fee_con_number',
    :'fee_ord_number', :'fee_cur'));
-- The fee item for amount, then - unless change_order is NULL - the change of that order naming it,
-- 1 000 000 before VAT at 10%.
CREATE FUNCTION pg_temp.fee_and_change(amount TEXT, change_order UUID) RETURNS TEXT LANGUAGE sql AS $$
    SELECT replace((SELECT stmt FROM qa93fee), '@amount@', amount) || CASE WHEN change_order IS NULL THEN '' ELSE
        format($f$;
        INSERT INTO ordering.order_address_change (id, order_id, order_status, new_recipient_name, new_phone,
            new_line1, new_ward_code, new_ward_name, new_province_code, new_province_name, new_country_code,
            changed_by, changed_at, contract_signed, note, evidence_message_id, surcharge, surcharge_tax_rate,
            surcharge_tax_amount, fee_installment_id, surcharge_entered_at, surcharge_entered_by)
        VALUES (md5('qa93:feechange')::uuid, %L, 'CONFIRMED', 'Kho C', '0901111222', '5 Pasteur', '26737', 'Da Kao',
                '79', 'Ho Chi Minh', 'VN', md5('demo:user:editor')::uuid, NOW(), TRUE, 'Khach dong y', %L, 1000000,
                10, 100000, md5('qa93:fee')::uuid, NOW(), md5('demo:user:editor')::uuid)$f$, change_order, pg_temp.message()) END
$$;

SELECT pg_temp.expect_fail('AC35 a fee item no address change names',
    pg_temp.fee_and_change('1100000', NULL));
SELECT pg_temp.expect_fail('AC36 a fee item for other than surcharge + VAT (1 100 001 for 1 000 000 + 100 000)',
    pg_temp.fee_and_change('1100001', :'fee_ord'));
SELECT pg_temp.expect_fail('AC37 a fee item named by a change of another order',
    pg_temp.fee_and_change('1100000', md5('qa93:o')::uuid));
SELECT pg_temp.expect_ok('AC38 the fee item of 1 100 000 named by its order''s change of 1 000 000 + 100 000',
    pg_temp.fee_and_change('1100000', :'fee_ord'));

ROLLBACK;
\echo 'PASS 93_order_address_change'
