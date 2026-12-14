-- =============================================================================
-- Adversarial checks: a GT delivery failure case riding with the next batch misses the ride (V20270401001300; kltn-docs
-- 17 §4.15 steps 66-67; round 3 R3-4): the system withdraws its decision after the release - OPEN again, the release
-- cleared - only once its batch left and only while its goods were not handed over. Needs the demo seed. Rolled back.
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

-- Fixture, with the triggers off for each set-up statement (session_replication_role, inside this rolled-back
-- transaction; real rows wherever a key points, since a row written again in this transaction has its keys checked):
-- a delivered shipment of batch 1 of a two-batch demo order failed, its GT case decided to ride with
-- batch 2 and released with it - the state OrderReleaseService leaves.
CREATE TEMP TABLE fx AS
SELECT s.id AS shipment_id, s.order_id, s.delivery_batch_id,
       (SELECT b2.id FROM ordering.delivery_batch b2 WHERE b2.contract_id = b.contract_id AND b2.seq > b.seq
         ORDER BY b2.seq LIMIT 1) AS next_batch_id,
       coalesce(o.shipping_warehouse_id, o.warehouse_id) AS warehouse_id,
       (SELECT id FROM identity.app_user ORDER BY id LIMIT 1) AS user_id,
       gen_random_uuid() AS case_id, gen_random_uuid() AS decision_id, gen_random_uuid() AS next_shipment_id,
       date_trunc('milliseconds', now()) AS at
  FROM ordering.order_shipment s
  JOIN ordering.delivery_batch b ON b.id = s.delivery_batch_id
  JOIN ordering.customer_order o ON o.id = s.order_id
 WHERE s.status = 'DELIVERED'
   AND EXISTS (SELECT 1 FROM ordering.delivery_batch b2 WHERE b2.contract_id = b.contract_id AND b2.seq > b.seq)
 ORDER BY s.id LIMIT 1;
SELECT pg_temp.expect_true('the demo has a delivered shipment of an order with a later batch',
    (SELECT count(*) FROM fx WHERE next_batch_id IS NOT NULL) = 1);

SET LOCAL session_replication_role = replica;
UPDATE ordering.order_shipment SET status = 'DELIVERY_FAILED', failure_reason = 'CUSTOMER_ABSENT', delivered_on = NULL
 WHERE id = (SELECT shipment_id FROM fx);
INSERT INTO ordering.delivery_failure_case (id, order_id, shipment_id, delivery_batch_id, warehouse_id, failure_reason,
                                            status, opened_at, legacy, failed_shipment_id, first_failed_on,
                                            reply_due_on)
SELECT case_id, order_id, shipment_id, delivery_batch_id, warehouse_id, 'CUSTOMER_ABSENT', 'OPEN', at, false,
       shipment_id, current_date - 3, current_date + 4 FROM fx;
INSERT INTO ordering.delivery_failure_decision (id, case_id, seq, decision, fault_group, basis_note,
                                                travels_with_batch_id, decided_by, decided_at)
SELECT decision_id, case_id, 1, 'REDELIVER_WITH_NEXT_BATCH', 'CUSTOMER', 'customer asked', next_batch_id, user_id, at
  FROM fx;
UPDATE ordering.delivery_failure_case c
   SET status = 'REDELIVERY', fault_group = 'CUSTOMER', decided_by = fx.user_id, decided_at = fx.at,
       decision_note = 'customer asked', redelivery_mode = 'WITH_NEXT_BATCH', travels_with_batch_id = fx.next_batch_id,
       redelivery_fee_net = 0, redelivery_fee_tax_rate = 8, redelivery_fee_tax = 0, receipt_id = r.id,
       receipt_number = r.receipt_number, goods_back_at = fx.at, released_at = fx.at, released_by = fx.user_id
  FROM fx, (SELECT id, receipt_number FROM procurement.goods_receipts ORDER BY id LIMIT 1) r
 WHERE c.id = fx.case_id;
SET LOCAL session_replication_role = origin;

-- The withdrawal OrderServiceImpl.withdrawMissedRides writes (DeliveryFailureCase.missedTheRide): OPEN again, the
-- decision and the release cleared, the answer period kept.
CREATE FUNCTION pg_temp.missed_ride(reason TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$UPDATE ordering.delivery_failure_case
                        SET status = 'OPEN', decided_by = NULL, decided_at = NULL, decision_note = NULL,
                            redelivery_mode = NULL, travels_with_batch_id = NULL, redelivery_fee_net = NULL,
                            redelivery_fee_tax_rate = NULL, redelivery_fee_tax = NULL, released_at = NULL,
                            released_by = NULL, redelivery_withdrawn_reason = %L, redelivery_withdrawn_at = now()
                      WHERE id = %L$f$, reason, (SELECT case_id FROM fx))
$$;

SELECT pg_temp.expect_fail('M1 a released ride is not withdrawn before its batch left',
    pg_temp.missed_ride('MISSED_RIDE'));

SET LOCAL session_replication_role = replica;
INSERT INTO ordering.order_shipment (id, order_id, status, amount, handed_over_at, delivery_batch_id)
SELECT next_shipment_id, order_id, 'HANDED_OVER', 1, now(), next_batch_id FROM fx;
SET LOCAL session_replication_role = origin;

SELECT pg_temp.expect_fail('M2 a released redelivery is withdrawn only as a missed ride (not by Sales)',
    pg_temp.missed_ride('SALES'));

SET LOCAL session_replication_role = replica;
UPDATE ordering.delivery_failure_case SET redelivery_shipment_id = (SELECT next_shipment_id FROM fx)
 WHERE id = (SELECT case_id FROM fx);
SET LOCAL session_replication_role = origin;
SELECT pg_temp.expect_fail('M3 goods handed over rode with their batch: never a missed ride',
    replace(pg_temp.missed_ride('MISSED_RIDE'), 'released_by = NULL,', 'released_by = NULL, redelivery_shipment_id = NULL,'));
SET LOCAL session_replication_role = replica;
UPDATE ordering.delivery_failure_case SET redelivery_shipment_id = NULL WHERE id = (SELECT case_id FROM fx);
SET LOCAL session_replication_role = origin;

SELECT pg_temp.expect_ok('M4 the batch left without the goods riding with it: the ride is withdrawn, OPEN again',
    pg_temp.missed_ride('MISSED_RIDE'));
SELECT pg_temp.expect_true('M5 the answer period is kept (GT-4) and the release cleared',
    (SELECT reply_due_on = current_date + 4 AND released_at IS NULL AND status = 'OPEN'
       FROM ordering.delivery_failure_case WHERE id = (SELECT case_id FROM fx)));
SELECT pg_temp.expect_fail('M6 the release of a withdrawn ride does not come back by hand',
    format($$UPDATE ordering.delivery_failure_case SET released_at = now(), released_by = %L WHERE id = %L$$,
           (SELECT user_id FROM fx), (SELECT case_id FROM fx)));

ROLLBACK;
