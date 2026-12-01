-- =============================================================================
-- Adversarial checks: warehouse map + product information management.
-- Needs the demo seed (local profile database). Everything runs in one transaction that is rolled
-- back at the end, so it leaves no data behind. Run: tools/db/qa/run.sh <database>
--
-- Each "expect_fail" is a hole a QA round found, or a rule a migration claims to enforce: if the
-- database accepts the statement, the rule is not there and the script stops with FAIL.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;

-- Every design is in a design project (kltn-docs 12 BR-23.1, V20270203000100): a design row below is written into
-- its customer's QA project, made here once per customer.
CREATE FUNCTION pg_temp.qa_design_project(p_customer UUID) RETURNS UUID LANGUAGE sql AS $f$
    INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, created_at)
    SELECT md5('qa:design-project:' || c.id)::uuid, c.id,
           COALESCE(c.user_id, (SELECT u.id FROM identity.app_user u ORDER BY u.id LIMIT 1)), 'QA project', 'ACTIVE',
           NOW()
      FROM customer.customer c WHERE c.id = p_customer
    ON CONFLICT (id) DO NOTHING;
    SELECT md5('qa:design-project:' || p_customer)::uuid;
$f$;

-- Inserts a warehouse whether or not the pre-C2 column "code" still exists (C2 drops it).
CREATE FUNCTION pg_temp.qa_warehouse(wid UUID, wprefix TEXT, wunit TEXT, w NUMERIC, h NUMERIC) RETURNS void
LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM information_schema.columns
                WHERE table_schema = 'warehouse' AND table_name = 'warehouse' AND column_name = 'code') THEN
        EXECUTE 'INSERT INTO warehouse.warehouse (id, code, name, status, prefix, address, map_unit, map_width, map_height, created_at)
                 VALUES ($1, $2, $2, ''ACTIVE'', $2, ''QA'', $3, $4, $5, NOW())' USING wid, wprefix, wunit, w, h;
    ELSE
        EXECUTE 'INSERT INTO warehouse.warehouse (id, name, status, prefix, address, map_unit, map_width, map_height, created_at)
                 VALUES ($1, $2, ''ACTIVE'', $2, ''QA'', $3, $4, $5, NOW())' USING wid, wprefix, wunit, w, h;
    END IF;
END $$;

CREATE FUNCTION pg_temp.expect_fail(label TEXT, stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    BEGIN
        EXECUTE stmt;
        -- Deferred constraints and constraint triggers fire here, still inside the sub-transaction.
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

-- A second warehouse, to try crossing warehouses.
SELECT pg_temp.qa_warehouse(md5('qa:wh:HN')::uuid, 'HN', 'M', 30, 20);
INSERT INTO warehouse.zone (id, warehouse_id, name) VALUES (md5('qa:zone:HN')::uuid, md5('qa:wh:HN')::uuid, 'Khu HN');

\echo '--- warehouse map'
SELECT pg_temp.expect_ok('W0 a correct new bin (location first, owned by commit)', $q$
    INSERT INTO warehouse.storage_location (id, warehouse_id, kind, location_code, is_pickable, is_putaway_target, status)
    VALUES (md5('qa:loc:C')::uuid, md5('demo:wh:HCM')::uuid, 'BIN', 'HCM-A01-1-C', TRUE, TRUE, 'ACTIVE');
    INSERT INTO warehouse.bin (id, level_id, location_id, code, x, y, width, length, rotation, type)
    VALUES (md5('qa:bin:C')::uuid, md5('demo:level:HCM-A01-1')::uuid, md5('qa:loc:C')::uuid, 'C', 0, 0, 1, 1, 0, 'STANDARD') $q$);
SELECT pg_temp.expect_fail('W1 bin location code in area format', $q$
    INSERT INTO warehouse.storage_location (id, warehouse_id, kind, location_code, is_pickable, is_putaway_target, status)
    VALUES (gen_random_uuid(), md5('demo:wh:HCM')::uuid, 'BIN', 'HCM-A01', TRUE, TRUE, 'ACTIVE') $q$);
SELECT pg_temp.expect_fail('W2 old-style code HCM-A-01-02-B', $q$
    INSERT INTO warehouse.storage_location (id, warehouse_id, kind, location_code, is_pickable, is_putaway_target, status)
    VALUES (gen_random_uuid(), md5('demo:wh:HCM')::uuid, 'BIN', 'HCM-A-01-02-B', TRUE, TRUE, 'ACTIVE') $q$);
SELECT pg_temp.expect_fail('W3 bin pointing at an AREA location', $q$
    INSERT INTO warehouse.bin (id, level_id, location_id, code, x, y, width, length, rotation, type)
    VALUES (gen_random_uuid(), md5('demo:level:HCM-A01-1')::uuid, md5('demo:loc:HCM-QC01')::uuid, 'Z', 0, 0, 1, 1, 0, 'STANDARD') $q$);
SELECT pg_temp.expect_fail('W4 bin whose location is in another warehouse', $q$
    INSERT INTO warehouse.storage_location (id, warehouse_id, kind, location_code, is_pickable, is_putaway_target, status)
    VALUES (md5('qa:loc:hn')::uuid, md5('qa:wh:HN')::uuid, 'BIN', 'HCM-A01-1-D', TRUE, TRUE, 'ACTIVE');
    INSERT INTO warehouse.bin (id, level_id, location_id, code, x, y, width, length, rotation, type)
    VALUES (gen_random_uuid(), md5('demo:level:HCM-A01-1')::uuid, md5('qa:loc:hn')::uuid, 'D', 0, 0, 1, 1, 0, 'STANDARD') $q$);
SELECT pg_temp.expect_fail('W5 bin code that does not assemble into its location code', $q$
    INSERT INTO warehouse.storage_location (id, warehouse_id, kind, location_code, is_pickable, is_putaway_target, status)
    VALUES (md5('qa:loc:e')::uuid, md5('demo:wh:HCM')::uuid, 'BIN', 'HCM-A01-1-E', TRUE, TRUE, 'ACTIVE');
    INSERT INTO warehouse.bin (id, level_id, location_id, code, x, y, width, length, rotation, type)
    VALUES (gen_random_uuid(), md5('demo:level:HCM-A01-1')::uuid, md5('qa:loc:e')::uuid, 'F', 0, 0, 1, 1, 0, 'STANDARD') $q$);
SELECT pg_temp.expect_fail('W6 storage location owned by nobody at commit', $q$
    INSERT INTO warehouse.storage_location (id, warehouse_id, kind, location_code, is_pickable, is_putaway_target, status)
    VALUES (gen_random_uuid(), md5('demo:wh:HCM')::uuid, 'AREA', 'HCM-LOST01', FALSE, FALSE, 'ACTIVE') $q$);
SELECT pg_temp.expect_fail('W7 warehouse prefix changed (BR-13)',
    $q$ UPDATE warehouse.warehouse SET prefix = 'SGN' WHERE id = md5('demo:wh:HCM')::uuid $q$);
SELECT pg_temp.expect_fail('W8 location code changed (BR-13)',
    $q$ UPDATE warehouse.storage_location SET location_code = 'HCM-A01-2-Z' WHERE location_code = 'HCM-A01-2-B' $q$);
SELECT pg_temp.expect_fail('W9 level index renumbered (BR-13)',
    $q$ UPDATE warehouse.shelf_level SET level_index = 3 WHERE id = md5('demo:level:HCM-A01-2')::uuid $q$);
SELECT pg_temp.expect_fail('W10 NON_STORAGE area with a location', $q$
    UPDATE warehouse.area SET location_id = md5('demo:loc:HCM-QC01')::uuid WHERE code = 'OFFICE' $q$);
SELECT pg_temp.expect_fail('W11 storage area without a location', $q$
    INSERT INTO warehouse.area (id, warehouse_id, code, type, name, x, y, width, length, rotation, is_obstacle, status)
    VALUES (gen_random_uuid(), md5('demo:wh:HCM')::uuid, 'OVF99', 'OVERFLOW', 'x', 1, 1, 1, 1, 0, FALSE, 'ACTIVE') $q$);
SELECT pg_temp.expect_fail('W12 shelf in a zone of another warehouse', $q$
    INSERT INTO warehouse.shelf (id, warehouse_id, zone_id, code, name, x, y, width, length, rotation, is_obstacle,
        pick_north, pick_east, pick_south, pick_west, status)
    VALUES (gen_random_uuid(), md5('demo:wh:HCM')::uuid, md5('qa:zone:HN')::uuid, 'Z99', 'x', 1, 1, 1, 1, 0, TRUE,
        TRUE, FALSE, FALSE, FALSE, 'ACTIVE') $q$);
SELECT pg_temp.expect_fail('W13 door without open/closed state', $q$
    INSERT INTO warehouse.boundary (id, warehouse_id, type, start_x, start_y, end_x, end_y, is_passable)
    VALUES (gen_random_uuid(), md5('demo:wh:HCM')::uuid, 'DOOR', 0, 0, 0, 5, TRUE) $q$);
SELECT pg_temp.expect_fail('W14 rotation of 45 degrees',
    $q$ UPDATE warehouse.shelf SET rotation = 45 WHERE code = 'A01' $q$);
SELECT pg_temp.expect_fail('W15 half-defined map frame', $q$
    SELECT pg_temp.qa_warehouse(gen_random_uuid(), 'DN', 'M', NULL, NULL) $q$);

SELECT pg_temp.expect_fail('W16 shelf in a warehouse that does not exist (D-W1)', $q$
    INSERT INTO warehouse.shelf (id, warehouse_id, code, name, x, y, width, length, rotation, is_obstacle,
        pick_north, pick_east, pick_south, pick_west, status)
    VALUES (gen_random_uuid(), gen_random_uuid(), 'Z98', 'x', 1, 1, 1, 1, 0, TRUE,
        TRUE, FALSE, FALSE, FALSE, 'ACTIVE') $q$);
SELECT pg_temp.expect_fail('W17 storage location in a warehouse that does not exist (D-W1)', $q$
    INSERT INTO warehouse.storage_location (id, warehouse_id, kind, location_code, is_pickable, is_putaway_target, status)
    VALUES (gen_random_uuid(), gen_random_uuid(), 'AREA', 'XX-GHOST01', FALSE, FALSE, 'ACTIVE') $q$);

\echo '--- product information management'
INSERT INTO product.attributes (id, code, name, data_type) VALUES (md5('qa:attr:NOTE')::uuid, 'NOTE', 'Ghi chú', 'TEXT');
INSERT INTO product.attribute_values (id, attribute_id, code, label, hex_color)
VALUES (md5('qa:val:BEIGE')::uuid, md5('demo:attr:COLOR')::uuid, 'BEIGE', 'Be', '#D8C8A8');
-- The demo box has its axes, COLOR and MATERIAL; no demo product has a DESCRIPTIVE attribute any more (the furniture's
-- MATERIAL was one), so the cup gets one here, with a value, to try the descriptive rules on: rolled back with the rest.
INSERT INTO product.attribute_values (id, attribute_id, code, label)
VALUES (md5('qa:val:KRAFT')::uuid, md5('demo:attr:MATERIAL')::uuid, 'KRAFT', 'Giấy kraft');
INSERT INTO product.product_attributes (id, product_id, attribute_id, role)
VALUES (md5('qa:pa:LY-GIAY-DEMO:MATERIAL')::uuid, md5('demo:wf02:product:LY-GIAY-DEMO')::uuid,
        md5('demo:attr:MATERIAL')::uuid, 'DESCRIPTIVE');
INSERT INTO product.product_descriptive_values (id, product_attribute_id, attribute_value_id)
VALUES (md5('qa:pd:LY-GIAY-DEMO:PAPER')::uuid, md5('qa:pa:LY-GIAY-DEMO:MATERIAL')::uuid,
        md5('demo:cups:attribute-value:MATERIAL:PAPER')::uuid);

SELECT pg_temp.expect_fail('P1 variant axis on a TEXT attribute', $q$
    INSERT INTO product.product_attributes (id, product_id, attribute_id, role)
    VALUES (gen_random_uuid(), md5('demo:cups:product:HOP-GIAY-DEMO')::uuid, md5('qa:attr:NOTE')::uuid, 'VARIANT_AXIS') $q$);
SELECT pg_temp.expect_fail('P2 a MATERIAL value offered on the COLOR axis', $q$
    INSERT INTO product.product_attribute_options (id, product_attribute_id, attribute_value_id)
    VALUES (gen_random_uuid(), md5('demo:cups:product-attribute:HOP-GIAY-DEMO:COLOR')::uuid, md5('qa:val:KRAFT')::uuid) $q$);
SELECT pg_temp.expect_fail('P3 option offered on a DESCRIPTIVE attribute', $q$
    INSERT INTO product.product_attribute_options (id, product_attribute_id, attribute_value_id)
    VALUES (gen_random_uuid(), md5('qa:pa:LY-GIAY-DEMO:MATERIAL')::uuid, md5('qa:val:KRAFT')::uuid) $q$);
SELECT pg_temp.expect_fail('P4 variant takes an option of another product (QA case A1)', $q$
    INSERT INTO product.variant_attribute_values (id, variant_id, product_attribute_option_id)
    VALUES (gen_random_uuid(), md5('demo:wf02:variant:LY-GIAY-DEMO-12OZ')::uuid,
            md5('demo:cups:option:HOP-GIAY-DEMO:COLOR:BLUE')::uuid) $q$);
SELECT pg_temp.expect_fail('P5 variant takes two options on one axis', $q$
    INSERT INTO product.product_attribute_options (id, product_attribute_id, attribute_value_id)
    VALUES (md5('qa:po:beige')::uuid, md5('demo:cups:product-attribute:HOP-GIAY-DEMO:COLOR')::uuid, md5('qa:val:BEIGE')::uuid);
    INSERT INTO product.variant_attribute_values (id, variant_id, product_attribute_option_id)
    VALUES (gen_random_uuid(), md5('demo:cups:variant:HOP-GIAY-DEMO-GREY-PAPER')::uuid, md5('qa:po:beige')::uuid) $q$);
SELECT pg_temp.expect_fail('P6 a second value for a single SELECT attribute', $q$
    INSERT INTO product.product_descriptive_values (id, product_attribute_id, attribute_value_id)
    VALUES (gen_random_uuid(), md5('qa:pa:LY-GIAY-DEMO:MATERIAL')::uuid, md5('qa:val:KRAFT')::uuid) $q$);
SELECT pg_temp.expect_fail('P7 free text on a SELECT attribute', $q$
    DELETE FROM product.product_descriptive_values WHERE id = md5('qa:pd:LY-GIAY-DEMO:PAPER')::uuid;
    INSERT INTO product.product_descriptive_values (id, product_attribute_id, value_text)
    VALUES (gen_random_uuid(), md5('qa:pa:LY-GIAY-DEMO:MATERIAL')::uuid, 'Giấy') $q$);
SELECT pg_temp.expect_fail('P8 descriptive value with two value columns', $q$
    INSERT INTO product.product_descriptive_values (id, product_attribute_id, value_text, value_number)
    VALUES (gen_random_uuid(), md5('qa:pa:LY-GIAY-DEMO:MATERIAL')::uuid, 'x', 1) $q$);
SELECT pg_temp.expect_fail('P9 approved by the submitter (BR-PRD-003)', $q$
    UPDATE product.products SET approved_by = submitted_by WHERE code = 'HOP-GIAY-DEMO' $q$);
SELECT pg_temp.expect_fail('P10 PUBLISHED without published_at', $q$
    UPDATE product.products SET published_at = NULL WHERE code = 'HOP-GIAY-DEMO' $q$);
SELECT pg_temp.expect_fail('P11 a second primary category', $q$
    INSERT INTO product.product_categories (id, product_id, category_id, is_primary)
    VALUES (gen_random_uuid(), md5('demo:cups:product:HOP-GIAY-DEMO')::uuid, md5('demo:wf02:category:LY_GIAY')::uuid,
            TRUE) $q$);
SELECT pg_temp.expect_fail('P12 a second default variant', $q$
    INSERT INTO product.variants (id, product_id, sku, name, is_default, attribute_signature)
    VALUES (gen_random_uuid(), md5('demo:cups:product:HOP-GIAY-DEMO')::uuid, 'HOP-GIAY-DEMO-BEIGE-PAPER', 'x', TRUE,
            'COLOR=BEIGE;MATERIAL=PAPER') $q$);
SELECT pg_temp.expect_fail('P13 two variants with the same combination', $q$
    INSERT INTO product.variants (id, product_id, sku, name, attribute_signature)
    VALUES (gen_random_uuid(), md5('demo:cups:product:HOP-GIAY-DEMO')::uuid, 'HOP-GIAY-DEMO-GREY-PAPER2', 'x',
            'COLOR=GREY;MATERIAL=PAPER') $q$);
SELECT pg_temp.expect_fail('P14 sku renamed on an ACTIVE variant (docs 01 BR-01)', $q$
    UPDATE product.variants SET sku = 'HOP-GIAY-DEMO-GRAY-PAPER' WHERE sku = 'HOP-GIAY-DEMO-GREY-PAPER' $q$);
SELECT pg_temp.expect_ok('P15 sku renamed while still DRAFT', $q$
    INSERT INTO product.variants (id, product_id, sku, name, attribute_signature)
    VALUES (md5('qa:variant:draft')::uuid, md5('demo:cups:product:HOP-GIAY-DEMO')::uuid, 'HOP-GIAY-DEMO-BEIGE-PAPER', 'x',
            'COLOR=BEIGE;MATERIAL=PAPER');
    UPDATE product.variants SET sku = 'HOP-GIAY-DEMO-BE-PAPER' WHERE id = md5('qa:variant:draft')::uuid $q$);
-- 5-9: every product is CUSTOMIZABLE, so there is no STANDARD product to refuse a template on: the kind itself is refused.
SELECT pg_temp.expect_fail('P16 a product cannot be STANDARD', $q$
    UPDATE product.products SET kind = 'STANDARD' WHERE id = md5('demo:cups:product:HOP-GIAY-DEMO')::uuid $q$);
SELECT pg_temp.expect_fail('P16b a product inserted as STANDARD', $q$
    INSERT INTO product.products (id, code, name, slug, status, kind, version, created_at)
    VALUES (gen_random_uuid(), 'QASTD', 'QA standard', 'qa-std', 'DRAFT', 'STANDARD', 0, NOW()) $q$);
SELECT pg_temp.expect_ok('P16c a product inserted without a kind is CUSTOMIZABLE', $q$
    INSERT INTO product.products (id, code, name, slug, status, version, created_at)
    VALUES (md5('qa:product:DEF')::uuid, 'QADEF', 'QA default', 'qa-def', 'DRAFT', 0, NOW()) $q$);
-- A CUSTOMIZABLE cup to hang templates on (V20261108000600): rolled back with the rest.
INSERT INTO product.products (id, code, name, slug, status, kind, version, created_at)
VALUES (md5('qa:product:CUP')::uuid, 'QACUP', 'QA cup', 'qa-cup', 'DRAFT', 'CUSTOMIZABLE', 0, NOW());
INSERT INTO product.variants (id, product_id, sku, name, status, is_default, attribute_signature, position, version,
                              created_at)
VALUES (md5('qa:variant:CUP')::uuid, md5('qa:product:CUP')::uuid, 'QACUP-8OZ', 'QA cup 8oz', 'ACTIVE', TRUE,
        'DEFAULT', 0, 0, NOW());
SELECT pg_temp.expect_ok('P16a an active template with a model on a CUSTOMIZABLE variant', $q$
    INSERT INTO product.customization_templates (id, variant_id, code, name, allowed_file_formats, max_file_size_mb,
                                                 model_params_json, is_active)
    VALUES (md5('qa:template:CUP')::uuid, md5('qa:variant:CUP')::uuid, 'CUP-BODY', 'x', ARRAY['image/png'], 20,
            '{"kind": "parametric-cup"}', TRUE);
    INSERT INTO product.print_areas (id, template_id, code, name, x_mm, y_mm, width_mm, height_mm, safe_margin_mm,
                                     bleed_mm, shape_json, uv_mapping_json)
    VALUES (gen_random_uuid(), md5('qa:template:CUP')::uuid, 'BODY', 'x', 0, 0, 250, 100, 3, 2,
            '{"type": "annular-sector"}', '{"meshPart": "body"}') $q$);
SELECT pg_temp.expect_fail('P16b an active template without a model', $q$
    UPDATE product.customization_templates SET model_params_json = NULL WHERE id = md5('qa:template:CUP')::uuid $q$);
SELECT pg_temp.expect_fail('P16c an upload type that is not a design asset MIME type', $q$
    UPDATE product.customization_templates SET allowed_file_formats = ARRAY['PNG']
     WHERE id = md5('qa:template:CUP')::uuid $q$);
SELECT pg_temp.expect_fail('P16d a model of a kind the studio cannot draw', $q$
    UPDATE product.customization_templates SET model_params_json = '{"kind": "gltf"}'
     WHERE id = md5('qa:template:CUP')::uuid $q$);
SELECT pg_temp.expect_fail('P16e a second active template on one variant', $q$
    INSERT INTO product.customization_templates (id, variant_id, code, name, allowed_file_formats, max_file_size_mb,
                                                 model_params_json, is_active)
    VALUES (gen_random_uuid(), md5('qa:variant:CUP')::uuid, 'CUP-BODY-2', 'x', ARRAY['image/png'], 20,
            '{"kind": "parametric-cup"}', TRUE) $q$);
SELECT pg_temp.expect_fail('P16f an upload limit over a design asset''s 50 MB', $q$
    UPDATE product.customization_templates SET max_file_size_mb = 51 WHERE id = md5('qa:template:CUP')::uuid $q$);
SELECT pg_temp.expect_fail('P16g a reference die-line outside print-templates/', $q$
    UPDATE product.customization_templates SET reference_file_key = 'documents/2026/11/a.pdf',
           reference_file_name = 'a.pdf', reference_content_type = 'application/pdf'
     WHERE id = md5('qa:template:CUP')::uuid $q$);
SELECT pg_temp.expect_fail('P16h a print area code the studio does not draw', $q$
    INSERT INTO product.print_areas (id, template_id, code, name, x_mm, y_mm, width_mm, height_mm, shape_json,
                                     uv_mapping_json)
    VALUES (gen_random_uuid(), md5('qa:template:CUP')::uuid, 'WRAP', 'x', 0, 0, 250, 100, '{"type": "rect"}',
            '{"meshPart": "body"}') $q$);
SELECT pg_temp.expect_fail('P16i a print area without a computed shape', $q$
    INSERT INTO product.print_areas (id, template_id, code, name, x_mm, y_mm, width_mm, height_mm, uv_mapping_json)
    VALUES (gen_random_uuid(), md5('qa:template:CUP')::uuid, 'FRONT', 'x', 0, 0, 250, 100, '{"meshPart": "front"}') $q$);
-- A customer's SKU is its own table since V20270105000100 (product.customer_skus).
SELECT pg_temp.expect_fail('P16j a customer SKU without its design snapshot', $q$
    INSERT INTO product.customer_skus (id, product_id, variant_id, customer_id, sku, name)
    SELECT gen_random_uuid(), md5('qa:product:CUP')::uuid, md5('qa:variant:CUP')::uuid, c.id, 'QACUP-KH-01', 'x'
      FROM customer.customer c ORDER BY c.id LIMIT 1 $q$);
-- A customer's draft on the cup's template, with one uploaded image (V20261108000800): rolled back with the rest.
INSERT INTO design.design_draft (id, customer_id, product_id, status, created_at, current_artifacts, variant_id, sku,
                                 template_id, template_code, project_id)
SELECT md5('qa:design:CUP')::uuid, c.id, md5('qa:product:CUP')::uuid, 'DRAFT', NOW(), '{}'::jsonb,
       md5('qa:variant:CUP')::uuid, 'QACUP-8OZ', md5('qa:template:CUP')::uuid, 'CUP-BODY', pg_temp.qa_design_project(c.id)
FROM customer.customer c ORDER BY c.id LIMIT 1;
INSERT INTO design.design_asset (draft_id, id, storage_key, original_name, content_type, size_bytes, checksum, width_px,
                                 height_px, created_at)
VALUES (md5('qa:design:CUP')::uuid, md5('qa:asset:CUP')::uuid, 'design-assets/2026/11/qa.png', 'qa.png', 'image/png',
        10, repeat('a', 64), 10, 10, NOW());
SELECT pg_temp.expect_fail('P16k a design status the business does not name (the old SUBMITTED)', $q$
    UPDATE design.design_draft SET status = 'SUBMITTED' WHERE id = md5('qa:design:CUP')::uuid $q$);
SELECT pg_temp.expect_fail('P16l a design on a SKU but on no template', $q$
    UPDATE design.design_draft SET template_id = NULL WHERE id = md5('qa:design:CUP')::uuid $q$);
SELECT pg_temp.expect_fail('P16m an archived design without when it was archived', $q$
    UPDATE design.design_draft SET status = 'ARCHIVED' WHERE id = md5('qa:design:CUP')::uuid $q$);
SELECT pg_temp.expect_fail('P16n a layout whose checksum is not its text''s', $q$
    INSERT INTO design.design_document (draft_id, document, checksum, updated_at)
    VALUES (md5('qa:design:CUP')::uuid, '{}', repeat('a', 64), NOW()) $q$);
SELECT pg_temp.expect_fail('P16o a layout over 1,000,000 bytes', $q$
    INSERT INTO design.design_document (draft_id, document, checksum, updated_at)
    VALUES (md5('qa:design:CUP')::uuid, repeat('x', 1000001),
            encode(sha256(convert_to(repeat('x', 1000001), 'UTF8')), 'hex'), NOW()) $q$);
SELECT pg_temp.expect_fail('P16p a design image changed after it was uploaded', $q$
    UPDATE design.design_asset SET original_name = 'other.png' WHERE draft_id = md5('qa:design:CUP')::uuid $q$);
SELECT pg_temp.expect_fail('P16q a design image taken away', $q$
    DELETE FROM design.design_asset WHERE draft_id = md5('qa:design:CUP')::uuid $q$);
SELECT pg_temp.expect_fail('P16r a design image stored outside design-assets/', $q$
    INSERT INTO design.design_asset (draft_id, id, storage_key, original_name, content_type, size_bytes, checksum,
                                     width_px, height_px, created_at)
    VALUES (md5('qa:design:CUP')::uuid, gen_random_uuid(), 'documents/2026/11/qa.png', 'qa.png', 'image/png', 10,
            repeat('a', 64), 10, 10, NOW()) $q$);
SELECT pg_temp.expect_fail('P16s a design image over 40 megapixels', $q$
    INSERT INTO design.design_asset (draft_id, id, storage_key, original_name, content_type, size_bytes, checksum,
                                     width_px, height_px, created_at)
    VALUES (md5('qa:design:CUP')::uuid, gen_random_uuid(), 'design-assets/2026/11/big.png', 'big.png', 'image/png',
            10, repeat('a', 64), 8000, 5001, NOW()) $q$);
SELECT pg_temp.expect_fail('P16t a customer design pending review without when it was submitted', $q$
    UPDATE design.design_draft SET status = 'PENDING_REVIEW' WHERE id = md5('qa:design:CUP')::uuid $q$);
SELECT pg_temp.expect_fail('P16u a design file naming a layout checksum that is not a SHA-256', $q$
    INSERT INTO design.design_artifact (id, draft_id, storage_key, original_name, content_type, size_bytes, stored_at,
                                        checksum, created_at, artifact_role, document_checksum)
    VALUES (gen_random_uuid(), md5('qa:design:CUP')::uuid, 'design-renders/qa.png', 'qa.png', 'image/png', 1, NOW(),
            repeat('a', 64), NOW(), 'PRINT_READY', 'not-a-checksum') $q$);
SELECT pg_temp.expect_fail('P16v a design file naming its layout but not the template version it was drawn on', $q$
    INSERT INTO design.design_artifact (id, draft_id, storage_key, original_name, content_type, size_bytes, stored_at,
                                        checksum, created_at, artifact_role, document_checksum)
    VALUES (gen_random_uuid(), md5('qa:design:CUP')::uuid, 'design-renders/qa2.png', 'qa.png', 'image/png', 1, NOW(),
            repeat('a', 64), NOW(), 'PRINT_READY', repeat('b', 64)) $q$);
SELECT pg_temp.expect_fail('P16w a design decision in a word the business no longer uses', $q$
    INSERT INTO design.design_decision (id, draft_id, actor_id, decision, notes, draft_version, created_at)
    SELECT gen_random_uuid(), md5('qa:design:CUP')::uuid, u.id, 'SENT_TO_CUSTOMER', 'x', 0, NOW()
    FROM identity.app_user u ORDER BY u.id LIMIT 1 $q$);
SELECT pg_temp.expect_fail('P16x an approved layout without its checksum', $q$
    INSERT INTO design.design_snapshot (id, draft_id, checksum, artifact_url, confirmed_at, created_at,
                                        artifact_manifest, document, assets, template)
    VALUES (gen_random_uuid(), md5('qa:design:CUP')::uuid, repeat('a', 64), 'design-renders/qa.pdf', NOW(), NOW(),
            '[]'::jsonb, '{}', '[]'::jsonb, '{}'::jsonb) $q$);
SELECT pg_temp.expect_fail('P16y a quote request for no carton', $q$
    INSERT INTO design.design_quote_request (id, draft_id, requested_by, cartons, status, created_at)
    SELECT gen_random_uuid(), md5('qa:design:CUP')::uuid, u.id, 0, 'OPEN', NOW()
    FROM identity.app_user u ORDER BY u.id LIMIT 1 $q$);
-- 18:00 UTC on 8 November is 01:00 on 9 November in Vietnam: the day it was asked is the 9th.
SELECT pg_temp.expect_fail('P16z a quote request wanting delivery before the day it was asked, in Vietnam', $q$
    INSERT INTO design.design_quote_request (id, draft_id, requested_by, cartons, desired_delivery_date, status,
                                             created_at)
    SELECT gen_random_uuid(), md5('qa:design:CUP')::uuid, u.id, 1, DATE '2026-11-08', 'OPEN',
           TIMESTAMPTZ '2026-11-08 18:00Z'
    FROM identity.app_user u ORDER BY u.id LIMIT 1 $q$);
SELECT pg_temp.expect_ok('P16z a quote request wanting delivery the day it was asked', $q$
    INSERT INTO design.design_quote_request (id, draft_id, requested_by, cartons, desired_delivery_date, status,
                                             created_at)
    SELECT md5('qa:quote-request:CUP')::uuid, md5('qa:design:CUP')::uuid, u.id, 1, DATE '2026-11-09', 'OPEN',
           TIMESTAMPTZ '2026-11-08 18:00Z'
    FROM identity.app_user u ORDER BY u.id LIMIT 1 $q$);
SELECT pg_temp.expect_fail('P16aa a second open quote request on one design', $q$
    INSERT INTO design.design_quote_request (id, draft_id, requested_by, cartons, status, created_at)
    SELECT gen_random_uuid(), md5('qa:design:CUP')::uuid, u.id, 3, 'OPEN', NOW()
    FROM identity.app_user u ORDER BY u.id LIMIT 1 $q$);
SELECT pg_temp.expect_fail('P16ab a closed quote request without when it closed', $q$
    UPDATE design.design_quote_request SET status = 'CLOSED' WHERE id = md5('qa:quote-request:CUP')::uuid $q$);
SELECT pg_temp.expect_fail('P16ac an open quote request naming who closed it', $q$
    UPDATE design.design_quote_request SET closed_by = requested_by WHERE id = md5('qa:quote-request:CUP')::uuid $q$);
SELECT pg_temp.expect_fail('P16ad a quote request for more cartons than anyone orders', $q$
    UPDATE design.design_quote_request SET cartons = 1000001 WHERE id = md5('qa:quote-request:CUP')::uuid $q$);
SELECT pg_temp.expect_ok('P16ae a design project of the design''s customer', $q$
    INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, created_at)
    SELECT md5('qa:project:CUP')::uuid, d.customer_id, u.id, 'QA', 'ACTIVE', NOW()
    FROM design.design_draft d CROSS JOIN (SELECT id FROM identity.app_user ORDER BY id LIMIT 1) u
    WHERE d.id = md5('qa:design:CUP')::uuid $q$);
SELECT pg_temp.expect_fail('P16af a design project without a name', $q$
    UPDATE design.design_project SET name = '  ' WHERE id = md5('qa:project:CUP')::uuid $q$);
SELECT pg_temp.expect_fail('P16ag a design project closed without when', $q$
    UPDATE design.design_project SET status = 'ARCHIVED' WHERE id = md5('qa:project:CUP')::uuid $q$);
SELECT pg_temp.expect_fail('P16ah a design in another customer''s project', $q$
    INSERT INTO design.design_project (id, customer_id, owner_user_id, name, status, created_at)
    SELECT md5('qa:project:OTHER')::uuid, c.id, u.id, 'QA', 'ACTIVE', NOW()
    FROM customer.customer c CROSS JOIN (SELECT id FROM identity.app_user ORDER BY id LIMIT 1) u
    WHERE c.id <> (SELECT customer_id FROM design.design_draft WHERE id = md5('qa:design:CUP')::uuid)
    ORDER BY c.id LIMIT 1;
    UPDATE design.design_draft SET project_id = md5('qa:project:OTHER')::uuid WHERE id = md5('qa:design:CUP')::uuid $q$);
SELECT pg_temp.expect_fail('P16ai a library file a design could never take', $q$
    INSERT INTO design.design_project_asset (id, project_id, storage_key, original_name, content_type, size_bytes,
                                             checksum, width_px, height_px, created_at)
    VALUES (gen_random_uuid(), md5('qa:project:CUP')::uuid, 'design-assets/qa.svg', 'qa.svg', 'image/svg+xml', 10,
            repeat('a', 64), 10, 10, NOW()) $q$);
SELECT pg_temp.expect_fail('P16aj a project quote request line for no carton', $q$
    INSERT INTO design.design_project_quote_request (id, project_id, requested_by, created_at)
    SELECT md5('qa:project-quote:CUP')::uuid, md5('qa:project:CUP')::uuid, u.id, NOW()
    FROM identity.app_user u ORDER BY u.id LIMIT 1;
    INSERT INTO design.design_project_quote_request_line (request_id, draft_id, cartons)
    VALUES (md5('qa:project-quote:CUP')::uuid, md5('qa:design:CUP')::uuid, 0) $q$);
SELECT pg_temp.expect_fail('P16ak two open quote requests of one project (uk_design_project_quote_request_open)', $q$
    INSERT INTO design.design_project_quote_request (id, project_id, requested_by, created_at)
    SELECT gen_random_uuid(), md5('qa:project:CUP')::uuid, u.id, NOW()
    FROM identity.app_user u ORDER BY u.id LIMIT 2 $q$);
SELECT pg_temp.expect_fail('P16al a project quote request closed with no time', $q$
    INSERT INTO design.design_project_quote_request (id, project_id, requested_by, status, created_at)
    SELECT gen_random_uuid(), md5('qa:project:CUP')::uuid, u.id, 'CLOSED', NOW()
    FROM identity.app_user u ORDER BY u.id LIMIT 1 $q$);
SELECT pg_temp.expect_ok('P16am an open request and a closed one of one project', $q$
    INSERT INTO design.design_project_quote_request (id, project_id, requested_by, status, closed_at, created_at)
    SELECT gen_random_uuid(), md5('qa:project:CUP')::uuid, u.id, 'CLOSED', NOW(), NOW()
    FROM identity.app_user u ORDER BY u.id LIMIT 1;
    INSERT INTO design.design_project_quote_request (id, project_id, requested_by, created_at)
    SELECT gen_random_uuid(), md5('qa:project:CUP')::uuid, u.id, NOW()
    FROM identity.app_user u ORDER BY u.id LIMIT 1 $q$);
-- The demo categories are two roots (LY_GIAY, HOP_GIAY): a child of the cups, to move its parent under.
INSERT INTO product.categories (id, parent_id, code, name, slug, path, depth)
VALUES (md5('qa:cat:LY_GIAY_12OZ')::uuid, md5('demo:wf02:category:LY_GIAY')::uuid, 'LY_GIAY_12OZ', 'Ly giấy 12 oz',
        'ly-giay-12oz', '/LY_GIAY/LY_GIAY_12OZ', 1);
SELECT pg_temp.expect_fail('P17 category path not under its parent', $q$
    INSERT INTO product.categories (id, parent_id, code, name, slug, path, depth)
    VALUES (gen_random_uuid(), md5('demo:wf02:category:LY_GIAY')::uuid, 'LY_GIAY_16OZ', 'Ly giấy 16 oz', 'ly-giay-16oz',
            '/HOP_GIAY/LY_GIAY_16OZ', 1) $q$);
SELECT pg_temp.expect_fail('P18 category moved under its own child', $q$
    UPDATE product.categories SET parent_id = md5('qa:cat:LY_GIAY_12OZ')::uuid, depth = 2,
           path = '/LY_GIAY/LY_GIAY_12OZ/LY_GIAY'
     WHERE code = 'LY_GIAY' $q$);
SELECT pg_temp.expect_fail('P19 stored media without its file metadata', $q$
    INSERT INTO product.media (id, variant_id, storage_key)
    VALUES (gen_random_uuid(), md5('demo:cups:variant:HOP-GIAY-DEMO-GREY-PAPER')::uuid, 'k/1.png') $q$);
SELECT pg_temp.expect_fail('P20 inventory item for a sku that is no customer''s SKU', $q$
    INSERT INTO inventory.inventory_items (id, sku, variant_id)
    VALUES (gen_random_uuid(), 'NO-SUCH-SKU', md5('demo:cups:variant:HOP-GIAY-DEMO-GREY-PAPER')::uuid) $q$);
-- P21 (expiry tracked without lots) went with expiry tracking (team plan 5-1, V20261111000300).
SELECT pg_temp.expect_fail('P22 inventory item sku changed',
    $q$ UPDATE inventory.inventory_items SET sku = 'LY-GIAY-DEMO-12OZ-XA' WHERE sku = 'LY-GIAY-DEMO-12OZ-XANH' $q$);
-- Since V20270105000100 an item is a customer's SKU's and a catalogue variant has none.
SELECT pg_temp.expect_fail('P23 customer SKU deleted while it has an inventory item',
    $q$ DELETE FROM product.customer_skus WHERE sku = 'LY-GIAY-DEMO-12OZ-XANH' $q$);
SELECT pg_temp.expect_fail('P23b catalogue variant deleted while a customer''s SKU is drawn on it',
    $q$ DELETE FROM product.variants WHERE sku = 'LY-GIAY-DEMO-12OZ' $q$);

\echo '--- product follow-ups (V20261014001100, SCRUM-461)'
SELECT pg_temp.expect_fail('P24 DISCONTINUED without a reason (docs 01 §5.1)', $q$
    UPDATE product.products SET status = 'DISCONTINUED', discontinued_at = NOW() WHERE code = 'HOP-GIAY-DEMO' $q$);
SELECT pg_temp.expect_fail('P24 DISCONTINUED with a blank reason', $q$
    UPDATE product.products SET status = 'DISCONTINUED', discontinued_at = NOW(), discontinue_reason = '  ' WHERE code = 'HOP-GIAY-DEMO' $q$);
SELECT pg_temp.expect_ok('P24 DISCONTINUED with a reason', $q$
    UPDATE product.products SET status = 'DISCONTINUED', discontinued_at = NOW(), discontinue_reason = 'QA: end of line'
     WHERE code = 'LY-GIAY-DEMO' $q$);
SELECT pg_temp.expect_fail('P25 PENDING_APPROVAL without a brand (docs 01 §3)', $q$
    INSERT INTO product.products (id, code, name, slug, status, submitted_by, submitted_at)
    VALUES (md5('qa:product:nobrand')::uuid, 'QA-NOBRAND', 'x', 'qa-nobrand', 'PENDING_APPROVAL',
            md5('demo:user:editor')::uuid, NOW()) $q$);
-- The demo carries no brand (the cups and the box have none): one of the QA's own.
SELECT pg_temp.expect_ok('P25 PENDING_APPROVAL with a brand; a DRAFT needs none', $q$
    INSERT INTO product.brands (id, code, name, slug) VALUES (md5('qa:brand:QA')::uuid, 'QA-BRAND', 'QA', 'qa-brand');
    INSERT INTO product.products (id, code, name, slug, status, brand_id, submitted_by, submitted_at)
    VALUES (md5('qa:product:brand')::uuid, 'QA-BRAND', 'x', 'qa-brand', 'PENDING_APPROVAL',
            md5('qa:brand:QA')::uuid, md5('demo:user:editor')::uuid, NOW());
    INSERT INTO product.products (id, code, name, slug) VALUES (md5('qa:product:draft')::uuid, 'QA-DRAFT', 'x', 'qa-draft') $q$);
SELECT pg_temp.expect_fail('P26 INACTIVE without suspended_at', $q$
    UPDATE product.products SET status = 'INACTIVE', suspend_reason = 'QA' WHERE code = 'HOP-GIAY-DEMO' $q$);
SELECT pg_temp.expect_fail('P26 INACTIVE without a reason', $q$
    UPDATE product.products SET status = 'INACTIVE', suspended_at = NOW() WHERE code = 'HOP-GIAY-DEMO' $q$);
SELECT pg_temp.expect_fail('P26 INACTIVE on a product nobody approved', $q$
    UPDATE product.products SET status = 'INACTIVE', suspended_at = NOW(), suspend_reason = 'QA' WHERE id = md5('qa:product:draft')::uuid $q$);
SELECT pg_temp.expect_ok('P26 INACTIVE with when and why', $q$
    UPDATE product.products SET status = 'INACTIVE', suspended_at = NOW(), suspend_reason = 'QA: supplier recall'
     WHERE code = 'HOP-GIAY-DEMO' $q$);
SELECT pg_temp.expect_ok('P27 a change log row is written', $q$
    INSERT INTO product.product_change_log (id, product_id, change_type, reason)
    VALUES (md5('qa:changelog:1')::uuid, md5('qa:product:draft')::uuid, 'CREATED', NULL) $q$);
SELECT pg_temp.expect_fail('P27 a change log row is updated (append-only)', $q$
    UPDATE product.product_change_log SET reason = 'edited' WHERE id = md5('qa:changelog:1')::uuid $q$);
SELECT pg_temp.expect_fail('P27 a change log row is deleted on its own', $q$
    DELETE FROM product.product_change_log WHERE id = md5('qa:changelog:1')::uuid $q$);
SELECT pg_temp.expect_fail('P27 SUSPENDED without a reason', $q$
    INSERT INTO product.product_change_log (id, product_id, change_type) VALUES (gen_random_uuid(), md5('qa:product:draft')::uuid, 'SUSPENDED') $q$);
SELECT pg_temp.expect_fail('P27 a variant change type on a product subject', $q$
    INSERT INTO product.product_change_log (id, product_id, change_type) VALUES (gen_random_uuid(), md5('qa:product:draft')::uuid, 'VARIANT_STATUS') $q$);
SELECT pg_temp.expect_fail('P27 a product status the product cannot have', $q$
    INSERT INTO product.product_change_log (id, product_id, change_type, from_status, to_status)
    VALUES (gen_random_uuid(), md5('qa:product:draft')::uuid, 'UPDATED', 'OBSOLETE', 'DRAFT') $q$);
SELECT pg_temp.expect_fail('P28 a product waiting for approval is deleted (docs 01 BR-02)', $q$
    DELETE FROM product.products WHERE id = md5('qa:product:brand')::uuid $q$);
SELECT pg_temp.expect_fail('P28 a PUBLISHED product is deleted', $q$
    DELETE FROM product.products WHERE code = 'HOP-GIAY-DEMO' $q$);
SELECT pg_temp.expect_ok('P28 a DRAFT product with history is deleted with it (cascade through append-only)', $q$
    DELETE FROM product.products WHERE id = md5('qa:product:draft')::uuid $q$);

-- P29 is a report, not an assertion: what the brand rule and the folded hazmat/oversized flags leave
-- behind in data that existed before them. Rows listed here need a person, not a constraint.
DO $$
DECLARE
    r RECORD;
BEGIN
    FOR r IN SELECT p.code, p.status FROM product.products p
              WHERE p.status IN ('APPROVED', 'PUBLISHED') AND p.brand_id IS NULL ORDER BY p.code LOOP
        RAISE NOTICE 'P29 report: product % (%) has no brand', r.code, r.status;
    END LOOP;
END $$;

ROLLBACK;
\echo 'PASS 01_warehouse_pim'
