-- =============================================================================
-- Adversarial checks + happy paths: a quote is drawn up for one design project (flow audit 2026-12-03 §2,
-- V20270301000100) - ck_quote_project, tg_quote_project, tg_quote_line_in_project. Needs the demo seed: a customer SKU
-- whose design is in a project of its customer. Rolled back at the end.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;
CREATE FUNCTION pg_temp.expect_fail(label TEXT, stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    BEGIN
        EXECUTE stmt;
        SET CONSTRAINTS ALL IMMEDIATE;
        SET CONSTRAINTS ALL DEFERRED;
    EXCEPTION WHEN OTHERS THEN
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

-- Fixture: a customer SKU whose design is in a project of its customer (the project "home"), with a carton unit; a
-- second, empty project of the same customer ("other"); and a project of another customer ("foreign").
CREATE TEMP TABLE qp AS
SELECT cs.sku, cs.customer_id, d.project_id AS home, u.id AS unit, u.factor
  FROM product.customer_skus cs
  JOIN design.design_snapshot s ON s.id = cs.design_snapshot_id
  JOIN design.design_draft d ON d.id = s.draft_id
  JOIN design.design_project p ON p.id = d.project_id AND p.customer_id = cs.customer_id
  JOIN inventory.uom_conversions u ON u.variant_id = cs.variant_id AND u.active AND u.factor > 1
 ORDER BY cs.sku, u.id LIMIT 1;

DO $$ BEGIN
    IF (SELECT count(*) FROM qp) <> 1 THEN
        RAISE EXCEPTION 'FAIL  fixture: the demo seed has no customer SKU of a design in a project';
    END IF;
END $$;

INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, created_at)
SELECT md5('qa:qp:other')::uuid, p.customer_id, p.owner_user_id, 'QA other project', 'ACTIVE', NOW()
  FROM design.design_project p WHERE p.id = (SELECT home FROM qp);
INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, created_at)
SELECT md5('qa:qp:foreign')::uuid, c.id, p.owner_user_id, 'QA foreign project', 'ACTIVE', NOW()
  FROM customer.customer c, design.design_project p
 WHERE c.id <> (SELECT customer_id FROM qp) AND p.id = (SELECT home FROM qp)
 ORDER BY c.id LIMIT 1;

\echo '--- a quote has a project unless it is a legacy one (ck_quote_project, tg_quote_project)'
SELECT pg_temp.expect_fail('QP1 a quote with neither a project nor the legacy mark', $q$
    INSERT INTO ordering.quote (id, quote_number, request_id, customer_id, status, valid_until)
    SELECT md5('qa:qp:none')::uuid, 'QT-QA-QP-0', gen_random_uuid(), customer_id, 'DRAFT', NOW() + interval '7 days'
      FROM qp $q$);
SELECT pg_temp.expect_fail('QP2 a quote of a project of another customer', $q$
    INSERT INTO ordering.quote (id, quote_number, request_id, customer_id, status, valid_until, project_id)
    SELECT md5('qa:qp:foreign-quote')::uuid, 'QT-QA-QP-F', gen_random_uuid(), customer_id, 'DRAFT',
           NOW() + interval '7 days', md5('qa:qp:foreign')::uuid FROM qp $q$);
SELECT pg_temp.expect_ok('QP3 a quote of a project of its customer', $q$
    INSERT INTO ordering.quote (id, quote_number, request_id, customer_id, status, valid_until, project_id)
    SELECT md5('qa:qp:quote')::uuid, 'QT-QA-QP-1', gen_random_uuid(), customer_id, 'DRAFT', NOW() + interval '7 days',
           home FROM qp $q$);

\echo '--- every line names a SKU of a design in the quote project now (tg_quote_line_in_project)'
SELECT pg_temp.expect_ok('QP4 a line of a SKU of a design in the project', $q$
    INSERT INTO ordering.quote_line (id, quote_id, line_no, sku, uom_conversion_id, cartons, units_per_carton)
    SELECT md5('qa:qp:line')::uuid, md5('qa:qp:quote')::uuid, 1, sku, unit, 10, factor FROM qp $q$);
SELECT pg_temp.expect_ok('QP5 a quote of the other project, with no line yet', $q$
    INSERT INTO ordering.quote (id, quote_number, request_id, customer_id, status, valid_until, project_id)
    SELECT md5('qa:qp:other-quote')::uuid, 'QT-QA-QP-2', gen_random_uuid(), customer_id, 'DRAFT',
           NOW() + interval '7 days', md5('qa:qp:other')::uuid FROM qp $q$);
SELECT pg_temp.expect_fail('QP6 a line of a SKU whose design is in another project', $q$
    INSERT INTO ordering.quote_line (id, quote_id, line_no, sku, uom_conversion_id, cartons, units_per_carton)
    SELECT gen_random_uuid(), md5('qa:qp:other-quote')::uuid, 1, sku, unit, 10, factor FROM qp $q$);
SELECT pg_temp.expect_fail('QP7 a line moved onto a quote of another project', $q$
    UPDATE ordering.quote_line SET quote_id = md5('qa:qp:other-quote')::uuid WHERE id = md5('qa:qp:line')::uuid $q$);

\echo '--- the project never changes, the legacy mark never changes (tg_quote_project)'
SELECT pg_temp.expect_fail('QP8 the quote moved to another project of its customer', $q$
    UPDATE ordering.quote SET project_id = md5('qa:qp:other')::uuid WHERE id = md5('qa:qp:quote')::uuid $q$);
SELECT pg_temp.expect_fail('QP9 the project cleared, the quote marked legacy', $q$
    UPDATE ordering.quote SET project_id = NULL, legacy_no_project = true WHERE id = md5('qa:qp:quote')::uuid $q$);
SELECT pg_temp.expect_fail('QP10 the project cleared without the mark', $q$
    UPDATE ordering.quote SET project_id = NULL WHERE id = md5('qa:qp:quote')::uuid $q$);

\echo '--- a legacy draft is bound to a project once, with every line in it'
SELECT pg_temp.expect_ok('QP11 a legacy draft, with a line of the SKU', $q$
    INSERT INTO ordering.quote (id, quote_number, request_id, customer_id, status, valid_until, legacy_no_project)
    SELECT md5('qa:qp:legacy')::uuid, 'QT-QA-QP-3', gen_random_uuid(), customer_id, 'DRAFT', NOW() + interval '7 days',
           true FROM qp;
    INSERT INTO ordering.quote_line (id, quote_id, line_no, sku, uom_conversion_id, cartons, units_per_carton)
    SELECT gen_random_uuid(), md5('qa:qp:legacy')::uuid, 1, sku, unit, 10, factor FROM qp $q$);
SELECT pg_temp.expect_fail('QP12 the legacy mark taken off', $q$
    UPDATE ordering.quote SET legacy_no_project = false WHERE id = md5('qa:qp:legacy')::uuid $q$);
SELECT pg_temp.expect_fail('QP13 a legacy draft bound to a project its line is not in (tg_quote_project_lines, at the commit)', $q$
    UPDATE ordering.quote SET project_id = md5('qa:qp:other')::uuid WHERE id = md5('qa:qp:legacy')::uuid $q$);
SELECT pg_temp.expect_fail('QP14 a legacy draft bound to a project of another customer', $q$
    UPDATE ordering.quote SET project_id = md5('qa:qp:foreign')::uuid WHERE id = md5('qa:qp:legacy')::uuid $q$);
SELECT pg_temp.expect_ok('QP15 a legacy draft bound to the project of its lines', $q$
    UPDATE ordering.quote SET project_id = (SELECT home FROM qp) WHERE id = md5('qa:qp:legacy')::uuid $q$);
SELECT pg_temp.expect_ok('QP16 a legacy quote that is sent', $q$
    INSERT INTO ordering.quote (id, quote_number, request_id, customer_id, status, valid_until, legacy_no_project,
                                sent_at, sent_by)
    SELECT md5('qa:qp:legacy-sent')::uuid, 'QT-QA-QP-4', gen_random_uuid(), customer_id, 'SENT',
           NOW() + interval '7 days', true, NOW(), (SELECT owner_user_id FROM design.design_project WHERE id = home)
      FROM qp $q$);
SELECT pg_temp.expect_fail('QP17 a project bound to a legacy quote that is not a draft', $q$
    UPDATE ordering.quote SET project_id = (SELECT home FROM qp) WHERE id = md5('qa:qp:legacy-sent')::uuid $q$);
SELECT pg_temp.expect_ok('QP18 a legacy quote takes a line of any SKU of its customer', $q$
    INSERT INTO ordering.quote (id, quote_number, request_id, customer_id, status, valid_until, legacy_no_project)
    SELECT md5('qa:qp:legacy2')::uuid, 'QT-QA-QP-5', gen_random_uuid(), customer_id, 'DRAFT', NOW() + interval '7 days',
           true FROM qp;
    INSERT INTO ordering.quote_line (id, quote_id, line_no, sku, uom_conversion_id, cartons, units_per_carton)
    SELECT gen_random_uuid(), md5('qa:qp:legacy2')::uuid, 1, sku, unit, 10, factor FROM qp $q$);

ROLLBACK;
\echo 'PASS 99_quote_project'
