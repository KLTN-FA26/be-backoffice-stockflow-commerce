-- =============================================================================
-- product: the print configuration as it was settled on the admin side (owner, 2026-12-21: every environment starts
-- from the print methods as they stand now). Module: product.
--
-- 1. A tapered cup printed on the formed cup - screen and dry offset - takes a rectangle along the median circumference
--    as its artwork (RECT_MEDIAN, owner decision N1): the producer bends it to the cone, as cup printers' templates do.
--    The seed (V20270410000200) gave every method the unrolled sector (FLAT_DEVELOPED); offset and flexo, printed on a
--    flat sheet before the cup is formed, keep it.
-- 2. Screen printing takes no bleed (set on the admin screen 2026-12-17): a screen print is laid on the formed cup or
--    the made-up bag, never trimmed after printing, so the six screen cells of paper cups and bags go from 3 mm to 0.
--    Offset and flexo keep theirs; plastic cups were 0 already.
--
-- Updates by code, so nothing changes where a row is already so, and no print_rule_changes row, for the reason the
-- seed gives (changed_by names an identity.app_user).
-- =============================================================================

UPDATE product.print_methods
   SET tapered_cup_artwork = 'RECT_MEDIAN',
       version             = version + 1,
       last_modified_at    = now(),
       last_modified_by    = 'flyway'
 WHERE code IN ('SCREEN', 'DRY_OFFSET')
   AND tapered_cup_artwork <> 'RECT_MEDIAN';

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
