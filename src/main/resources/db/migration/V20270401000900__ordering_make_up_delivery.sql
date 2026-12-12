-- =============================================================================
-- P7c - the make-up delivery of a "Giao thiếu N thùng" card (kltn-docs 17 §4.16 steps 71-74, §4.13 step 54a, BR-41;
-- GT-12, GT-20). Modules: ordering, fulfillment.
--
-- Sales carry out a card that chose MAKE_UP_WITH_NEXT_BATCH or MAKE_UP_SEPARATE: the missing cartons are owed again on
-- the order (V20270401000800, made_up_cartons) and become a make-up delivery of the card's OLD batch, carried out by the
-- machinery the failure-case redelivery already uses (WF-05 / D58: holds of its own, a release alone or with the next
-- batch, a second pick of the batch, the carton check, a load plan, the handover):
--
--   1. delivery_shortfall_card: make_up_warehouse_id (where the cartons ship from - the order's shipping warehouse),
--      make_up_travels_with_batch_id (the batch it is released with - the one chosen, or the next still unreleased when
--      that one was released meanwhile, step 72; null: on its own), make_up_released_at / _by (the warehouse
--      manager's release), make_up_switched_to_separate (owner 12/12/2026: chosen with the next batch, no batch
--      left unreleased at the execution - carried out on its own, and the card says so), make_up_shipment_id (the order shipment, named at its handover - P7b's column). Written once
--      each; the batch ridden with is a later batch of the card's order.
--   2. delivery_shortfall_card_hold: the stock held for a make-up - from the SKU's stock at the shipping warehouse,
--      topped up as goods are put away (the shortage path an order's batches take) - and, after the release, the
--      allocations that replaced those holds.
--   3. fulfillment.pick.make_up_card_id: the pick that picks a make-up - a second pick of the card's batch, as
--      redelivery_case_id is for a failure case's goods (never both); uk_fulfillment_pick_order_batch counts it.
-- =============================================================================

-- 1. --------------------------------------------------------------------------------------------------------------------
ALTER TABLE ordering.delivery_shortfall_card
    ADD COLUMN make_up_warehouse_id          uuid,
    ADD COLUMN make_up_travels_with_batch_id uuid,
    ADD COLUMN make_up_released_at           timestamptz,
    ADD COLUMN make_up_released_by           uuid,
    ADD COLUMN make_up_switched_to_separate  boolean NOT NULL DEFAULT FALSE,
    ADD COLUMN make_up_cancelled_at          timestamptz;
ALTER TABLE ordering.delivery_shortfall_card
    ADD CONSTRAINT fk_delivery_shortfall_card_make_up_warehouse FOREIGN KEY (make_up_warehouse_id)
        REFERENCES warehouse.warehouse (id) ON DELETE RESTRICT,
    ADD CONSTRAINT fk_delivery_shortfall_card_make_up_batch FOREIGN KEY (make_up_travels_with_batch_id)
        REFERENCES ordering.delivery_batch (id) ON DELETE RESTRICT,
    ADD CONSTRAINT fk_delivery_shortfall_card_make_up_released_by FOREIGN KEY (make_up_released_by)
        REFERENCES identity.app_user (id);

-- The make-ups carried out before this migration (P7b, unmerged: none outside a test) ship from the order's warehouse,
-- on their own.
UPDATE ordering.delivery_shortfall_card c
   SET make_up_warehouse_id = o.shipping_warehouse_id
  FROM ordering.customer_order o
 WHERE o.id = c.order_id AND c.status = 'EXECUTED' AND c.choice IN ('MAKE_UP_WITH_NEXT_BATCH', 'MAKE_UP_SEPARATE');

ALTER TABLE ordering.delivery_shortfall_card
    ADD CONSTRAINT ck_delivery_shortfall_card_make_up CHECK (
        (make_up_warehouse_id IS NOT NULL) = (status = 'EXECUTED' AND choice IN ('MAKE_UP_WITH_NEXT_BATCH',
                                                                                 'MAKE_UP_SEPARATE'))
        AND (make_up_travels_with_batch_id IS NULL OR (status = 'EXECUTED' AND choice = 'MAKE_UP_WITH_NEXT_BATCH'))
        AND (make_up_released_at IS NULL) = (make_up_released_by IS NULL)
        AND (make_up_released_at IS NULL OR make_up_warehouse_id IS NOT NULL)
        AND (make_up_released_at IS NULL OR make_up_released_at >= executed_at)
        AND (make_up_shipment_id IS NULL OR make_up_released_at IS NOT NULL)
        -- Owner 12/12/2026: "with the next batch" with no batch left unreleased is carried out on its own, and says so.
        AND (NOT make_up_switched_to_separate OR (status = 'EXECUTED' AND choice = 'MAKE_UP_WITH_NEXT_BATCH'
                                                   AND make_up_travels_with_batch_id IS NULL))
        AND (status <> 'EXECUTED' OR choice IS DISTINCT FROM 'MAKE_UP_WITH_NEXT_BATCH'
             OR make_up_travels_with_batch_id IS NOT NULL OR make_up_switched_to_separate)
        -- Owner 12/12/2026: a closure of the rest cancels a make-up not handed over - its cartons are reduced.
        AND (make_up_cancelled_at IS NULL OR (make_up_warehouse_id IS NOT NULL AND make_up_shipment_id IS NULL
                                              AND make_up_cancelled_at >= executed_at)));
COMMENT ON COLUMN ordering.delivery_shortfall_card.make_up_travels_with_batch_id IS
    'P7c: the later batch a make-up is released with (MAKE_UP_WITH_NEXT_BATCH); null for a make-up on its own.';

CREATE OR REPLACE FUNCTION ordering.check_delivery_shortfall_card() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    shipment RECORD;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'shortfall card %: cards are kept', OLD.code USING ERRCODE = 'check_violation';
    END IF;
    IF TG_OP = 'INSERT' THEN
        SELECT s.order_id, s.status, s.delivery_batch_id INTO shipment
          FROM ordering.order_shipment s WHERE s.id = NEW.shipment_id;
        IF NOT FOUND OR shipment.order_id <> NEW.order_id OR shipment.status <> 'DELIVERED_WITH_EXCEPTIONS'
            OR shipment.delivery_batch_id IS DISTINCT FROM NEW.delivery_batch_id THEN
            RAISE EXCEPTION 'shortfall card %: shipment % is not a delivery with exceptions of order %', NEW.code,
                NEW.shipment_id, NEW.order_id USING ERRCODE = 'check_violation';
        END IF;
        IF NEW.status NOT IN ('SENT', 'ANSWERED') OR NEW.executed_at IS NOT NULL OR NEW.closed_at IS NOT NULL THEN
            RAISE EXCEPTION 'shortfall card %: it is drawn up SENT, or ANSWERED under the threshold', NEW.code
                USING ERRCODE = 'check_violation';
        END IF;
        RETURN NEW;
    END IF;
    IF NEW.id <> OLD.id OR NEW.code <> OLD.code OR NEW.order_id <> OLD.order_id OR NEW.shipment_id <> OLD.shipment_id
        OR NEW.delivery_batch_id IS DISTINCT FROM OLD.delivery_batch_id OR NEW.delivered_on <> OLD.delivered_on
        OR NEW.shipment_cartons <> OLD.shipment_cartons OR NEW.missing_cartons <> OLD.missing_cartons
        OR NEW.threshold_percent IS DISTINCT FROM OLD.threshold_percent
        OR NEW.threshold_cartons IS DISTINCT FROM OLD.threshold_cartons
        OR NEW.above_threshold <> OLD.above_threshold OR NEW.legacy_contract <> OLD.legacy_contract
        OR NEW.choose_due_on <> OLD.choose_due_on THEN
        RAISE EXCEPTION 'shortfall card %: what it is about does not change', OLD.code USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.status IN ('EXECUTED', 'SUPERSEDED', 'EXPIRED') AND (NEW.status <> OLD.status
            OR NEW.choice IS DISTINCT FROM OLD.choice OR NEW.reduction_id IS DISTINCT FROM OLD.reduction_id
            OR NEW.executed_at IS DISTINCT FROM OLD.executed_at
            OR (NEW.make_up_shipment_id IS DISTINCT FROM OLD.make_up_shipment_id AND OLD.make_up_shipment_id IS NOT NULL)
            OR NEW.superseded_by_id IS DISTINCT FROM OLD.superseded_by_id
            -- P7c: where a make-up ships from and what it rides with are fixed when it is carried out; its release
            -- is recorded once.
            OR NEW.make_up_warehouse_id IS DISTINCT FROM OLD.make_up_warehouse_id
            OR NEW.make_up_travels_with_batch_id IS DISTINCT FROM OLD.make_up_travels_with_batch_id
            OR NEW.make_up_switched_to_separate IS DISTINCT FROM OLD.make_up_switched_to_separate
            OR (OLD.make_up_released_at IS NOT NULL
                AND (NEW.make_up_released_at IS DISTINCT FROM OLD.make_up_released_at
                     OR NEW.make_up_released_by IS DISTINCT FROM OLD.make_up_released_by))
            OR (OLD.make_up_cancelled_at IS NOT NULL
                AND (NEW.make_up_cancelled_at IS DISTINCT FROM OLD.make_up_cancelled_at
                     OR NEW.make_up_released_at IS DISTINCT FROM OLD.make_up_released_at
                     OR NEW.make_up_shipment_id IS DISTINCT FROM OLD.make_up_shipment_id))) THEN
        -- A make-up shipment is named on an EXECUTED card once, when it is handed over.
        RAISE EXCEPTION 'shortfall card %: it is % and does not change', OLD.code, OLD.status
            USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.status <> OLD.status AND NOT (
           (OLD.status = 'SENT' AND NEW.status IN ('ANSWERED', 'SUPERSEDED', 'EXPIRED'))
        OR (OLD.status = 'ANSWERED' AND NEW.status IN ('EXECUTED', 'SUPERSEDED', 'EXPIRED'))) THEN
        RAISE EXCEPTION 'shortfall card %: % -> % is not a transition', OLD.code, OLD.status, NEW.status
            USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.choice IS NOT NULL AND (NEW.choice IS DISTINCT FROM OLD.choice
            OR NEW.choice_source IS DISTINCT FROM OLD.choice_source OR NEW.chosen_at IS DISTINCT FROM OLD.chosen_at
            OR NEW.choice_snapshot IS DISTINCT FROM OLD.choice_snapshot
            OR NEW.target_batch_id IS DISTINCT FROM OLD.target_batch_id) THEN
        RAISE EXCEPTION 'shortfall card %: the choice is made once', OLD.code USING ERRCODE = 'check_violation';
    END IF;
    -- P7c (step 72): the batch a make-up rides with is a later batch of the card's own order.
    IF NEW.make_up_travels_with_batch_id IS NOT NULL AND OLD.make_up_travels_with_batch_id IS NULL
        AND NOT EXISTS (SELECT 1 FROM ordering.delivery_batch b
                          JOIN ordering.delivery_batch own ON own.id = NEW.delivery_batch_id
                         WHERE b.id = NEW.make_up_travels_with_batch_id AND b.contract_id = own.contract_id
                           AND b.seq > own.seq) THEN
        RAISE EXCEPTION 'shortfall card %: a make-up rides with a later batch of its own order', OLD.code
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;

-- 2. --------------------------------------------------------------------------------------------------------------------
CREATE TABLE ordering.delivery_shortfall_card_hold (
    reservation_id UUID        NOT NULL,
    card_id        UUID        NOT NULL,
    order_line_id  UUID        NOT NULL,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT pk_delivery_shortfall_card_hold PRIMARY KEY (reservation_id),
    CONSTRAINT fk_delivery_shortfall_card_hold_reservation FOREIGN KEY (reservation_id)
        REFERENCES inventory.stock_reservation (id) ON DELETE RESTRICT DEFERRABLE INITIALLY DEFERRED,
    CONSTRAINT fk_delivery_shortfall_card_hold_card FOREIGN KEY (card_id)
        REFERENCES ordering.delivery_shortfall_card (id) ON DELETE RESTRICT,
    CONSTRAINT fk_delivery_shortfall_card_hold_line FOREIGN KEY (order_line_id)
        REFERENCES ordering.order_line (id) ON DELETE RESTRICT
);
CREATE INDEX ix_delivery_shortfall_card_hold_card ON ordering.delivery_shortfall_card_hold (card_id);
COMMENT ON TABLE ordering.delivery_shortfall_card_hold IS
    'P7c: the holds taken for a make-up delivery (a SKU reservation, or its allocations after release) - a line the '
    'card names, of a card carried out as a make-up.';

CREATE FUNCTION ordering.check_delivery_shortfall_card_hold() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'hold % of shortfall card %: holds are recorded, not changed', OLD.reservation_id, OLD.card_id
            USING ERRCODE = 'check_violation';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM ordering.delivery_shortfall_card c
                     JOIN ordering.delivery_shortfall_card_line l ON l.card_id = c.id
                    WHERE c.id = NEW.card_id AND l.order_line_id = NEW.order_line_id AND c.status = 'EXECUTED'
                      AND c.choice IN ('MAKE_UP_WITH_NEXT_BATCH', 'MAKE_UP_SEPARATE')) THEN
        RAISE EXCEPTION 'hold % of shortfall card %: the card is not a make-up carried out of line %',
            NEW.reservation_id, NEW.card_id, NEW.order_line_id USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER tg_delivery_shortfall_card_hold BEFORE INSERT OR UPDATE OR DELETE
    ON ordering.delivery_shortfall_card_hold
    FOR EACH ROW EXECUTE FUNCTION ordering.check_delivery_shortfall_card_hold();

-- 3. --------------------------------------------------------------------------------------------------------------------
ALTER TABLE fulfillment.pick ADD COLUMN make_up_card_id UUID;
ALTER TABLE fulfillment.pick
    ADD CONSTRAINT fk_pick_make_up_card FOREIGN KEY (make_up_card_id)
        REFERENCES ordering.delivery_shortfall_card (id) ON DELETE RESTRICT,
    ADD CONSTRAINT ck_pick_one_redelivery CHECK (redelivery_case_id IS NULL OR make_up_card_id IS NULL);
ALTER TABLE fulfillment.pick DROP CONSTRAINT uk_fulfillment_pick_order_batch;
ALTER TABLE fulfillment.pick ADD CONSTRAINT uk_fulfillment_pick_order_batch
    UNIQUE NULLS NOT DISTINCT (order_id, delivery_batch_id, redelivery_case_id, make_up_card_id);
COMMENT ON COLUMN fulfillment.pick.make_up_card_id IS
    'P7c: the shortfall card whose make-up delivery this pick picks - a second pick of the card''s batch; null otherwise.';

CREATE FUNCTION fulfillment.check_pick_make_up_card() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
DECLARE
    card RECORD;
BEGIN
    IF NEW.make_up_card_id IS NULL THEN
        RETURN NEW;
    END IF;
    SELECT c.order_id, c.delivery_batch_id, c.status, c.make_up_released_at INTO card
      FROM ordering.delivery_shortfall_card c WHERE c.id = NEW.make_up_card_id;
    IF NOT FOUND OR card.order_id <> NEW.order_id OR card.delivery_batch_id IS DISTINCT FROM NEW.delivery_batch_id THEN
        RAISE EXCEPTION 'pick % of order %: card % is not a shortfall card of that order and batch', NEW.id,
            NEW.order_id, NEW.make_up_card_id USING ERRCODE = 'check_violation';
    END IF;
    IF TG_OP = 'INSERT' AND (card.status <> 'EXECUTED' OR card.make_up_released_at IS NULL) THEN
        RAISE EXCEPTION 'pick % of order %: the make-up of card % is not released', NEW.id, NEW.order_id,
            NEW.make_up_card_id USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER tg_pick_make_up_card BEFORE INSERT OR UPDATE OF make_up_card_id, order_id, delivery_batch_id
    ON fulfillment.pick
    FOR EACH ROW EXECUTE FUNCTION fulfillment.check_pick_make_up_card();

-- 4. -------------------------------------------------------------------------------------------------------------------
-- Owner decision 12/12/2026: a closure of the rest (or a termination) cancels a make-up not handed over yet
-- (make_up_cancelled_at) and reduces its cartons instead - a reduction sourced from that card. The settled cartons on
-- the shipment move from made up to reduced in the same transaction (check_shortfall_settled, rewritten: a cancelled
-- make-up no longer counts as made up), and the reduction of such a card is allowed (check_order_reduction, rewritten).
CREATE OR REPLACE FUNCTION ordering.check_shortfall_settled(p_shipment_id uuid) RETURNS void
    LANGUAGE plpgsql AS
$$
DECLARE
    bad RECORD;
BEGIN
    SELECT x.order_line_id, x.reduced_cartons, x.made_up_cartons, x.reductions, x.make_ups INTO bad
      FROM (SELECT sl.order_line_id, sl.reduced_cartons, sl.made_up_cartons,
                   coalesce((SELECT sum(rl.cartons) FROM ordering.order_reduction_line rl
                               JOIN ordering.order_reduction r ON r.id = rl.reduction_id
                               JOIN ordering.delivery_shortfall_card c ON c.id = r.source_id
                              WHERE r.source = 'SHORTFALL_CARD' AND r.reverted_at IS NULL
                                AND c.shipment_id = p_shipment_id AND rl.order_line_id = sl.order_line_id), 0)
                       AS reductions,
                   coalesce((SELECT sum(cl.missing_cartons) FROM ordering.delivery_shortfall_card_line cl
                               JOIN ordering.delivery_shortfall_card c ON c.id = cl.card_id
                              WHERE c.shipment_id = p_shipment_id AND c.status = 'EXECUTED'
                                AND c.choice IN ('MAKE_UP_WITH_NEXT_BATCH', 'MAKE_UP_SEPARATE')
                                AND c.make_up_cancelled_at IS NULL AND cl.order_line_id = sl.order_line_id), 0)
                       AS make_ups
              FROM ordering.order_shipment_line sl WHERE sl.shipment_id = p_shipment_id) x
     WHERE x.reduced_cartons <> x.reductions OR x.made_up_cartons <> x.make_ups
     LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'shipment %, line %: % carton(s) reduced and % made up on the shipment, but its cards say % and %',
            p_shipment_id, bad.order_line_id, bad.reduced_cartons, bad.made_up_cartons, bad.reductions, bad.make_ups
            USING ERRCODE = 'check_violation';
    END IF;
END
$$;

CREATE CONSTRAINT TRIGGER tg_delivery_shortfall_card_make_up_cancelled
    AFTER UPDATE OF make_up_cancelled_at ON ordering.delivery_shortfall_card
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (NEW.make_up_cancelled_at IS NOT NULL AND OLD.make_up_cancelled_at IS NULL)
    EXECUTE FUNCTION ordering.check_delivery_shortfall_card_settled();

CREATE OR REPLACE FUNCTION ordering.check_order_reduction() RETURNS TRIGGER LANGUAGE plpgsql AS $$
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
                 WHERE c.id = NEW.source_id AND c.order_id = NEW.order_id
                   AND ((c.status = 'ANSWERED' AND c.choice = 'REDUCE')
                        -- P7c: a make-up cancelled by a closure of the rest is reduced instead.
                        OR (c.status = 'EXECUTED' AND c.make_up_cancelled_at IS NOT NULL))) THEN
            RAISE EXCEPTION 'order reduction %: it carries out a shortfall card of its order that chose REDUCE, or '
                'reduces a make-up cancelled', NEW.id USING ERRCODE = 'check_violation';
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
