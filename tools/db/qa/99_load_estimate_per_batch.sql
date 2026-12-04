-- =============================================================================
-- Adversarial checks of the load estimate per delivery batch (V20270131000400; HOP-DONG-API-2 LE): one CURRENT
-- estimate per (order, batch), the whole order being one more key; a batch estimate names its batch and the batch's
-- number together; the batch must exist. Each rule is attacked by the statement that breaks only it (expect_fail_by
-- names the rule). Needs the demo seed's signed schedules for two real batches. Rolled back at the end.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;
CREATE FUNCTION pg_temp.expect_fail_by(label TEXT, rule TEXT, stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    BEGIN
        EXECUTE stmt;
        SET CONSTRAINTS ALL IMMEDIATE;
        SET CONSTRAINTS ALL DEFERRED;
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM NOT LIKE '%' || rule || '%' THEN
            RAISE EXCEPTION 'FAIL  %: refused, but not by %: %', label, rule, SQLERRM;
        END IF;
        RAISE NOTICE 'ok    %  [%]', label, rule;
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

-- Fixtures: an order of its own (no estimate yet) and two batches of the demo's signed schedules.
INSERT INTO ordering.customer_order (id, order_number, customer_id, request_id, status, total_amount, currency,
                                     placed_at, created_at)
VALUES (md5('qa99le:order')::uuid, 'SO-QA-99LE', 'c0000000-0000-4000-8000-000000000001', gen_random_uuid(),
        'PENDING_PAYMENT', 1, 'VND', NOW(), NOW());
CREATE TEMP TABLE qa99le_batch AS
SELECT row_number() OVER (ORDER BY b.id) AS n, b.id
  FROM ordering.delivery_batch b JOIN ordering.sales_contract c ON c.id = b.contract_id
 WHERE c.status IN ('SIGNED', 'COMPLETED')
 ORDER BY b.id LIMIT 2;
SELECT pg_temp.expect_true('F0 the demo seed has two batches of signed schedules to name',
    (SELECT count(*) FROM qa99le_batch) = 2);

\echo '--- one CURRENT estimate per order and batch (uk_load_estimate_current, ck_load_estimate_batch)'
SELECT pg_temp.expect_ok('B1 the whole order''s estimate and batch 1''s stand side by side', $q$
    INSERT INTO fulfillment.load_estimate (id, source_type, source_id, mode, status, delivery_batch_id,
                                           delivery_batch_seq)
    VALUES (md5('qa99le:whole')::uuid, 'ORDER', md5('qa99le:order')::uuid, 'SINGLE_TYPE', 'CURRENT', NULL, NULL),
           (md5('qa99le:b1')::uuid, 'ORDER', md5('qa99le:order')::uuid, 'SINGLE_TYPE', 'CURRENT',
            (SELECT id FROM qa99le_batch WHERE n = 1), 1) $q$);
SELECT pg_temp.expect_fail_by('B2 a second CURRENT estimate of the same batch', 'uk_load_estimate_current', $q$
    INSERT INTO fulfillment.load_estimate (id, source_type, source_id, mode, status, delivery_batch_id,
                                           delivery_batch_seq)
    VALUES (gen_random_uuid(), 'ORDER', md5('qa99le:order')::uuid, 'SINGLE_TYPE', 'CURRENT',
            (SELECT id FROM qa99le_batch WHERE n = 1), 1) $q$);
SELECT pg_temp.expect_fail_by('B3 a second CURRENT estimate of the whole order', 'uk_load_estimate_current', $q$
    INSERT INTO fulfillment.load_estimate (id, source_type, source_id, mode, status)
    VALUES (gen_random_uuid(), 'ORDER', md5('qa99le:order')::uuid, 'SINGLE_TYPE', 'CURRENT') $q$);
SELECT pg_temp.expect_ok('B4 another batch has its own, and superseded estimates of a batch are kept', $q$
    INSERT INTO fulfillment.load_estimate (id, source_type, source_id, mode, status, delivery_batch_id,
                                           delivery_batch_seq)
    VALUES (gen_random_uuid(), 'ORDER', md5('qa99le:order')::uuid, 'SINGLE_TYPE', 'CURRENT',
            (SELECT id FROM qa99le_batch WHERE n = 2), 2),
           (gen_random_uuid(), 'ORDER', md5('qa99le:order')::uuid, 'SINGLE_TYPE', 'SUPERSEDED',
            (SELECT id FROM qa99le_batch WHERE n = 1), 1),
           (gen_random_uuid(), 'ORDER', md5('qa99le:order')::uuid, 'SINGLE_TYPE', 'SUPERSEDED',
            (SELECT id FROM qa99le_batch WHERE n = 1), 1) $q$);
SELECT pg_temp.expect_fail_by('B5 a batch estimate without the batch''s number', 'ck_load_estimate_batch', $q$
    INSERT INTO fulfillment.load_estimate (id, source_type, source_id, mode, status, delivery_batch_id)
    VALUES (gen_random_uuid(), 'ORDER', md5('qa99le:order')::uuid, 'SINGLE_TYPE', 'SUPERSEDED',
            (SELECT id FROM qa99le_batch WHERE n = 1)) $q$);
SELECT pg_temp.expect_fail_by('B6 a batch number without the batch', 'ck_load_estimate_batch', $q$
    INSERT INTO fulfillment.load_estimate (id, source_type, source_id, mode, status, delivery_batch_seq)
    VALUES (gen_random_uuid(), 'ORDER', md5('qa99le:order')::uuid, 'SINGLE_TYPE', 'SUPERSEDED', 1) $q$);
SELECT pg_temp.expect_fail_by('B7 a batch that does not exist', 'fk_load_estimate_delivery_batch', $q$
    INSERT INTO fulfillment.load_estimate (id, source_type, source_id, mode, status, delivery_batch_id,
                                           delivery_batch_seq)
    VALUES (gen_random_uuid(), 'ORDER', md5('qa99le:order')::uuid, 'SINGLE_TYPE', 'SUPERSEDED',
            gen_random_uuid(), 1) $q$);
SELECT pg_temp.expect_ok('B8 once batch 1''s estimate is superseded, a new CURRENT one of it', $q$
    UPDATE fulfillment.load_estimate SET status = 'SUPERSEDED' WHERE id = md5('qa99le:b1')::uuid;
    INSERT INTO fulfillment.load_estimate (id, source_type, source_id, mode, status, delivery_batch_id,
                                           delivery_batch_seq)
    VALUES (gen_random_uuid(), 'ORDER', md5('qa99le:order')::uuid, 'SINGLE_TYPE', 'CURRENT',
            (SELECT id FROM qa99le_batch WHERE n = 1), 1) $q$);
SELECT pg_temp.expect_true('B9 the order holds three CURRENT estimates: the whole order and two batches',
    (SELECT count(*) FROM fulfillment.load_estimate
      WHERE source_id = md5('qa99le:order')::uuid AND status = 'CURRENT') = 3);

ROLLBACK;
