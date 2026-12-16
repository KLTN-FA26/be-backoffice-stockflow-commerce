-- =============================================================================
-- Adversarial checks of a pricing request's sources after SOAT-CODE-3 #1 (V20270420002300__ordering_cost_request_live_sources):
--   - a quote request names at most one LIVE source per pricing request (uk_cost_request_source_request);
--   - once its source was withdrawn it may name the request again with a new one;
--   - a withdrawn source asks nothing more: its cartons are frozen (tg_cost_request_source_withdrawn_frozen) and it is
--     never live again; a live source may still be recounted.
-- Rolled back at the end.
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
SELECT (SELECT id FROM identity.app_user ORDER BY username = 'demo.sale' DESC, id LIMIT 1) AS user_id,
       (SELECT customer_id FROM product.customer_skus WHERE sku = 'LY-GIAY-DEMO-12OZ-DO') AS customer_id;

SELECT pg_temp.expect_true('S0 a user and the demo SKU DO exist',
    (SELECT user_id IS NOT NULL AND customer_id IS NOT NULL FROM qa_ref));

-- A project of DO's customer with one quote request, and an open pricing request for DO (no sheet in force needed:
-- the table does not ask).
INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, created_at)
SELECT md5('qa-crs:project')::uuid, customer_id, user_id, 'QA nguon xin gia', 'ACTIVE', NOW() FROM qa_ref;
INSERT INTO design.design_project_quote_request (id, project_id, requested_by, desired_delivery_date, status,
                                                 created_at)
SELECT md5('qa-crs:qr')::uuid, md5('qa-crs:project')::uuid, user_id,
       (now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date + 30, 'OPEN', NOW() FROM qa_ref;
DELETE FROM ordering.cost_request WHERE sku = 'LY-GIAY-DEMO-12OZ-DO' AND status = 'OPEN';
INSERT INTO ordering.cost_request (id, customer_sku_id, sku, customer_id, status, opened_at, due_at)
SELECT md5('qa-crs:request')::uuid, s.id, s.sku, s.customer_id, 'OPEN', NOW() - interval '1 hour', NOW() + interval '1 day'
  FROM product.customer_skus s WHERE s.sku = 'LY-GIAY-DEMO-12OZ-DO';

CREATE FUNCTION pg_temp.source(source_id TEXT, cartons TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$ INSERT INTO ordering.cost_request_source (id, cost_request_id, kind, quote_request_id, cartons,
                                                               requested_at)
                      VALUES (md5(%L)::uuid, md5('qa-crs:request')::uuid, 'QUOTE_REQUEST', md5('qa-crs:qr')::uuid,
                              %L::integer[], NOW() - interval '30 minutes') $f$, source_id, cartons)
$$;

SELECT pg_temp.expect_ok('S1 the quote request asks DO for 100 cartons', pg_temp.source('qa-crs:s1', '{100}'));
SELECT pg_temp.expect_fail('S2 a second live source of the same quote request', 'uk_cost_request_source_request',
    pg_temp.source('qa-crs:s2', '{200}'));
SELECT pg_temp.expect_ok('S3 a live source recounted', $q$
    UPDATE ordering.cost_request_source SET cartons = '{100,150}' WHERE id = md5('qa-crs:s1')::uuid $q$);
SELECT pg_temp.expect_ok('S4 the source withdrawn', $q$
    UPDATE ordering.cost_request_source SET withdrawn_at = NOW() WHERE id = md5('qa-crs:s1')::uuid $q$);
SELECT pg_temp.expect_fail('S5 a withdrawn source recounted', 'tg_cost_request_source_withdrawn_frozen', $q$
    UPDATE ordering.cost_request_source SET cartons = '{300}' WHERE id = md5('qa-crs:s1')::uuid $q$);
SELECT pg_temp.expect_ok('S6 the quote request asks again with a new source', pg_temp.source('qa-crs:s3', '{100}'));
SELECT pg_temp.expect_fail('S7 the withdrawn source made live again beside it', 'immutable once set', $q$
    UPDATE ordering.cost_request_source SET withdrawn_at = NULL WHERE id = md5('qa-crs:s1')::uuid $q$);
SELECT pg_temp.expect_fail('S8 a third source while the new one is live', 'uk_cost_request_source_request',
    pg_temp.source('qa-crs:s4', '{50}'));
SELECT pg_temp.expect_true('S9 two sources of the quote request on the request, one live',
    (SELECT count(*) = 2 AND count(*) FILTER (WHERE withdrawn_at IS NULL) = 1
       FROM ordering.cost_request_source
      WHERE cost_request_id = md5('qa-crs:request')::uuid AND quote_request_id = md5('qa-crs:qr')::uuid));
SELECT pg_temp.expect_ok('S10 withdrawing a source still leaves its other columns alone', $q$
    UPDATE ordering.cost_request_source SET withdrawn_at = NOW(), version = version + 1
     WHERE id = md5('qa-crs:s3')::uuid $q$);

ROLLBACK;
