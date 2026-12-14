-- =============================================================================
-- product: a template no longer says "full colour / black only" (owner decision 2026-12-14, design-3d-print task
-- 5.1). How many colours a design may use is its print rule's: the method, the matrix cell, and a variant's exception.
-- A template that printed black only becomes a variant exception "at most 1 colour" - one colour of any hue: the ink
-- is no longer forced to be black. Module: product.
--
-- 1. Every variant that printed black only gets, for every method and layout its template can use, an exception
--    allowed = true, max_colours = 1 (an exception it already had keeps its values and gets max_colours = 1; one that
--    switches a cell off stays off). Which variants: those whose ACTIVE template was BLACK_ONLY, and those with no
--    active template whose templates were all BLACK_ONLY. A variant with a FULL_COLOR active template keeps no limit,
--    as its customers' new designs had none: the exception is per variant, print_color was per template.
--    "Can use" is the matrix of the template's print product type, every method whatever its status (an INACTIVE
--    method made ACTIVE again must not print in full colour on it), plus the variant's own allowed exceptions. A
--    variant with no type and no exception offered nothing and gets nothing. No print_rule_changes row: changed_by
--    names an app_user and a database migrated without the demo seed has none (as V20270410000200).
-- 2. product.effective_print_rule loses its BLACK_ONLY step (6): white ink, white counting and the underbase are the
--    method's again, and maxColours / whiteInk / whiteCounts / whiteUnderbase are never sourced TEMPLATE. Java's
--    PrintRuleResolver changes with it (PrintRuleSqlParityIntegrationTest).
-- 3. print_color goes with its check. No archive (owner decision QD-1).
--
-- Fingerprints (print-rule/1): a FULL_COLOR template's rules are unchanged, value for value. A BLACK_ONLY template's
-- keep maxColours = 1; its white values become the method's, so its fingerprint changes exactly when the method has
-- white ink (SCREEN, DRY_OFFSET, FLEXO) and stays when it has none (OFFSET). The demo has no BLACK_ONLY template.
-- =============================================================================

WITH black_variant AS (
    SELECT ct.variant_id
      FROM product.customization_templates ct
     GROUP BY ct.variant_id
    HAVING bool_or(ct.is_active AND ct.print_color = 'BLACK_ONLY')
        OR (NOT bool_or(ct.is_active) AND bool_and(ct.print_color = 'BLACK_ONLY'))
),
black_template AS (
    SELECT ct.variant_id, product.print_shape_of(ct.model_params_json ->> 'kind') AS shape,
           ct.model_params_json ->> 'material' AS material
      FROM product.customization_templates ct
      JOIN black_variant b ON b.variant_id = ct.variant_id
     WHERE ct.print_color = 'BLACK_ONLY'
),
type_of AS (
    SELECT bt.variant_id, pt.id AS type_id
      FROM black_template bt
      JOIN product.print_variant_types vt ON vt.variant_id = bt.variant_id
      JOIN product.print_product_types pt ON pt.id = vt.print_product_type_id AND pt.shape = bt.shape
    UNION
    SELECT bt.variant_id, m.print_product_type_id
      FROM black_template bt
      JOIN product.print_product_type_materials m
        ON m.shape = bt.shape AND m.material = bt.material AND m.type_status = 'ACTIVE'
     WHERE NOT EXISTS (SELECT 1 FROM product.print_variant_types vt WHERE vt.variant_id = bt.variant_id)
),
usable AS (
    SELECT t.variant_id, r.print_method_id, r.print_layout
      FROM type_of t
      JOIN product.print_method_rules r ON r.print_product_type_id = t.type_id
    UNION
    SELECT x.variant_id, x.print_method_id, x.print_layout
      FROM product.print_variant_rules x
      JOIN black_variant b ON b.variant_id = x.variant_id
     WHERE x.allowed
)
INSERT INTO product.print_variant_rules (id, variant_id, print_method_id, print_layout, allowed, max_colours, reason,
                                         created_by)
SELECT md5('print-variant-rule:one-colour:' || u.variant_id || ':' || u.print_method_id || ':' || u.print_layout)::uuid,
       u.variant_id, u.print_method_id, u.print_layout, TRUE, 1,
       'Mẫu in trước đây chỉ in đen: tối đa 1 màu', 'flyway'
  FROM usable u
ON CONFLICT (variant_id, print_method_id, print_layout) DO UPDATE
   SET max_colours = 1, version = product.print_variant_rules.version + 1, last_modified_at = now(),
       last_modified_by = 'flyway'
 WHERE product.print_variant_rules.allowed;

CREATE OR REPLACE FUNCTION product.effective_print_rule(p_template_id uuid, p_method_code character varying,
                                                        p_print_layout character varying) RETURNS jsonb
    LANGUAGE sql STABLE
    AS $$
WITH t AS (
    SELECT ct.variant_id,
           product.print_shape_of(ct.model_params_json ->> 'kind') AS shape,
           ct.model_params_json ->> 'material'                     AS material
      FROM product.customization_templates ct
     WHERE ct.id = p_template_id
),
typ AS (
    SELECT pt.id, pt.code, pt.name
      FROM t
      JOIN product.print_variant_types vt ON vt.variant_id = t.variant_id
      JOIN product.print_product_types pt ON pt.id = vt.print_product_type_id
     WHERE pt.status = 'ACTIVE' AND pt.shape = t.shape
    UNION ALL
    SELECT pt.id, pt.code, pt.name
      FROM t
      JOIN product.print_product_type_materials m
        ON m.shape = t.shape AND m.material = t.material AND m.type_status = 'ACTIVE'
      JOIN product.print_product_types pt ON pt.id = m.print_product_type_id
     WHERE NOT EXISTS (SELECT 1 FROM product.print_variant_types vt WHERE vt.variant_id = t.variant_id)
),
cell AS (
    SELECT t.shape, pm.code, pm.name, pm.customer_note, pm.ink_mode,
           pm.max_colours AS m_max, pm.white_ink, pm.white_counts, pm.white_underbase, pm.tone_mode, pm.min_line_mm,
           pm.min_text_pt, pm.min_reverse_line_mm, pm.min_reverse_text_pt, pm.special_inks, pm.over_limit_policy,
           pm.tapered_cup_artwork, typ.code AS type_code, typ.name AS type_name,
           r.id AS r_id, x.id AS x_id,
           r.max_colours AS r_max, r.frame_width_mm AS r_fw, r.frame_height_mm AS r_fh, r.seam_mode AS r_sm,
           r.seam_gap_mm AS r_sg, r.safe_top_mm AS r_st, r.safe_bottom_mm AS r_sb, r.safe_side_mm AS r_ss,
           r.bleed_mm AS r_bl,
           x.max_colours AS x_max, x.frame_width_mm AS x_fw, x.frame_height_mm AS x_fh, x.seam_mode AS x_sm,
           x.seam_gap_mm AS x_sg, x.safe_top_mm AS x_st, x.safe_bottom_mm AS x_sb, x.safe_side_mm AS x_ss,
           x.bleed_mm AS x_bl
      FROM t
      JOIN product.print_methods pm ON pm.code = p_method_code AND pm.status = 'ACTIVE'
      LEFT JOIN typ ON TRUE
      LEFT JOIN product.print_method_rules r
             ON r.print_method_id = pm.id AND r.print_product_type_id = typ.id AND r.print_layout = p_print_layout
      LEFT JOIN product.print_variant_rules x
             ON x.variant_id = t.variant_id AND x.print_method_id = pm.id AND x.print_layout = p_print_layout
     WHERE p_print_layout IN ('ONE_SIDE', 'TWO_SIDES', 'FULL_WRAP')
       AND COALESCE(x.allowed, r.id IS NOT NULL)
),
val AS (
    SELECT c.*,
           COALESCE(c.x_max, c.r_max, c.m_max) AS max_colours,
           COALESCE(c.x_fw, c.r_fw)       AS frame_width_mm,
           COALESCE(c.x_fh, c.r_fh)       AS frame_height_mm,
           COALESCE(c.x_sm, c.r_sm)       AS seam_mode,
           COALESCE(c.x_sg, c.r_sg)       AS seam_gap_mm,
           COALESCE(c.x_st, c.r_st, 0)    AS safe_top_mm,
           COALESCE(c.x_sb, c.r_sb, 0)    AS safe_bottom_mm,
           COALESCE(c.x_ss, c.r_ss, 0)    AS safe_side_mm,
           COALESCE(c.x_bl, c.r_bl, 0)    AS bleed_mm
      FROM cell c
)
SELECT jsonb_build_object(
           'methodCode', v.code, 'printLayout', p_print_layout, 'inkMode', v.ink_mode,
           'maxColours', v.max_colours, 'whiteInk', v.white_ink, 'whiteCounts', v.white_counts,
           'whiteUnderbase', v.white_underbase, 'toneMode', v.tone_mode, 'minLineMm', v.min_line_mm,
           'minTextPt', v.min_text_pt, 'minReverseLineMm', v.min_reverse_line_mm,
           'minReverseTextPt', v.min_reverse_text_pt, 'specialInks', v.special_inks,
           'overLimitPolicy', v.over_limit_policy, 'taperedCupArtwork', v.tapered_cup_artwork,
           'frameWidthMm', v.frame_width_mm, 'frameHeightMm', v.frame_height_mm, 'seamMode', v.seam_mode,
           'seamGapMm', v.seam_gap_mm, 'safeTopMm', v.safe_top_mm, 'safeBottomMm', v.safe_bottom_mm,
           'safeSideMm', v.safe_side_mm, 'bleedMm', v.bleed_mm,
           'methodName', v.name, 'customerNote', v.customer_note, 'productTypeCode', v.type_code,
           'productTypeName', v.type_name,
           'sources', jsonb_build_object(
               'allowed', CASE WHEN v.x_id IS NOT NULL THEN 'EXCEPTION' ELSE 'MATRIX' END,
               'maxColours', CASE WHEN v.x_max IS NOT NULL THEN 'EXCEPTION'
                                  WHEN v.r_max IS NOT NULL THEN 'MATRIX' ELSE 'METHOD' END,
               'whiteInk', 'METHOD', 'whiteCounts', 'METHOD', 'whiteUnderbase', 'METHOD',
               'inkMode', 'METHOD', 'toneMode', 'METHOD', 'minLineMm', 'METHOD', 'minTextPt', 'METHOD',
               'minReverseLineMm', 'METHOD', 'minReverseTextPt', 'METHOD', 'specialInks', 'METHOD',
               'overLimitPolicy', 'METHOD', 'taperedCupArtwork', 'METHOD')
           || jsonb_strip_nulls(jsonb_build_object(
               'frameWidthMm', CASE WHEN v.x_fw IS NOT NULL THEN 'EXCEPTION' WHEN v.r_fw IS NOT NULL THEN 'MATRIX' END,
               'frameHeightMm', CASE WHEN v.x_fh IS NOT NULL THEN 'EXCEPTION' WHEN v.r_fh IS NOT NULL THEN 'MATRIX' END,
               'seamMode', CASE WHEN v.x_sm IS NOT NULL THEN 'EXCEPTION' WHEN v.r_sm IS NOT NULL THEN 'MATRIX' END,
               'seamGapMm', CASE WHEN v.x_sg IS NOT NULL THEN 'EXCEPTION' WHEN v.r_sg IS NOT NULL THEN 'MATRIX' END,
               'safeTopMm', CASE WHEN v.x_st IS NOT NULL THEN 'EXCEPTION' WHEN v.r_st IS NOT NULL THEN 'MATRIX' END,
               'safeBottomMm', CASE WHEN v.x_sb IS NOT NULL THEN 'EXCEPTION' WHEN v.r_sb IS NOT NULL THEN 'MATRIX' END,
               'safeSideMm', CASE WHEN v.x_ss IS NOT NULL THEN 'EXCEPTION' WHEN v.r_ss IS NOT NULL THEN 'MATRIX' END,
               'bleedMm', CASE WHEN v.x_bl IS NOT NULL THEN 'EXCEPTION' WHEN v.r_bl IS NOT NULL THEN 'MATRIX' END)))
  FROM val v
 WHERE ((v.shape = 'CUP' AND p_print_layout IN ('ONE_SIDE', 'TWO_SIDES')) = (v.frame_width_mm IS NOT NULL))
   AND ((v.shape = 'CUP' AND p_print_layout = 'FULL_WRAP') = (v.seam_mode IS NOT NULL))
   AND (v.frame_height_mm IS NULL OR v.shape = 'CUP')
   AND ((v.seam_mode IS NULL) = (v.seam_gap_mm IS NULL))
   AND (v.seam_mode IS DISTINCT FROM 'GAP' OR v.seam_gap_mm > 0)
$$;

COMMENT ON FUNCTION product.effective_print_rule(uuid, character varying, character varying) IS 'Data design d, steps 1-5 and 7: the effective print rule of a template for a method and layout, as a snapshot freezes it; NULL when not offered or INCOMPLETE. Since V20270414000100 the template itself limits nothing (no BLACK_ONLY step): a one-colour limit is a variant exception.';

ALTER TABLE product.customization_templates
    DROP CONSTRAINT ck_customization_templates_print_color,
    DROP COLUMN print_color;
