-- =============================================================================
-- Adversarial checks + happy paths: an order line carries its delivery plan and surcharge, and an order's lines are
-- frozen once it leaves DRAFT (flow audit 2026-12-03 §6.2, V20270301000500) - ck_order_line_batch_cartons,
-- ck_order_line_shipping_surcharge, tg_order_line_frozen (tg_order_placing marks the transaction placing an order).
-- Needs the demo seed: an order past DRAFT with lines and a DRAFT order with lines, both placed before this
-- transaction. Rolled back at the end.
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

CREATE TEMP TABLE qa_lines ON COMMIT DROP AS
SELECT (SELECT l.id FROM ordering.order_line l JOIN ordering.customer_order o ON o.id = l.order_id
         WHERE o.status <> 'DRAFT' AND l.cartons IS NOT NULL ORDER BY l.id LIMIT 1) AS frozen_line,
       (SELECT l.id FROM ordering.order_line l JOIN ordering.customer_order o ON o.id = l.order_id
         WHERE o.status = 'DRAFT' AND l.cartons IS NOT NULL ORDER BY l.id LIMIT 1) AS draft_line;
DO $$ BEGIN
    IF (SELECT frozen_line IS NULL OR draft_line IS NULL FROM qa_lines) THEN
        RAISE EXCEPTION 'FAIL  the demo seed has no order line past DRAFT, or none of a DRAFT order';
    END IF;
END $$;

\echo '--- the delivery plan and the surcharge mirror the quote line''s'
SELECT pg_temp.expect_fail_by('OF1 a split that does not add up to the cartons', 'ck_order_line_batch_cartons', $q$
    UPDATE ordering.order_line SET batch_cartons = ARRAY[cartons + 1] WHERE id = (SELECT draft_line FROM qa_lines) $q$);
SELECT pg_temp.expect_fail_by('OF2 a negative batch', 'ck_order_line_batch_cartons', $q$
    UPDATE ordering.order_line SET batch_cartons = ARRAY[cartons + 1, -1] WHERE id = (SELECT draft_line FROM qa_lines) $q$);
SELECT pg_temp.expect_fail_by('OF3 a batch with no count', 'ck_order_line_batch_cartons', $q$
    UPDATE ordering.order_line SET batch_cartons = ARRAY[cartons, NULL] WHERE id = (SELECT draft_line FROM qa_lines) $q$);
SELECT pg_temp.expect_fail_by('OF4 a surcharge in fractions of a dong', 'ck_order_line_shipping_surcharge', $q$
    UPDATE ordering.order_line SET shipping_surcharge_per_carton = 10.5 WHERE id = (SELECT draft_line FROM qa_lines) $q$);
SELECT pg_temp.expect_fail_by('OF5 a negative surcharge', 'ck_order_line_shipping_surcharge', $q$
    UPDATE ordering.order_line SET shipping_surcharge_per_carton = -1 WHERE id = (SELECT draft_line FROM qa_lines) $q$);
SELECT pg_temp.expect_ok('OF6 a DRAFT order''s line takes a split and a surcharge', $q$
    UPDATE ordering.order_line SET batch_cartons = ARRAY[cartons - 1, 1], shipping_surcharge_per_carton = 25000
     WHERE id = (SELECT draft_line FROM qa_lines) $q$);
SELECT pg_temp.expect_ok('OF7 a DRAFT order''s line changes its delivery date', $q$
    UPDATE ordering.order_line SET requested_delivery_date = COALESCE(requested_delivery_date, CURRENT_DATE) + 1
     WHERE id = (SELECT draft_line FROM qa_lines) $q$);

\echo '--- an order past DRAFT keeps the lines it was placed with'
SELECT pg_temp.expect_fail_by('OF8 a line''s count changed', 'tg_order_line_frozen', $q$
    UPDATE ordering.order_line SET quantity = quantity + 1 WHERE id = (SELECT frozen_line FROM qa_lines) $q$);
SELECT pg_temp.expect_fail_by('OF9 a line''s price changed', 'tg_order_line_frozen', $q$
    UPDATE ordering.order_line SET unit_price = unit_price + 1 WHERE id = (SELECT frozen_line FROM qa_lines) $q$);
SELECT pg_temp.expect_fail_by('OF10 a line''s delivery plan changed', 'tg_order_line_frozen', $q$
    UPDATE ordering.order_line SET batch_cartons = ARRAY[cartons] WHERE id = (SELECT frozen_line FROM qa_lines) $q$);
SELECT pg_temp.expect_fail_by('OF11 a line''s surcharge changed', 'tg_order_line_frozen', $q$
    UPDATE ordering.order_line SET shipping_surcharge_per_carton = COALESCE(shipping_surcharge_per_carton, 0) + 1000
     WHERE id = (SELECT frozen_line FROM qa_lines) $q$);
SELECT pg_temp.expect_fail_by('OF12 a line''s delivery date changed', 'tg_order_line_frozen', $q$
    UPDATE ordering.order_line SET requested_delivery_date = COALESCE(requested_delivery_date, CURRENT_DATE) + 1
     WHERE id = (SELECT frozen_line FROM qa_lines) $q$);
SELECT pg_temp.expect_fail_by('OF13 a line deleted', 'tg_order_line_frozen', $q$
    DELETE FROM ordering.order_line WHERE id = (SELECT frozen_line FROM qa_lines) $q$);
SELECT pg_temp.expect_fail_by('OF14 a line added', 'tg_order_line_frozen', $q$
    INSERT INTO ordering.order_line (id, order_id, sku, quantity, unit_price, currency, uom_conversion_id, cartons,
                                     units_per_carton, tax_rate, tax_amount)
    SELECT gen_random_uuid(), order_id, sku, units_per_carton, unit_price, currency, uom_conversion_id, 1,
           units_per_carton, tax_rate, 0
      FROM ordering.order_line WHERE id = (SELECT frozen_line FROM qa_lines) $q$);
SELECT pg_temp.expect_ok('OF15 a column rewritten to the value it holds is no change', $q$
    UPDATE ordering.order_line SET quantity = quantity, unit_price = unit_price
     WHERE id = (SELECT frozen_line FROM qa_lines) $q$);
SELECT pg_temp.expect_ok('OF16 what was cancelled of a line is not commercial', $q$
    UPDATE ordering.order_line SET cancelled_quantity = cancelled_quantity
     WHERE id = (SELECT frozen_line FROM qa_lines) $q$);

\echo '--- a line this transaction rewrote is still frozen: only the transaction placing the order writes its lines'
SELECT pg_temp.expect_fail_by('OF18 a commercial change after the line was rewritten in this transaction',
    'tg_order_line_frozen', $q$
    UPDATE ordering.order_line SET cancelled_quantity = cancelled_quantity
     WHERE id = (SELECT frozen_line FROM qa_lines);
    UPDATE ordering.order_line SET quantity = quantity + 1 WHERE id = (SELECT frozen_line FROM qa_lines) $q$);
SELECT pg_temp.expect_fail_by('OF19 the mark of placing another order opens nothing here',
    'tg_order_line_frozen', $q$
    SELECT set_config(ordering.order_placing_key(gen_random_uuid()), 'on', true);
    DELETE FROM ordering.order_line WHERE id = (SELECT frozen_line FROM qa_lines) $q$);

ROLLBACK;
\echo 'PASS 99_order_line_frozen'
