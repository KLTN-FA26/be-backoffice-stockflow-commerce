-- P7b - the "Giao thiếu N thùng" card (kltn-docs 17 §4.16, §5.8, BR-40 - BR-43; P1a D2; owner decisions impl-giao-p7-q2,
-- q3 and impl-giao-p7-nguong-dung-sai, 11/12/2026).
--
-- A shipment delivered with exceptions left cartons with the customer's refusal (WET, TORN, CRUSHED, WRONG_ITEM) or
-- missing: the system draws up one card per such delivery (GT-28), a line per order line. At or under the contract's
-- quantity tolerance (sales_contract.quantity_tolerance_percent, now the small-shortfall threshold: rounded down, of the
-- shipment's cartons) the card is ANSWERED with REDUCE chosen for the customer (UNDER_THRESHOLD); above it the card is
-- SENT to the customer, who chooses until choose_due_on (the delivery day + shortfall_choice_days) between delivering the
-- missing cartons with the next batch, separately (always offered, q2), or reducing them off the order; past the day a
-- new contract's card is reduced (EXPIRED), a contract from before the rule is only reminded about (GT-27). Sales
-- then carry the choice out (EXECUTED). A correction of the delivery result supersedes a live card by a new one, or
-- expires it when nothing is missing any more.
--
-- Rules stated again here: the shape of each status (ck_delivery_shortfall_card_*), one live card per shipment
-- (ux_delivery_shortfall_card_live), what a card is about never changes, and its lifecycle
-- (check_delivery_shortfall_card).

CREATE TABLE ordering.delivery_shortfall_card (
    id                  UUID          NOT NULL,
    code                VARCHAR(40)   NOT NULL,
    order_id            UUID          NOT NULL,
    shipment_id         UUID          NOT NULL,
    delivery_batch_id   UUID,
    delivered_on        DATE          NOT NULL,
    shipment_cartons    INTEGER       NOT NULL,
    missing_cartons     INTEGER       NOT NULL,
    threshold_percent   INTEGER,
    threshold_cartons   INTEGER,
    above_threshold     BOOLEAN       NOT NULL,
    legacy_contract     BOOLEAN       NOT NULL,
    status              VARCHAR(16)   NOT NULL,
    choice              VARCHAR(32),
    choice_source       VARCHAR(16),
    chosen_by           UUID,
    chosen_at           TIMESTAMPTZ,
    choice_snapshot     JSONB,
    choose_due_on       DATE          NOT NULL,
    target_batch_id     UUID,
    reduction_id        UUID,
    make_up_shipment_id UUID,
    executed_by         UUID,
    executed_at         TIMESTAMPTZ,
    on_behalf           BOOLEAN       NOT NULL DEFAULT FALSE,
    superseded_by_id    UUID,
    closed_at           TIMESTAMPTZ,
    version             BIGINT        NOT NULL DEFAULT 0,
    created_at          TIMESTAMPTZ   NOT NULL DEFAULT now(),
    created_by          VARCHAR(100),
    last_modified_at    TIMESTAMPTZ,
    last_modified_by    VARCHAR(100),
    CONSTRAINT pk_delivery_shortfall_card PRIMARY KEY (id),
    CONSTRAINT uk_delivery_shortfall_card_code UNIQUE (code),
    CONSTRAINT fk_delivery_shortfall_card_order FOREIGN KEY (order_id) REFERENCES ordering.customer_order (id)
        ON DELETE RESTRICT,
    CONSTRAINT fk_delivery_shortfall_card_shipment FOREIGN KEY (shipment_id) REFERENCES ordering.order_shipment (id)
        ON DELETE RESTRICT,
    CONSTRAINT fk_delivery_shortfall_card_batch FOREIGN KEY (delivery_batch_id) REFERENCES ordering.delivery_batch (id)
        ON DELETE RESTRICT,
    CONSTRAINT fk_delivery_shortfall_card_target FOREIGN KEY (target_batch_id) REFERENCES ordering.delivery_batch (id)
        ON DELETE RESTRICT,
    CONSTRAINT fk_delivery_shortfall_card_make_up FOREIGN KEY (make_up_shipment_id)
        REFERENCES ordering.order_shipment (id) ON DELETE RESTRICT,
    -- Deferred: the card a correction draws up takes the live slot once the one it replaces is SUPERSEDED, so the
    -- replaced card names its successor before the successor's row exists.
    CONSTRAINT fk_delivery_shortfall_card_superseded_by FOREIGN KEY (superseded_by_id)
        REFERENCES ordering.delivery_shortfall_card (id) ON DELETE RESTRICT DEFERRABLE INITIALLY DEFERRED,
    CONSTRAINT fk_delivery_shortfall_card_chosen_by FOREIGN KEY (chosen_by) REFERENCES identity.app_user (id),
    CONSTRAINT fk_delivery_shortfall_card_executed_by FOREIGN KEY (executed_by) REFERENCES identity.app_user (id),
    CONSTRAINT ck_delivery_shortfall_card_counts CHECK (shipment_cartons > 0 AND missing_cartons > 0
        AND missing_cartons <= shipment_cartons),
    -- GT-27: a contract from before the rule has no threshold, every card goes to the customer and nothing is reduced
    -- by itself; under the rule the threshold is a whole number of the shipment's cartons, rounded down.
    CONSTRAINT ck_delivery_shortfall_card_threshold CHECK (
        (legacy_contract = (threshold_percent IS NULL)) AND ((threshold_percent IS NULL) = (threshold_cartons IS NULL))
        AND (threshold_percent IS NULL OR (threshold_percent BETWEEN 0 AND 10
             AND threshold_cartons = floor(shipment_cartons * threshold_percent / 100.0)))
        AND above_threshold = (legacy_contract OR missing_cartons > threshold_cartons)),
    CONSTRAINT ck_delivery_shortfall_card_status CHECK (status IN ('SENT', 'ANSWERED', 'EXECUTED', 'SUPERSEDED',
        'EXPIRED')),
    CONSTRAINT ck_delivery_shortfall_card_choice CHECK (
        (choice IS NULL OR choice IN ('MAKE_UP_WITH_NEXT_BATCH', 'MAKE_UP_SEPARATE', 'REDUCE'))
        AND (choice_source IS NULL OR choice_source IN ('CUSTOMER', 'UNDER_THRESHOLD', 'EXPIRED', 'SALES'))
        AND (choice IS NULL) = (choice_source IS NULL) AND (choice IS NULL) = (chosen_at IS NULL)
        AND (status <> 'SENT' OR choice IS NULL)
        AND (status NOT IN ('ANSWERED', 'EXECUTED') OR choice IS NOT NULL)
        AND (choice_source <> 'UNDER_THRESHOLD' OR (NOT above_threshold AND choice = 'REDUCE'))
        AND (choice_source <> 'EXPIRED' OR (NOT legacy_contract AND choice = 'REDUCE'))
        AND (choice_source <> 'CUSTOMER' OR (chosen_by IS NOT NULL AND choice_snapshot IS NOT NULL))
        AND ((choice = 'MAKE_UP_WITH_NEXT_BATCH') = (target_batch_id IS NOT NULL))),
    CONSTRAINT ck_delivery_shortfall_card_executed CHECK (
        (status = 'EXECUTED') = (executed_at IS NOT NULL) AND (executed_at IS NULL) = (executed_by IS NULL)
        AND (status <> 'EXECUTED' OR choice <> 'REDUCE' OR reduction_id IS NOT NULL)
        AND (reduction_id IS NULL OR (status = 'EXECUTED' AND choice = 'REDUCE'))
        AND (make_up_shipment_id IS NULL OR (status = 'EXECUTED' AND choice LIKE 'MAKE_UP_%'))),
    CONSTRAINT ck_delivery_shortfall_card_closed CHECK (
        (status IN ('SUPERSEDED', 'EXPIRED')) = (closed_at IS NOT NULL)
        AND (superseded_by_id IS NULL OR status = 'SUPERSEDED') AND superseded_by_id IS DISTINCT FROM id)
);
-- A shipment has one card waiting at a time; the one it replaces is SUPERSEDED first.
CREATE UNIQUE INDEX ux_delivery_shortfall_card_live ON ordering.delivery_shortfall_card (shipment_id)
    WHERE status IN ('SENT', 'ANSWERED');
CREATE INDEX ix_delivery_shortfall_card_order ON ordering.delivery_shortfall_card (order_id);
CREATE INDEX ix_delivery_shortfall_card_due ON ordering.delivery_shortfall_card (choose_due_on) WHERE status = 'SENT';

CREATE TABLE ordering.delivery_shortfall_card_line (
    card_id          UUID        NOT NULL,
    order_line_id    UUID        NOT NULL,
    sku              VARCHAR(64) NOT NULL,
    shipment_cartons INTEGER     NOT NULL,
    received_cartons INTEGER     NOT NULL,
    missing_cartons  INTEGER     NOT NULL,
    reasons          VARCHAR(16)[] NOT NULL DEFAULT '{}',
    CONSTRAINT pk_delivery_shortfall_card_line PRIMARY KEY (card_id, order_line_id),
    CONSTRAINT fk_delivery_shortfall_card_line_card FOREIGN KEY (card_id)
        REFERENCES ordering.delivery_shortfall_card (id) ON DELETE RESTRICT,
    CONSTRAINT fk_delivery_shortfall_card_line_order_line FOREIGN KEY (order_line_id)
        REFERENCES ordering.order_line (id) ON DELETE RESTRICT,
    CONSTRAINT ck_delivery_shortfall_card_line_counts CHECK (missing_cartons > 0 AND received_cartons >= 0
        AND received_cartons + missing_cartons = shipment_cartons),
    CONSTRAINT ck_delivery_shortfall_card_line_reasons CHECK (reasons <@ ARRAY['WET', 'TORN', 'CRUSHED', 'WRONG_ITEM',
        'MISSING']::VARCHAR(16)[])
);
CREATE TRIGGER tg_delivery_shortfall_card_line_append_only BEFORE UPDATE OR DELETE
    ON ordering.delivery_shortfall_card_line FOR EACH ROW EXECUTE FUNCTION platform.append_only();

-- The lifecycle (17 §5.8): SENT -> ANSWERED -> EXECUTED; SENT / ANSWERED -> SUPERSEDED (a correction) or EXPIRED
-- (nothing missing any more); what the card is about, its due day and the choice once made never change.
CREATE FUNCTION ordering.check_delivery_shortfall_card() RETURNS TRIGGER LANGUAGE plpgsql AS $$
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
            OR NEW.superseded_by_id IS DISTINCT FROM OLD.superseded_by_id) THEN
        -- A make-up shipment is named on an EXECUTED card once, when the warehouse makes it.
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
    RETURN NEW;
END;
$$;
CREATE TRIGGER tg_delivery_shortfall_card BEFORE INSERT OR UPDATE OR DELETE ON ordering.delivery_shortfall_card
    FOR EACH ROW EXECUTE FUNCTION ordering.check_delivery_shortfall_card();
