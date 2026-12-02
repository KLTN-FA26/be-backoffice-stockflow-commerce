-- =============================================================================
-- Adversarial check of the consolidation rule a load plan is created under (V20270204000400; HOP-DONG-API §2.3, VC-13):
-- a load plan says which rule it was created under, with no default. The freight overrun reviews, the booked price's
-- source / VAT / budget columns and the cancelled booking's source / budget that this script used to attack went with
-- the carrier integration (V20270207000200); the price that remains is attacked in 99_manual_shipping.
-- Needs the demo seed's warehouse HCM. Rolled back at the end.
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

\echo '--- load_plan.consolidation_allowed'
SELECT pg_temp.expect_fail_by('P1 a plan that does not say which rule it was created under', 'consolidation_allowed', $q$
    INSERT INTO fulfillment.load_plan (id, code, request_id, warehouse_id, status, revised_at)
    VALUES (gen_random_uuid(), 'LP-QA-99F2', gen_random_uuid(), md5('demo:wh:HCM')::uuid, 'DRAFT', NOW()) $q$);

ROLLBACK;
