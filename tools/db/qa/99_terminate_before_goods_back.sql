-- =============================================================================
-- Adversarial checks: P7c, fixing P7a - a termination before the goods are back (V20270401001000; kltn-docs 17
-- §4.15 step 64, row "Chấm dứt"). A shipment the driver recorded DELIVERY_FAILED may have its units owed again (closed
-- for nothing, path fixed) so the closure of the rest closes them; only on that path, never for LOST / DAMAGED (the
-- carrier's, settled), never on a shipment still out. Needs the demo seed (two DELIVERED shipments). Rolled back at the
-- end.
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

-- Two delivered shipments of the demo made, by hand and with the triggers off, one failed (REFUSED, its goods riding
-- back: no receipt yet) and one still out - the states the checks are about, which the demo has none of.
CREATE TEMP TABLE fx AS
SELECT (SELECT id FROM ordering.order_shipment WHERE status = 'DELIVERED' AND units_closed_at IS NULL
          ORDER BY id LIMIT 1) AS failed_id,
       (SELECT id FROM ordering.order_shipment WHERE status = 'DELIVERED' AND units_closed_at IS NULL
          ORDER BY id OFFSET 1 LIMIT 1) AS out_id;
SET session_replication_role = replica;
UPDATE ordering.order_shipment SET status = 'DELIVERY_FAILED', failure_reason = 'REFUSED', delivered_on = NULL
 WHERE id = (SELECT failed_id FROM fx);
UPDATE ordering.order_shipment SET status = 'HANDED_OVER', outcome_at = NULL, outcome_by = NULL, delivered_on = NULL
 WHERE id = (SELECT out_id FROM fx);
SET session_replication_role = origin;
SELECT pg_temp.expect_true('a failed shipment still holding its units, and one still out',
    (SELECT failed_id FROM fx) IS NOT NULL AND (SELECT out_id FROM fx) IS NOT NULL);

SELECT pg_temp.expect_fail('units owed again on a failed shipment fix its path',
    format($$UPDATE ordering.order_shipment SET units_closed_at = now() WHERE id = %L$$, (SELECT failed_id FROM fx)));
SELECT pg_temp.expect_fail('a DAMAGED failure is the carrier''s: settled, never owed again',
    format($$UPDATE ordering.order_shipment SET failure_reason = 'DAMAGED', units_closed_at = now(),
              path_fixed_at = now() WHERE id = %L$$, (SELECT failed_id FROM fx)));
SELECT pg_temp.expect_fail('a shipment still out has nothing owed again',
    format($$UPDATE ordering.order_shipment SET units_closed_at = now(), path_fixed_at = now() WHERE id = %L$$,
           (SELECT out_id FROM fx)));
SELECT pg_temp.expect_ok('a termination before the receipt: the failed shipment''s units owed again, its path fixed',
    format($$UPDATE ordering.order_shipment SET units_closed_at = now(), path_fixed_at = now() WHERE id = %L$$,
           (SELECT failed_id FROM fx)));
SELECT pg_temp.expect_fail('and they stay so',
    format($$UPDATE ordering.order_shipment SET units_closed_at = NULL WHERE id = %L$$, (SELECT failed_id FROM fx)));

ROLLBACK;
