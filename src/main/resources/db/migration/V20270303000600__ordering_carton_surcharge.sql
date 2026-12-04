-- =============================================================================
-- A surcharge per carton with a reason the customer reads (pricing plan 2026-12-03 section 4; owner decision Q5).
-- Modules: order, invoicing.
--
-- Sales may put a surcharge on a carton line - double packing against damp, a label the customer asked for - with the
-- reason the customer reads. No approval: it only raises what the customer pays (Q5).
--
--   quote_line.carton_surcharge_per_carton  whole VND above 0, at most 10 000 000, carton lines only
--   quote_line.carton_surcharge_reason      what the customer reads, 1 to 200 characters; there exactly with an amount
--   order_line (the same two)               copied at conversion and by a supplementary quote, frozen with the line
--
-- The money is a fee line of kind CARTON_SURCHARGE per surcharged SKU - surcharge x cartons - on the quote and on the
-- order, so it reaches the contract, the installments and the invoices as the plate fee does. Its VAT is the goods
-- line's own rate and class: a surcharge is part of the taxable price of the goods it is charged on (Luat thue GTGT
-- 48/2024/QH15, art. 7.2). Stated twice:
--   - the aggregate (Quote.Offer, Order) derives the fee from the lines and refuses one typed beside them;
--   - check_quote_carton_surcharges / check_order_carton_surcharges, deferred to the commit: for each SKU, the fee is
--     there exactly when a line of it is surcharged, its amount is the sum of surcharge x cartons over those lines, and
--     its rate (and on a quote its class) the line's.
--
-- An e-invoice carries the surcharge of each delivery's cartons as a FEE line naming its SKU (D133, interim: per carton
-- delivered, at the goods' rate of the day). No row exists before this file: nothing to backfill.
-- =============================================================================

ALTER TABLE ordering.quote_line
    ADD COLUMN carton_surcharge_per_carton NUMERIC(19,4),
    ADD COLUMN carton_surcharge_reason     VARCHAR(200),
    ADD CONSTRAINT ck_quote_line_carton_surcharge CHECK (
        (carton_surcharge_per_carton IS NULL) = (carton_surcharge_reason IS NULL)
        AND (carton_surcharge_per_carton IS NULL OR (cartons IS NOT NULL
            AND carton_surcharge_per_carton > 0 AND carton_surcharge_per_carton <= 10000000
            AND carton_surcharge_per_carton = trunc(carton_surcharge_per_carton)
            AND btrim(carton_surcharge_reason) <> '' AND carton_surcharge_reason = btrim(carton_surcharge_reason))));

ALTER TABLE ordering.order_line
    ADD COLUMN carton_surcharge_per_carton NUMERIC(19,4),
    ADD COLUMN carton_surcharge_reason     VARCHAR(200),
    ADD CONSTRAINT ck_order_line_carton_surcharge CHECK (
        (carton_surcharge_per_carton IS NULL) = (carton_surcharge_reason IS NULL)
        AND (carton_surcharge_per_carton IS NULL OR (cartons IS NOT NULL
            AND carton_surcharge_per_carton > 0 AND carton_surcharge_per_carton <= 10000000
            AND carton_surcharge_per_carton = trunc(carton_surcharge_per_carton)
            AND btrim(carton_surcharge_reason) <> '' AND carton_surcharge_reason = btrim(carton_surcharge_reason))));

COMMENT ON COLUMN ordering.quote_line.carton_surcharge_per_carton IS 'Pricing plan 2026-12-03 section 4: a surcharge per carton Sales set, whole VND 1..10 000 000, with the reason the customer reads; the quote''s CARTON_SURCHARGE fee line of the SKU is surcharge x cartons, at the line''s VAT.';
COMMENT ON COLUMN ordering.quote_line.carton_surcharge_reason IS 'Why the cartons carry a surcharge, as the customer reads it; with the amount only.';
COMMENT ON COLUMN ordering.order_line.carton_surcharge_per_carton IS 'Pricing plan 2026-12-03 section 4: the surcharge per carton accepted on the quote, copied at conversion; the order''s CARTON_SURCHARGE fee line of the SKU is surcharge x cartons.';
COMMENT ON COLUMN ordering.order_line.carton_surcharge_reason IS 'The reason accepted with it.';

-- The fee kinds: CARTON_SURCHARGE names its SKU, as a plate fee does, and is above 0 with its amount always known.
ALTER TABLE ordering.quote_fee_line
    DROP CONSTRAINT ck_quote_fee_line_kind,
    DROP CONSTRAINT ck_quote_fee_line_sku,
    DROP CONSTRAINT ck_quote_fee_line_amount,
    ADD CONSTRAINT ck_quote_fee_line_kind CHECK (kind IN ('PLATE_FEE', 'SHIPPING_FEE', 'CARTON_SURCHARGE')),
    ADD CONSTRAINT ck_quote_fee_line_sku CHECK ((kind IN ('PLATE_FEE', 'CARTON_SURCHARGE')) = (sku IS NOT NULL)),
    ADD CONSTRAINT ck_quote_fee_line_amount CHECK ((kind = 'PLATE_FEE' OR amount IS NOT NULL)
        AND (amount IS NULL OR (amount >= 0 AND amount = trunc(amount) AND (kind = 'PLATE_FEE' OR amount > 0))));

ALTER TABLE ordering.order_fee_line
    DROP CONSTRAINT ck_order_fee_line_kind,
    DROP CONSTRAINT ck_order_fee_line_sku,
    ADD CONSTRAINT ck_order_fee_line_kind CHECK (kind IN ('PLATE_FEE', 'SHIPPING_FEE', 'CARTON_SURCHARGE')),
    ADD CONSTRAINT ck_order_fee_line_sku CHECK ((kind IN ('PLATE_FEE', 'CARTON_SURCHARGE')) = (sku IS NOT NULL));

-- ---- the fee is the lines', checked at the commit -------------------------------------------------------------------

CREATE FUNCTION ordering.check_quote_carton_surcharges() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    target UUID := CASE WHEN TG_OP = 'DELETE' THEN OLD.quote_id ELSE NEW.quote_id END;
    broken TEXT;
BEGIN
    WITH owed AS (
        SELECT l.sku, sum(l.carton_surcharge_per_carton * l.cartons) AS amount,
               min(l.tax_class) AS tax_class, min(l.tax_rate) AS tax_rate,
               count(DISTINCT coalesce(l.tax_rate::text, '-')) AS rates
          FROM ordering.quote_line l
         WHERE l.quote_id = target AND l.carton_surcharge_per_carton IS NOT NULL
         GROUP BY l.sku
    ), charged AS (
        SELECT f.sku, sum(f.amount) AS amount, min(f.tax_class) AS tax_class, min(f.tax_rate) AS tax_rate,
               count(*) AS lines
          FROM ordering.quote_fee_line f
         WHERE f.quote_id = target AND f.kind = 'CARTON_SURCHARGE'
         GROUP BY f.sku
    )
    SELECT coalesce(o.sku, c.sku) INTO broken
      FROM owed o FULL JOIN charged c ON c.sku = o.sku
     WHERE o.sku IS NULL OR c.sku IS NULL OR c.lines <> 1 OR o.rates <> 1
        OR c.amount IS DISTINCT FROM o.amount
        OR c.tax_rate IS DISTINCT FROM o.tax_rate OR c.tax_class IS DISTINCT FROM o.tax_class
     LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'ck_quote_carton_surcharges: quote % SKU %: one CARTON_SURCHARGE fee line per surcharged SKU, surcharge x cartons, at the line''s VAT',
            target, broken USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END $$;

COMMENT ON FUNCTION ordering.check_quote_carton_surcharges() IS 'Pricing plan 2026-12-03 section 4: a quote''s CARTON_SURCHARGE fee lines are its lines'' surcharges - one per surcharged SKU, surcharge x cartons, at the line''s class and rate (Quote.Offer says it first).';

CREATE CONSTRAINT TRIGGER tg_quote_line_carton_surcharges AFTER INSERT OR UPDATE OR DELETE ON ordering.quote_line
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ordering.check_quote_carton_surcharges();
CREATE CONSTRAINT TRIGGER tg_quote_fee_line_carton_surcharges AFTER INSERT OR UPDATE OR DELETE
    ON ordering.quote_fee_line
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ordering.check_quote_carton_surcharges();

CREATE FUNCTION ordering.check_order_carton_surcharges() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    target UUID := CASE WHEN TG_OP = 'DELETE' THEN OLD.order_id ELSE NEW.order_id END;
    broken TEXT;
BEGIN
    WITH owed AS (
        SELECT l.sku, sum(l.carton_surcharge_per_carton * l.cartons) AS amount, min(l.tax_rate) AS tax_rate,
               count(DISTINCT coalesce(l.tax_rate::text, '-')) AS rates
          FROM ordering.order_line l
         WHERE l.order_id = target AND l.carton_surcharge_per_carton IS NOT NULL
         GROUP BY l.sku
    ), charged AS (
        SELECT f.sku, sum(f.amount) AS amount, min(f.tax_rate) AS tax_rate, count(*) AS lines
          FROM ordering.order_fee_line f
         WHERE f.order_id = target AND f.kind = 'CARTON_SURCHARGE'
         GROUP BY f.sku
    )
    SELECT coalesce(o.sku, c.sku) INTO broken
      FROM owed o FULL JOIN charged c ON c.sku = o.sku
     WHERE o.sku IS NULL OR c.sku IS NULL OR c.lines <> 1 OR o.rates <> 1
        OR c.amount IS DISTINCT FROM o.amount OR c.tax_rate IS DISTINCT FROM coalesce(o.tax_rate, 0)
     LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'ck_order_carton_surcharges: order % SKU %: one CARTON_SURCHARGE fee line per surcharged SKU, surcharge x cartons, at the line''s VAT',
            target, broken USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END $$;

COMMENT ON FUNCTION ordering.check_order_carton_surcharges() IS 'Pricing plan 2026-12-03 section 4: an order''s CARTON_SURCHARGE fee lines are its lines'' surcharges - one per surcharged SKU, surcharge x cartons, at the line''s rate (Order says it first).';

CREATE CONSTRAINT TRIGGER tg_order_line_carton_surcharges AFTER INSERT OR UPDATE OR DELETE ON ordering.order_line
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ordering.check_order_carton_surcharges();
CREATE CONSTRAINT TRIGGER tg_order_fee_line_carton_surcharges AFTER INSERT OR UPDATE OR DELETE
    ON ordering.order_fee_line
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ordering.check_order_carton_surcharges();

-- ---- an order line's surcharge is frozen with it (V20270301000700's rule, two columns more) -------------------------

CREATE OR REPLACE FUNCTION ordering.check_order_line_frozen() RETURNS trigger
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
       AND NEW.carton_surcharge_per_carton IS NOT DISTINCT FROM OLD.carton_surcharge_per_carton
       AND NEW.carton_surcharge_reason IS NOT DISTINCT FROM OLD.carton_surcharge_reason
       AND NEW.requested_delivery_date IS NOT DISTINCT FROM OLD.requested_delivery_date THEN
        RETURN NEW;
    END IF;
    SELECT o.status::text INTO order_status FROM ordering.customer_order o WHERE o.id = the_order;
    IF NOT FOUND OR order_status = 'DRAFT' THEN
        RETURN CASE WHEN TG_OP = 'DELETE' THEN OLD ELSE NEW END;
    END IF;
    -- Not a DRAFT: only the transaction placing the order writes its lines, or the one applying a supplementary quote
    -- to it while its contract waits for the customer (the order goes back to DRAFT in the same transaction).
    IF current_setting(ordering.order_placing_key(the_order), true) IS NOT DISTINCT FROM 'on' THEN
        RETURN CASE WHEN TG_OP = 'DELETE' THEN OLD ELSE NEW END;
    END IF;
    IF order_status = 'PENDING_CONTRACT'
       AND current_setting(ordering.order_amending_key(the_order), true) IS NOT DISTINCT FROM 'on' THEN
        RETURN CASE WHEN TG_OP = 'DELETE' THEN OLD ELSE NEW END;
    END IF;
    RAISE EXCEPTION 'tg_order_line_frozen: order % is %, its lines change only while it is a DRAFT (flow audit 2026-12-03 §6.2)',
            the_order, order_status
        USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_order_line_frozen';
END
$$;

COMMENT ON FUNCTION ordering.check_order_line_frozen() IS 'Flow audit 2026-12-03 §6.2, §6.4 (pricing plan section 4: the surcharge per carton too): an order''s lines are inserted, deleted or changed in their commercial columns only while the order is a DRAFT, by the transaction placing it with them, or by the one applying a supplementary quote to it (order_amendment).';

-- ---- invoicing: a delivery's invoice carries its cartons' surcharge as a fee line naming the SKU (D133, interim) ----

ALTER TABLE invoicing.einvoice_line
    DROP CONSTRAINT ck_einvoice_line_subject,
    ADD CONSTRAINT ck_einvoice_line_subject CHECK (
        ((kind = 'GOODS' AND fee_kind IS NULL AND order_line_id IS NOT NULL AND sku IS NOT NULL)
         OR (kind = 'FEE' AND fee_kind IN ('PLATE_FEE', 'SHIPPING_FEE', 'ADDRESS_CHANGE_FEE', 'REDELIVERY_FEE',
                                           'CARTON_SURCHARGE')
             AND order_line_id IS NULL AND units_per_carton IS NULL
             AND (fee_kind NOT IN ('ADDRESS_CHANGE_FEE', 'REDELIVERY_FEE') OR sku IS NULL)
             AND (fee_kind <> 'CARTON_SURCHARGE' OR sku IS NOT NULL))
         OR (kind = 'NOTE' AND fee_kind IS NULL AND order_line_id IS NULL AND sku IS NULL
             AND units_per_carton IS NULL AND quantity = 1 AND unit_price = 0 AND tax_rate = 0))
        AND (fee_kind IS NOT DISTINCT FROM 'REDELIVERY_FEE') = (delivery_failure_case_id IS NOT NULL));

-- ---- one carton surcharge fee line per SKU, as one plate fee per SKU ----------------------------------------------

CREATE UNIQUE INDEX uk_quote_fee_line_carton_surcharge ON ordering.quote_fee_line (quote_id, sku)
    WHERE kind = 'CARTON_SURCHARGE';
CREATE UNIQUE INDEX uk_order_fee_line_carton_surcharge ON ordering.order_fee_line (order_id, sku)
    WHERE kind = 'CARTON_SURCHARGE';
