-- =============================================================================
-- Adversarial checks: the redelivery fee is entered by the Accountant (V20270421006100; owner decision 18/12/2026).
-- Sales record a decision with no fee; fee_expected says, at the insert, whether one is to be entered (a redelivery of
-- the customer's fault under the failed-delivery clause); the fee columns then move exactly once, on a decision still in
-- force that expects one, from not entered to entered, with who and when. Needs the demo seed. Rolled back at the end.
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

CREATE FUNCTION pg_temp.expect_true(label TEXT, condition BOOLEAN) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF condition IS NOT TRUE THEN
        RAISE EXCEPTION 'FAIL  %', label;
    END IF;
    RAISE NOTICE 'ok    %', label;
END $$;

SELECT pg_temp.expect_true('nothing written before is left waiting for a fee (the backfill)',
    NOT EXISTS (SELECT 1 FROM ordering.delivery_failure_decision WHERE fee_expected AND fee_entered_at IS NULL));
SELECT pg_temp.expect_true('the Accountant holds sales-redelivery-fees READ and CREATE',
    (SELECT count(*) FROM identity.role_permission rp
       JOIN identity.app_role r ON r.id = rp.role_id JOIN identity.permission p ON p.id = rp.permission_id
      WHERE r.code = 'ACCOUNTANT' AND p.code IN ('sales-redelivery-fees:READ', 'sales-redelivery-fees:CREATE')) = 2);

-- Fixture: a delivered shipment of the demo made a failed one, its contract made to print the failed-delivery clause
-- (the triggers of each off for that one statement, in this rolled-back transaction), an OPEN GT case on it, and a
-- user.
CREATE TEMP TABLE fx AS
SELECT s.id AS shipment_id, s.order_id, s.delivery_batch_id,
       coalesce(o.shipping_warehouse_id, o.warehouse_id) AS warehouse_id,
       (SELECT id FROM identity.app_user ORDER BY id LIMIT 1) AS user_id,
       gen_random_uuid() AS case_id, gen_random_uuid() AS decision_id, gen_random_uuid() AS second_id
  FROM ordering.order_shipment s JOIN ordering.customer_order o ON o.id = s.order_id
 WHERE s.status = 'DELIVERED' AND s.delivery_batch_id IS NOT NULL
   AND EXISTS (SELECT 1 FROM ordering.sales_contract sc WHERE sc.order_id = s.order_id AND sc.status <> 'CANCELLED')
 ORDER BY s.id LIMIT 1;
SELECT pg_temp.expect_true('the demo has a delivered shipment of a contract to fail', (SELECT count(*) FROM fx) = 1);
ALTER TABLE ordering.sales_contract DISABLE TRIGGER USER;
UPDATE ordering.sales_contract SET failed_delivery_fee_clause = TRUE,
       shortfall_choice_days = coalesce(shortfall_choice_days, 7)
 WHERE order_id = (SELECT order_id FROM fx) AND status <> 'CANCELLED';
ALTER TABLE ordering.sales_contract ENABLE TRIGGER USER;
SELECT pg_temp.expect_true('its contract prints the clause',
    ordering.contract_charges_failed_delivery((SELECT order_id FROM fx)));
ALTER TABLE ordering.order_shipment DISABLE TRIGGER USER;
UPDATE ordering.order_shipment SET status = 'DELIVERY_FAILED', failure_reason = 'CUSTOMER_ABSENT', delivered_on = NULL
 WHERE id = (SELECT shipment_id FROM fx);
ALTER TABLE ordering.order_shipment ENABLE TRIGGER USER;
SELECT pg_temp.expect_ok('a GT case opens',
    format($$INSERT INTO ordering.delivery_failure_case (id, order_id, shipment_id, delivery_batch_id, warehouse_id,
              failure_reason, status, opened_at, legacy, failed_shipment_id, first_failed_on, reply_due_on)
              VALUES (%L, %L, %L, %L, %L, 'CUSTOMER_ABSENT', 'OPEN', now(), false, %L, current_date - 2,
              current_date + 5)$$,
           (SELECT case_id FROM fx), (SELECT order_id FROM fx), (SELECT shipment_id FROM fx),
           (SELECT delivery_batch_id FROM fx), (SELECT warehouse_id FROM fx), (SELECT shipment_id FROM fx)));

-- 1. The decision is recorded with no fee, and with the right expectation.
SELECT pg_temp.expect_fail('Sales type no fee at the decision',
    format($$INSERT INTO ordering.delivery_failure_decision (id, case_id, seq, decision, fault_group, basis_note,
              fee_expected, fee_net, fee_tax_rate, fee_tax, decided_by, decided_at)
              VALUES (%L, %L, 1, 'REDELIVER_SEPARATE', 'CUSTOMER', 'x', true, 100000, 8, 8000, %L, now())$$,
           gen_random_uuid(), (SELECT case_id FROM fx), (SELECT user_id FROM fx)));
SELECT pg_temp.expect_fail('nor an entry at the decision',
    format($$INSERT INTO ordering.delivery_failure_decision (id, case_id, seq, decision, fault_group, basis_note,
              fee_expected, fee_entered_at, fee_entered_by, decided_by, decided_at)
              VALUES (%L, %L, 1, 'REDELIVER_SEPARATE', 'CUSTOMER', 'x', true, now(), %L, %L, now())$$,
           gen_random_uuid(), (SELECT case_id FROM fx), (SELECT user_id FROM fx), (SELECT user_id FROM fx)));
SELECT pg_temp.expect_fail('a customer''s redelivery under the clause expects a fee',
    format($$INSERT INTO ordering.delivery_failure_decision (id, case_id, seq, decision, fault_group, basis_note,
              fee_expected, decided_by, decided_at)
              VALUES (%L, %L, 1, 'REDELIVER_SEPARATE', 'CUSTOMER', 'x', false, %L, now())$$,
           gen_random_uuid(), (SELECT case_id FROM fx), (SELECT user_id FROM fx)));
SELECT pg_temp.expect_fail('a seller''s fault expects none',
    format($$INSERT INTO ordering.delivery_failure_decision (id, case_id, seq, decision, fault_group, basis_note,
              fee_expected, decided_by, decided_at)
              VALUES (%L, %L, 1, 'REDELIVER_SEPARATE', 'SELLER', 'x', true, %L, now())$$,
           gen_random_uuid(), (SELECT case_id FROM fx), (SELECT user_id FROM fx)));
SELECT pg_temp.expect_ok('the redelivery is recorded, its fee expected',
    format($$INSERT INTO ordering.delivery_failure_decision (id, case_id, seq, decision, fault_group, basis_note,
              fee_expected, decided_by, decided_at)
              VALUES (%L, %L, 1, 'REDELIVER_SEPARATE', 'CUSTOMER', 'asked again', true, %L, now())$$,
           (SELECT decision_id FROM fx), (SELECT case_id FROM fx), (SELECT user_id FROM fx)));
SELECT pg_temp.expect_true('it is on Accounting''s worklist index',
    EXISTS (SELECT 1 FROM ordering.delivery_failure_decision WHERE id = (SELECT decision_id FROM fx)
               AND fee_expected AND fee_entered_at IS NULL AND withdrawn_at IS NULL));

-- 2. The entry: once, with who and when.
SELECT pg_temp.expect_fail('an entry names who entered it',
    format($$UPDATE ordering.delivery_failure_decision SET fee_entered_at = now() WHERE id = %L$$,
           (SELECT decision_id FROM fx)));
SELECT pg_temp.expect_fail('a fee above 0 names its item',
    format($$UPDATE ordering.delivery_failure_decision SET fee_net = 100000, fee_tax_rate = 8, fee_tax = 8000,
              fee_entered_at = now(), fee_entered_by = %L WHERE id = %L$$,
           (SELECT user_id FROM fx), (SELECT decision_id FROM fx)));
SELECT pg_temp.expect_fail('the expectation never changes',
    format($$UPDATE ordering.delivery_failure_decision SET fee_expected = false WHERE id = %L$$,
           (SELECT decision_id FROM fx)));
SELECT pg_temp.expect_ok('the Accountant enters 0',
    format($$UPDATE ordering.delivery_failure_decision SET fee_entered_at = now(), fee_entered_by = %L WHERE id = %L$$,
           (SELECT user_id FROM fx), (SELECT decision_id FROM fx)));
SELECT pg_temp.expect_fail('an entered fee is not entered again',
    format($$UPDATE ordering.delivery_failure_decision SET fee_entered_at = now() + interval '1 hour' WHERE id = %L$$,
           (SELECT decision_id FROM fx)));
SELECT pg_temp.expect_fail('nor cleared',
    format($$UPDATE ordering.delivery_failure_decision SET fee_entered_at = NULL, fee_entered_by = NULL WHERE id = %L$$,
           (SELECT decision_id FROM fx)));

-- 3. A decision withdrawn before its entry takes no fee afterwards.
SELECT pg_temp.expect_ok('the first decision is withdrawn',
    format($$UPDATE ordering.delivery_failure_decision SET withdrawn_at = now(), withdrawn_by = %L,
              withdrawn_reason = 'customer called back' WHERE id = %L$$,
           (SELECT user_id FROM fx), (SELECT decision_id FROM fx)));
SELECT pg_temp.expect_ok('a second redelivery is recorded',
    format($$INSERT INTO ordering.delivery_failure_decision (id, case_id, seq, decision, fault_group, basis_note,
              fee_expected, decided_by, decided_at)
              VALUES (%L, %L, 2, 'REDELIVER_SEPARATE', 'CUSTOMER', 'asked again', true, %L, now())$$,
           (SELECT second_id FROM fx), (SELECT case_id FROM fx), (SELECT user_id FROM fx)));
SELECT pg_temp.expect_ok('and withdrawn before any fee',
    format($$UPDATE ordering.delivery_failure_decision SET withdrawn_at = now(), withdrawn_by = %L,
              withdrawn_reason = 'customer called back' WHERE id = %L$$,
           (SELECT user_id FROM fx), (SELECT second_id FROM fx)));
SELECT pg_temp.expect_fail('a withdrawn decision takes no fee',
    format($$UPDATE ordering.delivery_failure_decision SET fee_entered_at = now(), fee_entered_by = %L WHERE id = %L$$,
           (SELECT user_id FROM fx), (SELECT second_id FROM fx)));

ROLLBACK;
