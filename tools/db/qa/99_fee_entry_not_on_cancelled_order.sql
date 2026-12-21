-- =============================================================================
-- Adversarial checks: no fee is entered on a cancelled order (V20270421009200; decision of 19/12/2026). The redelivery
-- fee of a decision and the surcharge of an address change after signing are each entered once by the Accountant; on
-- an order CANCELLED both entries are refused by their trigger, while the same entry on an order in another status
-- goes through as before. Needs the demo seed. Rolled back at the end.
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

SELECT pg_temp.expect_true('the demo has a chat message to name as consent', EXISTS (SELECT 1 FROM chat.message));
SELECT pg_temp.expect_ok('the redelivery is recorded, its fee expected',
    format($$INSERT INTO ordering.delivery_failure_decision (id, case_id, seq, decision, fault_group, basis_note,
              fee_expected, decided_by, decided_at)
              VALUES (%L, %L, 1, 'REDELIVER_SEPARATE', 'CUSTOMER', 'asked again', true, %L, now())$$,
           (SELECT decision_id FROM fx), (SELECT case_id FROM fx), (SELECT user_id FROM fx)));

-- Two changes of the address after signing, their surcharge still to enter (written with triggers off; the consent
-- names a demo chat message, which the foreign key checks again on the entry of a row of this transaction).
SET session_replication_role = replica;
INSERT INTO ordering.order_address_change (id, order_id, order_status, new_recipient_name, new_phone, new_line1,
    new_ward_code, new_ward_name, new_province_code, new_province_name, new_country_code, changed_by, changed_at,
    contract_signed, note, evidence_message_id)
SELECT k.id, fx.order_id, 'CONFIRMED', 'Kho B', '0901111222', '5 Pasteur', '26737', 'Da Kao', '79', 'Ho Chi Minh', 'VN',
       fx.user_id, now(), TRUE, 'Khach dong y', (SELECT m.id FROM chat.message m ORDER BY m.id LIMIT 1)
  FROM fx, (VALUES (md5('qa:cancelled-fee:change:1')::uuid), (md5('qa:cancelled-fee:change:2')::uuid)) k (id);
SET session_replication_role = DEFAULT;

-- 1. An order in another status takes the entry as before.
SELECT pg_temp.expect_ok('a surcharge is entered on an order not cancelled',
    format($$UPDATE ordering.order_address_change SET surcharge = 0, surcharge_entered_at = now(),
              surcharge_entered_by = %L WHERE id = md5('qa:cancelled-fee:change:1')::uuid$$, (SELECT user_id FROM fx)));

-- 2. The order cancelled (its triggers off for that one statement): neither entry is taken.
SET session_replication_role = replica;
UPDATE ordering.customer_order SET status = 'CANCELLED', cancellation_reason = 'qa', cancellation_reason_code = 'OTHER'
 WHERE id = (SELECT order_id FROM fx);
SET session_replication_role = DEFAULT;
SELECT pg_temp.expect_fail('no redelivery fee on a cancelled order, 0 included',
    format($$UPDATE ordering.delivery_failure_decision SET fee_entered_at = now(), fee_entered_by = %L WHERE id = %L$$,
           (SELECT user_id FROM fx), (SELECT decision_id FROM fx)));
SELECT pg_temp.expect_fail('no address-change surcharge on a cancelled order, 0 included',
    format($$UPDATE ordering.order_address_change SET surcharge = 0, surcharge_entered_at = now(),
              surcharge_entered_by = %L WHERE id = md5('qa:cancelled-fee:change:2')::uuid$$, (SELECT user_id FROM fx)));
SELECT pg_temp.expect_ok('a decision of a cancelled order is still withdrawn',
    format($$UPDATE ordering.delivery_failure_decision SET withdrawn_at = now(), withdrawn_by = %L,
              withdrawn_reason = 'order cancelled' WHERE id = %L$$,
           (SELECT user_id FROM fx), (SELECT decision_id FROM fx)));

ROLLBACK;
