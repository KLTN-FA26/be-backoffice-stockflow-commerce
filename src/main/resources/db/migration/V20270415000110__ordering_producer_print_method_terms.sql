-- =============================================================================
-- ordering: a producer's own minimum order quantity and lead time for a print method it declares (design-3d-print
-- plan, round 2 task "minimum and lead time per method", owner approval 2026-12-14). Module: order.
--
-- Both NULL = the producer states none: the method's default (product.print_methods, V20270415000100) is in force.
-- Written with the producer, like the row they sit on (V20270412000100). Shown on the producer and on each line of a
-- production order given to it, against the line's pieces; never a refusal, never a status, never a date worked out.
--
-- Stated twice (CLAUDE.md §7): ProducerPrintTerms refuses what the two CHECKs refuse.
-- =============================================================================

ALTER TABLE ordering.producer_print_method
    ADD COLUMN min_order_quantity integer,
    ADD COLUMN lead_time_days     integer,
    ADD CONSTRAINT ck_producer_print_method_min_order_quantity
        CHECK (min_order_quantity IS NULL OR min_order_quantity > 0),
    ADD CONSTRAINT ck_producer_print_method_lead_time_days
        CHECK (lead_time_days IS NULL OR lead_time_days BETWEEN 1 AND 365);

COMMENT ON COLUMN ordering.producer_print_method.min_order_quantity IS 'The producer''s own minimum for the method, units; NULL = the method''s default.';
COMMENT ON COLUMN ordering.producer_print_method.lead_time_days IS 'The producer''s own working days for the method, 1-365; NULL = the method''s default.';
