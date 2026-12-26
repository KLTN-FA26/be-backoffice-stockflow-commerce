-- =============================================================================
-- product: a paper box printed on all six faces, lid and base included (owner decision 2026-12-26). Module: product.
--
-- A box had to be entered as a bag with no fold, whose four sides are all it can print. A third kind of model,
-- parametric-box, brings the print shape BOX, two print areas more (TOP, the lid; BOTTOM, the base) and a print
-- product type of its own. Everything is added: no template, type, material, cell or design that exists changes.
--
-- 1. The kinds, areas and shapes the checks allow, and product.print_shape_of. product.effective_print_rule and the
--    geometry checks of print_method_rules ask only whether a shape is CUP, so a box is what a bag is to them - no
--    frame, no seam - and they stay as they are.
-- 2. A print material's code is unique per shape, not overall. A 3D file names the paper (stock:kraft-white) and never
--    the shape, which the template's model gives; the board of a white box and the paper of a white bag are one thing
--    in the file and two rows here, each with its own name, base and note. uk_print_materials_code_shape already
--    states the pair and is the target of fk_print_product_type_materials_material.
-- 3. The material and the type BOX_KRAFT_WHITE. Its cells are copied from the white kraft bag's as they stand now -
--    what the print-method admin changed there is kept - for one side (the lid) and all round (the six faces), in
--    every method that prints the bag so. Two sides (lid and front) is left for the admin to offer.
--
-- No print_rule_changes row, for the reason V20270410000200 gives: changed_by names an identity.app_user.
-- =============================================================================

-- 1. Kinds, areas, shapes ---------------------------------------------------------------------------------------

CREATE OR REPLACE FUNCTION product.print_shape_of(kind text) RETURNS character varying
    LANGUAGE sql IMMUTABLE PARALLEL SAFE
    AS $$
SELECT CASE kind WHEN 'parametric-cup' THEN 'CUP' WHEN 'parametric-bag' THEN 'BAG'
                 WHEN 'parametric-box' THEN 'BOX' END::character varying
$$;

COMMENT ON FUNCTION product.print_shape_of(text) IS 'The print shape (CUP, BAG, BOX) of a template model''s kind (model_params_json->>''kind''); NULL for any other. The only mapping from kind to shape.';

ALTER TABLE product.customization_templates DROP CONSTRAINT ck_customization_templates_model;
ALTER TABLE product.customization_templates ADD CONSTRAINT ck_customization_templates_model CHECK (
    model_params_json IS NULL
    OR (jsonb_typeof(model_params_json) = 'object'
        AND model_params_json ->> 'kind' IN ('parametric-cup', 'parametric-bag', 'parametric-box')));

ALTER TABLE product.print_areas DROP CONSTRAINT ck_print_areas_code;
ALTER TABLE product.print_areas ADD CONSTRAINT ck_print_areas_code
    CHECK (code IN ('BODY', 'FRONT', 'BACK', 'LEFT', 'RIGHT', 'TOP', 'BOTTOM'));
COMMENT ON COLUMN product.print_areas.code IS 'BODY: a cup''s wall. FRONT, BACK, LEFT, RIGHT: a bag''s sides. Those four with TOP (the lid) and BOTTOM (the base): a box''s faces.';

ALTER TABLE product.print_product_types DROP CONSTRAINT ck_print_product_types_shape;
ALTER TABLE product.print_product_types ADD CONSTRAINT ck_print_product_types_shape
    CHECK (shape IN ('CUP', 'BAG', 'BOX'));
COMMENT ON COLUMN product.print_product_types.shape IS 'CUP, BAG or BOX: product.print_shape_of(model_params_json->>''kind'').';

ALTER TABLE product.print_materials DROP CONSTRAINT ck_print_materials_shape;
ALTER TABLE product.print_materials ADD CONSTRAINT ck_print_materials_shape
    CHECK (shape IN ('CUP', 'BAG', 'BOX'));

-- 2. A material code per shape ----------------------------------------------------------------------------------

ALTER TABLE product.print_materials DROP CONSTRAINT uk_print_materials_code;
COMMENT ON COLUMN product.print_materials.code IS 'What a 3D model''s print meshes name (stock:<code>); unique per shape (uk_print_materials_code_shape): the template''s model says which shape''s material it is.';

-- 3. The white box ----------------------------------------------------------------------------------------------

INSERT INTO product.print_materials (id, code, name, shape, tone, sort_order, created_by)
VALUES ('01a29500-0000-7000-8000-000000000007', 'kraft-white', 'Bìa kraft trắng', 'BOX', 'WHITE', 70, 'flyway');

INSERT INTO product.print_product_types (id, code, name, shape, sort_order, created_by)
VALUES (md5('print-product-type:BOX_KRAFT_WHITE')::uuid, 'BOX_KRAFT_WHITE', 'Hộp giấy trắng', 'BOX', 70, 'flyway');

INSERT INTO product.print_product_type_materials (print_product_type_id, shape, type_status, material)
SELECT id, shape, status, 'kraft-white' FROM product.print_product_types WHERE code = 'BOX_KRAFT_WHITE';

INSERT INTO product.print_method_rules (id, print_method_id, print_product_type_id, shape, print_layout, max_colours,
                                        safe_top_mm, safe_bottom_mm, safe_side_mm, bleed_mm, created_by)
SELECT md5('print-method-rule:' || pm.code || ':' || box.code || ':' || bag.print_layout)::uuid, pm.id, box.id,
       box.shape, bag.print_layout, bag.max_colours, bag.safe_top_mm, bag.safe_bottom_mm, bag.safe_side_mm,
       bag.bleed_mm, 'flyway'
  FROM product.print_method_rules bag
  JOIN product.print_product_types bag_type ON bag_type.id = bag.print_product_type_id
                                           AND bag_type.code = 'BAG_KRAFT_WHITE'
  JOIN product.print_methods pm ON pm.id = bag.print_method_id
  JOIN product.print_product_types box ON box.code = 'BOX_KRAFT_WHITE'
 WHERE bag.print_layout IN ('ONE_SIDE', 'FULL_WRAP');

-- A method is saved whole, its cells with it: a method page opened before this must not save the new cells away.
UPDATE product.print_methods pm
   SET version          = pm.version + 1,
       last_modified_at = now(),
       last_modified_by = 'flyway'
 WHERE EXISTS (SELECT 1 FROM product.print_method_rules r
                JOIN product.print_product_types t ON t.id = r.print_product_type_id
               WHERE r.print_method_id = pm.id AND t.code = 'BOX_KRAFT_WHITE');
