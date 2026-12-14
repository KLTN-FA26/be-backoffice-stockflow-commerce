-- =============================================================================
-- Adversarial checks: P7a delivery failure cases (V20270401000100; kltn-docs 17 §4.15, §5.7; GT-1 ... GT-9, GT-30).
-- A case opens when a shipment is DELIVERY_FAILED, before its goods are back; Sales record whose fault it was and one
-- of five decisions, each a row of delivery_failure_decision; the answer period never moves; the D58 columns are never
-- written on a new case, and the D58 rows stay legacy. Needs the demo seed. Rolled back at the end.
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

-- Fixture: a delivered shipment of the demo made a failed one (the shipment's own triggers off for that one statement,
-- in this rolled-back transaction), and a user to decide.
CREATE TEMP TABLE fx AS
SELECT s.id AS shipment_id, s.order_id, s.delivery_batch_id,
       coalesce(o.shipping_warehouse_id, o.warehouse_id) AS warehouse_id,
       (SELECT id FROM identity.app_user ORDER BY id LIMIT 1) AS user_id,
       gen_random_uuid() AS case_id
  FROM ordering.order_shipment s JOIN ordering.customer_order o ON o.id = s.order_id
 WHERE s.status = 'DELIVERED' AND s.delivery_batch_id IS NOT NULL
 ORDER BY s.id LIMIT 1;
SELECT pg_temp.expect_true('the demo has a delivered shipment to fail', (SELECT count(*) FROM fx) = 1);
ALTER TABLE ordering.order_shipment DISABLE TRIGGER USER;
UPDATE ordering.order_shipment SET status = 'DELIVERY_FAILED', failure_reason = 'CUSTOMER_ABSENT', delivered_on = NULL
 WHERE id = (SELECT shipment_id FROM fx);
ALTER TABLE ordering.order_shipment ENABLE TRIGGER USER;

-- 1. The rows before the rewrite are legacy; a new row is not.
SELECT pg_temp.expect_true('every case written before V20270401000100 is legacy',
    NOT EXISTS (SELECT 1 FROM ordering.delivery_failure_case WHERE NOT legacy AND first_failed_on IS NULL));

-- 2. Opening: at the failure, OPEN, undecided, its answer period set.
SELECT pg_temp.expect_fail('a GT case needs its answer period',
    format($$INSERT INTO ordering.delivery_failure_case (id, order_id, shipment_id, delivery_batch_id, warehouse_id,
              failure_reason, status, opened_at, legacy, failed_shipment_id)
              VALUES (%L, %L, %L, %L, %L, 'CUSTOMER_ABSENT', 'OPEN', now(), false, %L)$$,
           gen_random_uuid(), (SELECT order_id FROM fx), (SELECT shipment_id FROM fx), (SELECT delivery_batch_id FROM fx),
           (SELECT warehouse_id FROM fx), (SELECT shipment_id FROM fx)));
SELECT pg_temp.expect_fail('a GT case carries its shipment''s reason',
    format($$INSERT INTO ordering.delivery_failure_case (id, order_id, shipment_id, delivery_batch_id, warehouse_id,
              failure_reason, status, opened_at, legacy, failed_shipment_id, first_failed_on, reply_due_on)
              VALUES (%L, %L, %L, %L, %L, 'REFUSED', 'OPEN', now(), false, %L, current_date, current_date + 7)$$,
           gen_random_uuid(), (SELECT order_id FROM fx), (SELECT shipment_id FROM fx), (SELECT delivery_batch_id FROM fx),
           (SELECT warehouse_id FROM fx), (SELECT shipment_id FROM fx)));
SELECT pg_temp.expect_fail('a GT case never writes a D58 column (carrier_claim)',
    format($$INSERT INTO ordering.delivery_failure_case (id, order_id, shipment_id, delivery_batch_id, warehouse_id,
              failure_reason, status, opened_at, legacy, failed_shipment_id, first_failed_on, reply_due_on,
              carrier_claim)
              VALUES (%L, %L, %L, %L, %L, 'CUSTOMER_ABSENT', 'OPEN', now(), false, %L, current_date, current_date + 7,
              true)$$,
           gen_random_uuid(), (SELECT order_id FROM fx), (SELECT shipment_id FROM fx), (SELECT delivery_batch_id FROM fx),
           (SELECT warehouse_id FROM fx), (SELECT shipment_id FROM fx)));
SELECT pg_temp.expect_ok('a GT case opens OPEN at the failure, before the goods are back',
    format($$INSERT INTO ordering.delivery_failure_case (id, order_id, shipment_id, delivery_batch_id, warehouse_id,
              failure_reason, status, opened_at, legacy, failed_shipment_id, first_failed_on, reply_due_on)
              VALUES (%L, %L, %L, %L, %L, 'CUSTOMER_ABSENT', 'OPEN', now(), false, %L, current_date - 10,
              current_date - 3)$$,
           (SELECT case_id FROM fx), (SELECT order_id FROM fx), (SELECT shipment_id FROM fx),
           (SELECT delivery_batch_id FROM fx), (SELECT warehouse_id FROM fx), (SELECT shipment_id FROM fx)));
SELECT pg_temp.expect_fail('a legacy case is not opened on a shipment only DELIVERY_FAILED',
    format($$INSERT INTO ordering.delivery_failure_case (id, order_id, shipment_id, delivery_batch_id, warehouse_id,
              failure_reason, status, opened_at, legacy)
              VALUES (%L, %L, %L, %L, %L, 'CUSTOMER_ABSENT', 'OPEN', now(), true)$$,
           gen_random_uuid(), (SELECT order_id FROM fx), (SELECT shipment_id FROM fx), (SELECT delivery_batch_id FROM fx),
           (SELECT warehouse_id FROM fx)));

-- 3. GT-4: the answer period never moves; legacy is fixed.
SELECT pg_temp.expect_fail('the answer period is not reset',
    format($$UPDATE ordering.delivery_failure_case SET reply_due_on = reply_due_on + 7 WHERE id = %L$$,
           (SELECT case_id FROM fx)));
SELECT pg_temp.expect_fail('a GT case does not become legacy',
    format($$UPDATE ordering.delivery_failure_case SET legacy = true WHERE id = %L$$, (SELECT case_id FROM fx)));

-- 4. Decisions: their shape.
SELECT pg_temp.expect_fail('a seller''s fault neither holds nor terminates',
    format($$INSERT INTO ordering.delivery_failure_decision (id, case_id, seq, decision, fault_group, basis_note,
              decided_by, decided_at) VALUES (%L, %L, 1, 'HOLD_FOR_CUSTOMER', 'SELLER', 'x', %L, now())$$,
           gen_random_uuid(), (SELECT case_id FROM fx), (SELECT user_id FROM fx)));
SELECT pg_temp.expect_fail('a termination says AGREED or NOTICE',
    format($$INSERT INTO ordering.delivery_failure_decision (id, case_id, seq, decision, fault_group, basis_note,
              decided_by, decided_at) VALUES (%L, %L, 1, 'TERMINATE', 'CUSTOMER', 'x', %L, now())$$,
           gen_random_uuid(), (SELECT case_id FROM fx), (SELECT user_id FROM fx)));
SELECT pg_temp.expect_fail('a redelivery with the next batch names it',
    format($$INSERT INTO ordering.delivery_failure_decision (id, case_id, seq, decision, fault_group, basis_note,
              decided_by, decided_at) VALUES (%L, %L, 1, 'REDELIVER_WITH_NEXT_BATCH', 'CUSTOMER', 'x', %L, now())$$,
           gen_random_uuid(), (SELECT case_id FROM fx), (SELECT user_id FROM fx)));
SELECT pg_temp.expect_fail('a seller''s fault carries no fee',
    format($$INSERT INTO ordering.delivery_failure_decision (id, case_id, seq, decision, fault_group, basis_note,
              fee_net, fee_tax_rate, fee_tax, decided_by, decided_at)
              VALUES (%L, %L, 1, 'REDELIVER_SEPARATE', 'SELLER', 'x', 100000, 8, 8000, %L, now())$$,
           gen_random_uuid(), (SELECT case_id FROM fx), (SELECT user_id FROM fx)));
SELECT pg_temp.expect_fail('a fee above 0 names the item opened for it (15 BR-35)',
    format($$INSERT INTO ordering.delivery_failure_decision (id, case_id, seq, decision, fault_group, basis_note,
              fee_net, fee_tax_rate, fee_tax, decided_by, decided_at)
              VALUES (%L, %L, 1, 'REDELIVER_SEPARATE', 'CUSTOMER', 'x', 100000, 8, 8000, %L, now())$$,
           gen_random_uuid(), (SELECT case_id FROM fx), (SELECT user_id FROM fx)));
SELECT pg_temp.expect_fail('a new address names an amendment of the order',
    format($$INSERT INTO ordering.delivery_failure_decision (id, case_id, seq, decision, fault_group, basis_note,
              address_amendment_id, decided_by, decided_at)
              VALUES (%L, %L, 1, 'REDELIVER_NEW_ADDRESS', 'CUSTOMER', 'x', %L, %L, now())$$,
           gen_random_uuid(), (SELECT case_id FROM fx),
           (SELECT a.id FROM ordering.order_address_change a WHERE a.order_id <> (SELECT order_id FROM fx) LIMIT 1),
           (SELECT user_id FROM fx)));

-- 5. A hold for the customer: decided before the goods are back, AWAITING_CUSTOMER, the decision written first.
CREATE TEMP TABLE fx_decision AS SELECT gen_random_uuid() AS id, date_trunc('milliseconds', now()) AS at;
SELECT pg_temp.expect_fail('a case follows only a decision recorded first',
    format($$UPDATE ordering.delivery_failure_case SET status = 'AWAITING_CUSTOMER', fault_group = 'CUSTOMER',
              decided_by = %L, decided_at = %L, decision_note = 'x' WHERE id = %L$$,
           (SELECT user_id FROM fx), (SELECT at FROM fx_decision), (SELECT case_id FROM fx)));
SELECT pg_temp.expect_ok('the hold is recorded',
    format($$INSERT INTO ordering.delivery_failure_decision (id, case_id, seq, decision, fault_group, basis_note,
              decided_by, decided_at) VALUES (%L, %L, 1, 'HOLD_FOR_CUSTOMER', 'CUSTOMER', 'customer asked', %L, %L)$$,
           (SELECT id FROM fx_decision), (SELECT case_id FROM fx), (SELECT user_id FROM fx),
           (SELECT at FROM fx_decision)));
SELECT pg_temp.expect_ok('the case waits for the customer, no receipt needed (GT-6)',
    format($$UPDATE ordering.delivery_failure_case SET status = 'AWAITING_CUSTOMER', fault_group = 'CUSTOMER',
              decided_by = %L, decided_at = %L, decision_note = 'customer asked' WHERE id = %L$$,
           (SELECT user_id FROM fx), (SELECT at FROM fx_decision), (SELECT case_id FROM fx)));
SELECT pg_temp.expect_fail('a decision is not rewritten',
    format($$UPDATE ordering.delivery_failure_decision SET basis_note = 'other' WHERE id = %L$$,
           (SELECT id FROM fx_decision)));
SELECT pg_temp.expect_fail('a decision is not deleted',
    format($$DELETE FROM ordering.delivery_failure_decision WHERE id = %L$$, (SELECT id FROM fx_decision)));
SELECT pg_temp.expect_fail('a redelivery waits for the goods back (GT-3)',
    format($$UPDATE ordering.delivery_failure_case SET status = 'REDELIVERY', redelivery_mode = 'OWN_TRIP',
              redelivery_fee_net = 0, redelivery_fee_tax_rate = 8, redelivery_fee_tax = 0 WHERE id = %L$$,
           (SELECT case_id FROM fx)));
SELECT pg_temp.expect_ok('the hold is withdrawn, once',
    format($$UPDATE ordering.delivery_failure_decision SET withdrawn_at = now(), withdrawn_by = %L,
              withdrawn_reason = 'customer called back' WHERE id = %L$$,
           (SELECT user_id FROM fx), (SELECT id FROM fx_decision)));
SELECT pg_temp.expect_fail('a withdrawal is not rewritten',
    format($$UPDATE ordering.delivery_failure_decision SET withdrawn_reason = 'other' WHERE id = %L$$,
           (SELECT id FROM fx_decision)));
SELECT pg_temp.expect_ok('the case is OPEN again, undecided',
    format($$UPDATE ordering.delivery_failure_case SET status = 'OPEN', fault_group = NULL, decided_by = NULL,
              decided_at = NULL, decision_note = NULL WHERE id = %L$$, (SELECT case_id FROM fx)));

-- 6. A termination closes it TERMINATED, for good.
SELECT pg_temp.expect_fail('a cancelled GT case says why it closed',
    format($$UPDATE ordering.delivery_failure_case SET status = 'CANCELLED', decided_by = %L, decided_at = now(),
              decision_note = 'ended', closed_at = now(), closed_by = %L, termination_basis = 'AGREED' WHERE id = %L$$,
           (SELECT user_id FROM fx), (SELECT user_id FROM fx), (SELECT case_id FROM fx)));
SELECT pg_temp.expect_ok('a termination closes the case TERMINATED',
    format($$UPDATE ordering.delivery_failure_case SET status = 'CANCELLED', decided_by = %L, decided_at = now(),
              decision_note = 'ended', closed_at = now(), closed_by = %L, termination_basis = 'AGREED',
              closed_reason = 'TERMINATED' WHERE id = %L$$,
           (SELECT user_id FROM fx), (SELECT user_id FROM fx), (SELECT case_id FROM fx)));
SELECT pg_temp.expect_fail('a closed GT case is never reopened (17 §4.6 step 20)',
    format($$UPDATE ordering.delivery_failure_case SET status = 'OPEN', closed_at = NULL, closed_by = NULL,
              closed_reason = NULL, decided_at = NULL, decided_by = NULL, decision_note = NULL,
              termination_basis = NULL WHERE id = %L$$, (SELECT case_id FROM fx)));
SELECT pg_temp.expect_fail('a closed GT case takes no new decision',
    format($$INSERT INTO ordering.delivery_failure_decision (id, case_id, seq, decision, fault_group, basis_note,
              decided_by, decided_at) VALUES (%L, %L, 2, 'HOLD_FOR_CUSTOMER', 'CUSTOMER', 'x', %L, now())$$,
           gen_random_uuid(), (SELECT case_id FROM fx), (SELECT user_id FROM fx)));

-- 7. The fee item check accepts an item a GT decision names (15 BR-35) - its function body mentions the decision.
SELECT pg_temp.expect_true('a FAILED_TRIP_FEE item may be owed by a GT decision',
    pg_get_functiondef('payment.check_delivery_failure_fee_item'::regproc) LIKE '%delivery_failure_decision%');

ROLLBACK;
