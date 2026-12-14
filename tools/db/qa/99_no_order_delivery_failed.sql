-- =============================================================================
-- Adversarial checks: P9 - a failed delivery is no order status (V20270402001000; kltn-docs 17 §5.1, GT-9, GT-34).
-- No edge leads into DELIVERY_FAILED and no order is in it; a delivered order corrected to a failure goes back to
-- SHIPPED, a termination with nothing delivered goes SHIPPED → RETURNED, a claim ending without money goes back to
-- SHIPPED. A legacy DELIVERY_FAILED row still leaves, without its reason. Needs the demo seed (a DELIVERED order).
-- Rolled back at the end.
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

-- ---------------------------------------------------------------- the table of edges
SELECT pg_temp.expect_true('no edge leads into DELIVERY_FAILED',
    NOT EXISTS (SELECT 1 FROM ordering.order_status_transition WHERE to_status = 'DELIVERY_FAILED'));
SELECT pg_temp.expect_true('its edges out stay, for the rows written before',
    (SELECT count(*) FROM ordering.order_status_transition WHERE from_status = 'DELIVERY_FAILED') = 5);
SELECT pg_temp.expect_true('SHIPPED → RETURNED, RETURN_REQUESTED / RETURNED → SHIPPED in their place',
    (SELECT count(*) FROM ordering.order_status_transition
      WHERE (from_status, to_status) IN (('SHIPPED', 'RETURNED'), ('RETURN_REQUESTED', 'SHIPPED'),
                                         ('RETURNED', 'SHIPPED'), ('DELIVERED', 'SHIPPED'))) = 4);

-- ---------------------------------------------------------------- the rows
SELECT pg_temp.expect_true('no order is DELIVERY_FAILED',
    NOT EXISTS (SELECT 1 FROM ordering.customer_order WHERE status = 'DELIVERY_FAILED'));
SELECT pg_temp.expect_true('no order carries a failed delivery''s reason',
    NOT EXISTS (SELECT 1 FROM ordering.customer_order WHERE delivery_failure_reason IS NOT NULL));
SELECT pg_temp.expect_true('nothing goes back to DELIVERY_FAILED from a hold or a claim',
    NOT EXISTS (SELECT 1 FROM ordering.customer_order
                 WHERE status_before_hold = 'DELIVERY_FAILED' OR status_before_return = 'DELIVERY_FAILED'));

-- ---------------------------------------------------------------- moving an order
SELECT o.id AS delivered_order FROM ordering.customer_order o
 WHERE o.status = 'DELIVERED' AND o.completed_at IS NULL AND o.shipped_at IS NOT NULL ORDER BY o.id LIMIT 1 \gset
SELECT pg_temp.expect_true('a DELIVERED order of the demo', :'delivered_order' IS NOT NULL);

SELECT pg_temp.expect_fail('DELIVERED → DELIVERY_FAILED: a correction to a failure no longer moves the order there',
    format($$UPDATE ordering.customer_order SET status = 'DELIVERY_FAILED', delivery_failure_reason = 'CUSTOMER_ABSENT'
              WHERE id = %L$$, :'delivered_order'));
SELECT pg_temp.expect_ok('DELIVERED → SHIPPED: no longer delivered in full',
    format($$UPDATE ordering.customer_order SET status = 'SHIPPED' WHERE id = %L$$, :'delivered_order'));
SELECT pg_temp.expect_fail('SHIPPED → DELIVERY_FAILED: a failed delivery leaves the order SHIPPED',
    format($$UPDATE ordering.customer_order SET status = 'DELIVERY_FAILED', delivery_failure_reason = 'REFUSED'
              WHERE id = %L$$, :'delivered_order'));

-- A legacy row, made by hand with the triggers off: it still leaves, and its reason goes with it.
SET session_replication_role = replica;
UPDATE ordering.customer_order SET status = 'DELIVERY_FAILED', delivery_failure_reason = 'REFUSED'
 WHERE id = :'delivered_order';
SET session_replication_role = origin;
SELECT pg_temp.expect_fail('a legacy DELIVERY_FAILED order leaves without its failure reason',
    format($$UPDATE ordering.customer_order SET status = 'SHIPPED' WHERE id = %L$$, :'delivered_order'));
SELECT pg_temp.expect_ok('a legacy DELIVERY_FAILED order → SHIPPED',
    format($$UPDATE ordering.customer_order SET status = 'SHIPPED', delivery_failure_reason = NULL WHERE id = %L$$,
           :'delivered_order'));

ROLLBACK;
