-- =============================================================================
-- Adversarial checks + happy paths: a paper box printed on all six faces (V20270426000100): the kind, the areas TOP and
-- BOTTOM, the shape BOX, a material code per shape, the type BOX_KRAFT_WHITE and its cells. A return that names the lid
-- (V20270426000200) is in 99_design_print_choice.sql, beside the other return issues.
-- Needs the demo seed (a catalogue variant with no template). Rolled back at the end.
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

CREATE FUNCTION pg_temp.expect_true(label TEXT, condition BOOLEAN) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF condition IS NOT TRUE THEN
        RAISE EXCEPTION 'FAIL  %', label;
    END IF;
    RAISE NOTICE 'ok    %', label;
END $$;

\echo '--- the starting rows'
SELECT pg_temp.expect_true('BS0 the white box has the white kraft bag''s cells for one side and all round, no other',
    NOT EXISTS (
        (SELECT r.print_method_id, r.print_layout, r.max_colours, r.safe_top_mm, r.safe_bottom_mm, r.safe_side_mm,
                r.bleed_mm
           FROM product.print_method_rules r JOIN product.print_product_types t ON t.id = r.print_product_type_id
          WHERE t.code = 'BAG_KRAFT_WHITE' AND r.print_layout IN ('ONE_SIDE', 'FULL_WRAP'))
        EXCEPT
        (SELECT r.print_method_id, r.print_layout, r.max_colours, r.safe_top_mm, r.safe_bottom_mm, r.safe_side_mm,
                r.bleed_mm
           FROM product.print_method_rules r JOIN product.print_product_types t ON t.id = r.print_product_type_id
          WHERE t.code = 'BOX_KRAFT_WHITE'))
    AND (SELECT count(*) FROM product.print_method_rules r
           JOIN product.print_product_types t ON t.id = r.print_product_type_id
          WHERE t.code = 'BOX_KRAFT_WHITE' AND r.shape = 'BOX') = 5);

\echo '--- the template and its six areas'
CREATE TEMP TABLE qa_box ON COMMIT DROP AS
SELECT md5('qa:box-template')::uuid AS template_id, v.id AS variant_id FROM product.variants v
 WHERE NOT EXISTS (SELECT 1 FROM product.customization_templates ct WHERE ct.variant_id = v.id)
   AND NOT EXISTS (SELECT 1 FROM product.print_variant_types vt WHERE vt.variant_id = v.id)
 ORDER BY v.sku LIMIT 1;
SELECT pg_temp.expect_ok('BX0 a box template', $q$
    INSERT INTO product.customization_templates (id, variant_id, code, name, allowed_file_formats, max_file_size_mb,
                                                 model_params_json)
    SELECT template_id, variant_id, 'QA_BOX', 'QA hộp', ARRAY['image/png'], 10,
           '{"kind": "parametric-box", "widthMm": 200, "depthMm": 150, "heightMm": 80, "material": "kraft-white"}'::jsonb
      FROM qa_box $q$);
SELECT pg_temp.expect_fail('BX0b a kind the studio cannot draw (ck_customization_templates_model)', $q$
    UPDATE product.customization_templates SET model_params_json = jsonb_set(model_params_json, '{kind}', '"box"')
     WHERE id = md5('qa:box-template')::uuid $q$);
CREATE FUNCTION pg_temp.area(code TEXT, width NUMERIC, height NUMERIC, place INT) RETURNS TEXT LANGUAGE sql AS $$
SELECT format('INSERT INTO product.print_areas (id, template_id, code, name, x_mm, y_mm, width_mm, height_mm,
    shape_json, uv_mapping_json, sort_order) VALUES (gen_random_uuid(), md5(''qa:box-template'')::uuid, %L, %L, 0, 0,
    %s, %s, ''{"type": "rect"}'', jsonb_build_object(''meshPart'', lower(%L)), %s)',
    code, 'QA ' || code, width, height, code, place)
$$;
SELECT pg_temp.expect_ok('BX1 the lid', pg_temp.area('TOP', 200, 150, 0));
SELECT pg_temp.expect_ok('BX1b the four walls', pg_temp.area('FRONT', 200, 80, 1) || ';' || pg_temp.area('BACK', 200, 80, 2)
    || ';' || pg_temp.area('LEFT', 150, 80, 3) || ';' || pg_temp.area('RIGHT', 150, 80, 4));
SELECT pg_temp.expect_ok('BX1c the base', pg_temp.area('BOTTOM', 200, 150, 5));
SELECT pg_temp.expect_fail('BX1d a face by another name (ck_print_areas_code)', pg_temp.area('LID', 200, 150, 6));
SELECT pg_temp.expect_fail('BX1e a face in lower case (ck_print_areas_code)', pg_temp.area('top', 200, 150, 6));
SELECT pg_temp.expect_fail('BX1f a second lid (uk_print_areas_code)', pg_temp.area('TOP', 200, 150, 6));

\echo '--- a material code per shape'
CREATE FUNCTION pg_temp.material(code TEXT, name TEXT, shape TEXT) RETURNS TEXT LANGUAGE sql AS $$
SELECT format('INSERT INTO product.print_materials (id, code, name, shape, tone)
    VALUES (gen_random_uuid(), %L, %L, %L, ''OTHER'')', code, name, shape)
$$;
SELECT pg_temp.expect_true('BM0 kraft-white is a bag''s paper and a box''s board',
    (SELECT array_agg(shape ORDER BY shape) = ARRAY['BAG', 'BOX']::varchar[] FROM product.print_materials
      WHERE code = 'kraft-white'));
SELECT pg_temp.expect_fail('BM1 a code twice in one shape (uk_print_materials_code_shape)',
    pg_temp.material('kraft-white', 'QA bìa trắng', 'BOX'));
SELECT pg_temp.expect_ok('BM1b the same code for a shape that has none',
    pg_temp.material('kraft-white', 'QA ly kraft trắng', 'CUP'));
SELECT pg_temp.expect_fail('BM1c a name another shape''s material has (uk_print_materials_name)',
    pg_temp.material('qa-board', 'kraft trắng', 'BOX'));
SELECT pg_temp.expect_fail('BM2 a shape no model has (ck_print_materials_shape)',
    pg_temp.material('qa-pulp', 'QA bột giấy', 'BOWL'));
SELECT pg_temp.expect_fail('BM3 the board turned into a bag''s paper (tg_print_materials_frozen)', $q$
    UPDATE product.print_materials SET shape = 'BAG' WHERE code = 'kraft-white' AND shape = 'BOX' $q$);

\echo '--- the type'
SELECT pg_temp.expect_ok('BT0 a second box type, no material yet', $q$
    INSERT INTO product.print_product_types (id, code, name, shape)
    VALUES (md5('qa:print-type:box2')::uuid, 'QA_BOX2', 'QA hộp 2', 'BOX') $q$);
CREATE FUNCTION pg_temp.takes(shape TEXT, material TEXT) RETURNS TEXT LANGUAGE sql AS $$
SELECT format('INSERT INTO product.print_product_type_materials (print_product_type_id, shape, type_status, material)
    VALUES (md5(''qa:print-type:box2'')::uuid, %L, ''ACTIVE'', %L)', shape, material)
$$;
SELECT pg_temp.expect_fail('BT1 (BOX, kraft-white) in two ACTIVE types (uk_print_product_type_materials_active)',
    pg_temp.takes('BOX', 'kraft-white'));
SELECT pg_temp.expect_fail('BT2 a paper only bags have (fk_print_product_type_materials_material)',
    pg_temp.takes('BOX', 'kraft-brown'));
SELECT pg_temp.expect_fail('BT3 a bag''s paper taken as a bag''s (fk_print_product_type_materials_type)',
    pg_temp.takes('BAG', 'kraft-brown'));

\echo '--- the cells'
CREATE FUNCTION pg_temp.box_cell(method TEXT, layout TEXT, frame NUMERIC, seam TEXT, gap NUMERIC) RETURNS TEXT
    LANGUAGE sql AS $$
SELECT format('INSERT INTO product.print_method_rules (id, print_method_id, print_product_type_id, shape, print_layout,
    frame_width_mm, seam_mode, seam_gap_mm)
    SELECT gen_random_uuid(), m.id, t.id, t.shape, %L, %L::numeric, %L, %L::numeric
      FROM product.print_methods m, product.print_product_types t WHERE m.code = %L AND t.code = ''BOX_KRAFT_WHITE''',
    layout, frame, seam, gap, method)
$$;
SELECT pg_temp.expect_fail('BR1 a box with a frame (ck_print_method_rules_frame)',
    pg_temp.box_cell('DRY_OFFSET', 'ONE_SIDE', 60, NULL, NULL));
SELECT pg_temp.expect_fail('BR2 a box with a seam (ck_print_method_rules_seam)',
    pg_temp.box_cell('DRY_OFFSET', 'FULL_WRAP', NULL, 'GLUE', 13));
SELECT pg_temp.expect_fail('BR3 the lid offered twice by one method (uk_print_method_rules_cell)',
    pg_temp.box_cell('OFFSET', 'ONE_SIDE', NULL, NULL, NULL));

\echo '--- the effective rule'
CREATE FUNCTION pg_temp.rule(method TEXT, layout TEXT) RETURNS JSONB LANGUAGE sql AS $$
SELECT product.effective_print_rule(md5('qa:box-template')::uuid, method, layout)
$$;
SELECT pg_temp.expect_true('BE0 the box is a white box in every layout offered, with no frame and no seam',
    (SELECT count(*) = 5
            AND bool_and(r ->> 'productTypeCode' = 'BOX_KRAFT_WHITE' AND r ->> 'frameWidthMm' IS NULL
                         AND r ->> 'seamMode' IS NULL)
       FROM product.print_methods m
      CROSS JOIN unnest(ARRAY['ONE_SIDE', 'TWO_SIDES', 'FULL_WRAP']) AS layout
      CROSS JOIN LATERAL pg_temp.rule(m.code, layout) AS r
      WHERE r IS NOT NULL));
SELECT pg_temp.expect_true('BE1 screen prints the lid alone; offset and flexo the lid or all six; nothing two sides',
    pg_temp.rule('SCREEN', 'ONE_SIDE') IS NOT NULL AND pg_temp.rule('SCREEN', 'FULL_WRAP') IS NULL
    AND pg_temp.rule('OFFSET', 'FULL_WRAP') IS NOT NULL AND pg_temp.rule('FLEXO', 'FULL_WRAP') IS NOT NULL
    AND pg_temp.rule('OFFSET', 'TWO_SIDES') IS NULL AND pg_temp.rule('DRY_OFFSET', 'ONE_SIDE') IS NULL);
SELECT pg_temp.expect_ok('BE2 two sides, once the admin offers it', pg_temp.box_cell('OFFSET', 'TWO_SIDES', NULL, NULL, NULL));
SELECT pg_temp.expect_true('BE2b ... is offered on the box',
    pg_temp.rule('OFFSET', 'TWO_SIDES') ->> 'productTypeCode' = 'BOX_KRAFT_WHITE');
UPDATE product.customization_templates
   SET model_params_json = '{"kind": "parametric-bag", "widthMm": 250, "gussetMm": 100, "heightMm": 300, "topFoldMm": 40, "bottomMarginMm": 0, "material": "kraft-white"}'
 WHERE id = md5('qa:box-template')::uuid;
SELECT pg_temp.expect_true('BE3 the same material code on a bag is still a white kraft bag',
    pg_temp.rule('OFFSET', 'ONE_SIDE') ->> 'productTypeCode' = 'BAG_KRAFT_WHITE');

\echo '--- a type chosen by hand'
SELECT pg_temp.expect_ok('BV0 the variant, a bag now, put in the bag type', $q$
    INSERT INTO product.print_variant_types (id, variant_id, print_product_type_id)
    SELECT gen_random_uuid(), q.variant_id, t.id FROM qa_box q, product.print_product_types t
     WHERE t.code = 'BAG_KRAFT_WHITE' $q$);
SELECT pg_temp.expect_fail('BV1 its template turned into a box (tg_customization_templates_print_shape)', $q$
    UPDATE product.customization_templates
       SET model_params_json = '{"kind": "parametric-box", "widthMm": 200, "depthMm": 150, "heightMm": 80, "material": "kraft-white"}'
     WHERE id = md5('qa:box-template')::uuid $q$);
SELECT pg_temp.expect_fail('BV2 the variant put in the box type while its template is a bag (tg_print_variant_types_shape)', $q$
    UPDATE product.print_variant_types
       SET print_product_type_id = (SELECT id FROM product.print_product_types WHERE code = 'BOX_KRAFT_WHITE')
     WHERE variant_id = (SELECT variant_id FROM qa_box) $q$);

ROLLBACK;
\echo 'PASS 99_six_face_box'
