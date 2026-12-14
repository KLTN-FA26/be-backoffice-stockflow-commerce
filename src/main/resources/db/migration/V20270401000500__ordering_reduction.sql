-- P7b - "giảm do bớt" (kltn-docs 17 §4.16 step 74, BR-41; 15 BR-37; P1a D3; TT-9).
--
-- A reduction takes cartons off the order that the customer will not receive: the missing cartons of a delivery with
-- exceptions whose card chose REDUCE. One row per reduction and one line per order line and batch, with the unit price
-- with VAT and the amount, so payment (P8) lowers the installments by exactly that (OrderReduced) and a reversal
-- (OrderReductionReversed) gives it back. A reduction is never deleted: a reversal records who, when and why, once.
--
-- Deviation from P1a D3 (said in the report): order_line and delivery_batch_line are not decremented here. The batch
-- lines are frozen once the contract is sent (tg_delivery_batch_line_draft), and the shipment that was delivered with
-- exceptions still carries the units on order_shipment_line - decrementing the order line as well would count them
-- twice. The reduction is the record that the order's "delivered in full" and its money read (P8/P9).

CREATE TABLE ordering.order_reduction (
    id               UUID          NOT NULL,
    order_id         UUID          NOT NULL,
    source           VARCHAR(16)   NOT NULL,
    source_id        UUID          NOT NULL,
    executed_by      UUID          NOT NULL,
    executed_at      TIMESTAMPTZ   NOT NULL,
    reverted_at      TIMESTAMPTZ,
    reverted_by      UUID,
    revert_reason    VARCHAR(1000),
    version          BIGINT        NOT NULL DEFAULT 0,
    created_at       TIMESTAMPTZ   NOT NULL DEFAULT now(),
    created_by       VARCHAR(100),
    last_modified_at TIMESTAMPTZ,
    last_modified_by VARCHAR(100),
    CONSTRAINT pk_order_reduction PRIMARY KEY (id),
    CONSTRAINT fk_order_reduction_order FOREIGN KEY (order_id) REFERENCES ordering.customer_order (id)
        ON DELETE RESTRICT,
    CONSTRAINT fk_order_reduction_executed_by FOREIGN KEY (executed_by) REFERENCES identity.app_user (id),
    CONSTRAINT fk_order_reduction_reverted_by FOREIGN KEY (reverted_by) REFERENCES identity.app_user (id),
    CONSTRAINT ck_order_reduction_source CHECK (source IN ('SHORTFALL_CARD', 'CLAIM')),
    CONSTRAINT ck_order_reduction_reverted CHECK ((reverted_at IS NULL) = (reverted_by IS NULL)
        AND (reverted_at IS NULL) = (revert_reason IS NULL)
        AND (revert_reason IS NULL OR btrim(revert_reason) <> '')
        AND (reverted_at IS NULL OR reverted_at >= executed_at))
);
-- One reduction in force per card (or claim); a reversed one may be followed by another.
CREATE UNIQUE INDEX ux_order_reduction_source_live ON ordering.order_reduction (source, source_id)
    WHERE reverted_at IS NULL;
CREATE INDEX ix_order_reduction_order ON ordering.order_reduction (order_id);

CREATE TABLE ordering.order_reduction_line (
    reduction_id      UUID           NOT NULL,
    order_line_id     UUID           NOT NULL,
    delivery_batch_id UUID,
    cartons           INTEGER        NOT NULL,
    unit_price_gross  NUMERIC(19, 4) NOT NULL,
    amount            NUMERIC(19, 4) NOT NULL,
    CONSTRAINT pk_order_reduction_line PRIMARY KEY (reduction_id, order_line_id),
    CONSTRAINT fk_order_reduction_line_reduction FOREIGN KEY (reduction_id) REFERENCES ordering.order_reduction (id)
        ON DELETE RESTRICT,
    CONSTRAINT fk_order_reduction_line_order_line FOREIGN KEY (order_line_id) REFERENCES ordering.order_line (id)
        ON DELETE RESTRICT,
    CONSTRAINT fk_order_reduction_line_batch FOREIGN KEY (delivery_batch_id) REFERENCES ordering.delivery_batch (id)
        ON DELETE RESTRICT,
    CONSTRAINT ck_order_reduction_line_amounts CHECK (cartons > 0 AND unit_price_gross >= 0 AND amount >= 0
        AND amount = round(cartons * unit_price_gross, 0))
);
CREATE TRIGGER tg_order_reduction_line_append_only BEFORE UPDATE OR DELETE ON ordering.order_reduction_line
    FOR EACH ROW EXECUTE FUNCTION platform.append_only();

-- Written once; only reverted, once. A card's reduction reduces the card's own order, an EXECUTED card naming it.
CREATE FUNCTION ordering.check_order_reduction() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'order reduction %: reductions are kept', OLD.id USING ERRCODE = 'check_violation';
    END IF;
    IF TG_OP = 'INSERT' THEN
        IF NEW.reverted_at IS NOT NULL THEN
            RAISE EXCEPTION 'order reduction %: it is made in force', NEW.id USING ERRCODE = 'check_violation';
        END IF;
        IF NEW.source = 'SHORTFALL_CARD' AND NOT EXISTS (
                SELECT 1 FROM ordering.delivery_shortfall_card c
                 WHERE c.id = NEW.source_id AND c.order_id = NEW.order_id AND c.status = 'ANSWERED'
                   AND c.choice = 'REDUCE') THEN
            RAISE EXCEPTION 'order reduction %: it carries out a shortfall card of its order that chose REDUCE',
                NEW.id USING ERRCODE = 'check_violation';
        END IF;
        RETURN NEW;
    END IF;
    IF NEW.order_id <> OLD.order_id OR NEW.source <> OLD.source OR NEW.source_id <> OLD.source_id
        OR NEW.executed_by <> OLD.executed_by OR NEW.executed_at <> OLD.executed_at
        OR (OLD.reverted_at IS NOT NULL AND (NEW.reverted_at IS DISTINCT FROM OLD.reverted_at
            OR NEW.reverted_by IS DISTINCT FROM OLD.reverted_by OR NEW.revert_reason IS DISTINCT FROM OLD.revert_reason))
    THEN
        RAISE EXCEPTION 'order reduction %: written once, reverted once', OLD.id USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER tg_order_reduction BEFORE INSERT OR UPDATE OR DELETE ON ordering.order_reduction
    FOR EACH ROW EXECUTE FUNCTION ordering.check_order_reduction();

ALTER TABLE ordering.delivery_shortfall_card
    ADD CONSTRAINT fk_delivery_shortfall_card_reduction FOREIGN KEY (reduction_id)
        REFERENCES ordering.order_reduction (id) ON DELETE RESTRICT;
