-- =============================================================================
-- product: the starting print configuration - 4 print methods, 6 print product types with their materials, 32 matrix
-- cells (design-3d-print plan §3.1, §3.2; data design THIET-KE-DU-LIEU.md f "Seed 1-B"). Module: product.
--
-- Configuration, not demo data: production starts from it too (plan §10 V23), so it lives in db/migration. The
-- numbers are defaults taken from public producer guides (owner decisions N3, N5 of 2026-12-14), changed on the admin
-- screen when a real producer gives better ones:
--   - a frame is 60 mm wide where the plan gives no number;
--   - cups keep a 3 mm safe margin top, bottom and side, bags none;
--   - bleed is 0 on plastic cups, 3 mm on paper cups and bags (owner decision N2).
--
-- Ids are md5 of a stable key, so a database rebuilt from scratch has the same rows:
--   print-method:<code>, print-product-type:<code>, print-method-rule:<method>:<type>:<layout>.
--
-- No print_rule_changes row: changed_by names an identity.app_user, and a database migrated without the demo seed has
-- none. The history starts with the first change made on the admin screen.
-- =============================================================================

INSERT INTO product.print_methods (id, code, name, ink_mode, max_colours, white_ink, white_counts, white_underbase,
                                   tone_mode, min_line_mm, min_text_pt, min_reverse_line_mm, min_reverse_text_pt,
                                   special_inks, over_limit_policy, tapered_cup_artwork, sort_order, created_by)
SELECT md5('print-method:' || m.code)::uuid, m.code, m.name, m.ink_mode, m.max_colours, m.white_ink, m.white_counts,
       m.white_underbase, m.tone_mode, m.min_line_mm, m.min_text_pt, m.min_reverse_line_mm, m.min_reverse_text_pt,
       m.special_inks, 'BLOCK', 'FLAT_DEVELOPED', m.sort_order, 'flyway'
  FROM (VALUES ('SCREEN',     'In lụa',        'SPOT',         3, TRUE,  TRUE,  TRUE,  'SOLID', 0.35, 8, 0.50, 10, TRUE,  10),
               ('DRY_OFFSET', 'In offset khô', 'SPOT',         6, TRUE,  TRUE,  FALSE, 'SOLID', 0.18, 6, 0.25,  8, FALSE, 20),
               ('OFFSET',     'In offset',     'PROCESS_SPOT', 6, FALSE, FALSE, FALSE, 'PHOTO', 0.10, 6, 0.15,  7, TRUE,  30),
               ('FLEXO',      'In flexo',      'PROCESS_SPOT', 6, TRUE,  TRUE,  TRUE,  'PHOTO', 0.15, 6, 0.25,  8, FALSE, 40))
       AS m (code, name, ink_mode, max_colours, white_ink, white_counts, white_underbase, tone_mode, min_line_mm,
             min_text_pt, min_reverse_line_mm, min_reverse_text_pt, special_inks, sort_order);

INSERT INTO product.print_product_types (id, code, name, shape, sort_order, created_by)
SELECT md5('print-product-type:' || t.code)::uuid, t.code, t.name, t.shape, t.sort_order, 'flyway'
  FROM (VALUES ('CUP_PAPER_WHITE', 'Ly giấy trắng',  'CUP', 10),
               ('CUP_KRAFT',       'Ly giấy kraft',  'CUP', 20),
               ('CUP_PET',         'Ly nhựa PET',    'CUP', 30),
               ('CUP_PP',          'Ly nhựa PP',     'CUP', 40),
               ('BAG_KRAFT_BROWN', 'Túi kraft nâu',  'BAG', 50),
               ('BAG_KRAFT_WHITE', 'Túi kraft trắng', 'BAG', 60))
       AS t (code, name, shape, sort_order);

INSERT INTO product.print_product_type_materials (print_product_type_id, shape, type_status, material)
SELECT pt.id, pt.shape, pt.status, m.material
  FROM (VALUES ('CUP_PAPER_WHITE', 'paper-white'),
               ('CUP_KRAFT',       'kraft'),
               ('CUP_PET',         'pet-clear'),
               ('CUP_PP',          'pp'),
               ('BAG_KRAFT_BROWN', 'kraft-brown'),
               ('BAG_KRAFT_WHITE', 'kraft-white'))
       AS m (type_code, material)
  JOIN product.print_product_types pt ON pt.code = m.type_code;

-- The matrix (plan §3.2). Frame: cups on one or two sides. Seam: cups all round. Bags: neither.
INSERT INTO product.print_method_rules (id, print_method_id, print_product_type_id, shape, print_layout,
                                        frame_width_mm, seam_mode, seam_gap_mm, safe_top_mm, safe_bottom_mm,
                                        safe_side_mm, bleed_mm, created_by)
SELECT md5('print-method-rule:' || c.method_code || ':' || pt.code || ':' || c.print_layout)::uuid, pm.id, pt.id,
       pt.shape, c.print_layout, c.frame_width_mm, c.seam_mode, c.seam_gap_mm,
       CASE pt.shape WHEN 'CUP' THEN 3 ELSE 0 END, CASE pt.shape WHEN 'CUP' THEN 3 ELSE 0 END,
       CASE pt.shape WHEN 'CUP' THEN 3 ELSE 0 END,
       CASE WHEN pt.code IN ('CUP_PET', 'CUP_PP') THEN 0 ELSE 3 END,
       'flyway'
  FROM (VALUES
        -- SCREEN: plastic cups one side, two sides, all round; paper cups one side; bags one and two sides (12)
        ('SCREEN',     'PLASTIC_CUP', 'ONE_SIDE',  60::numeric, NULL,  NULL::numeric),
        ('SCREEN',     'PLASTIC_CUP', 'TWO_SIDES', 60,          NULL,  NULL),
        ('SCREEN',     'PLASTIC_CUP', 'FULL_WRAP', NULL,        'GAP', 10),
        ('SCREEN',     'PAPER_CUP',   'ONE_SIDE',  60,          NULL,  NULL),
        ('SCREEN',     'BAG',         'ONE_SIDE',  NULL,        NULL,  NULL),
        ('SCREEN',     'BAG',         'TWO_SIDES', NULL,        NULL,  NULL),
        -- DRY_OFFSET: plastic cups all round and two sides (4)
        ('DRY_OFFSET', 'PLASTIC_CUP', 'FULL_WRAP', NULL,        'GAP', 5),
        ('DRY_OFFSET', 'PLASTIC_CUP', 'TWO_SIDES', 60,          NULL,  NULL),
        -- OFFSET and FLEXO: paper cups all round with a glued flap; bags one side, two sides, all round (8 each)
        ('OFFSET',     'PAPER_CUP',   'FULL_WRAP', NULL,        'GLUE', 13),
        ('OFFSET',     'BAG',         'ONE_SIDE',  NULL,        NULL,  NULL),
        ('OFFSET',     'BAG',         'TWO_SIDES', NULL,        NULL,  NULL),
        ('OFFSET',     'BAG',         'FULL_WRAP', NULL,        NULL,  NULL),
        ('FLEXO',      'PAPER_CUP',   'FULL_WRAP', NULL,        'GLUE', 13),
        ('FLEXO',      'BAG',         'ONE_SIDE',  NULL,        NULL,  NULL),
        ('FLEXO',      'BAG',         'TWO_SIDES', NULL,        NULL,  NULL),
        ('FLEXO',      'BAG',         'FULL_WRAP', NULL,        NULL,  NULL))
       AS c (method_code, type_group, print_layout, frame_width_mm, seam_mode, seam_gap_mm)
  JOIN product.print_methods pm ON pm.code = c.method_code
  JOIN product.print_product_types pt
    ON pt.code = ANY (CASE c.type_group
                          WHEN 'PLASTIC_CUP' THEN ARRAY['CUP_PET', 'CUP_PP']
                          WHEN 'PAPER_CUP' THEN ARRAY['CUP_PAPER_WHITE', 'CUP_KRAFT']
                          ELSE ARRAY['BAG_KRAFT_BROWN', 'BAG_KRAFT_WHITE'] END);

DO $$
BEGIN
    IF (SELECT count(*) FROM product.print_method_rules) <> 32 THEN
        RAISE EXCEPTION 'the starting matrix has % cells, not 32', (SELECT count(*) FROM product.print_method_rules);
    END IF;
END
$$;
