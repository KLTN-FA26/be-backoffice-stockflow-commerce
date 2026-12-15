-- =============================================================================
-- Adversarial checks of the pricing requests (quote rework 2026-12-15, ADR-0021; V20270420000300__ordering_cost_request):
--   - at most one OPEN request per SKU; it opens OPEN, is due after it opens, names its SKU, code and owner
--     consistently, and moves once, to FULFILLED (by a sheet, when) or CANCELLED (when, why; a reason from Sales);
--   - the revision it names is both an id and a code, not the SKU itself, and the SKU whose design the SKU's revises;
--   - a source has the shape of its kind and at least one carton count, each 1 or more.
-- Rolled back at the end.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;

-- The demo seed gives every demo SKU a sheet in force (V20270420000500); the cases below draw their own, so the demo's
-- are taken away first, inside this transaction, which rolls back.
DELETE FROM ordering.sku_cost_sheet WHERE id = md5('cost-sheet:' || sku)::uuid;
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
       (SELECT id FROM ordering.quote ORDER BY id LIMIT 1) AS quote_id,
       (now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date AS today;

SELECT pg_temp.expect_true('R0 a user, a quote and the demo SKUs DO and XANH exist',
    (SELECT user_id IS NOT NULL AND quote_id IS NOT NULL FROM qa_ref)
    AND (SELECT count(*) = 2 FROM product.customer_skus
          WHERE sku IN ('LY-GIAY-DEMO-12OZ-DO', 'LY-GIAY-DEMO-12OZ-XANH')));

-- An OPEN pricing request of `sku` with the given id; `cols` / `vals` add columns and their values to the insert.
CREATE FUNCTION pg_temp.request(request_id TEXT, sku TEXT, cols TEXT DEFAULT '', vals TEXT DEFAULT '')
    RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$ INSERT INTO ordering.cost_request (id, customer_sku_id, sku, customer_id, status, opened_at,
                                                        due_at %s)
                      SELECT md5(%L)::uuid, s.id, s.sku, s.customer_id, 'OPEN', NOW(), NOW() + interval '1 day' %s
                        FROM product.customer_skus s WHERE s.sku = %L $f$, cols, request_id, vals, sku)
$$;

-- ---- the request -----------------------------------------------------------------------------------------------------

SELECT pg_temp.expect_ok('R1 a request for DO', pg_temp.request('qa-cr:do', 'LY-GIAY-DEMO-12OZ-DO'));
SELECT pg_temp.expect_fail('R2 a second open request for DO', 'uk_cost_request_open',
    pg_temp.request('qa-cr:do-2', 'LY-GIAY-DEMO-12OZ-DO'));
SELECT pg_temp.expect_fail('R3 a request due when it opens', 'ck_cost_request_due', $q$
    INSERT INTO ordering.cost_request (id, customer_sku_id, sku, customer_id, status, opened_at, due_at)
    SELECT gen_random_uuid(), s.id, s.sku, s.customer_id, 'OPEN', NOW(), NOW()
      FROM product.customer_skus s WHERE s.sku = 'LY-GIAY-DEMO-12OZ-XANH' $q$);
SELECT pg_temp.expect_fail('R4 a request naming another SKU''s code', 'tg_cost_request_sku_matches', $q$
    INSERT INTO ordering.cost_request (id, customer_sku_id, sku, customer_id, status, opened_at, due_at)
    SELECT gen_random_uuid(), s.id, 'LY-GIAY-DEMO-12OZ-DO', s.customer_id, 'OPEN', NOW(), NOW() + interval '1 day'
      FROM product.customer_skus s WHERE s.sku = 'LY-GIAY-DEMO-12OZ-XANH' $q$);
SELECT pg_temp.expect_fail('R5 a request opening already cancelled', 'tg_cost_request_check', $q$
    INSERT INTO ordering.cost_request (id, customer_sku_id, sku, customer_id, status, opened_at, due_at, cancelled_at,
                                       cancel_kind)
    SELECT gen_random_uuid(), s.id, s.sku, s.customer_id, 'CANCELLED', NOW(), NOW() + interval '1 day', NOW(),
           'REQUEST_CLOSED'
      FROM product.customer_skus s WHERE s.sku = 'LY-GIAY-DEMO-12OZ-XANH' $q$);
SELECT pg_temp.expect_fail('R6 a request fulfilled by no sheet', 'ck_cost_request_fulfilled', $q$
    UPDATE ordering.cost_request SET status = 'FULFILLED', fulfilled_at = NOW() WHERE id = md5('qa-cr:do')::uuid $q$);
SELECT pg_temp.expect_fail('R7 a request cancelled with no time', 'ck_cost_request_cancelled', $q$
    UPDATE ordering.cost_request SET status = 'CANCELLED', cancel_kind = 'REQUEST_CLOSED'
     WHERE id = md5('qa-cr:do')::uuid $q$);
SELECT pg_temp.expect_fail('R8 a request cancelled by Sales with no reason', 'ck_cost_request_cancelled', $q$
    UPDATE ordering.cost_request SET status = 'CANCELLED', cancelled_at = NOW(), cancel_kind = 'BY_SALES'
     WHERE id = md5('qa-cr:do')::uuid $q$);
SELECT pg_temp.expect_fail('R9 a request cancelled by Sales with a blank reason', 'ck_cost_request_cancelled', $q$
    UPDATE ordering.cost_request SET status = 'CANCELLED', cancelled_at = NOW(), cancel_kind = 'BY_SALES',
           cancel_reason = '  ' WHERE id = md5('qa-cr:do')::uuid $q$);
SELECT pg_temp.expect_fail('R10 a request cancelled for an unknown cause', 'ck_cost_request_cancelled', $q$
    UPDATE ordering.cost_request SET status = 'CANCELLED', cancelled_at = NOW(), cancel_kind = 'FORGOTTEN'
     WHERE id = md5('qa-cr:do')::uuid $q$);
SELECT pg_temp.expect_ok('R11 Sales cancel DO''s request with a reason', $q$
    UPDATE ordering.cost_request SET status = 'CANCELLED', cancelled_at = NOW(), cancel_kind = 'BY_SALES',
           cancel_reason = 'customer dropped the SKU' WHERE id = md5('qa-cr:do')::uuid $q$);
SELECT pg_temp.expect_fail('R12 a cancelled request open again', 'tg_cost_request_check', $q$
    UPDATE ordering.cost_request SET status = 'OPEN' WHERE id = md5('qa-cr:do')::uuid $q$);
SELECT pg_temp.expect_fail('R13 the cause of a cancellation rewritten', 'immutable once set', $q$
    UPDATE ordering.cost_request SET cancel_reason = 'another story' WHERE id = md5('qa-cr:do')::uuid $q$);
SELECT pg_temp.expect_ok('R14 a new request for DO once the old one is closed',
    pg_temp.request('qa-cr:do-new', 'LY-GIAY-DEMO-12OZ-DO'));
SELECT pg_temp.expect_ok('R15 DO''s new request fulfilled by a sheet saved for it', format($q$
    INSERT INTO ordering.sku_cost_sheet (id, customer_sku_id, sku, customer_id, status, valid_from, valid_until,
                                        origin, entered_by, entered_at)
    SELECT md5('qa-cr:sheet')::uuid, s.id, s.sku, s.customer_id, 'ACTIVE', %L::date, %L::date + 30, 'ENTERED',
           %L::uuid, NOW() FROM product.customer_skus s WHERE s.sku = 'LY-GIAY-DEMO-12OZ-DO';
    INSERT INTO ordering.sku_cost_break (cost_sheet_id, min_cartons, unit_cost)
    VALUES (md5('qa-cr:sheet')::uuid, 1, 1000);
    UPDATE ordering.cost_request SET status = 'FULFILLED', fulfilled_by_sheet_id = md5('qa-cr:sheet')::uuid,
           fulfilled_at = NOW() WHERE id = md5('qa-cr:do-new')::uuid $q$, today, today, user_id)) FROM qa_ref;
SELECT pg_temp.expect_fail('R16 a fulfilled request cancelled', 'tg_cost_request_check', $q$
    UPDATE ordering.cost_request SET status = 'CANCELLED', cancelled_at = NOW(), cancel_kind = 'SKU_RETIRED',
           fulfilled_by_sheet_id = NULL, fulfilled_at = NULL WHERE id = md5('qa-cr:do-new')::uuid $q$);

-- ---- the revision it names -------------------------------------------------------------------------------------------

SELECT pg_temp.expect_fail('R17 a revision code with no id', 'ck_cost_request_revision_of',
    pg_temp.request('qa-cr:rev-half', 'LY-GIAY-DEMO-12OZ-XANH', ', revision_of_sku', ', ''LY-GIAY-DEMO-12OZ-DO'''));
SELECT pg_temp.expect_fail('R18 a revision id with no code', 'ck_cost_request_revision_of',
    pg_temp.request('qa-cr:rev-half2', 'LY-GIAY-DEMO-12OZ-XANH', ', revision_of_customer_sku_id',
                    ', (SELECT id FROM product.customer_skus WHERE sku = ''LY-GIAY-DEMO-12OZ-DO'')'));
SELECT pg_temp.expect_fail('R19 a SKU named a revision of itself', 'ck_cost_request_revision_of',
    pg_temp.request('qa-cr:rev-self', 'LY-GIAY-DEMO-12OZ-XANH', ', revision_of_customer_sku_id, revision_of_sku',
                    ', s.id, s.sku'));
SELECT pg_temp.expect_fail('R20 a revision of a SKU whose design it does not revise', 'tg_cost_request_check',
    pg_temp.request('qa-cr:rev-wrong', 'LY-GIAY-DEMO-12OZ-XANH', ', revision_of_customer_sku_id, revision_of_sku',
                    ', (SELECT id FROM product.customer_skus WHERE sku = ''LY-GIAY-DEMO-12OZ-DO''), '
                    || '''LY-GIAY-DEMO-12OZ-DO'''));
SELECT pg_temp.expect_ok('R21 XANH''s design revising DO''s, its request names DO (rolled back at the end)', $q$
    UPDATE design.design_draft d SET parent_snapshot_id = (SELECT design_snapshot_id FROM product.customer_skus
                                                            WHERE sku = 'LY-GIAY-DEMO-12OZ-DO')
     WHERE d.id = (SELECT s.draft_id FROM design.design_snapshot s JOIN product.customer_skus c
                     ON c.design_snapshot_id = s.id WHERE c.sku = 'LY-GIAY-DEMO-12OZ-XANH'); $q$
    || pg_temp.request('qa-cr:xanh', 'LY-GIAY-DEMO-12OZ-XANH', ', revision_of_customer_sku_id, revision_of_sku',
                       ', (SELECT id FROM product.customer_skus WHERE sku = ''LY-GIAY-DEMO-12OZ-DO''), '
                       || '''LY-GIAY-DEMO-12OZ-DO'''));
SELECT pg_temp.expect_fail('R22 the revision named changed afterwards', 'immutable once set', $q$
    UPDATE ordering.cost_request SET revision_of_customer_sku_id = NULL, revision_of_sku = NULL
     WHERE id = md5('qa-cr:xanh')::uuid $q$);

-- ---- its sources -----------------------------------------------------------------------------------------------------

CREATE FUNCTION pg_temp.source(kind TEXT, quote_request TEXT, quote TEXT, cartons TEXT, requested_by TEXT)
    RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$ INSERT INTO ordering.cost_request_source (id, cost_request_id, kind, quote_request_id, quote_id,
                                                               cartons, requested_by, requested_at)
                      VALUES (gen_random_uuid(), md5('qa-cr:xanh')::uuid, %L, %s, %s, %L::integer[], %s, NOW()) $f$,
                  kind, quote_request, quote, cartons, requested_by)
$$;

SELECT pg_temp.expect_ok('R23 Sales ask from a draft for 10 and 50 cartons; a quote drawn up again asks for 20',
    pg_temp.source('SALES_ASK', 'NULL', quote_literal(quote_id), '{10,50}', quote_literal(user_id)) || ';'
    || pg_temp.source('REQUOTE', 'NULL', quote_literal(quote_id), '{20}', 'NULL')) FROM qa_ref;
SELECT pg_temp.expect_fail('R24 a quote request source naming no quote request', 'ck_cost_request_source_shape',
    pg_temp.source('QUOTE_REQUEST', 'NULL', 'NULL', '{10}', 'NULL'));
SELECT pg_temp.expect_fail('R25 Sales asking with nobody who asked', 'ck_cost_request_source_shape',
    pg_temp.source('SALES_ASK', 'NULL', 'NULL', '{10}', 'NULL'));
SELECT pg_temp.expect_fail('R26 a quote drawn up again naming no quote', 'ck_cost_request_source_shape',
    pg_temp.source('REQUOTE', 'NULL', 'NULL', '{10}', 'NULL'));
SELECT pg_temp.expect_fail('R27 Sales adding cartons of no quote request', 'ck_cost_request_source_shape',
    pg_temp.source('MERGE_ASK', 'NULL', 'NULL', '{10}', quote_literal(user_id))) FROM qa_ref;
SELECT pg_temp.expect_fail('R28 a source of an unknown kind', 'ck_cost_request_source_kind',
    pg_temp.source('PHONE_CALL', 'NULL', 'NULL', '{10}', quote_literal(user_id))) FROM qa_ref;
SELECT pg_temp.expect_fail('R29 a source needing no carton count', 'ck_cost_request_source_cartons',
    pg_temp.source('SALES_ASK', 'NULL', 'NULL', '{}', quote_literal(user_id))) FROM qa_ref;
SELECT pg_temp.expect_fail('R30 a source needing 0 cartons', 'ck_cost_request_source_cartons',
    pg_temp.source('SALES_ASK', 'NULL', 'NULL', '{10,0}', quote_literal(user_id))) FROM qa_ref;
SELECT pg_temp.expect_fail('R31 a source with a missing carton count', 'ck_cost_request_source_cartons',
    pg_temp.source('SALES_ASK', 'NULL', 'NULL', '{10,NULL}', quote_literal(user_id))) FROM qa_ref;
SELECT pg_temp.expect_fail('R32 a source moved to another request', 'immutable once set', $q$
    UPDATE ordering.cost_request_source SET cost_request_id = md5('qa-cr:do')::uuid
     WHERE cost_request_id = md5('qa-cr:xanh')::uuid $q$);
SELECT pg_temp.expect_ok('R33 a source withdrawn', $q$
    UPDATE ordering.cost_request_source SET withdrawn_at = NOW()
     WHERE cost_request_id = md5('qa-cr:xanh')::uuid AND kind = 'REQUOTE' $q$);
SELECT pg_temp.expect_fail('R34 a withdrawn source back', 'immutable once set', $q$
    UPDATE ordering.cost_request_source SET withdrawn_at = NULL
     WHERE cost_request_id = md5('qa-cr:xanh')::uuid AND kind = 'REQUOTE' $q$);

ROLLBACK;
