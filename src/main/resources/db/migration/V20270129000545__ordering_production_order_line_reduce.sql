-- =============================================================================
-- "Giảm số thùng" on a shortage card (kltn-docs 17 §4.14 step 58; owner decision UNH-R2-1129, 29/11): the cartons dropped
-- were being made by an open production order - before mass printing it now makes exactly that much less. Until now a
-- production order kept its lines once it was sent (check_production_order_line); this lets through ONE change to a sent
-- one, and only before mass printing (SENT, ACCEPTED, SAMPLE_PENDING): cartons go down - never up - and a line left with
-- none is deleted (the deferred tg_production_order_line_removed still refuses a production order with no line: the
-- application cancels such an order instead). Everything else about a sent line stays refused, as does any change from
-- IN_PRODUCTION on. A draft is edited as before. Module: order.
-- =============================================================================

CREATE OR REPLACE FUNCTION ordering.check_production_order_line() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    po          RECORD;
    line        RECORD;
BEGIN
    SELECT p.code, p.status, p.sales_order_id, p.delivery_batch_id INTO po FROM ordering.production_order p
     WHERE p.id = CASE WHEN TG_OP = 'DELETE' THEN OLD.production_order_id ELSE NEW.production_order_id END;
    IF TG_OP = 'DELETE' THEN
        IF po.status IS NOT NULL AND po.status NOT IN ('DRAFT', 'SENT', 'ACCEPTED', 'SAMPLE_PENDING') THEN
            RAISE EXCEPTION 'production order %: a % production order keeps its lines', po.code, po.status
                USING ERRCODE = 'check_violation';
        END IF;
        RETURN OLD;
    END IF;
    IF TG_OP = 'UPDATE' AND po.status <> 'DRAFT' AND (NEW.order_line_id IS DISTINCT FROM OLD.order_line_id
        OR NEW.sku IS DISTINCT FROM OLD.sku
        OR NEW.units_per_carton IS DISTINCT FROM OLD.units_per_carton
        OR NEW.design_snapshot_id IS DISTINCT FROM OLD.design_snapshot_id
        OR NEW.print_file_checksum IS DISTINCT FROM OLD.print_file_checksum
        OR NEW.packing_requirements IS DISTINCT FROM OLD.packing_requirements
        OR (NEW.cartons IS DISTINCT FROM OLD.cartons
            AND NOT (po.status IN ('SENT', 'ACCEPTED', 'SAMPLE_PENDING') AND NEW.cartons < OLD.cartons))) THEN
        RAISE EXCEPTION 'production order %: a % production order''s lines are not edited', po.code, po.status
            USING ERRCODE = 'check_violation';
    END IF;
    IF TG_OP = 'INSERT' AND po.status <> 'DRAFT' THEN
        RAISE EXCEPTION 'production order %: lines are drawn up while it is a draft', po.code
            USING ERRCODE = 'check_violation';
    END IF;
    SELECT l.order_id, l.sku, l.units_per_carton INTO line FROM ordering.order_line l WHERE l.id = NEW.order_line_id;
    IF line.order_id IS DISTINCT FROM po.sales_order_id OR line.sku IS DISTINCT FROM NEW.sku
        OR line.units_per_carton IS DISTINCT FROM NEW.units_per_carton THEN
        RAISE EXCEPTION 'production order %: a line is one of its order''s lines, with its SKU and carton (17 BR-05)',
            po.code USING ERRCODE = 'check_violation';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM ordering.delivery_batch_line b
                    WHERE b.delivery_batch_id = po.delivery_batch_id AND b.order_line_id = NEW.order_line_id
                      AND b.cartons >= NEW.cartons) THEN
        RAISE EXCEPTION 'production order %: a line is of its delivery batch, never above its cartons (17 BR-05)',
            po.code USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;
