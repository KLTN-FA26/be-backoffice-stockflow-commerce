-- =============================================================================
-- Adversarial checks: where a quote drawn up again came from (B3.1; V20270420001000 c.11, V20270420002400).
--   * a quote names at most one source, never itself (ck_quote_requote_source);
--   * the source is a quote or an order of the quote's own customer (tg_quote_requote_same_customer);
--   * the source never changes once written (tg_quote_requote_source_fixed).
-- Needs the demo seed: Trà Sữa Mây (TSM) and Cà Phê Sáng (CPS) with their delivered orders and converted quotes
-- (V20261128000200). Rolled back at the end.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;
CREATE FUNCTION pg_temp.expect_fail(label TEXT, stmt TEXT, needle TEXT) RETURNS void LANGUAGE plpgsql AS $$
DECLARE
    constraint_name TEXT;
BEGIN
    BEGIN
        EXECUTE stmt;
        SET CONSTRAINTS ALL IMMEDIATE;
        SET CONSTRAINTS ALL DEFERRED;
    EXCEPTION WHEN OTHERS THEN
        GET STACKED DIAGNOSTICS constraint_name = CONSTRAINT_NAME;
        IF position(needle IN SQLERRM) = 0 AND position(needle IN COALESCE(constraint_name, '')) = 0 THEN
            RAISE EXCEPTION 'FAIL  %: refused for another reason than %: %', label, needle, SQLERRM;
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
END $$;

-- A draft of TSM, in the project of its converted quote O01, naming the given source.
CREATE FUNCTION pg_temp.requote(tag TEXT, from_quote UUID, from_order UUID) RETURNS text LANGUAGE sql AS $f$
    SELECT format($q$
        INSERT INTO ordering.quote (id, quote_number, request_id, customer_id, project_id, status, valid_until,
                                    requoted_from_quote_id, requoted_from_order_id)
        SELECT md5('qa99rq:%1$s')::uuid, 'QT-QA-RQ-%1$s', gen_random_uuid(), q.customer_id, q.project_id, 'DRAFT',
               NOW() + interval '7 days', %2$L::uuid, %3$L::uuid
          FROM ordering.quote q WHERE q.id = md5('demo:history:quote:O01')::uuid $q$, tag, from_quote, from_order)
$f$;

\echo '--- the same customer'
SELECT pg_temp.expect_ok('RQ1 drawn up again from a quote of its own customer',
    pg_temp.requote('1', md5('demo:history:quote:O02')::uuid, NULL));
SELECT pg_temp.expect_ok('RQ2 drawn up again from an order of its own customer',
    pg_temp.requote('2', NULL, md5('demo:history:order:O08')::uuid));
SELECT pg_temp.expect_fail('RQ3 drawn up again from another customer''s quote',
    pg_temp.requote('3', md5('demo:history:quote:O06')::uuid, NULL), 'tg_quote_requote_same_customer');
SELECT pg_temp.expect_fail('RQ4 drawn up again from another customer''s order',
    pg_temp.requote('4', NULL, md5('demo:history:order:O06')::uuid), 'tg_quote_requote_same_customer');

\echo '--- one source, never itself, never changed'
SELECT pg_temp.expect_fail('RQ5 two sources at once',
    pg_temp.requote('5', md5('demo:history:quote:O02')::uuid, md5('demo:history:order:O08')::uuid),
    'ck_quote_requote_source');
SELECT pg_temp.expect_fail('RQ6 the source changed afterwards', $q$
    UPDATE ordering.quote SET requoted_from_quote_id = md5('demo:history:quote:O08')::uuid
     WHERE id = md5('qa99rq:1')::uuid $q$, 'tg_quote_requote_source_fixed');
SELECT pg_temp.expect_fail('RQ7 the source cleared afterwards', $q$
    UPDATE ordering.quote SET requoted_from_order_id = NULL WHERE id = md5('qa99rq:2')::uuid $q$,
    'tg_quote_requote_source_fixed');

ROLLBACK;
\echo 'PASS 99_quote_requoted_from'
