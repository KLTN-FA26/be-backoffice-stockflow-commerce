-- =============================================================================
-- Adversarial checks: GT-30 - a delivery failure case delivered again twice is picked once per release
-- (V20270402001100). The pick names the release it picks (redelivery_released_at, filled by tg_pick_redelivery_case
-- from the case), the key counts it: a second pick of the same release is refused, a pick of a later release is not;
-- the release a pick names never changes, and only a case's pick names one. Needs the demo seed (a delivered shipment
-- of a delivery batch). Rolled back at the end.
-- =============================================================================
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

-- Fixture: a delivered shipment of a delivery batch of the demo, and a case of it released for redelivery - written
-- with triggers off (how a case is decided and released is not this file's subject).
CREATE TEMP TABLE fx AS
SELECT s.id AS shipment_id, s.order_id, o.order_number, s.delivery_batch_id,
       coalesce(o.shipping_warehouse_id, o.warehouse_id) AS warehouse_id,
       md5('qa-pick-release:case')::uuid AS case_id
  FROM ordering.order_shipment s JOIN ordering.customer_order o ON o.id = s.order_id
 WHERE s.status = 'DELIVERED' AND s.delivery_batch_id IS NOT NULL
 ORDER BY s.id LIMIT 1;
SELECT pg_temp.expect_true('the demo has a delivered shipment of a batch', (SELECT count(*) FROM fx) = 1);
SET session_replication_role = replica;
INSERT INTO ordering.delivery_failure_case (id, order_id, shipment_id, delivery_batch_id, warehouse_id, failure_reason,
                                            status, opened_at, legacy, receipt_id, receipt_number, goods_back_at,
                                            decided_at, decided_by, decision_note, released_at, released_by, carrier_claim)
SELECT case_id, order_id, shipment_id, delivery_batch_id, warehouse_id, 'CUSTOMER_ABSENT', 'REDELIVERY',
       now() - interval '2 days', true, md5('qa-pick-release:receipt')::uuid, 'GR-QA-PICK-RELEASE', now(),
       now(), (SELECT id FROM identity.app_user ORDER BY id LIMIT 1), 'Giao lại',
       TIMESTAMPTZ '2027-04-01 08:00:00+07', (SELECT id FROM identity.app_user ORDER BY id LIMIT 1), true
  FROM fx;
SET session_replication_role = origin;

SELECT pg_temp.expect_true('the key counts the release',
    (SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = 'uk_fulfillment_pick_order_batch')
        LIKE '%redelivery_released_at%');

-- 1. The first trip's pick names the case's release, whatever the insert said.
SELECT pg_temp.expect_ok('a pick of the released case',
    format($$INSERT INTO fulfillment.pick (id, order_id, order_number, warehouse_id, status, created_at,
              delivery_batch_id, redelivery_case_id, redelivery_released_at)
              VALUES (md5('qa-pick-release:p1')::uuid, %L, %L, %L, 'PENDING', now(), %L, %L, now())$$,
           (SELECT order_id FROM fx), (SELECT order_number FROM fx), (SELECT warehouse_id FROM fx),
           (SELECT delivery_batch_id FROM fx), (SELECT case_id FROM fx)));
SELECT pg_temp.expect_true('it names the case''s release, filled by the trigger',
    (SELECT redelivery_released_at FROM fulfillment.pick WHERE id = md5('qa-pick-release:p1')::uuid)
        = TIMESTAMPTZ '2027-04-01 08:00:00+07');

-- 2. One pick per release.
SELECT pg_temp.expect_fail('a second pick of the same release',
    format($$INSERT INTO fulfillment.pick (id, order_id, order_number, warehouse_id, status, created_at,
              delivery_batch_id, redelivery_case_id)
              VALUES (gen_random_uuid(), %L, %L, %L, 'PENDING', now(), %L, %L)$$,
           (SELECT order_id FROM fx), (SELECT order_number FROM fx), (SELECT warehouse_id FROM fx),
           (SELECT delivery_batch_id FROM fx), (SELECT case_id FROM fx)));

-- 3. GT-30: the trip failed again, the case decided and released again - its second trip is picked.
SET session_replication_role = replica;
UPDATE ordering.delivery_failure_case SET released_at = TIMESTAMPTZ '2027-04-03 08:00:00+07'
 WHERE id = (SELECT case_id FROM fx);
SET session_replication_role = origin;
SELECT pg_temp.expect_ok('a pick of the case''s second release',
    format($$INSERT INTO fulfillment.pick (id, order_id, order_number, warehouse_id, status, created_at,
              delivery_batch_id, redelivery_case_id)
              VALUES (md5('qa-pick-release:p2')::uuid, %L, %L, %L, 'PENDING', now(), %L, %L)$$,
           (SELECT order_id FROM fx), (SELECT order_number FROM fx), (SELECT warehouse_id FROM fx),
           (SELECT delivery_batch_id FROM fx), (SELECT case_id FROM fx)));

-- 4. The release a pick names is written once, and only a case's pick names one.
SELECT pg_temp.expect_fail('the release a pick names changed',
    $$UPDATE fulfillment.pick SET redelivery_released_at = now() WHERE id = md5('qa-pick-release:p2')::uuid$$);
SELECT pg_temp.expect_fail('a release named by a pick of no case',
    format($$INSERT INTO fulfillment.pick (id, order_id, order_number, warehouse_id, status, created_at,
              delivery_batch_id, redelivery_released_at)
              VALUES (gen_random_uuid(), %L, %L, %L, 'PENDING', now(), %L, now())$$,
           (SELECT order_id FROM fx), (SELECT order_number FROM fx), (SELECT warehouse_id FROM fx),
           (SELECT delivery_batch_id FROM fx)));

ROLLBACK;
\echo 'PASS 99_pick_per_redelivery_release'
