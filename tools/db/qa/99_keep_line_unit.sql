-- =============================================================================
-- Adversarial checks for the carton unit of a supplement's KEEP line (V20270301000900; flow audit 2026-12-03 §6.3):
-- a KEEP line keeps the order line's carton, so ordering.check_line_carton_unit lets it name the unit of the order line
-- it keeps even when that unit is retired - and nothing else: a CHANGE line, a standard quote's line, or a KEEP line
-- naming a retired unit that is not its order line's are still refused. Needs the demo seed: QT-20261120-9001
-- (converted; its order's line is packed in THUNG_R7, a carton its variant has since retired for THUNG).
-- Rolled back at the end.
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

CREATE FUNCTION pg_temp.expect_true(label TEXT, ok BOOLEAN) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF ok IS DISTINCT FROM true THEN
        RAISE EXCEPTION 'FAIL  %', label;
    END IF;
    RAISE NOTICE 'ok    %', label;
END $$;

-- A supplement drawn on a converted quote, as the application writes one: the base's offer, a DRAFT, the next number.
CREATE FUNCTION pg_temp.supplement(the_id uuid, base_number text, n integer, amends uuid) RETURNS void
    LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO ordering.quote
    SELECT (jsonb_populate_record(NULL::ordering.quote, to_jsonb(q) || jsonb_build_object(
        'id', the_id, 'quote_number', q.quote_number || '-BS' || n, 'request_id', gen_random_uuid(),
        'status', 'DRAFT', 'revision', 1, 'sent_at', NULL, 'sent_by', NULL, 'responded_at', NULL,
        'responded_by', NULL, 'customer_feedback', NULL, 'cancellation_reason', NULL, 'converted_order_id', NULL,
        'converted_at', NULL, 'version', 0, 'created_at', now(), 'valid_until', now() + interval '14 days',
        'price_review', 'NONE', 'revision_cause', NULL, 'revision_note', NULL, 'kind', 'SUPPLEMENT',
        'base_quote_id', q.id, 'amends_order_id', amends, 'supplement_no', n))).*
      FROM ordering.quote q WHERE q.quote_number = base_number;
END $$;

CREATE TEMP TABLE kl ON COMMIT DROP AS
SELECT b.id AS base, b.converted_order_id AS ord, md5('kl:supplement')::uuid AS supp, l.id AS ord_line, l.sku,
       l.uom_conversion_id AS old_unit, l.units_per_carton AS old_factor, l.cartons, l.unit_price, l.tax_rate,
       (SELECT u.id FROM inventory.uom_conversions u JOIN product.customer_skus c ON c.variant_id = u.variant_id
         WHERE c.sku = l.sku AND NOT u.active AND u.id <> l.uom_conversion_id AND u.factor = l.units_per_carton
         ORDER BY u.id LIMIT 1) AS other_retired
  FROM ordering.quote b
  JOIN ordering.order_line l ON l.order_id = b.converted_order_id
 WHERE b.quote_number = 'QT-20261120-9001';
SELECT pg_temp.expect_true('fixtures: the order line''s unit is retired, another retired unit of the same size exists',
    (SELECT count(*) = 1 AND bool_and(NOT u.active) AND bool_and(other_retired IS NOT NULL)
       FROM kl JOIN inventory.uom_conversions u ON u.id = kl.old_unit));
SELECT pg_temp.supplement((SELECT supp FROM kl), 'QT-20261120-9001', 1, (SELECT ord FROM kl));

CREATE FUNCTION pg_temp.kept_line(the_id uuid, unit uuid, role text, amends uuid) RETURNS text LANGUAGE sql AS $$
    SELECT format('INSERT INTO ordering.quote_line (id, quote_id, line_no, sku, uom_conversion_id, cartons, '
               || 'units_per_carton, tax_class, tax_rate, line_role, amends_order_line_id, cartons_before, '
               || 'unit_price_before) SELECT %L, supp, 1, sku, %L, cartons, old_factor, ''STANDARD'', tax_rate, %L, %L, '
               || 'cartons, unit_price FROM kl', the_id, unit, role, amends)
$$;

SELECT pg_temp.expect_fail_by('KL1 a CHANGE line in the retired carton', 'is retired',
    pg_temp.kept_line(md5('kl:change')::uuid, (SELECT old_unit FROM kl), 'CHANGE', (SELECT ord_line FROM kl)));
SELECT pg_temp.expect_fail_by('KL2 a KEEP line in a retired carton its order line is not in', 'is retired',
    pg_temp.kept_line(md5('kl:other')::uuid, (SELECT other_retired FROM kl), 'KEEP', (SELECT ord_line FROM kl)));
SELECT pg_temp.expect_ok('KL3 a KEEP line in its order line''s carton, retired since',
    pg_temp.kept_line(md5('kl:keep')::uuid, (SELECT old_unit FROM kl), 'KEEP', (SELECT ord_line FROM kl)));
SELECT pg_temp.expect_fail_by('KL4 the kept line moved to another retired carton', 'is retired',
    format('UPDATE ordering.quote_line SET uom_conversion_id = %L WHERE id = %L', (SELECT other_retired FROM kl),
           md5('kl:keep')::uuid));
-- A standard draft of the same customer, drawn as the base's offer (the supplement helper's way, without the kind).
INSERT INTO ordering.quote
SELECT (jsonb_populate_record(NULL::ordering.quote, to_jsonb(q) || jsonb_build_object(
    'id', md5('kl:standard-quote')::uuid, 'quote_number', q.quote_number || '-KL', 'request_id', gen_random_uuid(),
    'status', 'DRAFT', 'revision', 1, 'sent_at', NULL, 'sent_by', NULL, 'responded_at', NULL, 'responded_by', NULL,
    'customer_feedback', NULL, 'cancellation_reason', NULL, 'converted_order_id', NULL, 'converted_at', NULL,
    'version', 0, 'created_at', now(), 'valid_until', now() + interval '14 days', 'price_review', 'NONE',
    'revision_cause', NULL, 'revision_note', NULL))).*
  FROM ordering.quote q WHERE q.quote_number = 'QT-20261120-9001';
SELECT pg_temp.expect_fail_by('KL5 a standard quote''s line in the retired carton', 'is retired',
    format('INSERT INTO ordering.quote_line (id, quote_id, line_no, sku, uom_conversion_id, cartons, units_per_carton, '
           || 'tax_class, tax_rate) SELECT %L, %L, 1, sku, old_unit, 1, old_factor, ''STANDARD'', tax_rate FROM kl',
           md5('kl:standard')::uuid, md5('kl:standard-quote')::uuid));

ROLLBACK;
