-- =============================================================================
-- The production handover (design 2026-12-22, section 7): the coordinator hands finished cartons over to the warehouse,
-- which counts them in.
--
-- A handover is a DRAFT goods receipt that says how many cartons of each production order line were handed over. The
-- figures are kept here, beside the receipts a production order already registers, so the order module can tell what is
-- awaited without reading procurement. They are written once: a wrong handover is cancelled and made again.
--
-- What a line has given away (production_line_committed_cartons): a draft handover counts for what was handed over,
-- however far its count has come; every other receipt not cancelled counts for what was counted. Both kinds of draft
-- share the line's cartons while receipts may still be started without a handover.
-- =============================================================================

CREATE TABLE ordering.production_order_receipt_line (
    goods_receipt_id         UUID    NOT NULL,
    production_order_line_id UUID    NOT NULL,
    cartons                  INTEGER NOT NULL,
    CONSTRAINT pk_production_order_receipt_line PRIMARY KEY (goods_receipt_id, production_order_line_id),
    CONSTRAINT ck_production_order_receipt_line_cartons CHECK (cartons > 0),
    CONSTRAINT fk_production_order_receipt_line_receipt FOREIGN KEY (goods_receipt_id)
        REFERENCES ordering.production_order_receipt (goods_receipt_id) ON DELETE RESTRICT,
    CONSTRAINT fk_production_order_receipt_line_line FOREIGN KEY (production_order_line_id)
        REFERENCES ordering.production_order_line (id) ON DELETE RESTRICT
);
CREATE INDEX ix_production_order_receipt_line_line
    ON ordering.production_order_receipt_line (production_order_line_id);
COMMENT ON TABLE ordering.production_order_receipt_line IS
    'Cartons of a production order line handed over to the warehouse with a goods receipt. Written once with the draft; the most the warehouse counts on it. A receipt without rows was started without a handover.';

CREATE FUNCTION ordering.production_line_committed_cartons(p_line UUID) RETURNS INTEGER
    LANGUAGE sql STABLE AS $$
    SELECT (COALESCE((SELECT SUM(g.received_qty)
                        FROM procurement.goods_receipt_lines g
                        JOIN procurement.goods_receipts r ON r.id = g.receipt_id
                       WHERE g.production_order_line_id = l.id AND r.status <> 'CANCELLED'
                         AND NOT (r.status = 'DRAFT'
                                  AND EXISTS (SELECT 1 FROM ordering.production_order_receipt_line h
                                               WHERE h.goods_receipt_id = r.id))), 0) / l.units_per_carton
          + COALESCE((SELECT SUM(h.cartons)
                        FROM ordering.production_order_receipt_line h
                        JOIN procurement.goods_receipts r ON r.id = h.goods_receipt_id
                       WHERE h.production_order_line_id = l.id AND r.status = 'DRAFT'), 0))::INTEGER
      FROM ordering.production_order_line l
     WHERE l.id = p_line
$$;
COMMENT ON FUNCTION ordering.production_line_committed_cartons(UUID) IS
    'Cartons of a production order line on its receipts not cancelled: handed over on a draft handover, counted on any other.';

CREATE FUNCTION ordering.check_production_order_receipt_line() RETURNS trigger
    LANGUAGE plpgsql AS $$
DECLARE
    receipt   RECORD;
    line      RECORD;
    committed INTEGER;
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'cartons handed over are not changed: cancel the receipt and hand over again'
            USING ERRCODE = 'check_violation';
    END IF;
    SELECT r.production_order_id, r.receipt_number, r.status INTO receipt
      FROM ordering.production_order_receipt r WHERE r.goods_receipt_id = NEW.goods_receipt_id;
    IF receipt.status IS DISTINCT FROM 'DRAFT' THEN
        RAISE EXCEPTION 'receipt %: cartons are handed over with a draft', receipt.receipt_number
            USING ERRCODE = 'check_violation';
    END IF;
    -- Two handovers of one line wait here, and the count below is taken after the wait.
    SELECT l.production_order_id, l.cartons, l.sku INTO line
      FROM ordering.production_order_line l WHERE l.id = NEW.production_order_line_id FOR UPDATE;
    IF line.production_order_id IS DISTINCT FROM receipt.production_order_id THEN
        RAISE EXCEPTION 'receipt %: the line handed over is another production order''s', receipt.receipt_number
            USING ERRCODE = 'check_violation';
    END IF;
    IF EXISTS (SELECT 1 FROM procurement.goods_receipt_lines g WHERE g.receipt_id = NEW.goods_receipt_id) THEN
        RAISE EXCEPTION 'receipt %: counting has started, nothing more is handed over on it', receipt.receipt_number
            USING ERRCODE = 'check_violation';
    END IF;
    committed := ordering.production_line_committed_cartons(NEW.production_order_line_id);
    IF committed > line.cartons THEN
        RAISE EXCEPTION 'receipt % line %: % carton(s) handed over or counted, % ordered', receipt.receipt_number,
            line.sku, committed, line.cartons USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END
$$;

CREATE TRIGGER tg_production_order_receipt_line
    AFTER INSERT OR UPDATE OR DELETE ON ordering.production_order_receipt_line
    FOR EACH ROW EXECUTE FUNCTION ordering.check_production_order_receipt_line();

-- The count of a receipt: within what the line orders (03 BR-02), and on a handover within what was handed over.
CREATE OR REPLACE FUNCTION procurement.check_production_receipt_cartons() RETURNS trigger
    LANGUAGE plpgsql AS $$
DECLARE
    line        RECORD;
    committed   INTEGER;
    handed_over INTEGER;
BEGIN
    SELECT l.cartons, l.units_per_carton, l.sku, p.code INTO line
      FROM ordering.production_order_line l
      JOIN ordering.production_order p ON p.id = l.production_order_id
     WHERE l.id = NEW.production_order_line_id;
    IF NOT FOUND THEN
        RETURN NULL;
    END IF;
    IF EXISTS (SELECT 1 FROM ordering.production_order_receipt_line h WHERE h.goods_receipt_id = NEW.receipt_id) THEN
        SELECT h.cartons INTO handed_over FROM ordering.production_order_receipt_line h
         WHERE h.goods_receipt_id = NEW.receipt_id AND h.production_order_line_id = NEW.production_order_line_id;
        IF NEW.received_qty > COALESCE(handed_over, 0) * line.units_per_carton THEN
            RAISE EXCEPTION 'production order % line %: % carton(s) counted, % handed over', line.code, line.sku,
                trunc(NEW.received_qty / line.units_per_carton), COALESCE(handed_over, 0)
                USING ERRCODE = 'check_violation';
        END IF;
    END IF;
    committed := ordering.production_line_committed_cartons(NEW.production_order_line_id);
    IF committed > line.cartons THEN
        RAISE EXCEPTION 'production order % line %: % carton(s) on receipts not cancelled, % ordered (03 BR-02)',
            line.code, line.sku, committed, line.cartons USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END
$$;
