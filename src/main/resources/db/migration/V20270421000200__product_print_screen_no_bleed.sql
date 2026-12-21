-- =============================================================================
-- product: screen printing takes no bleed (owner, 2026-12-17, set on the print-method admin screen and kept as the
-- configuration every environment starts from, 2026-12-21). Module: product.
--
-- The seed (V20270410000200) gave paper cups and bags a 3 mm bleed for every method. A screen print is a logo laid on
-- the formed cup or the made-up bag, never a sheet trimmed after printing, so it has nothing to bleed into: the six
-- screen cells of paper cups and bags go to 0. Offset and flexo keep theirs; plastic cups were 0 already.
--
-- An update by code, so it changes nothing where the cells were already set this way on the screen, and no
-- print_rule_changes row, for the reason the seed gives (changed_by names an identity.app_user).
-- =============================================================================

UPDATE product.print_method_rules r
   SET bleed_mm         = 0,
       version          = r.version + 1,
       last_modified_at = now(),
       last_modified_by = 'flyway'
  FROM product.print_methods m,
       product.print_product_types t
 WHERE r.print_method_id = m.id
   AND r.print_product_type_id = t.id
   AND m.code = 'SCREEN'
   AND (t.code, r.print_layout) IN (('CUP_PAPER_WHITE', 'ONE_SIDE'),
                                    ('CUP_KRAFT', 'ONE_SIDE'),
                                    ('BAG_KRAFT_BROWN', 'ONE_SIDE'),
                                    ('BAG_KRAFT_BROWN', 'TWO_SIDES'),
                                    ('BAG_KRAFT_WHITE', 'ONE_SIDE'),
                                    ('BAG_KRAFT_WHITE', 'TWO_SIDES'))
   AND r.bleed_mm <> 0;
