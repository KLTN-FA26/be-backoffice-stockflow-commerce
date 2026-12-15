-- =============================================================================
-- product: a print method's minimum order quantity and lead time (design-3d-print plan, round 2 task "minimum and lead
-- time per method", owner approval 2026-12-14). Module: product.
--
-- What a print technology asks of an order: the fewest pieces worth setting a press up for, and how many working days
-- printing takes. Shown beside the method to customers and staff, never priced and never blocking (quotes do not price
-- by print method, owner decision 2026-12-13): a quote line below the minimum is flagged, not refused.
--
-- Both NULL = not declared: nothing is shown and nothing is flagged. They are not print rules: not part of the
-- fingerprint (product.print_rule_fingerprint, PrintRuleFingerprint) nor of the frozen print_rule of a snapshot, so a
-- change never makes a rendered file stale. A producer may state its own figures per method
-- (ordering.producer_print_method, V20270415000110); these are the defaults where it states none.
--
-- Stated twice (CLAUDE.md §7): PrintMethodSpec refuses what the two CHECKs refuse.
--
-- The four seeded methods get starting values at the level public producer guides give (screen printing from about a
-- thousand pieces, flexo and offset from several thousand). They are placeholders, not a producer's terms: the
-- Production Coordinator corrects them on the print-method configuration screen. Configuration, not demo data, like
-- the seed it completes (V20270410000200); no print_rule_changes row, for the reason that seed gives.
-- =============================================================================

ALTER TABLE product.print_methods
    ADD COLUMN min_order_quantity integer,
    ADD COLUMN lead_time_days     integer,
    ADD CONSTRAINT ck_print_methods_min_order_quantity CHECK (min_order_quantity IS NULL OR min_order_quantity > 0),
    ADD CONSTRAINT ck_print_methods_lead_time_days CHECK (lead_time_days IS NULL OR lead_time_days BETWEEN 1 AND 365);

COMMENT ON COLUMN product.print_methods.min_order_quantity IS 'The fewest pieces an order of the method should be, units; NULL = not declared. Shown and flagged, never priced, never refused.';
COMMENT ON COLUMN product.print_methods.lead_time_days IS 'Working days printing by the method takes, 1-365; NULL = not declared. Shown only: no date is worked out from it.';

UPDATE product.print_methods m
   SET min_order_quantity = v.min_order_quantity,
       lead_time_days     = v.lead_time_days
  FROM (VALUES ('SCREEN',      1000,  5),
               ('FLEXO',       5000,  7),
               ('DRY_OFFSET', 10000, 10),
               ('OFFSET',     10000, 10)) AS v (code, min_order_quantity, lead_time_days)
 WHERE m.code = v.code;
