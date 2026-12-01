-- =============================================================================
-- Adversarial checks of the freight settings (V20270204000100, V20270204000110; HOP-DONG-API §2.1) and of the
-- per-carton budget of an order line (V20270204000120, VC-11):
--   - each setting table holds exactly one row, id 1, seeded with the defaults (contingency 10 %, threshold 10 %,
--     consolidation off), and its percentages stay within 0..100 (VC-4, VC-12, VC-13, VC-14);
--   - a change log row records a real change with a note that is absent or not blank, and is never updated nor deleted;
--   - an order line has a budget per carton only when ordered in cartons, and never below zero.
-- Each rule is attacked by the statement that breaks only it (expect_fail_by names the rule). Needs the demo seed's
-- editor and the WF-02 order. Rolled back at the end.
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

-- One budget change row with every column given, so each attack changes exactly one thing.
CREATE FUNCTION pg_temp.budget_change(c_before NUMERIC DEFAULT 10, c_after NUMERIC DEFAULT 12,
                                      t_before NUMERIC DEFAULT 10, t_after NUMERIC DEFAULT 10,
                                      note TEXT DEFAULT NULL, by_user UUID DEFAULT md5('demo:user:editor')::uuid,
                                      id UUID DEFAULT gen_random_uuid()) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format('INSERT INTO ordering.freight_budget_setting_change (id, changed_at, changed_by, contingency_before, '
        || 'contingency_after, threshold_before, threshold_after, note) VALUES (%L, NOW(), %L, %s, %s, %s, %s, %L)',
        id, by_user, c_before, c_after, t_before, t_after, note)
$$;

CREATE FUNCTION pg_temp.switch_change(before_value BOOLEAN DEFAULT FALSE, after_value BOOLEAN DEFAULT TRUE,
                                      note TEXT DEFAULT NULL, by_user UUID DEFAULT md5('demo:user:editor')::uuid,
                                      id UUID DEFAULT gen_random_uuid()) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format('INSERT INTO fulfillment.consolidation_setting_change (id, changed_at, changed_by, allowed_before, '
        || 'allowed_after, note) VALUES (%L, NOW(), %L, %L, %L, %L)', id, by_user, before_value, after_value, note)
$$;

SELECT pg_temp.expect_true('F0 the demo seed has the editor to change with and the WF-02 order line',
    EXISTS (SELECT 1 FROM identity.app_user WHERE id = md5('demo:user:editor')::uuid)
    AND EXISTS (SELECT 1 FROM ordering.order_line WHERE id = md5('demo:wf02:order-line')::uuid AND cartons IS NOT NULL));

\echo '--- the vehicle budget parameters (VC-4, VC-12, VC-14)'
SELECT pg_temp.expect_true('S1 one row, seeded with contingency 10 % and threshold 10 %',
    (SELECT count(*) FROM ordering.freight_budget_setting) = 1
    AND (SELECT contingency_percent = 10 AND overrun_threshold_percent = 10 AND updated_by IS NULL
           FROM ordering.freight_budget_setting WHERE id = 1));
SELECT pg_temp.expect_fail_by('S2 a second row', 'ck_freight_budget_setting_single', $q$
    INSERT INTO ordering.freight_budget_setting (id, contingency_percent, overrun_threshold_percent)
    VALUES (2, 10, 10) $q$);
SELECT pg_temp.expect_fail_by('S3 a negative contingency', 'ck_freight_budget_setting_contingency', $q$
    UPDATE ordering.freight_budget_setting SET contingency_percent = -1 WHERE id = 1 $q$);
SELECT pg_temp.expect_fail_by('S4 a contingency above 100 %', 'ck_freight_budget_setting_contingency', $q$
    UPDATE ordering.freight_budget_setting SET contingency_percent = 100.01 WHERE id = 1 $q$);
SELECT pg_temp.expect_fail_by('S5 a threshold above 100 %', 'ck_freight_budget_setting_threshold', $q$
    UPDATE ordering.freight_budget_setting SET overrun_threshold_percent = 101 WHERE id = 1 $q$);
SELECT pg_temp.expect_fail_by('S6 a negative threshold', 'ck_freight_budget_setting_threshold', $q$
    UPDATE ordering.freight_budget_setting SET overrun_threshold_percent = -0.01 WHERE id = 1 $q$);
SELECT pg_temp.expect_fail_by('S7 changed by a user who does not exist', 'fk_freight_budget_setting_updated_by', $q$
    UPDATE ordering.freight_budget_setting SET updated_by = gen_random_uuid() WHERE id = 1 $q$);
SELECT pg_temp.expect_ok('S8 the bounds themselves, 0 and 100', $q$
    UPDATE ordering.freight_budget_setting SET contingency_percent = 0, overrun_threshold_percent = 100 WHERE id = 1 $q$);

\echo '--- its change log (ck_freight_budget_setting_change_*, append-only)'
SELECT pg_temp.expect_ok('S9 a real change, with a note',
    pg_temp.budget_change(note => 'Ahamove raised its prices', id => md5('qa99fs:budget')::uuid));
SELECT pg_temp.expect_ok('S10 a change of the threshold alone, without a note',
    pg_temp.budget_change(c_after => 10, t_after => 15));
SELECT pg_temp.expect_fail_by('S11 a change that changed nothing', 'ck_freight_budget_setting_change_changed',
    pg_temp.budget_change(c_after => 10));
SELECT pg_temp.expect_fail_by('S12 a blank note', 'ck_freight_budget_setting_change_note',
    pg_temp.budget_change(note => '   '));
SELECT pg_temp.expect_fail_by('S13 a value after outside 0..100', 'ck_freight_budget_setting_change_ranges',
    pg_temp.budget_change(c_after => 100.5));
SELECT pg_temp.expect_fail_by('S14 a value before outside 0..100', 'ck_freight_budget_setting_change_ranges',
    pg_temp.budget_change(t_before => -1));
SELECT pg_temp.expect_fail_by('S15 changed by a user who does not exist', 'fk_freight_budget_setting_change_by',
    pg_temp.budget_change(by_user => gen_random_uuid()));
SELECT pg_temp.expect_fail_by('S16 a logged change rewritten', 'append-only', $q$
    UPDATE ordering.freight_budget_setting_change SET contingency_after = 11 WHERE id = md5('qa99fs:budget')::uuid $q$);
SELECT pg_temp.expect_fail_by('S17 a logged change deleted', 'append-only', $q$
    DELETE FROM ordering.freight_budget_setting_change WHERE id = md5('qa99fs:budget')::uuid $q$);

\echo '--- the consolidation switch (VC-13)'
SELECT pg_temp.expect_true('C1 one row, seeded off',
    (SELECT count(*) FROM fulfillment.consolidation_setting) = 1
    AND (SELECT NOT consolidation_allowed AND updated_by IS NULL FROM fulfillment.consolidation_setting WHERE id = 1));
SELECT pg_temp.expect_fail_by('C2 a second row', 'ck_consolidation_setting_single', $q$
    INSERT INTO fulfillment.consolidation_setting (id, consolidation_allowed) VALUES (2, TRUE) $q$);
SELECT pg_temp.expect_fail_by('C3 switched by a user who does not exist', 'fk_consolidation_setting_updated_by', $q$
    UPDATE fulfillment.consolidation_setting SET updated_by = gen_random_uuid() WHERE id = 1 $q$);
SELECT pg_temp.expect_ok('C4 a real switch, with a note',
    pg_temp.switch_change(note => 'The committee asked to combine', id => md5('qa99fs:switch')::uuid));
SELECT pg_temp.expect_fail_by('C5 a switch that switched nothing', 'ck_consolidation_setting_change_changed',
    pg_temp.switch_change(after_value => FALSE));
SELECT pg_temp.expect_fail_by('C6 a blank note', 'ck_consolidation_setting_change_note',
    pg_temp.switch_change(note => ''));
SELECT pg_temp.expect_fail_by('C7 switched by a user who does not exist', 'fk_consolidation_setting_change_by',
    pg_temp.switch_change(by_user => gen_random_uuid()));
SELECT pg_temp.expect_fail_by('C8 a logged switch rewritten', 'append-only', $q$
    UPDATE fulfillment.consolidation_setting_change SET note = 'x' WHERE id = md5('qa99fs:switch')::uuid $q$);
SELECT pg_temp.expect_fail_by('C9 a logged switch deleted', 'append-only', $q$
    DELETE FROM fulfillment.consolidation_setting_change WHERE id = md5('qa99fs:switch')::uuid $q$);

\echo '--- the budget per carton of an order line (ck_order_line_freight_budget, VC-11)'
SELECT pg_temp.expect_ok('L1 a carton line with a budget per carton', $q$
    UPDATE ordering.order_line SET freight_budget_per_carton = 7333.3333 WHERE id = md5('demo:wf02:order-line')::uuid $q$);
SELECT pg_temp.expect_ok('L2 a carton line with a zero budget (a free shipment)', $q$
    UPDATE ordering.order_line SET freight_budget_per_carton = 0 WHERE id = md5('demo:wf02:order-line')::uuid $q$);
SELECT pg_temp.expect_fail_by('L3 a negative budget', 'ck_order_line_freight_budget', $q$
    UPDATE ordering.order_line SET freight_budget_per_carton = -0.0001 WHERE id = md5('demo:wf02:order-line')::uuid $q$);
SELECT pg_temp.expect_fail_by('L4 a budget on a line not ordered in cartons', 'ck_order_line_freight_budget', $q$
    INSERT INTO ordering.order_line (id, order_id, sku, quantity, unit_price, currency, freight_budget_per_carton)
    VALUES (gen_random_uuid(), md5('demo:wf02:order')::uuid, 'LY-GIAY-DEMO-12OZ-XANH', 10, 1000, 'VND', 1) $q$);

ROLLBACK;
