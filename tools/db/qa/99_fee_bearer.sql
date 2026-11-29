-- =============================================================================
-- Adversarial checks: who bears a cancellation or closure fee (V20270131000210; HOP-DONG-API-2 §C7; D46, D50).
--   * the order names a bearer only once CANCELLED, of two known values, and the company bears an agreed amount
--     (ck_order_cancellation_fee_bearer);
--   * a closure keeps a fee and its bearer together, the fee a positive whole amount (ck_order_remainder_closure_fee);
--   * a settlement keeps a company-borne fee apart from the customer's - no fee of the customer's, no share, its reason
--     kept - and a bearer names a fee (ck_order_settlement_fee_bearer, ck_order_settlement_fee_terms);
--   * the rules of an agreed fee hold for the company's amount too: none before printing, at most the order's worth
--     (payment.check_order_settlement).
-- Needs the demo seed (an order of a signed contract with installments and nothing settled). Rolled back at the end.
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

-- An order of a signed contract with installments and nothing settled yet, not cancelled and no carton labelled (it
-- may still be cancelled, ck_order_labeled_not_cancelled).
SELECT i.order_id AS ord, i.contract_id AS con, i.customer_id AS cust, i.order_number AS ord_number,
       i.contract_number AS con_number, i.currency AS cur
  FROM payment.installment i
  JOIN ordering.sales_contract c ON c.id = i.contract_id AND c.status = 'SIGNED'
  JOIN ordering.customer_order o ON o.id = i.order_id AND o.status <> 'CANCELLED' AND o.first_labeled_at IS NULL
 WHERE NOT EXISTS (SELECT 1 FROM payment.order_settlement s WHERE s.order_id = i.order_id)
 ORDER BY i.order_id LIMIT 1 \gset
SELECT COALESCE(SUM(paid_amount), 0) AS plan_paid FROM payment.installment
 WHERE order_id = :'ord' AND milestone NOT IN ('CANCELLATION_FEE', 'FAILED_TRIP_FEE', 'ADDRESS_CHANGE_FEE') \gset
SELECT total_amount - closed_amount AS worth,
       LEAST(500000, floor(total_amount - closed_amount))::numeric(19, 0) AS company_ok
  FROM ordering.customer_order WHERE id = :'ord' \gset
SELECT u.id AS some_user FROM identity.app_user u ORDER BY u.id LIMIT 1 \gset

\echo '--- the order''s cancellation (ck_order_cancellation_fee_bearer)'
SET LOCAL session_replication_role = replica;
SELECT pg_temp.expect_fail_with('FB01 a bearer on an order that is not cancelled', format($q$
    UPDATE ordering.customer_order SET cancellation_fee_bearer = 'CUSTOMER' WHERE id = %L $q$, :'ord'),
    'ck_order_cancellation_fee_bearer');
UPDATE ordering.customer_order SET status = 'CANCELLED', cancellation_reason_code = 'CUSTOMER_REQUEST',
       cancellation_reason = 'CUSTOMER_REQUEST', cancellation_retained_amount = 0, printing_started_at = NULL,
       cancellation_fee_amount = NULL, cancellation_fee_reason = NULL, cancellation_fee_detail = NULL
 WHERE id = :'ord';
SELECT pg_temp.expect_fail_with('FB02 a bearer nobody knows', format($q$
    UPDATE ordering.customer_order SET cancellation_fee_bearer = 'SHARED' WHERE id = %L $q$, :'ord'),
    'ck_order_cancellation_fee_bearer');
SELECT pg_temp.expect_fail_with('FB03 the company bearing no agreed amount', format($q$
    UPDATE ordering.customer_order SET cancellation_fee_bearer = 'COMPANY' WHERE id = %L $q$, :'ord'),
    'ck_order_cancellation_fee_bearer');
SELECT pg_temp.expect_ok('FB04 a share the customer bears (no agreed amount on the order)', format($q$
    UPDATE ordering.customer_order SET cancellation_fee_bearer = 'CUSTOMER' WHERE id = %L $q$, :'ord'));
SELECT pg_temp.expect_ok('FB05 an agreed amount the company bears', format($q$
    UPDATE ordering.customer_order SET cancellation_fee_bearer = 'COMPANY', cancellation_fee_amount = 500000,
           cancellation_fee_reason = 'In hong', cancellation_fee_detail = 'Cong ty chiu', printing_started_at = NOW()
     WHERE id = %L $q$, :'ord'));

\echo '--- each closure of the rest (ck_order_remainder_closure_fee)'
CREATE TEMP TABLE qa99f_closure (stmt TEXT);
INSERT INTO qa99f_closure VALUES (format($q$
    INSERT INTO ordering.order_remainder_closure (id, order_id, closure_id, reason_code, closed_by, closed_at,
                                                  fee_amount, fee_bearer)
    VALUES (gen_random_uuid(), %L, gen_random_uuid(), 'OUT_OF_STOCK', %L, NOW(), @fee@, @bearer@)$q$, :'ord',
    :'some_user'));
CREATE FUNCTION pg_temp.closure(fee TEXT, bearer TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT replace(replace((SELECT stmt FROM qa99f_closure), '@fee@', fee), '@bearer@', bearer)
$$;
SELECT pg_temp.expect_fail_with('FB10 a fee with nobody bearing it', pg_temp.closure('100000', 'NULL'),
    'ck_order_remainder_closure_fee');
SELECT pg_temp.expect_fail_with('FB11 a bearer of no fee', pg_temp.closure('NULL', '''CUSTOMER'''),
    'ck_order_remainder_closure_fee');
SELECT pg_temp.expect_fail_with('FB12 a fee of nothing', pg_temp.closure('0', '''CUSTOMER'''),
    'ck_order_remainder_closure_fee');
SELECT pg_temp.expect_fail_with('FB13 a fee in part of a dong', pg_temp.closure('100000.5', '''COMPANY'''),
    'ck_order_remainder_closure_fee');
SELECT pg_temp.expect_fail_with('FB14 a bearer nobody knows', pg_temp.closure('100000', '''SHARED'''),
    'ck_order_remainder_closure_fee');
SELECT pg_temp.expect_ok('FB15 a closure fee the company bears', pg_temp.closure('100000', '''COMPANY'''));
SELECT pg_temp.expect_ok('FB16 a closure with no fee', pg_temp.closure('NULL', 'NULL'));

\echo '--- the settlement (ck_order_settlement_fee_bearer, ck_order_settlement_fee_terms)'
-- An ORDER_CANCELLED settlement collecting what the plan was paid, refunding all of it; its fee columns to fill in.
CREATE TEMP TABLE qa99f_settle (stmt TEXT);
INSERT INTO qa99f_settle VALUES (format($q$
    INSERT INTO payment.order_settlement (id, order_id, contract_id, customer_id, order_number, contract_number, kind,
        source_id, currency, collected_amount, surplus_amount, fee_amount, fee_percent, fee_reason, fee_detail,
        fee_covered_amount, refundable_amount, fee_owed_amount, settled_by, settled_at, fee_bearer, company_fee_amount)
    VALUES (gen_random_uuid(), %1$L, %2$L, %3$L, %4$L, %5$L, 'ORDER_CANCELLED', %1$L, %6$L, %7$s, %7$s, @fee@,
            @percent@, @reason@, @detail@, @fee@, %7$s - @fee@, 0, %8$L, NOW(), @bearer@, @company@)$q$,
    :'ord', :'con', :'cust', :'ord_number', :'con_number', :'cur', :'plan_paid', :'some_user'));
CREATE FUNCTION pg_temp.settlement(fee TEXT, percent TEXT, reason TEXT, bearer TEXT, company TEXT) RETURNS TEXT
    LANGUAGE sql AS $$
    SELECT replace(replace(replace(replace(replace(replace((SELECT stmt FROM qa99f_settle), '@fee@', fee),
           '@percent@', percent), '@reason@', reason), '@detail@', CASE WHEN reason = 'NULL' THEN 'NULL'
           ELSE '''Chi tiet''' END), '@bearer@', bearer), '@company@', company)
$$;
SELECT pg_temp.expect_fail_with('FB20 the company bearing a fee of the customer''s too',
    pg_temp.settlement('1', 'NULL', '''In hong''', '''COMPANY''', '500000'), 'ck_order_settlement_fee_bearer');
SELECT pg_temp.expect_fail_with('FB21 the company bearing a share',
    pg_temp.settlement('0', '10', 'NULL', '''COMPANY''', '500000'), 'ck_order_settlement_fee_bearer');
SELECT pg_temp.expect_fail_with('FB22 a company-borne fee with no reason',
    pg_temp.settlement('0', 'NULL', 'NULL', '''COMPANY''', '500000'), 'ck_order_settlement_fee_bearer');
SELECT pg_temp.expect_fail_with('FB23 a company amount the customer bears',
    pg_temp.settlement('0', 'NULL', '''In hong''', '''CUSTOMER''', '500000'), 'ck_order_settlement_fee_bearer');
SELECT pg_temp.expect_fail_with('FB24 the company bearing nothing',
    pg_temp.settlement('0', 'NULL', '''In hong''', '''COMPANY''', '0'), 'ck_order_settlement_fee_bearer');
SELECT pg_temp.expect_fail_with('FB25 the customer bearing no fee',
    pg_temp.settlement('0', 'NULL', 'NULL', '''CUSTOMER''', '0'), 'ck_order_settlement_fee_bearer');
SELECT pg_temp.expect_fail_with('FB26 a company amount in part of a dong',
    pg_temp.settlement('0', 'NULL', '''In hong''', '''COMPANY''', '500000.5'), 'ck_order_settlement_fee_bearer');
SELECT pg_temp.expect_fail_with('FB27 a reason with no fee of anyone''s',
    pg_temp.settlement('0', 'NULL', '''In hong''', 'NULL', '0'), 'ck_order_settlement_fee_terms');

\echo '--- the rules of an agreed fee hold for the company''s (payment.check_order_settlement)'
-- Back to an order cancelled before printing started, nothing agreed on it yet.
UPDATE ordering.customer_order SET cancellation_fee_bearer = NULL, cancellation_fee_amount = NULL,
       cancellation_fee_reason = NULL, cancellation_fee_detail = NULL, printing_started_at = NULL
 WHERE id = :'ord';
SET LOCAL session_replication_role = origin;
SELECT pg_temp.expect_fail_with('FB30 a company-borne fee before mass printing started (17 BR-11)',
    pg_temp.settlement('0', 'NULL', '''In hong''', '''COMPANY''', '500000'), 'no fee before mass printing');
SET LOCAL session_replication_role = replica;
UPDATE ordering.customer_order SET printing_started_at = NOW() WHERE id = :'ord';
SET LOCAL session_replication_role = origin;
SELECT pg_temp.expect_fail_with('FB31 a company-borne fee above what the order is worth (17 §4.8 step 30)',
    pg_temp.settlement('0', 'NULL', '''In hong''', '''COMPANY''', (:'worth'::numeric + 1)::numeric(19, 0)::text),
    'above what the order is worth');
SELECT pg_temp.expect_ok('FB32 the cancellation with a fee the company bears: everything collected refundable',
    pg_temp.settlement('0', 'NULL', '''In hong''', '''COMPANY''', :'company_ok'));

ROLLBACK;
\echo 'PASS 99_fee_bearer'
