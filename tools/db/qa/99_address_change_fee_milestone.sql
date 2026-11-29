-- =============================================================================
-- Adversarial checks: the address change surcharge's fee item (V20270131000200; HOP-DONG-API-2 §C3.1).
--   * ADDRESS_CHANGE_FEE is a fee item - numbered 21-40, no plan row, due at once, tied to no batch - and the one fee
--     item a whole cancellation may cancel; a CANCELLATION_FEE item is still never cancelled;
--   * a whole cancellation's collected_amount counts what such an item was paid; one that leaves it out is refused,
--     and any other kind of settlement that counts it is refused;
--   * a receipt it paid, counted by a whole cancellation recorded after it, is not voided.
-- Needs the demo seed (an order of a signed contract with installments and nothing settled). Rolled back at the end.
-- The fixtures are written with triggers off (session_replication_role = replica): the CHECKs still hold, and what a
-- fee item's address change must say of it (payment.check_address_change_fee_item) is 93_order_address_change.sql's.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;
CREATE FUNCTION pg_temp.expect_fail_with(label TEXT, stmt TEXT, needle TEXT) RETURNS void LANGUAGE plpgsql AS $$
DECLARE
    constraint_name TEXT;
BEGIN
    BEGIN
        EXECUTE stmt;
        SET CONSTRAINTS ALL IMMEDIATE;
        SET CONSTRAINTS ALL DEFERRED;
    EXCEPTION WHEN OTHERS THEN
        GET STACKED DIAGNOSTICS constraint_name = CONSTRAINT_NAME;
        IF position(needle IN SQLERRM) = 0 AND position(needle IN COALESCE(constraint_name, '')) = 0 THEN
            RAISE EXCEPTION 'FAIL  %: refused for another reason than %: %', label, needle, SQLERRM;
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

-- An order of a signed contract with installments, no fee item and nothing settled yet, no carton labelled (it may
-- still be cancelled, ck_order_labeled_not_cancelled).
SELECT i.order_id AS ord, i.contract_id AS con, i.customer_id AS cust, i.order_number AS ord_number,
       i.contract_number AS con_number, i.currency AS cur
  FROM payment.installment i
  JOIN ordering.sales_contract c ON c.id = i.contract_id AND c.status = 'SIGNED'
  JOIN ordering.customer_order o ON o.id = i.order_id AND o.first_labeled_at IS NULL
 WHERE NOT EXISTS (SELECT 1 FROM payment.order_settlement s WHERE s.order_id = i.order_id)
   AND NOT EXISTS (SELECT 1 FROM payment.installment f WHERE f.contract_id = i.contract_id AND f.seq > 20)
 ORDER BY i.order_id LIMIT 1 \gset
SELECT COALESCE(SUM(paid_amount), 0) AS plan_paid FROM payment.installment WHERE order_id = :'ord' \gset
SELECT u.id AS some_user FROM identity.app_user u ORDER BY u.id LIMIT 1 \gset

-- What every insert below shares, with its seq, plan row, milestone, status and the rest to fill in.
CREATE TEMP TABLE qa99a (stmt TEXT);
INSERT INTO qa99a VALUES (format($q$
    INSERT INTO payment.installment (id, contract_id, contract_installment_id, order_id, customer_id, contract_number,
        order_number, seq, name, milestone, delivery_batch_id, delivery_batch_seq, amount, paid_amount, currency,
        due_days, reached_at, due_date, status)
    VALUES (gen_random_uuid(), %L, @plan@, %L, %L, %L, %L, @seq@, 'Address change fee', @milestone@, @batch@,
            @batchseq@, 110000, 0, %L, 0, @reached@, CURRENT_DATE, @status@)$q$, :'con', :'ord', :'cust', :'con_number', :'ord_number',
    :'cur'));
CREATE FUNCTION pg_temp.fee_item(seq TEXT, plan TEXT, milestone TEXT, batch TEXT, reached TEXT, status TEXT)
    RETURNS TEXT LANGUAGE sql AS $$
    SELECT replace(replace(replace(replace(replace(replace(replace((SELECT stmt FROM qa99a), '@seq@', seq), '@plan@',
           plan), '@milestone@', milestone), '@batchseq@', CASE WHEN batch = 'NULL' THEN 'NULL' ELSE '1' END),
           '@batch@', batch), '@reached@', reached), '@status@', status)
$$;

\echo '--- the fee item (ck_installment_milestone, ck_installment_seq, ck_installment_fee_item)'
SET LOCAL session_replication_role = replica;
SELECT pg_temp.expect_fail_with('AC01 an address change fee item numbered inside the plan',
    pg_temp.fee_item('5', 'NULL', '''ADDRESS_CHANGE_FEE''', 'NULL', 'NOW()', '''DUE'''), 'ck_installment_seq');
SELECT pg_temp.expect_fail_with('AC02 an address change fee item naming a plan row',
    pg_temp.fee_item('21', 'gen_random_uuid()', '''ADDRESS_CHANGE_FEE''', 'NULL', 'NOW()', '''DUE'''),
    'ck_installment_fee_item');
SELECT pg_temp.expect_fail_with('AC03 an address change fee item not due from the day it is opened',
    replace(pg_temp.fee_item('21', 'NULL', '''ADDRESS_CHANGE_FEE''', 'NULL', 'NULL', '''NOT_DUE'''),
            'CURRENT_DATE', 'NULL'), 'ck_installment_fee_item');
SELECT pg_temp.expect_fail_with('AC04 an address change fee item tied to a delivery batch',
    pg_temp.fee_item('21', 'NULL', '''ADDRESS_CHANGE_FEE''', 'gen_random_uuid()', 'NOW()', '''DUE'''),
    'ck_installment_fee_item');
SELECT pg_temp.expect_fail_with('AC05 a milestone nobody knows',
    pg_temp.fee_item('5', 'gen_random_uuid()', '''ADDRESS_FEE''', 'NULL', 'NOW()', '''DUE'''),
    'ck_installment_milestone');

-- The fixtures: the surcharge's item (fee item 21, 110,000, 50,000 of it paid a moment ago by receipt R1), and a
-- cancellation fee item 22 (DUE) - as a settlement and an address change would have left them.
INSERT INTO payment.installment (id, contract_id, contract_installment_id, order_id, customer_id, contract_number,
    order_number, seq, name, milestone, amount, paid_amount, currency, due_days, reached_at, due_date, status)
VALUES (md5('qa99a:fee')::uuid, :'con', NULL, :'ord', :'cust', :'con_number', :'ord_number', 21,
        'Address change fee', 'ADDRESS_CHANGE_FEE', 110000, 50000, :'cur', 0, NOW(), CURRENT_DATE, 'PARTIALLY_PAID'),
       (md5('qa99a:cfee')::uuid, :'con', NULL, :'ord', :'cust', :'con_number', :'ord_number', 22,
        'Fee for the rest closed', 'CANCELLATION_FEE', 100000, 0, :'cur', 0, NOW(), CURRENT_DATE, 'DUE');
INSERT INTO payment.payment_receipt (id, customer_id, reference, received_on, amount, currency, status, recorded_by,
                                     recorded_at)
VALUES (md5('qa99a:r1')::uuid, :'cust', 'FT-QA99A-1', CURRENT_DATE, 50000, :'cur', 'RECORDED', :'some_user',
        NOW() - INTERVAL '1 hour');
INSERT INTO payment.payment_receipt_line (id, receipt_id, installment_id, amount)
VALUES (gen_random_uuid(), md5('qa99a:r1')::uuid, md5('qa99a:fee')::uuid, 50000);
-- The order cancelled (how it got there is not this file's subject).
UPDATE ordering.customer_order SET status = 'CANCELLED', cancellation_reason_code = 'CUSTOMER_REQUEST',
       cancellation_reason = 'CUSTOMER_REQUEST', cancellation_retained_amount = 0
 WHERE id = :'ord';
SET LOCAL session_replication_role = origin;

\echo '--- a fee item is never cancelled - but the address change surcharge''s'
SELECT pg_temp.expect_fail_with('AC10 a cancellation fee item cancelled, still', $q$
    UPDATE payment.installment SET status = 'CANCELLED', cancelled_at = NOW() WHERE id = md5('qa99a:cfee')::uuid $q$,
    'ck_installment_fee_item');

\echo '--- what a settlement counts as collected (payment.check_order_settlement)'
CREATE TEMP TABLE qa99a_settle (stmt TEXT);
INSERT INTO qa99a_settle VALUES (format($q$
    INSERT INTO payment.order_settlement (id, order_id, contract_id, customer_id, order_number, contract_number, kind,
        source_id, currency, collected_amount, closed_amount, reduced_amount, surplus_amount, fee_amount,
        fee_covered_amount, refundable_amount, fee_owed_amount, settled_by, settled_at)
    VALUES (md5('qa99a:s1')::uuid, %1$L, %2$L, %3$L, %4$L, %5$L, @kind@, @source@, %6$L, @collected@, @closed@, 0,
            @surplus@, 0, 0, @surplus@, 0, %7$L, NOW())$q$, :'ord', :'con', :'cust', :'ord_number', :'con_number',
    :'cur', :'some_user'));
CREATE FUNCTION pg_temp.settlement(kind TEXT, source TEXT, collected NUMERIC, closed NUMERIC, surplus NUMERIC)
    RETURNS TEXT LANGUAGE sql AS $$
    SELECT replace(replace(replace(replace(replace((SELECT stmt FROM qa99a_settle), '@kind@', quote_literal(kind)),
           '@source@', source), '@collected@', collected::text), '@closed@', closed::text), '@surplus@', surplus::text)
$$;
SELECT pg_temp.expect_fail_with('AC11 a closure of the rest counting the surcharge''s money as collected',
    pg_temp.settlement('REMAINDER_CLOSED', 'gen_random_uuid()', :'plan_paid'::numeric + 50000, 1, 1),
    'collected on record');
SELECT pg_temp.expect_fail_with('AC12 a whole cancellation leaving out what the surcharge was paid',
    pg_temp.settlement('ORDER_CANCELLED', quote_literal(:'ord'), :'plan_paid'::numeric, 0, :'plan_paid'::numeric),
    'collected on record');
SELECT pg_temp.expect_ok('AC13 the whole cancellation: the unpaid surcharge cancelled, what it was paid collected',
    $q$UPDATE payment.installment SET status = 'CANCELLED', cancelled_at = NOW() WHERE id = md5('qa99a:fee')::uuid;$q$
    || pg_temp.settlement('ORDER_CANCELLED', quote_literal(:'ord'), :'plan_paid'::numeric + 50000, 0,
                          :'plan_paid'::numeric + 50000));
SELECT pg_temp.expect_true('AC14 the surcharge''s item is CANCELLED and keeps the 50,000 paid on it',
    (SELECT status || ':' || paid_amount::numeric(19, 0) FROM payment.installment WHERE id = md5('qa99a:fee')::uuid)
    = 'CANCELLED:50000');

\echo '--- a receipt the cancellation counted (payment.check_payment_receipt_void)'
SELECT pg_temp.expect_fail_with('AC15 the receipt that paid the surcharge, counted by the cancellation, voided', $q$
    UPDATE payment.payment_receipt SET status = 'VOIDED', voided_by = (SELECT id FROM identity.app_user LIMIT 1),
           voided_at = NOW(), void_reason = 'wrong' WHERE id = md5('qa99a:r1')::uuid $q$,
    'was settled on what it paid');

\echo '--- what the migration put in place'
SELECT pg_temp.expect_true('AC20 no closure or return takes anything off the surcharge''s item; assert_fee_item stays '
    || 'the cancellation fee item''s',
    (SELECT pg_get_functiondef('payment.check_installment_reduction'::regproc)) LIKE '%ADDRESS_CHANGE_FEE%'
    AND (SELECT pg_get_functiondef('payment.assert_fee_item'::regproc)) NOT LIKE '%ADDRESS_CHANGE_FEE%');

ROLLBACK;
\echo 'PASS 99_address_change_fee_milestone'
