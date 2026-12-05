-- =============================================================================
-- Adversarial checks of the freight settings (V20270204000100, V20270204000110; HOP-DONG-API §2.1).
-- (The per-carton budget of an order line, V20270204000120, went with the trip budget: V20270206000130. The
-- overrun threshold went with the over-budget approval, V20270206000130. The contingency of the vehicle budget and its
-- change log went with the vehicle budget: V20270323000100.)
--   - the consolidation switch holds exactly one row, id 1, seeded off (VC-13);
--   - a change log row records a real change with a note that is absent or not blank, and is never updated nor deleted;
-- Each rule is attacked by the statement that breaks only it (expect_fail_by names the rule). Needs the demo seed's
-- editor. Rolled back at the end.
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

CREATE FUNCTION pg_temp.switch_change(before_value BOOLEAN DEFAULT FALSE, after_value BOOLEAN DEFAULT TRUE,
                                      note TEXT DEFAULT NULL, by_user UUID DEFAULT md5('demo:user:editor')::uuid,
                                      id UUID DEFAULT gen_random_uuid()) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format('INSERT INTO fulfillment.consolidation_setting_change (id, changed_at, changed_by, allowed_before, '
        || 'allowed_after, note) VALUES (%L, NOW(), %L, %L, %L, %L)', id, by_user, before_value, after_value, note)
$$;

SELECT pg_temp.expect_true('F0 the demo seed has the editor to change with',
    EXISTS (SELECT 1 FROM identity.app_user WHERE id = md5('demo:user:editor')::uuid));

\echo '--- the vehicle budget parameters are gone (V20270323000100, owner decision 2026-12-05)'
SELECT pg_temp.expect_true('S1 no contingency table and no change log of it', NOT EXISTS (
    SELECT 1 FROM information_schema.tables WHERE table_schema = 'ordering'
       AND table_name IN ('freight_budget_setting', 'freight_budget_setting_change')));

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

ROLLBACK;
