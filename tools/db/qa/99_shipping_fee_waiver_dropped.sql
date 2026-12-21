-- =============================================================================
-- Adversarial checks: the WF-05 Q-19 shipping fee waiver is gone (V20270421006000; owner decision 18/12/2026). Its
-- columns and trigger are dropped; what they also held stays held: a closure of the rest keeps a fee of at most the
-- goods it closed (ck_order_settlement_closure_fee), a shipment's closed units stay closed and carry a value only once
-- closed. Needs the demo seed (a DELIVERED shipment). Rolled back at the end.
-- =============================================================================
BEGIN;
CREATE FUNCTION pg_temp.expect_fail_with(label TEXT, stmt TEXT, needle TEXT) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    BEGIN
        EXECUTE stmt;
        SET CONSTRAINTS ALL IMMEDIATE;
        SET CONSTRAINTS ALL DEFERRED;
    EXCEPTION WHEN OTHERS THEN
        IF position(needle IN SQLERRM) = 0 THEN
            RAISE EXCEPTION 'FAIL  %: refused for another reason [%]', label, SQLERRM;
        END IF;
        RAISE NOTICE 'ok    %  [%]', label, left(SQLERRM, 110);
        RETURN;
    END;
    RAISE EXCEPTION 'FAIL  %: the database accepted it', label;
END $$;

CREATE FUNCTION pg_temp.expect_true(label TEXT, condition BOOLEAN) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF condition IS NOT TRUE THEN
        RAISE EXCEPTION 'FAIL  %', label;
    END IF;
    RAISE NOTICE 'ok    %', label;
END $$;

SELECT pg_temp.expect_true('no column holds a shipping fee waiver any more',
    NOT EXISTS (SELECT 1 FROM information_schema.columns
                 WHERE (table_schema, table_name, column_name) IN (
                       ('payment', 'order_settlement', 'shipping_fee_waived_amount'),
                       ('payment', 'order_settlement', 'returned_goods_amount'),
                       ('ordering', 'order_shipment', 'shipping_fee_waived'),
                       ('ordering', 'order_remainder_closure', 'shipping_fee_waived'))));
SELECT pg_temp.expect_true('the waiver trigger and its function are gone',
    NOT EXISTS (SELECT 1 FROM pg_trigger WHERE tgname = 'tg_order_settlement_shipping_waiver')
    AND to_regprocedure('payment.check_order_settlement_shipping_waiver()') IS NULL);
SELECT pg_temp.expect_true('the shipment closure trigger still stands',
    EXISTS (SELECT 1 FROM pg_trigger WHERE tgname = 'tg_order_shipment_units_closed'));

-- A closure of the rest above the goods it closed: one made by hand from any settlement row, the other rules kept true.
CREATE TEMP TABLE fx AS
SELECT (SELECT id FROM ordering.order_shipment WHERE status = 'DELIVERED' AND units_closed_at IS NULL
          ORDER BY id LIMIT 1) AS shipment_id;
SELECT pg_temp.expect_true('a delivered shipment to work on', (SELECT shipment_id FROM fx) IS NOT NULL);

-- With the triggers off, so that the CHECK constraints alone answer (they are tested in the order of their names).
SET session_replication_role = replica;
SELECT pg_temp.expect_fail_with('a closure keeps a fee of at most the goods it closed',
    $$INSERT INTO payment.order_settlement (id, order_id, contract_id, customer_id, order_number, contract_number, kind,
          source_id, currency, collected_amount, closed_amount, reduced_amount, surplus_amount, fee_amount,
          fee_reason, fee_detail, fee_covered_amount, refundable_amount, fee_owed_amount, settled_at, version, created_at,
          created_by)
      SELECT gen_random_uuid(), o.id, c.id, o.customer_id, o.order_number, c.contract_number, 'REMAINDER_CLOSED',
             gen_random_uuid(), 'VND', 0, 100, 100, 0, 101, 'qa', 'qa', 0, 0, 101, now(), 0, now(), 'qa'
        FROM ordering.sales_contract c JOIN ordering.customer_order o ON o.id = c.order_id LIMIT 1$$,
    'ck_order_settlement_closure_fee');

SELECT pg_temp.expect_fail_with('an open shipment carries no closed value',
    format($$UPDATE ordering.order_shipment SET closed_goods_value = 10 WHERE id = %L$$, (SELECT shipment_id FROM fx)),
    'ck_order_shipment_closed_money');
SET session_replication_role = origin;

ROLLBACK;
