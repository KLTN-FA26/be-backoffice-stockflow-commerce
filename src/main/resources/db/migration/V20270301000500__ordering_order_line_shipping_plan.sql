-- =============================================================================
-- An order line carries its delivery plan and its shipping surcharge, and an order's lines are frozen once it leaves
-- DRAFT (flow audit 2026-12-03 §6.2, §11 item 1; decision Q5). Module: order.
--
--   batch_cartons                 the line's cartons in each delivery batch the quote planned (VC-10), copied from
--                                 the quote line at conversion: what a supplementary quote rebuilds the order's
--                                 shipping on for the lines it leaves alone (§6.1, §6.3)
--   shipping_surcharge_per_carton the surcharge per carton the customer accepted (VC-2), copied the same way: the
--                                 shipping fee of an order amended by a supplementary quote is the sum of surcharge x
--                                 cartons over every line after the change, and an untouched line keeps its price
--
-- The CHECKs are the quote line's own (ck_quote_line_batch_cartons, ck_quote_line_shipping_surcharge).
--
-- Backfill: each line of an order converted from a quote takes the values of the quote line of the same SKU (one line
-- per SKU on a quote, 14 BR-22), when that line's split adds up to the order line's cartons; anything else stays NULL
-- (an order placed before VC-10, a line that cannot be matched).
--
-- tg_order_line_frozen: "the order lines are what was accepted" (14 §4.2 step 7, BR-02) was a convention of the code
-- only. Now a line is written - inserted, deleted, or its commercial columns changed - only while its order is a DRAFT
-- (the one way to change a converted order is a supplementary quote, applied to a DRAFT order, §6.4), or by the
-- transaction that places the order with its lines: an order's lines are written with it, and no line written by an
-- earlier transaction moves once the order has left DRAFT. cancelled_quantity, design_checksum and the holds are not
-- commercial and stay writable; a rewrite of a column to the value it holds is no change.
-- =============================================================================

ALTER TABLE ordering.order_line
    ADD COLUMN batch_cartons                 INTEGER[],
    ADD COLUMN shipping_surcharge_per_carton NUMERIC(19,4);

UPDATE ordering.order_line ol
   SET batch_cartons = ql.batch_cartons,
       shipping_surcharge_per_carton = ql.shipping_surcharge_per_carton
  FROM ordering.quote q
  JOIN ordering.quote_line ql ON ql.quote_id = q.id
 WHERE q.converted_order_id = ol.order_id
   AND ql.sku IS NOT NULL AND upper(ql.sku) = upper(ol.sku)
   AND ol.cartons IS NOT NULL
   AND (ql.batch_cartons IS NULL OR ordering.int_array_sum(ql.batch_cartons) = ol.cartons)
   AND (ql.batch_cartons IS NOT NULL OR ql.shipping_surcharge_per_carton IS NOT NULL);

ALTER TABLE ordering.order_line
    ADD CONSTRAINT ck_order_line_batch_cartons CHECK (batch_cartons IS NULL OR (cartons IS NOT NULL
        AND array_ndims(batch_cartons) = 1 AND cardinality(batch_cartons) BETWEEN 1 AND 20
        AND array_position(batch_cartons, NULL) IS NULL
        AND 0 <= ALL (batch_cartons) AND ordering.int_array_sum(batch_cartons) = cartons)),
    ADD CONSTRAINT ck_order_line_shipping_surcharge CHECK (shipping_surcharge_per_carton IS NULL OR (cartons IS NOT NULL
        AND shipping_surcharge_per_carton BETWEEN 0 AND 10000000
        AND shipping_surcharge_per_carton = trunc(shipping_surcharge_per_carton)));

COMMENT ON COLUMN ordering.order_line.batch_cartons IS 'Flow audit 2026-12-03 §6.2: the line''s cartons in each delivery batch the quote planned (VC-10), copied at conversion; NULL on a line placed before, or not matched to its quote line.';
COMMENT ON COLUMN ordering.order_line.shipping_surcharge_per_carton IS 'Flow audit 2026-12-03 §6.2: the shipping surcharge per carton accepted on the quote (VC-2), copied at conversion; the shipping fee of an amended order is the sum of surcharge x cartons over its lines.';

-- The transaction that inserts an order marks it, transaction-local (set_config(..., true): gone at commit or
-- rollback, and with a subtransaction rolled back): that transaction writes the order's lines whatever status it is
-- placed in. A marker rather than the lines' xmin, because a line's xmin is also this transaction's after any update of
-- it - a rewrite of cancelled_quantity would then open the order's lines to the same transaction.
CREATE FUNCTION ordering.order_placing_key(order_id uuid) RETURNS text
    LANGUAGE sql IMMUTABLE AS $$
    SELECT 'ordering.placing_' || replace(order_id::text, '-', '')
$$;

CREATE FUNCTION ordering.mark_order_placing() RETURNS trigger
    LANGUAGE plpgsql AS $$
BEGIN
    PERFORM set_config(ordering.order_placing_key(NEW.id), 'on', true);
    RETURN NEW;
END
$$;

COMMENT ON FUNCTION ordering.mark_order_placing() IS 'Flow audit 2026-12-03 §6.2: marks, for the inserting transaction only, the order it places, so tg_order_line_frozen lets that transaction write the order''s lines.';

CREATE TRIGGER tg_order_placing AFTER INSERT ON ordering.customer_order
    FOR EACH ROW EXECUTE FUNCTION ordering.mark_order_placing();

CREATE FUNCTION ordering.check_order_line_frozen() RETURNS trigger
    LANGUAGE plpgsql AS $$
DECLARE
    the_order uuid := CASE WHEN TG_OP = 'INSERT' THEN NEW.order_id ELSE OLD.order_id END;
    order_status text;
BEGIN
    IF TG_OP = 'UPDATE'
       AND NEW.order_id IS NOT DISTINCT FROM OLD.order_id
       AND NEW.sku IS NOT DISTINCT FROM OLD.sku
       AND NEW.quantity IS NOT DISTINCT FROM OLD.quantity
       AND NEW.unit_price IS NOT DISTINCT FROM OLD.unit_price
       AND NEW.currency IS NOT DISTINCT FROM OLD.currency
       AND NEW.cartons IS NOT DISTINCT FROM OLD.cartons
       AND NEW.units_per_carton IS NOT DISTINCT FROM OLD.units_per_carton
       AND NEW.uom_conversion_id IS NOT DISTINCT FROM OLD.uom_conversion_id
       AND NEW.tax_rate IS NOT DISTINCT FROM OLD.tax_rate
       AND NEW.tax_amount IS NOT DISTINCT FROM OLD.tax_amount
       AND NEW.batch_cartons IS NOT DISTINCT FROM OLD.batch_cartons
       AND NEW.shipping_surcharge_per_carton IS NOT DISTINCT FROM OLD.shipping_surcharge_per_carton
       AND NEW.requested_delivery_date IS NOT DISTINCT FROM OLD.requested_delivery_date THEN
        RETURN NEW;
    END IF;
    SELECT o.status::text INTO order_status FROM ordering.customer_order o WHERE o.id = the_order;
    IF NOT FOUND OR order_status = 'DRAFT' THEN
        RETURN CASE WHEN TG_OP = 'DELETE' THEN OLD ELSE NEW END;
    END IF;
    -- Not a DRAFT: only the transaction placing the order writes its lines.
    IF current_setting(ordering.order_placing_key(the_order), true) IS DISTINCT FROM 'on' THEN
        RAISE EXCEPTION 'tg_order_line_frozen: order % is %, its lines change only while it is a DRAFT (flow audit 2026-12-03 §6.2)',
                the_order, order_status
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_order_line_frozen';
    END IF;
    RETURN CASE WHEN TG_OP = 'DELETE' THEN OLD ELSE NEW END;
END
$$;

COMMENT ON FUNCTION ordering.check_order_line_frozen() IS 'Flow audit 2026-12-03 §6.2: an order''s lines are inserted, deleted or changed in their commercial columns only while the order is a DRAFT, or by the transaction placing it with them.';

CREATE TRIGGER tg_order_line_frozen BEFORE INSERT OR DELETE OR UPDATE ON ordering.order_line
    FOR EACH ROW EXECUTE FUNCTION ordering.check_order_line_frozen();
