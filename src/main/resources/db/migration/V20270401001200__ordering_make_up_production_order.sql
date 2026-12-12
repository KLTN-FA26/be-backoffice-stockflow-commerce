-- =============================================================================
-- P7c (owner decision 12/12/2026; kltn-docs 17 §4.13 step 54a, §4.16 step 74): a make-up delivery its warehouse cannot
-- hold in full gets a production order of the kind MAKE_UP for the cartons it lacks - the existing production-order
-- path (drawn up, sent, received, put away; the goods held for the card first), with the shortfall card as its source
-- instead of write-offs (ProductionOrderService.drawUpMakeUp).
--
--   1. production_order.shortfall_card_id: present exactly for a MAKE_UP (ck_production_order_kind gains it), written
--      once (check_production_order_make_up); the card is a make-up carried out of the same sales order, and the
--      production order is for the card's batch.
--   2. ux_production_order_make_up_live: one live (not CANCELLED) MAKE_UP per card - the draw-up is idempotent, and a
--      cancelled one may be followed by another.
--   3. check_production_order_make_up_cartons (deferred): a MAKE_UP's lines are lines the card names, each making no
--      more cartons than the card misses of it.
-- A closure of the rest stops it as any production order of the order (SalesOrderCancellationListener).
-- =============================================================================

ALTER TABLE ordering.production_order ADD COLUMN shortfall_card_id UUID;
ALTER TABLE ordering.production_order
    ADD CONSTRAINT fk_production_order_shortfall_card FOREIGN KEY (shortfall_card_id)
        REFERENCES ordering.delivery_shortfall_card (id) ON DELETE RESTRICT;
ALTER TABLE ordering.production_order DROP CONSTRAINT ck_production_order_kind;
ALTER TABLE ordering.production_order
    ADD CONSTRAINT ck_production_order_kind CHECK (kind IN ('STANDARD', 'REPLACEMENT', 'MAKE_UP')),
    ADD CONSTRAINT ck_production_order_make_up CHECK ((kind = 'MAKE_UP') = (shortfall_card_id IS NOT NULL));
CREATE UNIQUE INDEX ux_production_order_make_up_live ON ordering.production_order (shortfall_card_id)
    WHERE shortfall_card_id IS NOT NULL AND status <> 'CANCELLED';
COMMENT ON COLUMN ordering.production_order.shortfall_card_id IS
    'P7c: the "Giao thiếu N thùng" card whose make-up delivery a MAKE_UP production order makes the missing cartons of.';

CREATE FUNCTION ordering.check_production_order_make_up() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF TG_OP = 'UPDATE' AND NEW.shortfall_card_id IS DISTINCT FROM OLD.shortfall_card_id THEN
        RAISE EXCEPTION 'production order %: the card it makes up is written once', OLD.code
            USING ERRCODE = 'check_violation';
    END IF;
    IF TG_OP = 'INSERT' AND NEW.shortfall_card_id IS NOT NULL AND NOT EXISTS (
            SELECT 1 FROM ordering.delivery_shortfall_card c
             WHERE c.id = NEW.shortfall_card_id AND c.order_id = NEW.sales_order_id
               AND c.delivery_batch_id = NEW.delivery_batch_id AND c.status = 'EXECUTED'
               AND c.choice IN ('MAKE_UP_WITH_NEXT_BATCH', 'MAKE_UP_SEPARATE')) THEN
        RAISE EXCEPTION 'production order %: a make-up is for a make-up carried out of its own order and batch',
            NEW.code USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER tg_production_order_make_up BEFORE INSERT OR UPDATE OF shortfall_card_id ON ordering.production_order
    FOR EACH ROW EXECUTE FUNCTION ordering.check_production_order_make_up();

CREATE FUNCTION ordering.check_production_order_make_up_cartons() RETURNS trigger
    LANGUAGE plpgsql AS
$$
DECLARE
    the_order UUID;
    po        RECORD;
    over      TEXT;
BEGIN
    IF TG_TABLE_NAME = 'production_order' THEN
        the_order := NEW.id;
    ELSE
        the_order := NEW.production_order_id;
    END IF;
    SELECT p.code, p.shortfall_card_id INTO po FROM ordering.production_order p WHERE p.id = the_order;
    IF po.shortfall_card_id IS NULL THEN
        RETURN NULL;
    END IF;
    SELECT string_agg(format('%s: %s carton(s), %s missing', l.sku, l.cartons, coalesce(cl.missing_cartons, 0)), '; ')
      INTO over
      FROM ordering.production_order_line l
      LEFT JOIN ordering.delivery_shortfall_card_line cl
             ON cl.card_id = po.shortfall_card_id AND cl.order_line_id = l.order_line_id
     WHERE l.production_order_id = the_order AND l.cartons > coalesce(cl.missing_cartons, 0);
    IF over IS NOT NULL THEN
        RAISE EXCEPTION 'production order %: a make-up makes no more cartons than its card misses: %', po.code, over
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END;
$$;
CREATE CONSTRAINT TRIGGER tg_production_order_make_up_cartons AFTER INSERT ON ordering.production_order
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ordering.check_production_order_make_up_cartons();
CREATE CONSTRAINT TRIGGER tg_production_order_line_make_up_cartons
    AFTER INSERT OR UPDATE ON ordering.production_order_line
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ordering.check_production_order_make_up_cartons();
