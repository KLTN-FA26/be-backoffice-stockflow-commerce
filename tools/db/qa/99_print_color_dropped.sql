-- =============================================================================
-- A template no longer says "full colour / black only" (V20270414000100, task 5.1): print_color and its check are
-- gone, and the effective print rule takes white and the colour limit from the method, matrix and exception only.
-- Needs the demo seed; rolled back.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;
CREATE FUNCTION pg_temp.expect_fail(label TEXT, stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    BEGIN
        EXECUTE stmt;
    EXCEPTION WHEN OTHERS THEN
        RAISE NOTICE 'ok    %  [%]', label, left(SQLERRM, 110);
        RETURN;
    END;
    RAISE EXCEPTION 'FAIL  %: the database accepted it', label;
END $$;

CREATE FUNCTION pg_temp.expect_true(label TEXT, condition BOOLEAN) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF condition IS NOT TRUE THEN
        RAISE EXCEPTION 'FAIL  %', label;
    END IF;
    RAISE NOTICE 'ok    %', label;
END $$;

SELECT pg_temp.expect_true('PCD1 print_color is gone', NOT EXISTS (
    SELECT 1 FROM information_schema.columns
     WHERE table_schema = 'product' AND table_name = 'customization_templates' AND column_name = 'print_color'));
SELECT pg_temp.expect_true('PCD2 its check is gone', NOT EXISTS (
    SELECT 1 FROM pg_constraint WHERE conname = 'ck_customization_templates_print_color'));
SELECT pg_temp.expect_fail('PCD3 a template cannot be written black only',
    $$UPDATE product.customization_templates SET print_color = 'BLACK_ONLY'$$);

-- Every rule the demo offers takes white from the method and is never sourced TEMPLATE.
CREATE TEMP TABLE qa_rules ON COMMIT DROP AS
SELECT ct.id AS template_id, pm.code, l.layout, pm.white_ink, pm.white_counts, pm.white_underbase,
       product.effective_print_rule(ct.id, pm.code, l.layout) AS rule
  FROM product.customization_templates ct
 CROSS JOIN product.print_methods pm
 CROSS JOIN (VALUES ('ONE_SIDE'), ('TWO_SIDES'), ('FULL_WRAP')) AS l (layout)
 WHERE pm.status = 'ACTIVE';
DELETE FROM qa_rules WHERE rule IS NULL;
SELECT pg_temp.expect_true('PCD4 the demo offers rules', (SELECT count(*) > 0 FROM qa_rules));
SELECT pg_temp.expect_true('PCD5 no value is sourced TEMPLATE', NOT EXISTS (
    SELECT 1 FROM qa_rules, jsonb_each_text(rule -> 'sources') s WHERE s.value = 'TEMPLATE'));
SELECT pg_temp.expect_true('PCD6 white ink, counting and underbase are the method''s', NOT EXISTS (
    SELECT 1 FROM qa_rules
     WHERE (rule ->> 'whiteInk')::boolean IS DISTINCT FROM white_ink
        OR (rule ->> 'whiteCounts')::boolean IS DISTINCT FROM white_counts
        OR (rule ->> 'whiteUnderbase')::boolean IS DISTINCT FROM white_underbase));

-- What black only became: an exception of one colour on the cell, sourced EXCEPTION, white untouched.
CREATE TEMP TABLE qa_one ON COMMIT DROP AS
SELECT r.template_id, r.code, r.layout, ct.variant_id, pm.id AS method_id
  FROM qa_rules r
  JOIN product.customization_templates ct ON ct.id = r.template_id
  JOIN product.print_methods pm ON pm.code = r.code
 WHERE NOT EXISTS (SELECT 1 FROM product.print_variant_rules x
                    WHERE x.variant_id = ct.variant_id AND x.print_method_id = pm.id AND x.print_layout = r.layout)
 ORDER BY r.template_id, r.code, r.layout
 LIMIT 1;
INSERT INTO product.print_variant_rules (id, variant_id, print_method_id, print_layout, allowed, max_colours, reason)
SELECT md5('qa:print-color:one')::uuid, variant_id, method_id, layout, TRUE, 1, 'QA tối đa 1 màu' FROM qa_one;
SELECT pg_temp.expect_true('PCD7 a one-colour exception gives one colour, sourced EXCEPTION', (
    SELECT (rule ->> 'maxColours')::int = 1 AND rule #>> '{sources,maxColours}' = 'EXCEPTION'
      FROM qa_one o, LATERAL (SELECT product.effective_print_rule(o.template_id, o.code, o.layout) AS rule) e));
SELECT pg_temp.expect_fail('PCD8 an exception of no colour is refused',
    $$UPDATE product.print_variant_rules SET max_colours = 0 WHERE id = md5('qa:print-color:one')::uuid$$);

ROLLBACK;
