-- P8 (kltn-docs 15 §4.5 steps 15-16b, §5.2, §5.6, BR-14, BR-36, BR-39; TT-1, TT-11, TT-12, TT-15, TT-19):
--   * customer_payable - each sum the system owes the customer on an order ("số tiền phải trả khách"): a settlement's
--     refundable (cancellation, closure of the rest, return, shipment back; a termination of a failed delivery is a
--     closure re-labelled FAILURE_TERMINATION), or what a reduction lowered beyond what was still unpaid. The customer
--     chooses REFUND or CREDIT (Sales record it; none = refund). Its sum is the order's "phải hoàn".
--   * customer_credit - a payable kept as a credit ("khoản trừ"): used by offset receipts on another order of the same
--     customer, given back by voiding them, turned back into a refund when the customer changes their mind.
-- The order's "còn phải hoàn" = payables in force - refunds recorded - credited (credit amount less what was turned back).
--
-- Rows before: one payable per settlement that made money refundable (backfilled below, no choice = refund). The
-- refund records recorded against them stay as they are; nothing existing changes.

CREATE TABLE payment.customer_payable (
    id               UUID PRIMARY KEY,
    order_id         UUID          NOT NULL,
    customer_id      UUID          NOT NULL,
    order_number     VARCHAR(32)   NOT NULL,
    currency         VARCHAR(3)    NOT NULL,
    source_kind      VARCHAR(24)   NOT NULL,
    settlement_id    UUID,
    reduction_id     UUID,
    failure_case_id  UUID,
    amount           NUMERIC(19, 4) NOT NULL,
    choice           VARCHAR(8),
    choice_source    VARCHAR(8),
    chosen_by        UUID,
    chosen_at        TIMESTAMPTZ,
    choice_note      VARCHAR(500),
    credit_id        UUID,
    cancelled_at     TIMESTAMPTZ,
    version          BIGINT        NOT NULL DEFAULT 0,
    created_at       TIMESTAMPTZ   NOT NULL DEFAULT now(),
    created_by       VARCHAR(100),
    last_modified_at TIMESTAMPTZ,
    last_modified_by VARCHAR(100),
    CONSTRAINT fk_customer_payable_order FOREIGN KEY (order_id) REFERENCES ordering.customer_order (id),
    CONSTRAINT fk_customer_payable_customer FOREIGN KEY (customer_id) REFERENCES customer.customer (id),
    CONSTRAINT fk_customer_payable_settlement FOREIGN KEY (settlement_id) REFERENCES payment.order_settlement (id),
    CONSTRAINT fk_customer_payable_reduction FOREIGN KEY (reduction_id) REFERENCES ordering.order_reduction (id)
        ON DELETE RESTRICT,
    CONSTRAINT fk_customer_payable_failure_case FOREIGN KEY (failure_case_id)
        REFERENCES ordering.delivery_failure_case (id) ON DELETE RESTRICT,
    CONSTRAINT fk_customer_payable_chosen_by FOREIGN KEY (chosen_by) REFERENCES identity.app_user (id),
    CONSTRAINT ck_customer_payable_amount CHECK (amount > 0 AND amount = trunc(amount)),
    CONSTRAINT ck_customer_payable_source CHECK (
        (source_kind = 'SETTLEMENT' AND settlement_id IS NOT NULL AND reduction_id IS NULL AND failure_case_id IS NULL)
        OR (source_kind = 'FAILURE_TERMINATION' AND settlement_id IS NOT NULL AND reduction_id IS NULL
            AND failure_case_id IS NOT NULL)
        OR (source_kind = 'REDUCTION' AND reduction_id IS NOT NULL AND settlement_id IS NULL
            AND failure_case_id IS NULL)),
    CONSTRAINT ck_customer_payable_choice CHECK (
        (choice IS NULL OR choice IN ('REFUND', 'CREDIT'))
        AND (choice_source IS NULL OR choice_source IN ('SALES', 'CUSTOMER'))
        AND (choice IS NULL) = (chosen_at IS NULL) AND (choice IS NULL) = (choice_source IS NULL)
        AND (chosen_by IS NULL OR chosen_at IS NOT NULL)
        AND (choice_note IS NULL OR (choice IS NOT NULL AND btrim(choice_note) <> ''))
        AND (choice IS NOT DISTINCT FROM 'CREDIT') = (credit_id IS NOT NULL)),
    CONSTRAINT ck_customer_payable_cancelled CHECK (
        cancelled_at IS NULL OR (source_kind = 'REDUCTION' AND choice IS DISTINCT FROM 'CREDIT'))
);

CREATE UNIQUE INDEX uk_customer_payable_settlement ON payment.customer_payable (settlement_id)
    WHERE settlement_id IS NOT NULL;
CREATE UNIQUE INDEX uk_customer_payable_reduction ON payment.customer_payable (reduction_id)
    WHERE reduction_id IS NOT NULL;
CREATE INDEX ix_customer_payable_order ON payment.customer_payable (order_id, created_at);
CREATE INDEX ix_customer_payable_customer ON payment.customer_payable (customer_id);

CREATE SEQUENCE payment.customer_credit_number_seq;

CREATE TABLE payment.customer_credit (
    id                  UUID PRIMARY KEY,
    code                VARCHAR(20)    NOT NULL,
    customer_id         UUID           NOT NULL,
    source_order_id     UUID           NOT NULL,
    source_order_number VARCHAR(32)    NOT NULL,
    payable_id          UUID           NOT NULL,
    currency            VARCHAR(3)     NOT NULL,
    amount              NUMERIC(19, 4) NOT NULL,
    used_amount         NUMERIC(19, 4) NOT NULL DEFAULT 0,
    refunded_amount     NUMERIC(19, 4) NOT NULL DEFAULT 0,
    status              VARCHAR(16)    NOT NULL,
    created_by_user     UUID,
    refunded_at         TIMESTAMPTZ,
    refunded_by         UUID,
    refund_reason       VARCHAR(500),
    version             BIGINT         NOT NULL DEFAULT 0,
    created_at          TIMESTAMPTZ    NOT NULL DEFAULT now(),
    created_by          VARCHAR(100),
    last_modified_at    TIMESTAMPTZ,
    last_modified_by    VARCHAR(100),
    CONSTRAINT uk_customer_credit_code UNIQUE (code),
    CONSTRAINT uk_customer_credit_payable UNIQUE (payable_id),
    CONSTRAINT fk_customer_credit_customer FOREIGN KEY (customer_id) REFERENCES customer.customer (id),
    CONSTRAINT fk_customer_credit_order FOREIGN KEY (source_order_id) REFERENCES ordering.customer_order (id),
    CONSTRAINT fk_customer_credit_payable FOREIGN KEY (payable_id) REFERENCES payment.customer_payable (id),
    CONSTRAINT fk_customer_credit_created_by FOREIGN KEY (created_by_user) REFERENCES identity.app_user (id),
    CONSTRAINT fk_customer_credit_refunded_by FOREIGN KEY (refunded_by) REFERENCES identity.app_user (id),
    CONSTRAINT ck_customer_credit_amounts CHECK (
        amount > 0 AND amount = trunc(amount) AND used_amount >= 0 AND used_amount = trunc(used_amount)
        AND refunded_amount >= 0 AND refunded_amount = trunc(refunded_amount)
        AND used_amount + refunded_amount <= amount),
    -- 15 §5.6: OPEN while something is left; else USED, or REFUNDED once part of it was turned back into a refund.
    CONSTRAINT ck_customer_credit_status CHECK (
        (status = 'OPEN' AND used_amount + refunded_amount < amount)
        OR (status = 'USED' AND used_amount + refunded_amount = amount AND refunded_amount = 0)
        OR (status = 'REFUNDED' AND used_amount + refunded_amount = amount AND refunded_amount > 0)),
    CONSTRAINT ck_customer_credit_refunded CHECK (
        (refunded_at IS NULL) = (refunded_amount = 0) AND (refund_reason IS NULL OR btrim(refund_reason) <> ''))
);

CREATE INDEX ix_customer_credit_customer ON payment.customer_credit (customer_id, status);
CREATE INDEX ix_customer_credit_order ON payment.customer_credit (source_order_id);

ALTER TABLE payment.customer_payable
    ADD CONSTRAINT fk_customer_payable_credit FOREIGN KEY (credit_id) REFERENCES payment.customer_credit (id)
        DEFERRABLE INITIALLY DEFERRED;

-- What the order still has to refund in money: its payables in force, less the refunds recorded, less what became a
-- credit and was not turned back. Never below zero. The one figure the refund record total, the order's closing and
-- the Java side (RefundStanding) agree on.
CREATE OR REPLACE FUNCTION payment.order_refund_remaining(the_order UUID) RETURNS NUMERIC
    LANGUAGE sql STABLE AS
$$
SELECT GREATEST(
    COALESCE((SELECT SUM(p.amount) FROM payment.customer_payable p
               WHERE p.order_id = the_order AND p.cancelled_at IS NULL), 0)
    - COALESCE((SELECT SUM(r.amount) FROM payment.refund_record r
                 WHERE r.order_id = the_order AND r.status = 'RECORDED'), 0)
    - COALESCE((SELECT SUM(c.amount - c.refunded_amount) FROM payment.customer_credit c
                 WHERE c.source_order_id = the_order), 0), 0)
$$;

-- 15 BR-14 with TT-1: refunded + credited never above what is payable.
CREATE OR REPLACE FUNCTION payment.assert_order_refund(the_order UUID) RETURNS VOID
    LANGUAGE plpgsql AS
$$
DECLARE
    payable  NUMERIC;
    refunded NUMERIC;
    credited NUMERIC;
    number   VARCHAR;
BEGIN
    SELECT COALESCE(SUM(p.amount), 0) INTO payable FROM payment.customer_payable p
     WHERE p.order_id = the_order AND p.cancelled_at IS NULL;
    SELECT COALESCE(SUM(r.amount), 0) INTO refunded FROM payment.refund_record r
     WHERE r.order_id = the_order AND r.status = 'RECORDED';
    SELECT COALESCE(SUM(c.amount - c.refunded_amount), 0) INTO credited FROM payment.customer_credit c
     WHERE c.source_order_id = the_order;
    IF refunded + credited > payable THEN
        SELECT o.order_number INTO number FROM ordering.customer_order o WHERE o.id = the_order;
        RAISE EXCEPTION 'order %: % recorded refunded and % kept as credit, only % is payable to the customer '
            '(15 BR-14, BR-36)', number, refunded, credited, payable USING ERRCODE = 'check_violation';
    END IF;
END;
$$;

CREATE OR REPLACE FUNCTION payment.check_refund_record_total() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
BEGIN
    PERFORM payment.assert_order_refund(NEW.order_id);
    RETURN NULL;
END;
$$;

-- A payable is written for its own order and customer, from a source of that order; what it is never changes. Its
-- choice: none -> REFUND or CREDIT, REFUND -> CREDIT; CREDIT is final (a change of mind is the credit's). A settlement's
-- payable is the settlement's refundable; a termination re-labels the closure's payable once.
CREATE OR REPLACE FUNCTION payment.check_customer_payable() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
DECLARE
    o RECORD;
    s RECORD;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'customer payable %: kept (15 §4.5)', OLD.id USING ERRCODE = 'check_violation';
    END IF;
    IF TG_OP = 'INSERT' THEN
        SELECT co.customer_id, co.order_number, co.currency INTO o FROM ordering.customer_order co
         WHERE co.id = NEW.order_id;
        IF NEW.customer_id IS DISTINCT FROM o.customer_id OR NEW.order_number IS DISTINCT FROM o.order_number
            OR NEW.currency IS DISTINCT FROM o.currency OR NEW.choice IS NOT NULL OR NEW.cancelled_at IS NOT NULL THEN
            RAISE EXCEPTION 'customer payable of order %: written for the order, its customer, in its currency, with '
                'no choice yet', o.order_number USING ERRCODE = 'check_violation';
        END IF;
        IF NEW.settlement_id IS NOT NULL THEN
            SELECT st.order_id, st.refundable_amount INTO s FROM payment.order_settlement st WHERE st.id = NEW.settlement_id;
            IF s.order_id IS DISTINCT FROM NEW.order_id OR s.refundable_amount IS DISTINCT FROM NEW.amount THEN
                RAISE EXCEPTION 'customer payable of order %: a settlement''s payable is what it made refundable',
                    o.order_number USING ERRCODE = 'check_violation';
            END IF;
        END IF;
        IF NEW.reduction_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM ordering.order_reduction r
                                                         WHERE r.id = NEW.reduction_id AND r.order_id = NEW.order_id
                                                           AND r.reverted_at IS NULL) THEN
            RAISE EXCEPTION 'customer payable of order %: a reduction''s payable is of a reduction of the order in force',
                o.order_number USING ERRCODE = 'check_violation';
        END IF;
        RETURN NEW;
    END IF;
    IF NEW.order_id IS DISTINCT FROM OLD.order_id OR NEW.customer_id IS DISTINCT FROM OLD.customer_id
        OR NEW.order_number IS DISTINCT FROM OLD.order_number OR NEW.currency IS DISTINCT FROM OLD.currency
        OR NEW.settlement_id IS DISTINCT FROM OLD.settlement_id OR NEW.reduction_id IS DISTINCT FROM OLD.reduction_id
        OR NEW.amount IS DISTINCT FROM OLD.amount
        OR (NEW.source_kind IS DISTINCT FROM OLD.source_kind
            AND NOT (OLD.source_kind = 'SETTLEMENT' AND NEW.source_kind = 'FAILURE_TERMINATION'))
        OR (NEW.failure_case_id IS DISTINCT FROM OLD.failure_case_id AND OLD.failure_case_id IS NOT NULL) THEN
        RAISE EXCEPTION 'customer payable %: what it is owed for does not change', OLD.id
            USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.choice IS DISTINCT FROM OLD.choice
       AND NOT ((OLD.choice IS NULL AND NEW.choice IN ('REFUND', 'CREDIT'))
                OR (OLD.choice = 'REFUND' AND NEW.choice = 'CREDIT')) THEN
        RAISE EXCEPTION 'customer payable %: % -> % is not a choice (15 §4.5 step 15a)', OLD.id, OLD.choice, NEW.choice
            USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.choice = 'CREDIT' AND (NEW.credit_id IS DISTINCT FROM OLD.credit_id
                                  OR NEW.chosen_at IS DISTINCT FROM OLD.chosen_at) THEN
        RAISE EXCEPTION 'customer payable %: kept as a credit, it stays so', OLD.id USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.cancelled_at IS NOT NULL AND (NEW.cancelled_at IS DISTINCT FROM OLD.cancelled_at
                                         OR NEW.choice IS DISTINCT FROM OLD.choice) THEN
        RAISE EXCEPTION 'customer payable %: cancelled with its reduction, it stays so', OLD.id
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER tg_customer_payable
    BEFORE INSERT OR UPDATE OR DELETE ON payment.customer_payable
    FOR EACH ROW EXECUTE FUNCTION payment.check_customer_payable();

CREATE OR REPLACE FUNCTION payment.check_customer_payable_totals() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
BEGIN
    PERFORM payment.assert_order_refund(NEW.order_id);
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER tg_customer_payable_totals
    AFTER INSERT OR UPDATE OF cancelled_at, choice ON payment.customer_payable
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION payment.check_customer_payable_totals();

-- A credit is its payable's, of the same order and customer, never more than it; what it is never changes; used is what
-- the live offset receipts naming it paid (checked at commit).
CREATE OR REPLACE FUNCTION payment.check_customer_credit() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
DECLARE
    p RECORD;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'customer credit %: credits are kept (15 §5.6)', OLD.code USING ERRCODE = 'check_violation';
    END IF;
    IF TG_OP = 'INSERT' THEN
        SELECT cp.order_id, cp.customer_id, cp.order_number, cp.currency, cp.amount INTO p
          FROM payment.customer_payable cp WHERE cp.id = NEW.payable_id;
        IF p.order_id IS DISTINCT FROM NEW.source_order_id OR p.customer_id IS DISTINCT FROM NEW.customer_id
            OR p.order_number IS DISTINCT FROM NEW.source_order_number OR p.currency IS DISTINCT FROM NEW.currency
            OR NEW.amount > p.amount OR NEW.used_amount <> 0 OR NEW.refunded_amount <> 0 OR NEW.status <> 'OPEN' THEN
            RAISE EXCEPTION 'customer credit %: kept from a payable of its order, customer and currency, at most its '
                'amount, open and unused', NEW.code USING ERRCODE = 'check_violation';
        END IF;
        RETURN NEW;
    END IF;
    IF NEW.code IS DISTINCT FROM OLD.code OR NEW.customer_id IS DISTINCT FROM OLD.customer_id
        OR NEW.source_order_id IS DISTINCT FROM OLD.source_order_id OR NEW.payable_id IS DISTINCT FROM OLD.payable_id
        OR NEW.amount IS DISTINCT FROM OLD.amount OR NEW.currency IS DISTINCT FROM OLD.currency
        OR NEW.refunded_amount < OLD.refunded_amount THEN
        RAISE EXCEPTION 'customer credit %: what it is does not change, and what was turned back into a refund stays so',
            OLD.code USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER tg_customer_credit
    BEFORE INSERT OR UPDATE OR DELETE ON payment.customer_credit
    FOR EACH ROW EXECUTE FUNCTION payment.check_customer_credit();

CREATE OR REPLACE FUNCTION payment.check_customer_credit_totals() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
BEGIN
    PERFORM payment.assert_order_refund(NEW.source_order_id);
    IF NOT EXISTS (SELECT 1 FROM payment.customer_payable p
                    WHERE p.id = NEW.payable_id AND p.choice = 'CREDIT' AND p.credit_id = NEW.id) THEN
        RAISE EXCEPTION 'customer credit %: its payable was kept as this credit', NEW.code
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER tg_customer_credit_totals
    AFTER INSERT OR UPDATE OF refunded_amount, used_amount ON payment.customer_credit
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION payment.check_customer_credit_totals();

-- The settlements that made money refundable before P8: one payable each, no choice yet (= refund, TT-11).
INSERT INTO payment.customer_payable (id, order_id, customer_id, order_number, currency, source_kind, settlement_id,
                                      amount, created_at, created_by)
SELECT gen_random_uuid(), s.order_id, s.customer_id, s.order_number, s.currency, 'SETTLEMENT', s.id,
       s.refundable_amount, s.settled_at, 'V20270402000300'
  FROM payment.order_settlement s
 WHERE s.refundable_amount > 0;
