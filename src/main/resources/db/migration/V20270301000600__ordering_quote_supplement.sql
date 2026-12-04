-- =============================================================================
-- Supplementary quotes (flow audit 2026-12-03 §6, step 6; decisions Q5, Q6, Q7, Q14). Module: order.
--
-- A customer who wants more after a quote became an order does not get a second order: Sales draw up a supplementary
-- quote for that order ("QT-...-BS1"), the customer accepts it like any quote, and the order is amended in the same
-- transaction. While nobody signed the order's contract, this is the only way to change what was accepted
-- (tg_order_line_frozen, V20270301000500).
--
--   quote.kind               STANDARD, or SUPPLEMENT for a quote amending an order
--   quote.base_quote_id      the converted quote the supplement continues (its number is the base's plus -BSn)
--   quote.amends_order_id    the order it amends; once the supplement is applied it is also its converted_order_id,
--                            so uk_quote_converted_order now holds for standard quotes only
--   quote.supplement_no      n in -BSn, 1.. per base quote
--
-- A supplement's lines are the WHOLE order after the change: KEEP for an order line left alone, CHANGE for one whose
-- cartons or price change, ADD for a new SKU. Holding the whole order (rather than only the differences) is what lets
-- every rule of an offer - the derived shipping fee, the delivery batches, the freight estimate, tg_quote_send_ready -
-- run unchanged on the order the customer will have. A line the supplement removes is a quote_line_removal row.
--   quote_line.line_role             NULL on a standard quote; KEEP, CHANGE or ADD on a supplement
--   quote_line.amends_order_line_id  the order line a KEEP / CHANGE line continues (SET NULL if that line goes later)
--   quote_line.cartons_before        cartons of that order line when the supplement was drawn up
--   quote_line.unit_price_before     its unit price then
--
-- At most one live supplement (DRAFT, SENT, CHANGES_REQUESTED, ACCEPTED) per order: uk_quote_supplement_live.
-- =============================================================================

ALTER TABLE ordering.quote
    ADD COLUMN kind            character varying(16) NOT NULL DEFAULT 'STANDARD',
    ADD COLUMN base_quote_id   uuid,
    ADD COLUMN amends_order_id uuid,
    ADD COLUMN supplement_no   integer;

ALTER TABLE ordering.quote
    ADD CONSTRAINT fk_quote_base_quote FOREIGN KEY (base_quote_id) REFERENCES ordering.quote (id),
    ADD CONSTRAINT fk_quote_amends_order FOREIGN KEY (amends_order_id) REFERENCES ordering.customer_order (id),
    ADD CONSTRAINT ck_quote_kind CHECK (kind IN ('STANDARD', 'SUPPLEMENT')),
    ADD CONSTRAINT ck_quote_supplement_shape CHECK (
        (kind = 'STANDARD' AND base_quote_id IS NULL AND amends_order_id IS NULL AND supplement_no IS NULL)
        OR (kind = 'SUPPLEMENT' AND base_quote_id IS NOT NULL AND amends_order_id IS NOT NULL
            AND supplement_no BETWEEN 1 AND 99 AND base_quote_id <> id)),
    -- A supplement converts into the order it amends and no other.
    ADD CONSTRAINT ck_quote_supplement_converted CHECK (
        kind = 'STANDARD' OR converted_order_id IS NULL OR converted_order_id = amends_order_id);

COMMENT ON COLUMN ordering.quote.kind IS 'Flow audit 2026-12-03 §6: STANDARD, or SUPPLEMENT for a quote amending the order amends_order_id';
COMMENT ON COLUMN ordering.quote.base_quote_id IS 'Flow audit 2026-12-03 §6: the converted standard quote a supplement continues';
COMMENT ON COLUMN ordering.quote.amends_order_id IS 'Flow audit 2026-12-03 §6: the order a supplement amends';
COMMENT ON COLUMN ordering.quote.supplement_no IS 'Flow audit 2026-12-03 §6: n of the -BSn suffix, per base quote';

-- One order per standard quote, as before; the supplements of that order name it too.
ALTER TABLE ordering.quote DROP CONSTRAINT uk_quote_converted_order;
CREATE UNIQUE INDEX uk_quote_converted_order ON ordering.quote (converted_order_id)
    WHERE kind = 'STANDARD' AND converted_order_id IS NOT NULL;
CREATE UNIQUE INDEX uk_quote_supplement_no ON ordering.quote (base_quote_id, supplement_no)
    WHERE kind = 'SUPPLEMENT';
CREATE UNIQUE INDEX uk_quote_supplement_live ON ordering.quote (amends_order_id)
    WHERE kind = 'SUPPLEMENT' AND status IN ('DRAFT', 'SENT', 'CHANGES_REQUESTED', 'ACCEPTED');

-- A supplement continues a converted standard quote of the same customer and project, for the order it became.
CREATE FUNCTION ordering.check_quote_supplement() RETURNS trigger
    LANGUAGE plpgsql AS $$
DECLARE
    base RECORD;
BEGIN
    IF NEW.kind <> 'SUPPLEMENT' THEN
        RETURN NEW;
    END IF;
    SELECT q.kind, q.status, q.customer_id, q.project_id, q.converted_order_id INTO base
      FROM ordering.quote q WHERE q.id = NEW.base_quote_id;
    IF NOT FOUND OR base.kind <> 'STANDARD' OR base.status <> 'CONVERTED'
       OR base.converted_order_id IS DISTINCT FROM NEW.amends_order_id
       OR base.customer_id <> NEW.customer_id
       OR base.project_id IS DISTINCT FROM NEW.project_id THEN
        RAISE EXCEPTION 'tg_quote_supplement: quote % continues a converted standard quote of the same customer and project, for the order it became (flow audit 2026-12-03 §6)',
                NEW.quote_number
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_supplement';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_quote_supplement BEFORE INSERT OR UPDATE OF kind, base_quote_id, amends_order_id, customer_id, project_id
    ON ordering.quote FOR EACH ROW EXECUTE FUNCTION ordering.check_quote_supplement();

ALTER TABLE ordering.quote_line
    ADD COLUMN line_role            character varying(8),
    ADD COLUMN amends_order_line_id uuid,
    ADD COLUMN cartons_before       integer,
    ADD COLUMN unit_price_before    numeric(19,4);

ALTER TABLE ordering.quote_line
    ADD CONSTRAINT fk_quote_line_amends_order_line FOREIGN KEY (amends_order_line_id)
        REFERENCES ordering.order_line (id) ON DELETE SET NULL,
    ADD CONSTRAINT ck_quote_line_role CHECK (line_role IS NULL OR line_role IN ('KEEP', 'CHANGE', 'ADD')),
    ADD CONSTRAINT ck_quote_line_role_shape CHECK (
        ((line_role IS NULL OR line_role = 'ADD')
            AND amends_order_line_id IS NULL AND cartons_before IS NULL AND unit_price_before IS NULL)
        OR (line_role IN ('KEEP', 'CHANGE') AND sku IS NOT NULL
            AND cartons_before IS NOT NULL AND cartons_before > 0
            AND unit_price_before IS NOT NULL AND unit_price_before >= 0)),
    -- A KEEP line is the order line as it is: its cartons are the ones it had.
    ADD CONSTRAINT ck_quote_line_keep CHECK (line_role IS DISTINCT FROM 'KEEP' OR cartons = cartons_before);

COMMENT ON COLUMN ordering.quote_line.line_role IS 'Flow audit 2026-12-03 §6: on a supplement, KEEP (order line left alone), CHANGE or ADD; NULL on a standard quote';
COMMENT ON COLUMN ordering.quote_line.amends_order_line_id IS 'Flow audit 2026-12-03 §6: the order line a KEEP / CHANGE line continues';

CREATE TABLE ordering.quote_line_removal (
    id                uuid          NOT NULL,
    quote_id          uuid          NOT NULL,
    order_line_id     uuid,
    sku               character varying(64) NOT NULL,
    cartons_before    integer       NOT NULL,
    unit_price_before numeric(19,4) NOT NULL,
    created_at        timestamp with time zone NOT NULL DEFAULT now(),
    CONSTRAINT pk_quote_line_removal PRIMARY KEY (id),
    CONSTRAINT fk_quote_line_removal_quote FOREIGN KEY (quote_id) REFERENCES ordering.quote (id) ON DELETE CASCADE,
    CONSTRAINT fk_quote_line_removal_order_line FOREIGN KEY (order_line_id)
        REFERENCES ordering.order_line (id) ON DELETE SET NULL,
    CONSTRAINT fk_quote_line_removal_sku FOREIGN KEY (sku) REFERENCES product.customer_skus (sku) ON DELETE RESTRICT,
    CONSTRAINT ck_quote_line_removal_values CHECK (cartons_before > 0 AND unit_price_before >= 0),
    CONSTRAINT uk_quote_line_removal UNIQUE (quote_id, sku)
);

CREATE INDEX ix_quote_line_removal_order_line ON ordering.quote_line_removal (order_line_id)
    WHERE order_line_id IS NOT NULL;
CREATE INDEX ix_quote_line_amends_order_line ON ordering.quote_line (amends_order_line_id)
    WHERE amends_order_line_id IS NOT NULL;

COMMENT ON TABLE ordering.quote_line_removal IS 'Flow audit 2026-12-03 §6: an order line a supplementary quote removes, as it was when the supplement was drawn up.';

-- A supplement's lines have roles and a standard quote's do not; a removed SKU is not also a line of the quote; only a
-- supplement removes. Deferred: a quote is written with its lines in one transaction, in whichever order Hibernate
-- flushes them.
CREATE FUNCTION ordering.check_quote_line_role() RETURNS trigger
    LANGUAGE plpgsql AS $$
DECLARE
    the_quote  uuid := CASE WHEN TG_OP = 'DELETE' THEN OLD.quote_id ELSE NEW.quote_id END;
    the_kind   text;
    the_number text;
BEGIN
    SELECT q.kind, q.quote_number INTO the_kind, the_number FROM ordering.quote q WHERE q.id = the_quote;
    IF NOT FOUND THEN
        RETURN NULL;
    END IF;
    IF the_kind = 'STANDARD' AND (
           EXISTS (SELECT 1 FROM ordering.quote_line l WHERE l.quote_id = the_quote AND l.line_role IS NOT NULL)
           OR EXISTS (SELECT 1 FROM ordering.quote_line_removal r WHERE r.quote_id = the_quote)) THEN
        RAISE EXCEPTION 'tg_quote_line_role: quote % is a standard quote; only a supplement has line roles and removals',
                the_number USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_line_role';
    END IF;
    IF the_kind = 'SUPPLEMENT' AND EXISTS (
           SELECT 1 FROM ordering.quote_line l WHERE l.quote_id = the_quote AND l.line_role IS NULL) THEN
        RAISE EXCEPTION 'tg_quote_line_role: every line of supplement % is KEEP, CHANGE or ADD', the_number
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_line_role';
    END IF;
    IF EXISTS (SELECT 1 FROM ordering.quote_line l
                 JOIN ordering.quote_line_removal r ON r.quote_id = l.quote_id AND upper(r.sku) = upper(l.sku)
                WHERE l.quote_id = the_quote) THEN
        RAISE EXCEPTION 'tg_quote_line_role: supplement % both keeps and removes a SKU', the_number
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_line_role';
    END IF;
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER tg_quote_line_role AFTER INSERT OR UPDATE ON ordering.quote_line
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ordering.check_quote_line_role();
CREATE CONSTRAINT TRIGGER tg_quote_line_removal AFTER INSERT OR UPDATE ON ordering.quote_line_removal
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ordering.check_quote_line_role();
