-- =============================================================================
-- Adversarial checks of the plate sets' announced storage periods (quote rework 2026-12-15, B3.4;
-- V20270420001700__ordering_plate_set_expiry_notice):
--   - one notice per set and period (the key a later run stops on); another period of the same set is its own;
--   - only a kept set in use is announced: never one made for every run, one not made yet, or one retired;
--   - told on or before the period's last day; the day is the Vietnam day of the moment;
--   - append-only.
-- Each rule is attacked by the statement that breaks only it (expect_fail names the constraint or trigger). Uses the
-- demo customer's two SKUs (DO, XANH) and a demo warehouse. Rolled back.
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

-- 10:00 in Vietnam on a day of 2031, far from any day a run of the application or a test writes.
CREATE TEMP TABLE qa_ref ON COMMIT DROP AS
SELECT (SELECT id FROM identity.app_user ORDER BY created_at, id LIMIT 1) AS user_id,
       (SELECT id FROM warehouse.warehouse ORDER BY prefix LIMIT 1) AS warehouse_a,
       TIMESTAMPTZ '2031-03-04 10:00:00+07' AS at, DATE '2031-03-04' AS day;

SELECT pg_temp.expect_true('X0 the references this script needs', (SELECT user_id IS NOT NULL AND warehouse_a IS NOT NULL
    FROM qa_ref) AND EXISTS (SELECT 1 FROM product.customer_skus WHERE sku = 'LY-GIAY-DEMO-12OZ-DO')
    AND EXISTS (SELECT 1 FROM product.customer_skus WHERE sku = 'LY-GIAY-DEMO-12OZ-XANH'));

-- A kept FLEXO set of DO made at warehouse A (its MADE history row, then IN_USE), and one of XANH not made.
SELECT pg_temp.expect_ok('X1 a kept set of DO in use, a kept set of XANH not made', $q$
    INSERT INTO ordering.plate_set (id, method_code, plate_reuse, plate_count, cost, cause, company_borne,
                                    origin_snapshot_id, status, entered_by, entered_at)
    SELECT md5('qa-pen:do')::uuid, 'FLEXO', 'REUSABLE', 2, 1500000, 'NEW_DESIGN', FALSE, c.design_snapshot_id,
           'NOT_MADE', r.user_id, NOW()
      FROM product.customer_skus c, qa_ref r WHERE c.sku = 'LY-GIAY-DEMO-12OZ-DO';
    INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku)
    SELECT md5('qa-pen:do')::uuid, c.id, c.sku FROM product.customer_skus c WHERE c.sku = 'LY-GIAY-DEMO-12OZ-DO';
    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, holder_after, changed_by, changed_at)
    SELECT gen_random_uuid(), md5('qa-pen:do')::uuid, 'MADE', warehouse_a, user_id, NOW() FROM qa_ref;
    UPDATE ordering.plate_set SET status = 'IN_USE', holder_warehouse_id = (SELECT warehouse_a FROM qa_ref),
           made_on = CURRENT_DATE WHERE id = md5('qa-pen:do')::uuid;
    INSERT INTO ordering.plate_set (id, method_code, plate_reuse, plate_count, cost, cause, company_borne,
                                    origin_snapshot_id, status, entered_by, entered_at)
    SELECT md5('qa-pen:xanh')::uuid, 'FLEXO', 'REUSABLE', 2, 1500000, 'NEW_DESIGN', FALSE, c.design_snapshot_id,
           'NOT_MADE', r.user_id, NOW()
      FROM product.customer_skus c, qa_ref r WHERE c.sku = 'LY-GIAY-DEMO-12OZ-XANH';
    INSERT INTO ordering.plate_set_sku (plate_set_id, customer_sku_id, sku)
    SELECT md5('qa-pen:xanh')::uuid, c.id, c.sku FROM product.customer_skus c WHERE c.sku = 'LY-GIAY-DEMO-12OZ-XANH'
    $q$);

SELECT pg_temp.expect_ok('X2 the period of DO''s set ending in 30 days, told today', $q$
    INSERT INTO ordering.plate_set_expiry_notice (plate_set_id, keep_until, noticed_on, noticed_at)
    SELECT md5('qa-pen:do')::uuid, day + 30, day, at FROM qa_ref $q$);
SELECT pg_temp.expect_fail('X3 the same period told again', 'pk_plate_set_expiry_notice', $q$
    INSERT INTO ordering.plate_set_expiry_notice (plate_set_id, keep_until, noticed_on, noticed_at)
    SELECT md5('qa-pen:do')::uuid, day + 30, day + 1, at + interval '1 day' FROM qa_ref $q$);
SELECT pg_temp.expect_ok('X4 a new period of the same set (extended), told on its last day', $q$
    INSERT INTO ordering.plate_set_expiry_notice (plate_set_id, keep_until, noticed_on, noticed_at)
    SELECT md5('qa-pen:do')::uuid, day + 90, day + 90, at + interval '90 days' FROM qa_ref $q$);
SELECT pg_temp.expect_fail('X5 a period told after its last day', 'ck_plate_set_expiry_notice_before_end', $q$
    INSERT INTO ordering.plate_set_expiry_notice (plate_set_id, keep_until, noticed_on, noticed_at)
    SELECT md5('qa-pen:do')::uuid, day - 1, day, at FROM qa_ref $q$);
SELECT pg_temp.expect_fail('X6 a day that is not the Vietnam day of its moment', 'ck_plate_set_expiry_notice_day', $q$
    INSERT INTO ordering.plate_set_expiry_notice (plate_set_id, keep_until, noticed_on, noticed_at)
    SELECT md5('qa-pen:do')::uuid, day + 60, day, TIMESTAMPTZ '2031-03-04 23:30:00+07' + interval '1 hour'
      FROM qa_ref $q$);
SELECT pg_temp.expect_ok('X6b 00:30 in Vietnam is that Vietnam day, though still the day before in UTC', $q$
    INSERT INTO ordering.plate_set_expiry_notice (plate_set_id, keep_until, noticed_on, noticed_at)
    SELECT md5('qa-pen:do')::uuid, day + 61, day + 1, TIMESTAMPTZ '2031-03-05 00:30:00+07' FROM qa_ref $q$);
SELECT pg_temp.expect_fail('X7 a kept set not made yet', 'tg_plate_set_expiry_notice', $q$
    INSERT INTO ordering.plate_set_expiry_notice (plate_set_id, keep_until, noticed_on, noticed_at)
    SELECT md5('qa-pen:xanh')::uuid, day + 30, day, at FROM qa_ref $q$);
-- X8 inserts from a SELECT: with no such set it would insert nothing and pass for the wrong reason (SOAT-CODE-5).
SELECT pg_temp.expect_true('X8a DO has a set made for every run, not retired',
    EXISTS (SELECT 1 FROM ordering.plate_set s JOIN ordering.plate_set_sku p ON p.plate_set_id = s.id
             WHERE p.sku = 'LY-GIAY-DEMO-12OZ-DO' AND s.plate_reuse = 'PER_RUN' AND s.status <> 'RETIRED'));
SELECT pg_temp.expect_fail('X8 a set made for every run', 'tg_plate_set_expiry_notice', $q$
    INSERT INTO ordering.plate_set_expiry_notice (plate_set_id, keep_until, noticed_on, noticed_at)
    SELECT s.id, r.day + 30, r.day, r.at
      FROM ordering.plate_set s JOIN ordering.plate_set_sku p ON p.plate_set_id = s.id, qa_ref r
     WHERE p.sku = 'LY-GIAY-DEMO-12OZ-DO' AND s.plate_reuse = 'PER_RUN' AND s.status <> 'RETIRED' $q$);
SELECT pg_temp.expect_ok('X9 XANH''s set not made is retired', $q$
    INSERT INTO ordering.plate_set_change (id, plate_set_id, action, note, changed_by, changed_at)
    SELECT gen_random_uuid(), md5('qa-pen:xanh')::uuid, 'RETIRED', 'qa', user_id, NOW() FROM qa_ref;
    UPDATE ordering.plate_set SET status = 'RETIRED', retired_kind = 'REPLACED', retired_at = NOW()
     WHERE id = md5('qa-pen:xanh')::uuid $q$);
SELECT pg_temp.expect_fail('X10 a retired set', 'tg_plate_set_expiry_notice', $q$
    INSERT INTO ordering.plate_set_expiry_notice (plate_set_id, keep_until, noticed_on, noticed_at)
    SELECT md5('qa-pen:xanh')::uuid, day + 30, day, at FROM qa_ref $q$);
SELECT pg_temp.expect_fail('X11 a notice rewritten', 'append-only', $q$
    UPDATE ordering.plate_set_expiry_notice SET noticed_on = noticed_on
     WHERE plate_set_id = md5('qa-pen:do')::uuid $q$);
SELECT pg_temp.expect_fail('X12 a notice deleted while its set stands', 'append-only', $q$
    DELETE FROM ordering.plate_set_expiry_notice WHERE plate_set_id = md5('qa-pen:do')::uuid $q$);
SELECT pg_temp.expect_true('X13 what stands: three periods of DO''s set, none of the others',
    (SELECT count(*) FROM ordering.plate_set_expiry_notice WHERE plate_set_id = md5('qa-pen:do')::uuid) = 3
    AND NOT EXISTS (SELECT 1 FROM ordering.plate_set_expiry_notice WHERE plate_set_id = md5('qa-pen:xanh')::uuid));

ROLLBACK;
