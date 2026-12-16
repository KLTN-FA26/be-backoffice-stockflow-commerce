-- =============================================================================
-- The midnight edge of the copy at a revision's approval (quote rework 2026-12-15, ADR-0021; KE-HOACH 3.2c T2;
-- SOAT-CODE-5 "Unconfirmed: midnight edge of the copy"; V20270420000800 check_sku_cost_sheet_origin).
--
-- An approval's transaction starts on one Vietnam day (now(), what the origin trigger judges "in force" on) and the
-- copier reads its clock later, possibly on the next day, where the parent's sheet may have been entered with that new
-- day as its first. Played here with now() fixed on today (one transaction) and the two sheets entered just after the
-- next midnight: ordering.cost_sheet_valid reads only the status and the last day, so a sheet in force on the later day
-- is in force on the earlier one, and the copy commits. The reverse (the copier's day before now()'s) cannot happen:
-- the clock is read after the transaction started. Uses the demo SKUs DO (parent) and XANH (revision). Rolled back.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;

CREATE FUNCTION pg_temp.expect_fail(label TEXT, rule TEXT, stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
DECLARE
    refused_by TEXT;
BEGIN
    BEGIN
        EXECUTE stmt;
        SET CONSTRAINTS ALL IMMEDIATE;
        SET CONSTRAINTS ALL DEFERRED;
    EXCEPTION WHEN OTHERS THEN
        GET STACKED DIAGNOSTICS refused_by = CONSTRAINT_NAME;
        IF position(rule IN SQLERRM) = 0 AND refused_by IS DISTINCT FROM rule THEN
            RAISE EXCEPTION 'FAIL  %: refused, but not by %: % [%]', label, rule, SQLERRM, refused_by;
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

CREATE TEMP TABLE qa_ref ON COMMIT DROP AS
SELECT (SELECT id FROM identity.app_user ORDER BY username = 'demo.ketoan' DESC, id LIMIT 1) AS user_id,
       (now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date AS today,
       ((now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date + 1)::timestamp AT TIME ZONE 'Asia/Ho_Chi_Minh' AS midnight;

DELETE FROM ordering.sku_cost_sheet
 WHERE id IN (md5('cost-sheet:LY-GIAY-DEMO-12OZ-DO')::uuid, md5('cost-sheet:LY-GIAY-DEMO-12OZ-XANH')::uuid);

SELECT pg_temp.expect_ok('M1 XANH''s design revises DO''s and the two share a set of kept plates', $q$
    UPDATE design.design_draft d SET parent_snapshot_id = (SELECT design_snapshot_id FROM product.customer_skus
                                                            WHERE sku = 'LY-GIAY-DEMO-12OZ-DO')
     WHERE d.id = (SELECT s.draft_id FROM design.design_snapshot s JOIN product.customer_skus c
                     ON c.design_snapshot_id = s.id WHERE c.sku = 'LY-GIAY-DEMO-12OZ-XANH');
    INSERT INTO ordering.plate_set (id, method_code, plate_reuse, plate_count, cost, cause, company_borne,
                                    origin_snapshot_id, status, entered_by, entered_at)
    SELECT md5('qa-cd:plates')::uuid, 'FLEXO', 'REUSABLE', 2, 1500000, 'NEW_DESIGN', FALSE, c.design_snapshot_id,
           'NOT_MADE', (SELECT user_id FROM qa_ref), NOW()
      FROM product.customer_skus c WHERE c.sku = 'LY-GIAY-DEMO-12OZ-DO';
    INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku)
    SELECT md5('qa-cd:plates')::uuid, c.id, c.sku FROM product.customer_skus c
     WHERE c.sku IN ('LY-GIAY-DEMO-12OZ-DO', 'LY-GIAY-DEMO-12OZ-XANH') $q$);
SELECT pg_temp.expect_ok('M2 DO''s sheet entered a second after midnight, its first day the new day', $q$
    INSERT INTO ordering.sku_cost_sheet (id, customer_sku_id, sku, customer_id, status, valid_from, valid_until,
                                        origin, entered_by, entered_at)
    SELECT md5('qa-cd:parent')::uuid, s.id, s.sku, s.customer_id, 'ACTIVE', r.today + 1, r.today + 11, 'ENTERED',
           r.user_id, r.midnight + interval '1 second'
      FROM product.customer_skus s, qa_ref r WHERE s.sku = 'LY-GIAY-DEMO-12OZ-DO';
    INSERT INTO ordering.sku_cost_break (cost_sheet_id, min_cartons, unit_cost)
    VALUES (md5('qa-cd:parent')::uuid, 1, 1000), (md5('qa-cd:parent')::uuid, 10, 900) $q$);
SELECT pg_temp.expect_ok('M3 the approval begun before midnight copies it after midnight: the copy commits', $q$
    INSERT INTO ordering.sku_cost_sheet (id, customer_sku_id, sku, customer_id, status, valid_from, valid_until,
                                        origin, source_sheet_id, entered_by, entered_at, copied_for_plate_set_id)
    SELECT md5('qa-cd:copy')::uuid, s.id, s.sku, s.customer_id, 'ACTIVE', r.today + 1, r.today + 11,
           'COPIED_FROM_PARENT', md5('qa-cd:parent')::uuid, NULL, r.midnight + interval '5 seconds',
           md5('qa-cd:plates')::uuid
      FROM product.customer_skus s, qa_ref r WHERE s.sku = 'LY-GIAY-DEMO-12OZ-XANH';
    INSERT INTO ordering.sku_cost_break (cost_sheet_id, min_cartons, unit_cost)
    VALUES (md5('qa-cd:copy')::uuid, 1, 1000), (md5('qa-cd:copy')::uuid, 10, 900) $q$);
SELECT pg_temp.expect_true('M4 the transaction''s day was the earlier one, and the copy starts on the later',
    (SELECT (now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date = r.today AND s.valid_from = r.today + 1
       FROM ordering.sku_cost_sheet s, qa_ref r WHERE s.id = md5('qa-cd:copy')::uuid));

ROLLBACK;
