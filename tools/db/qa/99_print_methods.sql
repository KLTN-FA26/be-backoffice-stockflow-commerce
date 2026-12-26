-- =============================================================================
-- Adversarial checks + happy paths: the print configuration (V20270410000100 tables and triggers, V20270410000200
-- starting rows, V20270410000300 permissions; design-3d-print data design f "99_print_methods.sql").
-- Needs the demo seed (a user, a catalogue variant with a cup template). Rolled back at the end.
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

-- A method the cases below change; every other column as the seed writes them.
CREATE FUNCTION pg_temp.method_insert(code TEXT, name TEXT, ink_mode TEXT, max_colours INT, white_ink BOOLEAN,
                                      white_counts BOOLEAN, white_underbase BOOLEAN, tone_mode TEXT DEFAULT 'SOLID',
                                      policy TEXT DEFAULT 'BLOCK', tapered TEXT DEFAULT 'FLAT_DEVELOPED')
    RETURNS TEXT LANGUAGE sql AS $$
SELECT format('INSERT INTO product.print_methods (id, code, name, ink_mode, max_colours, white_ink, white_counts,
    white_underbase, tone_mode, min_line_mm, min_text_pt, min_reverse_line_mm, min_reverse_text_pt, over_limit_policy,
    tapered_cup_artwork, plate_reuse) VALUES (gen_random_uuid(), %L, %L, %L, %s, %L, %L, %L, %L, 0.2, 6, 0.3, 8, %L, %L,
    ''REUSABLE'')',
    code, name, ink_mode, max_colours, white_ink, white_counts, white_underbase, tone_mode, policy, tapered)
$$;

\echo '--- print_methods'
SELECT pg_temp.expect_ok('PM0 a method as the seed writes them',
    pg_temp.method_insert('QA_UV', 'QA in UV', 'PROCESS', 4, TRUE, TRUE, FALSE));
SELECT pg_temp.expect_fail('PM1 a code in lower case (ck_print_methods_code)',
    pg_temp.method_insert('qa_uv2', 'QA in UV 2', 'SPOT', 2, FALSE, FALSE, FALSE));
SELECT pg_temp.expect_fail('PM2a no colour at all (ck_print_methods_max_colours)',
    pg_temp.method_insert('QA_ZERO', 'QA zero', 'SPOT', 0, FALSE, FALSE, FALSE));
SELECT pg_temp.expect_fail('PM2b thirteen colours (ck_print_methods_max_colours)',
    pg_temp.method_insert('QA_13', 'QA thirteen', 'SPOT', 13, FALSE, FALSE, FALSE));
SELECT pg_temp.expect_fail('PM3 process colour with three plates (ck_print_methods_process)',
    pg_temp.method_insert('QA_CMY', 'QA cmy', 'PROCESS', 3, FALSE, FALSE, FALSE));
SELECT pg_temp.expect_fail('PM4 white counts without white ink (ck_print_methods_white)',
    pg_temp.method_insert('QA_W1', 'QA w1', 'SPOT', 2, FALSE, TRUE, FALSE));
SELECT pg_temp.expect_fail('PM5 a white underbase without white ink (ck_print_methods_white)',
    pg_temp.method_insert('QA_W2', 'QA w2', 'SPOT', 2, FALSE, FALSE, TRUE));
SELECT pg_temp.expect_fail('PM6 a code changed (tg_print_methods_code_frozen)', $q$
    UPDATE product.print_methods SET code = 'SILK' WHERE code = 'SCREEN' $q$);
SELECT pg_temp.expect_fail('PM7a an unknown tone mode (ck_print_methods_tone_mode)',
    pg_temp.method_insert('QA_T', 'QA t', 'SPOT', 2, FALSE, FALSE, FALSE, 'GRADIENT'));
SELECT pg_temp.expect_fail('PM7b an unknown over-limit policy (ck_print_methods_policy)',
    pg_temp.method_insert('QA_P', 'QA p', 'SPOT', 2, FALSE, FALSE, FALSE, 'SOLID', 'WARN'));
SELECT pg_temp.expect_fail('PM7c an unknown tapered cup artwork (ck_print_methods_tapered)',
    pg_temp.method_insert('QA_A', 'QA a', 'SPOT', 2, FALSE, FALSE, FALSE, 'SOLID', 'BLOCK', 'SECTOR'));
SELECT pg_temp.expect_fail('PM8 a name another method has, in other case (uk_print_methods_name)',
    pg_temp.method_insert('QA_SCREEN2', 'in lụa', 'SPOT', 2, FALSE, FALSE, FALSE));
SELECT pg_temp.expect_fail('PM9 a threshold of 0 (ck_print_methods_thresholds)', $q$
    UPDATE product.print_methods SET min_text_pt = 0 WHERE code = 'QA_UV' $q$);
SELECT pg_temp.expect_fail('PM10 a blank customer note (ck_print_methods_customer_note)', $q$
    UPDATE product.print_methods SET customer_note = '  ' WHERE code = 'QA_UV' $q$);
SELECT pg_temp.expect_ok('PM11 a method switched off and its name changed', $q$
    UPDATE product.print_methods SET status = 'INACTIVE', name = 'QA in UV (ngừng)' WHERE code = 'QA_UV' $q$);

\echo '--- print_product_types'
SELECT pg_temp.expect_fail('PT1 a shape no model has (ck_print_product_types_shape)', $q$
    INSERT INTO product.print_product_types (id, code, name, shape)
    VALUES (gen_random_uuid(), 'QA_BOWL', 'QA tô', 'BOWL') $q$);
SELECT pg_temp.expect_fail('PT2a a shape changed (tg_print_product_types_frozen)', $q$
    UPDATE product.print_product_types SET shape = 'BAG' WHERE code = 'CUP_PET' $q$);
SELECT pg_temp.expect_fail('PT2b a code changed (tg_print_product_types_frozen)', $q$
    UPDATE product.print_product_types SET code = 'CUP_PET_CLEAR' WHERE code = 'CUP_PET' $q$);

\echo '--- print_product_type_materials'
SELECT pg_temp.expect_ok('MT0 a second PET cup type, no material yet', $q$
    INSERT INTO product.print_product_types (id, code, name, shape)
    VALUES (md5('qa:print-type:pet2')::uuid, 'QA_CUP_PET2', 'QA ly PET 2', 'CUP') $q$);
SELECT pg_temp.expect_fail('MT1 (CUP, pet-clear) in two ACTIVE types (uk_print_product_type_materials_active)', $q$
    INSERT INTO product.print_product_type_materials (print_product_type_id, shape, type_status, material)
    VALUES (md5('qa:print-type:pet2')::uuid, 'CUP', 'ACTIVE', 'pet-clear') $q$);
SELECT pg_temp.expect_fail('MT1b a material row with a status its type does not have (fk_print_product_type_materials_type)', $q$
    INSERT INTO product.print_product_type_materials (print_product_type_id, shape, type_status, material)
    VALUES (md5('qa:print-type:pet2')::uuid, 'CUP', 'INACTIVE', 'pet-clear') $q$);
SELECT pg_temp.expect_ok('MT2a that type switched off', $q$
    UPDATE product.print_product_types SET status = 'INACTIVE' WHERE id = md5('qa:print-type:pet2')::uuid $q$);
SELECT pg_temp.expect_ok('MT2 the same material once that type is INACTIVE', $q$
    INSERT INTO product.print_product_type_materials (print_product_type_id, shape, type_status, material)
    VALUES (md5('qa:print-type:pet2')::uuid, 'CUP', 'INACTIVE', 'pet-clear') $q$);
SELECT pg_temp.expect_fail('MT3 re-activating it while CUP_PET is ACTIVE (cascade into uk_..._active)', $q$
    UPDATE product.print_product_types SET status = 'ACTIVE' WHERE id = md5('qa:print-type:pet2')::uuid $q$);
SELECT pg_temp.expect_true('MT3b the material row follows its type''s status',
    (SELECT type_status = 'INACTIVE' FROM product.print_product_type_materials
      WHERE print_product_type_id = md5('qa:print-type:pet2')::uuid));
SELECT pg_temp.expect_fail('MT4 a material code with capitals and a space (ck_..._material)', $q$
    INSERT INTO product.print_product_type_materials (print_product_type_id, shape, type_status, material)
    VALUES (md5('qa:print-type:pet2')::uuid, 'CUP', 'INACTIVE', 'PET Clear') $q$);

\echo '--- print_method_rules'
CREATE FUNCTION pg_temp.cell_insert(method TEXT, type_code TEXT, layout TEXT, frame NUMERIC, seam TEXT, gap NUMERIC,
                                    safe_top NUMERIC DEFAULT 0, shape_override TEXT DEFAULT NULL)
    RETURNS TEXT LANGUAGE sql AS $$
SELECT format('INSERT INTO product.print_method_rules (id, print_method_id, print_product_type_id, shape, print_layout,
    frame_width_mm, seam_mode, seam_gap_mm, safe_top_mm)
    SELECT gen_random_uuid(), m.id, t.id, coalesce(%L, t.shape), %L, %L::numeric, %L, %L::numeric, %L::numeric
      FROM product.print_methods m, product.print_product_types t WHERE m.code = %L AND t.code = %L',
    shape_override, layout, frame, seam, gap, safe_top, method, type_code)
$$;

SELECT pg_temp.expect_ok('MR0 offset on PET cups on one side, framed',
    pg_temp.cell_insert('OFFSET', 'CUP_PET', 'ONE_SIDE', 60, NULL, NULL));
SELECT pg_temp.expect_fail('MR1 a cup on one side with no frame (ck_print_method_rules_frame)',
    pg_temp.cell_insert('OFFSET', 'CUP_PP', 'ONE_SIDE', NULL, NULL, NULL));
SELECT pg_temp.expect_fail('MR2 a bag with a frame (ck_print_method_rules_frame)',
    pg_temp.cell_insert('DRY_OFFSET', 'BAG_KRAFT_BROWN', 'ONE_SIDE', 60, NULL, NULL));
SELECT pg_temp.expect_fail('MR3 a cup all round with no seam (ck_print_method_rules_seam)',
    pg_temp.cell_insert('OFFSET', 'CUP_PP', 'FULL_WRAP', NULL, NULL, NULL));
SELECT pg_temp.expect_fail('MR3b a bag with a seam (ck_print_method_rules_seam)',
    pg_temp.cell_insert('DRY_OFFSET', 'BAG_KRAFT_BROWN', 'FULL_WRAP', NULL, 'GAP', 5));
SELECT pg_temp.expect_fail('MR4 a seam gap of 0 mm (ck_print_method_rules_seam)',
    pg_temp.cell_insert('OFFSET', 'CUP_PP', 'FULL_WRAP', NULL, 'GAP', 0));
SELECT pg_temp.expect_ok('MR4b an overlap of 0 mm is a butt joint',
    pg_temp.cell_insert('OFFSET', 'CUP_PP', 'FULL_WRAP', NULL, 'OVERLAP', 0));
SELECT pg_temp.expect_fail('MR5 the same cell twice (uk_print_method_rules_cell)',
    pg_temp.cell_insert('SCREEN', 'CUP_PET', 'ONE_SIDE', 60, NULL, NULL));
SELECT pg_temp.expect_fail('MR6 a negative safe margin (ck_print_method_rules_safe)',
    pg_temp.cell_insert('OFFSET', 'CUP_PP', 'TWO_SIDES', 60, NULL, NULL, -1));
SELECT pg_temp.expect_fail('MR6b a negative bleed (ck_print_method_rules_safe)', $q$
    UPDATE product.print_method_rules SET bleed_mm = -0.5
     WHERE print_layout = 'ONE_SIDE' AND shape = 'BAG' $q$);
SELECT pg_temp.expect_fail('MR7 a type removed while it has cells (fk_print_method_rules_type)', $q$
    DELETE FROM product.print_product_types WHERE code = 'CUP_PET' $q$);
SELECT pg_temp.expect_fail('MR8 a cell that says BAG for a cup type (fk_print_method_rules_type)',
    pg_temp.cell_insert('OFFSET', 'CUP_PP', 'TWO_SIDES', NULL, NULL, NULL, 0, 'BAG'));
SELECT pg_temp.expect_fail('MR9 a layout the studio does not draw (ck_print_method_rules_layout)',
    pg_temp.cell_insert('OFFSET', 'BAG_KRAFT_BROWN', 'THREE_SIDES', NULL, NULL, NULL));
SELECT pg_temp.expect_fail('MR10 a frame wider than 2000 mm (ck_print_method_rules_max_size)',
    pg_temp.cell_insert('OFFSET', 'CUP_PP', 'TWO_SIDES', 2000.01, NULL, NULL));
SELECT pg_temp.expect_ok('MR10b a frame of exactly 2000 mm',
    pg_temp.cell_insert('OFFSET', 'CUP_PP', 'TWO_SIDES', 2000, NULL, NULL));
SELECT pg_temp.expect_fail('MR10c a safe margin above 2000 mm (ck_print_method_rules_max_size)',
    pg_temp.cell_insert('OFFSET', 'CUP_PP', 'ONE_SIDE', 60, NULL, NULL, 2001));
SELECT pg_temp.expect_fail('MR10d a bleed above 2000 mm (ck_print_method_rules_max_size)', $q$
    UPDATE product.print_method_rules SET bleed_mm = 2500 WHERE print_layout = 'ONE_SIDE' AND shape = 'BAG' $q$);

\echo '--- print_variant_rules'
SELECT pg_temp.expect_ok('VR0 a variant switches dry offset on one side on, with a reason', $q$
    INSERT INTO product.print_variant_rules (id, variant_id, print_method_id, print_layout, allowed, frame_width_mm,
        reason)
    SELECT md5('qa:print-variant-rule:1')::uuid, md5('demo:wf02:variant:LY-GIAY-DEMO-12OZ')::uuid, m.id, 'ONE_SIDE',
           TRUE, 50, 'QA khung hẹp'
      FROM product.print_methods m WHERE m.code = 'DRY_OFFSET' $q$);
SELECT pg_temp.expect_fail('VR1 a cell switched off that overrides a value (ck_print_variant_rules_off)', $q$
    INSERT INTO product.print_variant_rules (id, variant_id, print_method_id, print_layout, allowed, max_colours,
        reason)
    SELECT gen_random_uuid(), md5('demo:wf02:variant:LY-GIAY-DEMO-12OZ')::uuid, m.id, 'ONE_SIDE', FALSE, 1, 'QA'
      FROM product.print_methods m WHERE m.code = 'SCREEN' $q$);
SELECT pg_temp.expect_fail('VR2a an empty reason (ck_print_variant_rules_reason)', $q$
    INSERT INTO product.print_variant_rules (id, variant_id, print_method_id, print_layout, allowed, reason)
    SELECT gen_random_uuid(), md5('demo:wf02:variant:LY-GIAY-DEMO-12OZ')::uuid, m.id, 'ONE_SIDE', FALSE, ''
      FROM product.print_methods m WHERE m.code = 'SCREEN' $q$);
SELECT pg_temp.expect_fail('VR2b a reason of spaces only (ck_print_variant_rules_reason)', $q$
    INSERT INTO product.print_variant_rules (id, variant_id, print_method_id, print_layout, allowed, reason)
    SELECT gen_random_uuid(), md5('demo:wf02:variant:LY-GIAY-DEMO-12OZ')::uuid, m.id, 'ONE_SIDE', FALSE, '   '
      FROM product.print_methods m WHERE m.code = 'SCREEN' $q$);
SELECT pg_temp.expect_fail('VR3 the same cell twice for one variant (uk_print_variant_rules_cell)', $q$
    INSERT INTO product.print_variant_rules (id, variant_id, print_method_id, print_layout, allowed, reason)
    SELECT gen_random_uuid(), md5('demo:wf02:variant:LY-GIAY-DEMO-12OZ')::uuid, m.id, 'ONE_SIDE', FALSE, 'QA'
      FROM product.print_methods m WHERE m.code = 'DRY_OFFSET' $q$);
SELECT pg_temp.expect_fail('VR4 a seam mode with no gap (ck_print_variant_rules_values)', $q$
    UPDATE product.print_variant_rules SET seam_mode = 'GLUE' WHERE id = md5('qa:print-variant-rule:1')::uuid $q$);
-- Each value of ck_print_variant_rules_values on its own, on the switched-on exception VR0 made.
CREATE FUNCTION pg_temp.vr_set(assignment TEXT) RETURNS TEXT LANGUAGE sql AS $$
SELECT format('UPDATE product.print_variant_rules SET %s WHERE id = md5(''qa:print-variant-rule:1'')::uuid', assignment)
$$;
SELECT pg_temp.expect_fail('VR6a no colour (ck_print_variant_rules_values)', pg_temp.vr_set('max_colours = 0'));
SELECT pg_temp.expect_fail('VR6b thirteen colours (ck_print_variant_rules_values)', pg_temp.vr_set('max_colours = 13'));
SELECT pg_temp.expect_ok('VR6c twelve colours', pg_temp.vr_set('max_colours = 12'));
SELECT pg_temp.expect_fail('VR6d a frame of 0 mm (ck_print_variant_rules_values)', pg_temp.vr_set('frame_width_mm = 0'));
SELECT pg_temp.expect_fail('VR6e a frame height of 0 mm (ck_print_variant_rules_values)',
    pg_temp.vr_set('frame_height_mm = 0'));
SELECT pg_temp.expect_fail('VR6f a seam mode that does not exist (ck_print_variant_rules_values)',
    pg_temp.vr_set('seam_mode = ''WELD'', seam_gap_mm = 2'));
SELECT pg_temp.expect_fail('VR6g a negative seam width (ck_print_variant_rules_values)',
    pg_temp.vr_set('seam_mode = ''OVERLAP'', seam_gap_mm = -1'));
SELECT pg_temp.expect_fail('VR6h a gap seam of 0 mm (ck_print_variant_rules_values)',
    pg_temp.vr_set('seam_mode = ''GAP'', seam_gap_mm = 0'));
SELECT pg_temp.expect_ok('VR6i a seam width of 0 mm alone: an override of a cell''s seam width',
    pg_temp.vr_set('seam_gap_mm = 0'));
SELECT pg_temp.expect_fail('VR6j a negative safe top (ck_print_variant_rules_values)', pg_temp.vr_set('safe_top_mm = -1'));
SELECT pg_temp.expect_fail('VR6k a negative safe bottom (ck_print_variant_rules_values)',
    pg_temp.vr_set('safe_bottom_mm = -1'));
SELECT pg_temp.expect_fail('VR6l a negative safe side (ck_print_variant_rules_values)', pg_temp.vr_set('safe_side_mm = -1'));
SELECT pg_temp.expect_fail('VR6m a negative bleed (ck_print_variant_rules_values)', pg_temp.vr_set('bleed_mm = -0.01'));
SELECT pg_temp.expect_fail('VR6n a frame above 2000 mm (ck_print_variant_rules_values)',
    pg_temp.vr_set('frame_width_mm = 2000.01'));
SELECT pg_temp.expect_fail('VR6o a bleed above 2000 mm (ck_print_variant_rules_values)', pg_temp.vr_set('bleed_mm = 2001'));
SELECT pg_temp.expect_ok('VR6p back to the exception VR0 made',
    pg_temp.vr_set('max_colours = NULL, seam_gap_mm = NULL'));
SELECT pg_temp.expect_fail('VR5 a method removed while an exception names it (fk_print_variant_rules_method)', $q$
    DELETE FROM product.print_methods WHERE code = 'DRY_OFFSET' $q$);

\echo '--- print_variant_types'
SELECT pg_temp.expect_ok('VT0 the demo paper cup put in the paper cup type by hand', $q$
    INSERT INTO product.print_variant_types (id, variant_id, print_product_type_id)
    SELECT md5('qa:print-variant-type:1')::uuid, md5('demo:wf02:variant:LY-GIAY-DEMO-12OZ')::uuid, t.id
      FROM product.print_product_types t WHERE t.code = 'CUP_PAPER_WHITE' $q$);
SELECT pg_temp.expect_fail('VT1 a second type for the same variant (uk_print_variant_types_variant)', $q$
    INSERT INTO product.print_variant_types (id, variant_id, print_product_type_id)
    SELECT gen_random_uuid(), md5('demo:wf02:variant:LY-GIAY-DEMO-12OZ')::uuid, t.id
      FROM product.print_product_types t WHERE t.code = 'CUP_KRAFT' $q$);
SELECT pg_temp.expect_fail('VT2 a bag type for a variant whose template is a cup (tg_print_variant_types_shape)', $q$
    UPDATE product.print_variant_types
       SET print_product_type_id = (SELECT id FROM product.print_product_types WHERE code = 'BAG_KRAFT_BROWN')
     WHERE id = md5('qa:print-variant-type:1')::uuid $q$);
-- A catalogue variant with no template yet, put in a bag type: then a cup template for it.
SELECT pg_temp.expect_ok('VT3a a variant with no template put in a bag type', $q$
    INSERT INTO product.print_variant_types (id, variant_id, print_product_type_id)
    SELECT md5('qa:print-variant-type:2')::uuid,
           (SELECT v.id FROM product.variants v
             WHERE NOT EXISTS (SELECT 1 FROM product.customization_templates ct WHERE ct.variant_id = v.id)
               AND NOT EXISTS (SELECT 1 FROM product.print_variant_types vt WHERE vt.variant_id = v.id)
             ORDER BY v.sku LIMIT 1),
           t.id
      FROM product.print_product_types t WHERE t.code = 'BAG_KRAFT_WHITE' $q$);
SELECT pg_temp.expect_fail('VT3 a cup template added to a variant put in a bag type (tg_customization_templates_print_shape)', $q$
    INSERT INTO product.customization_templates (id, variant_id, code, name, allowed_file_formats, max_file_size_mb,
        model_params_json)
    SELECT gen_random_uuid(), vt.variant_id, 'QA', 'QA ly', ARRAY['image/png'], 10,
           '{"kind": "parametric-cup", "topDiameterMm": 90, "bottomDiameterMm": 60, "heightMm": 110, "rimMm": 3, "bandTopOffsetMm": 6, "bandBottomOffsetMm": 8, "material": "paper-white"}'::jsonb
      FROM product.print_variant_types vt WHERE vt.id = md5('qa:print-variant-type:2')::uuid $q$);
SELECT pg_temp.expect_ok('VT3b a bag template is fine there', $q$
    INSERT INTO product.customization_templates (id, variant_id, code, name, allowed_file_formats, max_file_size_mb,
        model_params_json)
    SELECT gen_random_uuid(), vt.variant_id, 'QA', 'QA túi', ARRAY['image/png'], 10,
           '{"kind": "parametric-bag", "widthMm": 250, "gussetMm": 100, "heightMm": 300, "topFoldMm": 40, "bottomMarginMm": 0, "material": "kraft-white"}'::jsonb
      FROM product.print_variant_types vt WHERE vt.id = md5('qa:print-variant-type:2')::uuid $q$);
SELECT pg_temp.expect_fail('VT3c that template''s model turned into a cup (tg_customization_templates_print_shape)', $q$
    UPDATE product.customization_templates
       SET model_params_json = jsonb_set(model_params_json, '{kind}', '"parametric-cup"')
     WHERE variant_id = (SELECT variant_id FROM product.print_variant_types WHERE id = md5('qa:print-variant-type:2')::uuid)
       AND code = 'QA' $q$);
SELECT pg_temp.expect_fail('VT4 a type removed while a variant is put in it (fk_print_variant_types_type)', $q$
    DELETE FROM product.print_product_types WHERE code = 'BAG_KRAFT_WHITE' $q$);
SELECT pg_temp.expect_true('VT5 print_shape_of maps the three kinds and nothing else',
    product.print_shape_of('parametric-cup') = 'CUP' AND product.print_shape_of('parametric-bag') = 'BAG'
    AND product.print_shape_of('parametric-box') = 'BOX' AND product.print_shape_of('gltf') IS NULL
    AND product.print_shape_of(NULL) IS NULL);

\echo '--- print_rule_changes'
CREATE FUNCTION pg_temp.change_insert(tier TEXT, action TEXT, method_id UUID, type_id UUID, variant UUID, layout TEXT,
                                      before_row JSONB, after_row JSONB)
    RETURNS TEXT LANGUAGE sql AS $$
SELECT format('INSERT INTO product.print_rule_changes (id, change_set_id, tier, action, print_method_id,
    print_product_type_id, variant_id, print_layout, before, after, changed_by, changed_at)
    SELECT gen_random_uuid(), md5(''qa:print-change-set'')::uuid, %L, %L, %L::uuid, %L::uuid, %L::uuid, %L, %L::jsonb,
           %L::jsonb, (SELECT id FROM identity.app_user ORDER BY id LIMIT 1), now()',
    tier, action, method_id, type_id, variant, layout, before_row, after_row)
$$;

SELECT pg_temp.expect_ok('RC0 a method created',
    pg_temp.change_insert('METHOD', 'CREATE', md5('print-method:SCREEN')::uuid, NULL, NULL, NULL, NULL,
                          '{"code": "SCREEN"}'));
SELECT pg_temp.expect_fail('RC1a a history row changed (tg_print_rule_changes_append_only)', $q$
    UPDATE product.print_rule_changes SET reason = 'QA' WHERE change_set_id = md5('qa:print-change-set')::uuid $q$);
SELECT pg_temp.expect_fail('RC1b a history row deleted (tg_print_rule_changes_append_only)', $q$
    DELETE FROM product.print_rule_changes WHERE change_set_id = md5('qa:print-change-set')::uuid $q$);
SELECT pg_temp.expect_fail('RC2 a matrix cell with no layout (ck_print_rule_changes_subject)',
    pg_temp.change_insert('MATRIX_CELL', 'CREATE', md5('print-method:SCREEN')::uuid,
                          md5('print-product-type:CUP_PET')::uuid, NULL, NULL, NULL, '{"frameWidthMm": 60}'));
SELECT pg_temp.expect_fail('RC3 an update that changes nothing (ck_print_rule_changes_shape)',
    pg_temp.change_insert('METHOD', 'UPDATE', md5('print-method:SCREEN')::uuid, NULL, NULL, NULL,
                          '{"maxColours": 3}', '{"maxColours": 3}'));
SELECT pg_temp.expect_fail('RC4 a create that has a row before (ck_print_rule_changes_shape)',
    pg_temp.change_insert('METHOD', 'CREATE', md5('print-method:SCREEN')::uuid, NULL, NULL, NULL,
                          '{"maxColours": 3}', '{"maxColours": 4}'));
SELECT pg_temp.expect_fail('RC5 a row that is a JSON array (ck_print_rule_changes_json)',
    pg_temp.change_insert('METHOD', 'CREATE', md5('print-method:SCREEN')::uuid, NULL, NULL, NULL, NULL, '[1]'));
SELECT pg_temp.expect_fail('RC6 a variant type change that names a method (ck_print_rule_changes_subject)',
    pg_temp.change_insert('VARIANT_TYPE', 'DELETE', md5('print-method:SCREEN')::uuid, NULL,
                          md5('demo:wf02:variant:LY-GIAY-DEMO-12OZ')::uuid, NULL, '{"x": 1}', NULL));
SELECT pg_temp.expect_fail('RC7 a matrix cell change in layout THREE_SIDES (ck_print_rule_changes_layout)',
    pg_temp.change_insert('MATRIX_CELL', 'CREATE', md5('print-method:SCREEN')::uuid,
                          md5('print-product-type:CUP_PET')::uuid, NULL, 'THREE_SIDES', NULL, '{"frameWidthMm": 60}'));
SELECT pg_temp.expect_ok('RC7b ... and in layout ONE_SIDE',
    pg_temp.change_insert('MATRIX_CELL', 'CREATE', md5('print-method:SCREEN')::uuid,
                          md5('print-product-type:CUP_PET')::uuid, NULL, 'ONE_SIDE', NULL, '{"frameWidthMm": 60}'));
SELECT pg_temp.expect_fail('RC8 a reason of spaces only (ck_print_rule_changes_reason)',
    replace(pg_temp.change_insert('METHOD', 'CREATE', md5('print-method:SCREEN')::uuid, NULL, NULL, NULL, NULL,
                                  '{"code": "SCREEN"}'), 'changed_by, changed_at)', 'changed_by, changed_at, reason)')
    || ', ''   ''');
SELECT pg_temp.expect_ok('RC8b a reason with text',
    replace(pg_temp.change_insert('METHOD', 'CREATE', md5('print-method:SCREEN')::uuid, NULL, NULL, NULL, NULL,
                                  '{"code": "SCREEN"}'), 'changed_by, changed_at)', 'changed_by, changed_at, reason)')
    || ', ''QA lý do''');
SELECT pg_temp.expect_fail('RC9b an update of 60 to 60.00 (jsonb compares numbers by value: ck_print_rule_changes_shape)',
    pg_temp.change_insert('METHOD', 'UPDATE', md5('print-method:SCREEN')::uuid, NULL, NULL, NULL,
                          '{"minLineMm": 60}', '{"minLineMm": 60.00}'));

\echo '--- the effective rule and an exception (S1)'
-- SCREEN all round on PET cups is a GAP seam of 10 mm. A PET cup template on a variant of its own: an exception
-- overriding the width alone to 0 mm keeps the GAP mode and is impossible - Java drops it (Problem.VALUES), and so does
-- the SQL twin.
CREATE TEMP TABLE qa_pet ON COMMIT DROP AS
SELECT md5('qa:pet-template')::uuid AS template_id, v.id AS variant_id FROM product.variants v
 WHERE NOT EXISTS (SELECT 1 FROM product.customization_templates ct WHERE ct.variant_id = v.id)
   AND NOT EXISTS (SELECT 1 FROM product.print_variant_types vt WHERE vt.variant_id = v.id)
 ORDER BY v.sku LIMIT 1;
INSERT INTO product.customization_templates (id, variant_id, code, name, allowed_file_formats, max_file_size_mb,
                                             model_params_json)
SELECT template_id, variant_id, 'QA_PET', 'QA ly PET', ARRAY['image/png'], 10,
       '{"kind": "parametric-cup", "topDiameterMm": 90, "bottomDiameterMm": 60, "heightMm": 110, "rimMm": 3, "bandTopOffsetMm": 6, "bandBottomOffsetMm": 8, "material": "pet-clear"}'::jsonb
  FROM qa_pet;
SELECT pg_temp.expect_true('ER0 a PET cup template offers SCREEN all round, a GAP seam',
    (SELECT product.effective_print_rule(template_id, 'SCREEN', 'FULL_WRAP') ->> 'seamMode' = 'GAP' FROM qa_pet));
INSERT INTO product.print_variant_rules (id, variant_id, print_method_id, print_layout, allowed, seam_gap_mm, reason)
SELECT gen_random_uuid(), q.variant_id, m.id, 'FULL_WRAP', TRUE, 0, 'QA mép 0'
  FROM qa_pet q, product.print_methods m WHERE m.code = 'SCREEN';
SELECT pg_temp.expect_true('ER1 a GAP seam inherited with a 0 mm width is not offered',
    (SELECT product.effective_print_rule(template_id, 'SCREEN', 'FULL_WRAP') IS NULL FROM qa_pet));
UPDATE product.print_variant_rules SET seam_gap_mm = 4, reason = 'QA mép 4'
 WHERE variant_id IN (SELECT variant_id FROM qa_pet) AND print_layout = 'FULL_WRAP';
SELECT pg_temp.expect_true('ER2 ... a 4 mm width is, with the exception as its source and the Java sources shape',
    (SELECT COALESCE(r -> 'sources' @> '{"allowed": "EXCEPTION", "seamGapMm": "EXCEPTION", "seamMode": "MATRIX", "inkMode": "METHOD", "whiteCounts": "METHOD"}'
                     AND NOT (r -> 'sources' ? 'frameWidthMm') AND (r ->> 'seamGapMm')::numeric = 4, FALSE)
       FROM (SELECT product.effective_print_rule(template_id, 'SCREEN', 'FULL_WRAP') AS r FROM qa_pet) e));

\echo '--- permissions'
CREATE FUNCTION pg_temp.holds(role_code TEXT, permission_code TEXT) RETURNS BOOLEAN LANGUAGE sql AS $$
SELECT EXISTS (SELECT 1 FROM identity.role_permission rp
                 JOIN identity.app_role r ON r.id = rp.role_id
                 JOIN identity.permission p ON p.id = rp.permission_id
                WHERE r.code = role_code AND p.code = permission_code)
$$;
SELECT pg_temp.expect_true('PE1 the Sales Manager, the coordinator (V20270416000100) and the System Admin hold all four',
    pg_temp.holds('SALES_MANAGER', 'product-print-methods:UPDATE')
    AND pg_temp.holds('SALES_MANAGER', 'product-print-methods:CREATE')
    AND pg_temp.holds('SALES_MANAGER', 'product-print-methods:READ')
    AND pg_temp.holds('SALES_MANAGER', 'product-print-methods:VIEW_PAGE')
    AND pg_temp.holds('PRODUCTION_COORDINATOR', 'product-print-methods:UPDATE')
    AND pg_temp.holds('PRODUCTION_COORDINATOR', 'product-print-methods:CREATE')
    AND pg_temp.holds('PRODUCTION_COORDINATOR', 'product-print-methods:READ')
    AND pg_temp.holds('PRODUCTION_COORDINATOR', 'product-print-methods:VIEW_PAGE')
    AND pg_temp.holds('SYSTEM_ADMIN', 'product-print-methods:UPDATE')
    AND pg_temp.holds('SYSTEM_ADMIN', 'product-print-methods:CREATE'));
SELECT pg_temp.expect_true('PE2 Sales Staff only read and open the page',
    pg_temp.holds('SALES_STAFF', 'product-print-methods:READ')
    AND pg_temp.holds('SALES_STAFF', 'product-print-methods:VIEW_PAGE')
    AND NOT pg_temp.holds('SALES_STAFF', 'product-print-methods:CREATE')
    AND NOT pg_temp.holds('SALES_STAFF', 'product-print-methods:UPDATE'));
SELECT pg_temp.expect_true('PE2b no other role holds any of them',
    NOT EXISTS (SELECT 1 FROM identity.role_permission rp
                  JOIN identity.app_role r ON r.id = rp.role_id
                  JOIN identity.permission p ON p.id = rp.permission_id
                 WHERE p.resource = 'product-print-methods'
                   AND r.code NOT IN ('SALES_MANAGER', 'SYSTEM_ADMIN', 'PRODUCTION_COORDINATOR', 'SALES_STAFF')));
SELECT pg_temp.expect_true('PE3 every role granted one advanced its version with the grant (ADR-0008)',
    NOT EXISTS (SELECT 1 FROM identity.role_permission rp
                  JOIN identity.app_role r ON r.id = rp.role_id
                  JOIN identity.permission p ON p.id = rp.permission_id
                 WHERE p.resource = 'product-print-methods'
                   AND (r.version < 1 OR r.last_modified_at IS NULL OR r.last_modified_at < rp.created_at)));

\echo '--- starting rows'
SELECT pg_temp.expect_true('SD0 4 methods, 7 types with one material each, 37 cells (the box: V20270426000100)',
    (SELECT count(*) FROM product.print_methods WHERE created_by = 'flyway') = 4
    AND (SELECT count(*) FROM product.print_product_types WHERE created_by = 'flyway') = 7
    AND (SELECT count(*) FROM product.print_product_type_materials m
           JOIN product.print_product_types t ON t.id = m.print_product_type_id
          WHERE t.created_by = 'flyway') = 7
    AND (SELECT count(*) FROM product.print_method_rules WHERE created_by = 'flyway') = 37);
ROLLBACK;

-- The seed checks run on the database as migrated, without the cases above.
BEGIN;
CREATE FUNCTION pg_temp.expect_true(label TEXT, condition BOOLEAN) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF condition IS NOT TRUE THEN
        RAISE EXCEPTION 'FAIL  %', label;
    END IF;
    RAISE NOTICE 'ok    %', label;
END $$;

-- SD1 (plan §10 V13, V14): a template with a model that matches no type, or two, gives the customer no print option.
SELECT pg_temp.expect_true('SD1 every template with a model matches exactly one print product type',
    NOT EXISTS (
        SELECT 1 FROM product.customization_templates ct
         WHERE ct.model_params_json IS NOT NULL
           AND (SELECT count(*) FROM (
                    SELECT pt.id FROM product.print_variant_types vt
                      JOIN product.print_product_types pt ON pt.id = vt.print_product_type_id
                     WHERE vt.variant_id = ct.variant_id AND pt.status = 'ACTIVE'
                       AND pt.shape = product.print_shape_of(ct.model_params_json ->> 'kind')
                    UNION ALL
                    SELECT m.print_product_type_id FROM product.print_product_type_materials m
                     WHERE m.shape = product.print_shape_of(ct.model_params_json ->> 'kind')
                       AND m.material = ct.model_params_json ->> 'material' AND m.type_status = 'ACTIVE'
                       AND NOT EXISTS (SELECT 1 FROM product.print_variant_types vt
                                        WHERE vt.variant_id = ct.variant_id)) matched) <> 1));
-- SD2: a cell or a switched-on exception without the geometry of its shape would be dropped as INCOMPLETE.
SELECT pg_temp.expect_true('SD2 every cell has the geometry of its shape (0 INCOMPLETE)',
    NOT EXISTS (SELECT 1 FROM product.print_method_rules r
                 WHERE (r.shape = 'CUP' AND r.print_layout IN ('ONE_SIDE', 'TWO_SIDES') AND r.frame_width_mm IS NULL)
                    OR (r.shape = 'CUP' AND r.print_layout = 'FULL_WRAP' AND r.seam_mode IS NULL)
                    OR (r.shape <> 'CUP' AND (r.frame_width_mm IS NOT NULL OR r.frame_height_mm IS NOT NULL
                                              OR r.seam_mode IS NOT NULL))));
SELECT pg_temp.expect_true('SD2b every switched-on exception, with its cell, has the geometry of its type''s shape',
    NOT EXISTS (
        SELECT 1 FROM product.print_variant_rules x
          JOIN product.customization_templates ct ON ct.variant_id = x.variant_id AND ct.model_params_json IS NOT NULL
          LEFT JOIN product.print_method_rules r
                 ON r.print_method_id = x.print_method_id AND r.print_layout = x.print_layout
                AND r.print_product_type_id = (
                    SELECT coalesce(
                        (SELECT vt.print_product_type_id FROM product.print_variant_types vt
                          WHERE vt.variant_id = x.variant_id),
                        (SELECT m.print_product_type_id FROM product.print_product_type_materials m
                          WHERE m.shape = product.print_shape_of(ct.model_params_json ->> 'kind')
                            AND m.material = ct.model_params_json ->> 'material' AND m.type_status = 'ACTIVE')))
         WHERE x.allowed
           AND ((product.print_shape_of(ct.model_params_json ->> 'kind') = 'CUP'
                 AND x.print_layout IN ('ONE_SIDE', 'TWO_SIDES')
                 AND coalesce(x.frame_width_mm, r.frame_width_mm) IS NULL)
             OR (product.print_shape_of(ct.model_params_json ->> 'kind') = 'CUP' AND x.print_layout = 'FULL_WRAP'
                 AND coalesce(x.seam_mode, r.seam_mode) IS NULL)
             OR (product.print_shape_of(ct.model_params_json ->> 'kind') <> 'CUP'
                 AND (x.frame_width_mm IS NOT NULL OR x.frame_height_mm IS NOT NULL OR x.seam_mode IS NOT NULL)))));
SELECT pg_temp.expect_true('SD3 the bleed defaults: plastic cups 0, paper cups, bags, boxes 3 mm, screen 0 (V20270421000200)',
    NOT EXISTS (SELECT 1 FROM product.print_method_rules r
                  JOIN product.print_product_types t ON t.id = r.print_product_type_id
                  JOIN product.print_methods m ON m.id = r.print_method_id
                 WHERE r.created_by = 'flyway'
                   AND r.bleed_mm <> CASE WHEN t.code IN ('CUP_PET', 'CUP_PP') OR m.code = 'SCREEN' THEN 0 ELSE 3 END));
ROLLBACK;
