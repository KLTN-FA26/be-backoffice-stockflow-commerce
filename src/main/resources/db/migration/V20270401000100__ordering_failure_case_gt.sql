-- P7a - delivery failure cases as the business now runs them (kltn-docs 17 §4.15, §5.7, BR-40 - BR-43; 15 BR-35;
-- P1a D1; owner decisions impl-giao-p7-q1...q3, 11/12/2026).
--
-- A case opens the moment a shipment is recorded DELIVERY_FAILED - by its driver, on the driver's behalf, or by a
-- correction - not when the goods come back. Sales record whose fault it was (fault_group, GT-1) and one of five
-- decisions, each a row of delivery_failure_decision (GT-30: a redelivery that fails again brings the same case back
-- OPEN for a new decision). The answer period runs from the first failure and is never reset (first_failed_on,
-- reply_due_on, GT-4). A decision to hold the goods for the customer leaves the case AWAITING_CUSTOMER.
--
-- The cases of the D58 design stay as they are, read only: legacy = true for every row written before this file, and
-- every rule of check_delivery_failure_case and the table's CHECKs that was theirs still governs them; a new case takes
-- the GT rules only (17 §4.6 step 20: an old case is never reopened). The D58-only columns (carrier_claim,
-- failed_trip_fee, fee_installment_id, straight_to_check, redelivery_fee_state, the refund owed ...) are never written
-- on a GT case: its fee lives on its decision, due when it is made.
--
-- 1. delivery_failure_case: legacy, fault_group, first_failed_on, reply_due_on, closed_reason, failed_shipment_id;
--    status AWAITING_CUSTOMER; the D58 CHECKs that a GT case cannot meet apply to legacy rows; ck_..._gt for the rest.
-- 2. delivery_failure_decision: one row per decision, append-only but for its withdrawal and the redelivery shipment
--    recorded at the handover.
-- 3. check_delivery_failure_case: a GT branch before the D58 rules (the D58 body is V20270202000800's, unchanged).

ALTER TABLE ordering.delivery_failure_case
    ADD COLUMN legacy BOOLEAN NOT NULL DEFAULT TRUE,
    ADD COLUMN fault_group VARCHAR(16),
    ADD COLUMN first_failed_on DATE,
    ADD COLUMN reply_due_on DATE,
    ADD COLUMN closed_reason VARCHAR(24),
    ADD COLUMN failed_shipment_id UUID;
-- Every row so far is a D58 case. The default stays TRUE so that a writer of the old shape (a fixture, a replayed
-- script) still writes one; the application writes legacy explicitly, FALSE for every case it opens from now on.

ALTER TABLE ordering.delivery_failure_case
    ADD CONSTRAINT fk_delivery_failure_case_failed_shipment FOREIGN KEY (failed_shipment_id)
        REFERENCES ordering.order_shipment (id) ON DELETE RESTRICT;
-- A shipment's failure is answered by one case at a time (the original, or the redelivery that failed again).
CREATE UNIQUE INDEX ux_delivery_failure_case_failed_shipment ON ordering.delivery_failure_case (failed_shipment_id)
    WHERE failed_shipment_id IS NOT NULL;

-- AWAITING_CUSTOMER is 17 characters.
ALTER TABLE ordering.delivery_failure_case ALTER COLUMN status TYPE VARCHAR(24);
ALTER TABLE ordering.delivery_failure_case DROP CONSTRAINT ck_delivery_failure_case_status;
ALTER TABLE ordering.delivery_failure_case ADD CONSTRAINT ck_delivery_failure_case_status
    CHECK (status IN ('OPEN', 'REDELIVERY', 'AWAITING_CUSTOMER', 'REDELIVERED', 'CANCELLED'));

ALTER TABLE ordering.delivery_failure_case DROP CONSTRAINT ck_delivery_failure_case_fee;
ALTER TABLE ordering.delivery_failure_case ADD CONSTRAINT ck_delivery_failure_case_fee
    CHECK (NOT legacy OR (((((redelivery_mode IS NULL) AND (redelivery_fee_state IS NULL) AND (redelivery_fee_refund_owed = (0)::numeric) AND (redelivery_fee_cancelled_at IS NULL) AND ((failed_trip_fee IS NULL) = (fee_installment_id IS NULL)) AND ((failed_trip_fee IS NULL) OR ((failed_trip_fee > (0)::numeric) AND (failed_trip_fee = trunc(failed_trip_fee)) AND ((failure_reason)::text = ANY ((ARRAY['REFUSED'::character varying, 'WRONG_ADDRESS'::character varying])::text[])) AND ((status)::text <> 'OPEN'::text))) AND ((NOT carrier_claim) OR (((failure_reason)::text <> ALL ((ARRAY['REFUSED'::character varying, 'WRONG_ADDRESS'::character varying])::text[])) AND ((status)::text <> 'OPEN'::text) AND (failed_trip_fee IS NULL))) AND (((status)::text <> ALL ((ARRAY['REDELIVERY'::character varying, 'REDELIVERED'::character varying])::text[])) OR (((failure_reason)::text = ANY ((ARRAY['REFUSED'::character varying, 'WRONG_ADDRESS'::character varying])::text[])) = (failed_trip_fee IS NOT NULL))) AND (((status)::text <> ALL ((ARRAY['REDELIVERY'::character varying, 'REDELIVERED'::character varying])::text[])) OR (((failure_reason)::text <> ALL ((ARRAY['REFUSED'::character varying, 'WRONG_ADDRESS'::character varying])::text[])) = carrier_claim))) OR ((redelivery_mode IS NOT NULL) AND (NOT carrier_claim) AND (decided_cause IS NOT NULL) AND (redelivery_fee_refund_owed >= (0)::numeric) AND ((redelivery_fee_state IS NULL) OR ((redelivery_fee_state)::text = ANY ((ARRAY['PENDING'::character varying, 'CHARGED'::character varying, 'DROPPED'::character varying])::text[]))) AND ((redelivery_fee_state IS NOT NULL) = (((status)::text = 'REDELIVERED'::text) AND (redelivery_fee_net > (0)::numeric))) AND ((failed_trip_fee IS NULL) = (fee_installment_id IS NULL)) AND ((failed_trip_fee IS NOT NULL) = (NOT ((redelivery_fee_state)::text IS DISTINCT FROM 'CHARGED'::text))) AND ((failed_trip_fee IS NULL) OR (failed_trip_fee = (redelivery_fee_net + redelivery_fee_tax))) AND ((redelivery_fee_cancelled_at IS NOT NULL) = (NOT ((redelivery_fee_state)::text IS DISTINCT FROM 'DROPPED'::text))) AND ((redelivery_fee_net = (0)::numeric) OR ((decided_cause)::text = ANY ((ARRAY['CUSTOMER_ABSENT'::character varying, 'REFUSED'::character varying, 'WRONG_ADDRESS'::character varying])::text[]))))))));

ALTER TABLE ordering.delivery_failure_case DROP CONSTRAINT ck_delivery_failure_case_redelivered;
ALTER TABLE ordering.delivery_failure_case ADD CONSTRAINT ck_delivery_failure_case_redelivered
    CHECK (NOT legacy OR ((((((status)::text = 'REDELIVERED'::text) = (redelivery_shipment_id IS NOT NULL)) AND (((status)::text = 'REDELIVERED'::text) = (redelivered_at IS NOT NULL)) AND (((status)::text <> 'REDELIVERED'::text) OR (released_at IS NOT NULL)) AND ((redelivery_shipment_id IS NULL) OR (redelivery_shipment_id <> shipment_id))))));

-- A hold for the customer may be decided before the goods are back (GT-6): AWAITING_CUSTOMER needs no receipt.
ALTER TABLE ordering.delivery_failure_case DROP CONSTRAINT ck_delivery_failure_case_receipt;
ALTER TABLE ordering.delivery_failure_case ADD CONSTRAINT ck_delivery_failure_case_receipt
    CHECK ((receipt_id IS NULL) = (receipt_number IS NULL) AND (receipt_id IS NULL) = (goods_back_at IS NULL)
        AND (receipt_id IS NOT NULL OR status IN ('OPEN', 'CANCELLED', 'AWAITING_CUSTOMER')));

ALTER TABLE ordering.delivery_failure_case ADD CONSTRAINT ck_delivery_failure_case_gt CHECK (
    CASE WHEN legacy THEN
        fault_group IS NULL AND first_failed_on IS NULL AND reply_due_on IS NULL AND closed_reason IS NULL
        AND failed_shipment_id IS NULL AND status <> 'AWAITING_CUSTOMER'
    ELSE
        first_failed_on IS NOT NULL AND reply_due_on IS NOT NULL AND reply_due_on >= first_failed_on
        AND failed_shipment_id IS NOT NULL
        AND (fault_group IS NULL OR fault_group IN ('CUSTOMER', 'SELLER'))
        AND (closed_reason IS NULL OR closed_reason IN ('REDELIVERED', 'TERMINATED', 'OUTCOME_CORRECTED'))
        -- The D58 money and stock columns are never written on a GT case.
        AND NOT carrier_claim AND NOT straight_to_check AND decided_cause IS NULL AND failed_trip_fee IS NULL
        AND fee_installment_id IS NULL AND redelivery_fee_state IS NULL AND redelivery_fee_refund_owed = 0
        AND redelivery_fee_cancelled_at IS NULL AND redelivery_fee_cancelled_item_id IS NULL
        AND last_missed_ride_at IS NULL
        AND (status IN ('REDELIVERED', 'CANCELLED')) = (closed_reason IS NOT NULL)
        AND (status = 'REDELIVERED') = (closed_reason IS NOT DISTINCT FROM 'REDELIVERED')
        AND (status = 'REDELIVERED') = (redelivered_at IS NOT NULL)
        AND (status NOT IN ('REDELIVERY', 'AWAITING_CUSTOMER') OR fault_group IS NOT NULL)
        AND (status <> 'REDELIVERY' OR (redelivery_mode IS NOT NULL AND receipt_id IS NOT NULL))
        AND (status <> 'AWAITING_CUSTOMER' OR (redelivery_mode IS NULL AND released_at IS NULL))
        AND (status <> 'REDELIVERED' OR redelivery_shipment_id IS NOT NULL)
        AND (redelivery_shipment_id IS NULL OR (released_at IS NOT NULL
             AND status IN ('REDELIVERY', 'REDELIVERED', 'CANCELLED')
             AND redelivery_shipment_id <> shipment_id))
    END);

-- Sales' work list: what is undecided or waits on the customer, by due day.
CREATE INDEX ix_delivery_failure_case_reply_due ON ordering.delivery_failure_case (reply_due_on)
    WHERE NOT legacy AND status IN ('OPEN', 'AWAITING_CUSTOMER');

CREATE TABLE ordering.delivery_failure_decision (
    id                      UUID          NOT NULL,
    case_id                 UUID          NOT NULL,
    seq                     INTEGER       NOT NULL,
    decision                VARCHAR(32)   NOT NULL,
    fault_group             VARCHAR(16)   NOT NULL,
    basis_note              VARCHAR(1000) NOT NULL,
    termination_basis       VARCHAR(16),
    travels_with_batch_id   UUID,
    address_amendment_id    UUID,
    cancellation_fee        NUMERIC(19, 4),
    cancellation_fee_bearer VARCHAR(16),
    fee_net                 NUMERIC(19, 4) NOT NULL DEFAULT 0,
    fee_tax_rate            NUMERIC(5, 2),
    fee_tax                 NUMERIC(19, 4) NOT NULL DEFAULT 0,
    fee_installment_id      UUID,
    redelivery_shipment_id  UUID,
    decided_by              UUID          NOT NULL,
    decided_at              TIMESTAMPTZ   NOT NULL,
    on_behalf               BOOLEAN       NOT NULL DEFAULT FALSE,
    withdrawn_at            TIMESTAMPTZ,
    withdrawn_by            UUID,
    withdrawn_reason        VARCHAR(1000),
    version                 BIGINT        NOT NULL DEFAULT 0,
    created_at              TIMESTAMPTZ   NOT NULL DEFAULT now(),
    created_by              VARCHAR(100),
    last_modified_at        TIMESTAMPTZ,
    last_modified_by        VARCHAR(100),
    CONSTRAINT pk_delivery_failure_decision PRIMARY KEY (id),
    CONSTRAINT uk_delivery_failure_decision_seq UNIQUE (case_id, seq),
    CONSTRAINT fk_delivery_failure_decision_case FOREIGN KEY (case_id)
        REFERENCES ordering.delivery_failure_case (id) ON DELETE RESTRICT,
    CONSTRAINT fk_delivery_failure_decision_batch FOREIGN KEY (travels_with_batch_id)
        REFERENCES ordering.delivery_batch (id) ON DELETE RESTRICT,
    CONSTRAINT fk_delivery_failure_decision_amendment FOREIGN KEY (address_amendment_id)
        REFERENCES ordering.order_address_change (id) ON DELETE RESTRICT,
    CONSTRAINT fk_delivery_failure_decision_fee_item FOREIGN KEY (fee_installment_id)
        REFERENCES payment.installment (id) ON DELETE RESTRICT,
    CONSTRAINT fk_delivery_failure_decision_shipment FOREIGN KEY (redelivery_shipment_id)
        REFERENCES ordering.order_shipment (id) ON DELETE RESTRICT,
    CONSTRAINT fk_delivery_failure_decision_decided_by FOREIGN KEY (decided_by) REFERENCES identity.app_user (id),
    CONSTRAINT fk_delivery_failure_decision_withdrawn_by FOREIGN KEY (withdrawn_by) REFERENCES identity.app_user (id),
    CONSTRAINT ck_delivery_failure_decision_seq CHECK (seq >= 1),
    CONSTRAINT ck_delivery_failure_decision_kind CHECK (decision IN ('REDELIVER_SEPARATE', 'REDELIVER_WITH_NEXT_BATCH',
        'REDELIVER_NEW_ADDRESS', 'HOLD_FOR_CUSTOMER', 'TERMINATE')),
    CONSTRAINT ck_delivery_failure_decision_fault CHECK (fault_group IN ('CUSTOMER', 'SELLER')
        -- GT-6, GT-7: holding the goods and terminating are open only for the customer's fault.
        AND (fault_group = 'CUSTOMER' OR decision NOT IN ('HOLD_FOR_CUSTOMER', 'TERMINATE'))),
    CONSTRAINT ck_delivery_failure_decision_note CHECK (btrim(basis_note) <> ''),
    CONSTRAINT ck_delivery_failure_decision_shape CHECK (
        (decision = 'TERMINATE') = (termination_basis IS NOT NULL)
        AND (termination_basis IS NULL OR termination_basis IN ('AGREED', 'NOTICE'))
        AND (decision = 'REDELIVER_WITH_NEXT_BATCH') = (travels_with_batch_id IS NOT NULL)
        AND (decision = 'REDELIVER_NEW_ADDRESS') = (address_amendment_id IS NOT NULL)
        AND (decision = 'TERMINATE' OR (cancellation_fee IS NULL AND cancellation_fee_bearer IS NULL))
        AND (cancellation_fee IS NULL OR (cancellation_fee >= 0 AND cancellation_fee = trunc(cancellation_fee)))
        AND (redelivery_shipment_id IS NULL OR decision LIKE 'REDELIVER_%')),
    -- 15 BR-35: the fee of a redelivery is due when it is decided - an item opened at once when above 0; a seller's
    -- fault, a hold or a termination carries none.
    CONSTRAINT ck_delivery_failure_decision_fee CHECK (
        fee_net >= 0 AND fee_net = trunc(fee_net) AND fee_tax >= 0 AND fee_tax = trunc(fee_tax)
        AND (fee_net > 0 OR fee_tax = 0)
        AND (fee_net = 0 OR (fault_group = 'CUSTOMER' AND decision LIKE 'REDELIVER_%'))
        AND (fee_net > 0) = (fee_installment_id IS NOT NULL)
        AND (fee_net = 0 OR fee_tax_rate IS NOT NULL)
        AND (fee_tax_rate IS NULL OR (fee_tax_rate >= 0 AND fee_tax_rate <= 100))),
    -- withdrawn_by is null only for the system's withdrawal: the batch a redelivery rode with left without it.
    CONSTRAINT ck_delivery_failure_decision_withdrawn CHECK ((withdrawn_by IS NULL OR withdrawn_at IS NOT NULL)
        AND (withdrawn_at IS NULL) = (withdrawn_reason IS NULL)
        AND (withdrawn_reason IS NULL OR btrim(withdrawn_reason) <> ''))
);
CREATE INDEX ix_delivery_failure_decision_amendment ON ordering.delivery_failure_decision (address_amendment_id)
    WHERE address_amendment_id IS NOT NULL;
CREATE INDEX ix_delivery_failure_decision_batch ON ordering.delivery_failure_decision (travels_with_batch_id)
    WHERE travels_with_batch_id IS NOT NULL;

-- The decision is the record Sales are held to: written once, then only withdrawn (before its release) or completed
-- by the shipment that carried it again (at the handover). Of a GT case, of its own order's batch and amendment.
CREATE FUNCTION ordering.check_delivery_failure_decision() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    failure RECORD;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'delivery failure decision %: decisions are kept', OLD.id USING ERRCODE = 'check_violation';
    END IF;
    SELECT c.order_id, c.legacy, c.delivery_batch_id, c.status INTO failure
      FROM ordering.delivery_failure_case c WHERE c.id = NEW.case_id;
    IF TG_OP = 'INSERT' THEN
        IF failure.legacy THEN
            RAISE EXCEPTION 'delivery failure decision of case %: a D58 case takes no new decision', NEW.case_id
                USING ERRCODE = 'check_violation';
        END IF;
        IF failure.status IN ('REDELIVERED', 'CANCELLED') THEN
            RAISE EXCEPTION 'delivery failure decision of case %: the case is % and takes no decision', NEW.case_id,
                failure.status USING ERRCODE = 'check_violation';
        END IF;
        IF NEW.withdrawn_at IS NOT NULL OR NEW.redelivery_shipment_id IS NOT NULL THEN
            RAISE EXCEPTION 'delivery failure decision of case %: it is recorded in force, not carried out yet',
                NEW.case_id USING ERRCODE = 'check_violation';
        END IF;
        -- One decision in force at a time (GT-30: the next comes once this one is withdrawn or failed again).
        IF EXISTS (SELECT 1 FROM ordering.delivery_failure_decision d
                    WHERE d.case_id = NEW.case_id AND d.withdrawn_at IS NULL
                      AND d.decision IN ('REDELIVER_SEPARATE', 'REDELIVER_WITH_NEXT_BATCH', 'REDELIVER_NEW_ADDRESS')
                      AND d.redelivery_shipment_id IS NULL) THEN
            RAISE EXCEPTION 'delivery failure decision of case %: a redelivery decided is still in force', NEW.case_id
                USING ERRCODE = 'check_violation';
        END IF;
        IF NEW.travels_with_batch_id IS NOT NULL AND NOT EXISTS (
                SELECT 1 FROM ordering.delivery_batch b
                  JOIN ordering.sales_contract sc ON sc.id = b.contract_id
                  JOIN ordering.delivery_batch own ON own.id = failure.delivery_batch_id AND own.contract_id = b.contract_id
                 WHERE b.id = NEW.travels_with_batch_id AND sc.order_id = failure.order_id AND b.seq > own.seq) THEN
            RAISE EXCEPTION 'delivery failure decision of case %: it rides with a later batch of its own contract',
                NEW.case_id USING ERRCODE = 'check_violation';
        END IF;
        IF NEW.address_amendment_id IS NOT NULL AND NOT EXISTS (
                SELECT 1 FROM ordering.order_address_change a
                 WHERE a.id = NEW.address_amendment_id AND a.order_id = failure.order_id) THEN
            RAISE EXCEPTION 'delivery failure decision of case %: the address amendment is one of its order',
                NEW.case_id USING ERRCODE = 'check_violation';
        END IF;
        -- 14 BR-50: a fee above 0 only under a contract that prints the failed-delivery clause.
        IF NEW.fee_net > 0 AND NOT EXISTS (
                SELECT 1 FROM ordering.sales_contract sc
                 WHERE sc.order_id = failure.order_id AND sc.status <> 'CANCELLED'
                   AND sc.failed_delivery_reply_days IS NOT NULL) THEN
            RAISE EXCEPTION 'delivery failure decision of case %: a redelivery fee above 0 needs a contract with the '
                'failed-delivery clause', NEW.case_id USING ERRCODE = 'check_violation';
        END IF;
        RETURN NEW;
    END IF;
    IF NEW.id <> OLD.id OR NEW.case_id <> OLD.case_id OR NEW.seq <> OLD.seq OR NEW.decision <> OLD.decision
        OR NEW.fault_group <> OLD.fault_group OR NEW.basis_note <> OLD.basis_note
        OR NEW.termination_basis IS DISTINCT FROM OLD.termination_basis
        OR NEW.travels_with_batch_id IS DISTINCT FROM OLD.travels_with_batch_id
        OR NEW.address_amendment_id IS DISTINCT FROM OLD.address_amendment_id
        OR NEW.cancellation_fee IS DISTINCT FROM OLD.cancellation_fee
        OR NEW.cancellation_fee_bearer IS DISTINCT FROM OLD.cancellation_fee_bearer
        OR NEW.fee_net <> OLD.fee_net OR NEW.fee_tax_rate IS DISTINCT FROM OLD.fee_tax_rate
        OR NEW.fee_tax <> OLD.fee_tax OR NEW.fee_installment_id IS DISTINCT FROM OLD.fee_installment_id
        OR NEW.decided_by <> OLD.decided_by OR NEW.decided_at <> OLD.decided_at OR NEW.on_behalf <> OLD.on_behalf
        OR (OLD.withdrawn_at IS NOT NULL AND (NEW.withdrawn_at IS DISTINCT FROM OLD.withdrawn_at
            OR NEW.withdrawn_by IS DISTINCT FROM OLD.withdrawn_by
            OR NEW.withdrawn_reason IS DISTINCT FROM OLD.withdrawn_reason))
        OR (OLD.redelivery_shipment_id IS NOT NULL
            AND NEW.redelivery_shipment_id IS DISTINCT FROM OLD.redelivery_shipment_id)
        OR (NEW.withdrawn_at IS NOT NULL AND NEW.redelivery_shipment_id IS NOT NULL) THEN
        RAISE EXCEPTION 'delivery failure decision %: written once; only withdrawn, or completed by its handover',
            OLD.id USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER tg_delivery_failure_decision BEFORE INSERT OR UPDATE OR DELETE ON ordering.delivery_failure_decision
    FOR EACH ROW EXECUTE FUNCTION ordering.check_delivery_failure_decision();

CREATE OR REPLACE FUNCTION ordering.check_delivery_failure_case() RETURNS TRIGGER LANGUAGE plpgsql AS $function$
DECLARE
    shipment   RECORD;
    receipt    RECORD;
    attaching  BOOLEAN;
    withdrawing BOOLEAN;
    settling   BOOLEAN;
    refunding  BOOLEAN;
    reopening  BOOLEAN;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'delivery failure case % of order %: cases are kept', OLD.id, OLD.order_id
            USING ERRCODE = 'check_violation';
    END IF;
    -- P7a (17 §4.15, §5.7; GT-1 ... GT-9, GT-30): a case opened since the failure-case rewrite is not D58's. Its own
    -- rules below; the D58 rules after this branch keep governing the legacy rows, which never take a GT write.
    IF TG_OP = 'UPDATE' AND NEW.legacy IS DISTINCT FROM OLD.legacy THEN
        RAISE EXCEPTION 'delivery failure case % of order %: legacy or not is fixed', OLD.id, OLD.order_id
            USING ERRCODE = 'check_violation';
    END IF;
    IF NOT NEW.legacy THEN
        IF TG_OP = 'INSERT' THEN
            SELECT s.order_id, s.status, s.delivery_batch_id, s.failure_reason, s.units_closed_at INTO shipment
              FROM ordering.order_shipment s WHERE s.id = NEW.shipment_id;
            -- Opened at the failure itself (driver, on-behalf or correction), never at a report or a receipt.
            IF NOT FOUND OR shipment.order_id <> NEW.order_id OR shipment.status <> 'DELIVERY_FAILED'
                OR shipment.units_closed_at IS NOT NULL THEN
                RAISE EXCEPTION 'delivery failure case of order %: shipment % is not a failed shipment of that order',
                    NEW.order_id, NEW.shipment_id USING ERRCODE = 'check_violation';
            END IF;
            IF shipment.delivery_batch_id IS DISTINCT FROM NEW.delivery_batch_id
                OR coalesce(shipment.failure_reason, 'OTHER') <> NEW.failure_reason
                OR NEW.failed_shipment_id IS DISTINCT FROM NEW.shipment_id OR NEW.status <> 'OPEN'
                OR NEW.receipt_id IS NOT NULL OR NEW.decided_at IS NOT NULL THEN
                RAISE EXCEPTION 'delivery failure case of order %: it opens OPEN, undecided, with no goods back, '
                    'carrying its shipment''s batch and reason', NEW.order_id USING ERRCODE = 'check_violation';
            END IF;
            RETURN NEW;
        END IF;
        reopening := OLD.status = 'REDELIVERY' AND NEW.status = 'OPEN'
            AND NEW.failed_shipment_id IS DISTINCT FROM OLD.failed_shipment_id;
        IF NEW.order_id IS DISTINCT FROM OLD.order_id OR NEW.shipment_id IS DISTINCT FROM OLD.shipment_id
            OR NEW.delivery_batch_id IS DISTINCT FROM OLD.delivery_batch_id
            OR NEW.opened_at IS DISTINCT FROM OLD.opened_at
            OR NEW.first_failed_on IS DISTINCT FROM OLD.first_failed_on
            OR NEW.reply_due_on IS DISTINCT FROM OLD.reply_due_on THEN
            -- GT-4: the answer period runs from the first failure and is never reset, not even by GT-30.
            RAISE EXCEPTION 'delivery failure case % of order %: what it is about and its answer period do not change',
                OLD.id, OLD.order_id USING ERRCODE = 'check_violation';
        END IF;
        IF OLD.status IN ('REDELIVERED', 'CANCELLED') AND (NEW.status IS DISTINCT FROM OLD.status
                OR NEW.closed_at IS DISTINCT FROM OLD.closed_at OR NEW.closed_reason IS DISTINCT FROM OLD.closed_reason
                OR NEW.decided_at IS DISTINCT FROM OLD.decided_at
                OR NEW.redelivery_shipment_id IS DISTINCT FROM OLD.redelivery_shipment_id
                OR NEW.failed_shipment_id IS DISTINCT FROM OLD.failed_shipment_id
                OR (NEW.receipt_id IS DISTINCT FROM OLD.receipt_id AND OLD.receipt_id IS NOT NULL)) THEN
            -- 17 §4.6 step 20: a closed case is never reopened; goods coming back later only book in their receipt.
            RAISE EXCEPTION 'delivery failure case % of order %: it is % and does not change', OLD.id, OLD.order_id,
                OLD.status USING ERRCODE = 'check_violation';
        END IF;
        IF NEW.status <> OLD.status AND NOT (
               (OLD.status = 'OPEN' AND NEW.status IN ('REDELIVERY', 'AWAITING_CUSTOMER', 'CANCELLED'))
            OR (OLD.status = 'AWAITING_CUSTOMER' AND NEW.status IN ('OPEN', 'REDELIVERY', 'CANCELLED'))
            OR (OLD.status = 'REDELIVERY' AND NEW.status IN ('OPEN', 'REDELIVERED', 'CANCELLED'))) THEN
            RAISE EXCEPTION 'delivery failure case % of order %: % -> % is not a transition', OLD.id, OLD.order_id,
                OLD.status, NEW.status USING ERRCODE = 'check_violation';
        END IF;
        -- GT-30: a redelivery that failed again brings the case back OPEN, about the shipment that failed now; its
        -- goods come back on that shipment's own receipt, so the receipt columns start again.
        IF NEW.failed_shipment_id IS DISTINCT FROM OLD.failed_shipment_id AND NOT (reopening
                AND NEW.failed_shipment_id = OLD.redelivery_shipment_id AND NEW.redelivery_shipment_id IS NULL
                AND EXISTS (SELECT 1 FROM ordering.order_shipment s WHERE s.id = NEW.failed_shipment_id
                               AND s.order_id = NEW.order_id AND s.status = 'DELIVERY_FAILED')) THEN
            RAISE EXCEPTION 'delivery failure case % of order %: it moves to a shipment only when its redelivery '
                'failed again', OLD.id, OLD.order_id USING ERRCODE = 'check_violation';
        END IF;
        IF OLD.receipt_id IS NOT NULL AND NOT reopening AND (NEW.receipt_id IS DISTINCT FROM OLD.receipt_id
                OR NEW.receipt_number IS DISTINCT FROM OLD.receipt_number
                OR NEW.goods_back_at IS DISTINCT FROM OLD.goods_back_at) THEN
            RAISE EXCEPTION 'delivery failure case % of order %: its return receipt does not change', OLD.id,
                OLD.order_id USING ERRCODE = 'check_violation';
        END IF;
        IF reopening AND NEW.receipt_id IS NOT NULL THEN
            RAISE EXCEPTION 'delivery failure case % of order %: reopened, it waits for the goods of the shipment that '
                'failed again', OLD.id, OLD.order_id USING ERRCODE = 'check_violation';
        END IF;
        IF NEW.receipt_id IS NOT NULL AND NEW.receipt_id IS DISTINCT FROM OLD.receipt_id THEN
            SELECT r.receipt_type, r.status, r.return_shipment_id, r.customer_order_id, r.warehouse_id, r.receipt_number
              INTO receipt FROM procurement.goods_receipts r WHERE r.id = NEW.receipt_id;
            IF NOT FOUND OR receipt.receipt_type <> 'RETURN' OR receipt.status <> 'CLOSED'
                OR receipt.return_shipment_id IS DISTINCT FROM NEW.failed_shipment_id
                OR receipt.customer_order_id IS DISTINCT FROM NEW.order_id
                OR receipt.receipt_number IS DISTINCT FROM NEW.receipt_number THEN
                RAISE EXCEPTION 'delivery failure case % of order %: receipt % is not the closed return receipt of '
                    'shipment %', OLD.id, OLD.order_id, NEW.receipt_number, NEW.failed_shipment_id
                    USING ERRCODE = 'check_violation';
            END IF;
        END IF;
        IF (NEW.failure_reason IS DISTINCT FROM OLD.failure_reason OR NEW.failure_note IS DISTINCT FROM OLD.failure_note)
            AND NOT (NEW.status = 'OPEN' AND NEW.failure_reason = (SELECT coalesce(s.failure_reason, 'OTHER')
                                                                    FROM ordering.order_shipment s
                                                                   WHERE s.id = NEW.failed_shipment_id)) THEN
            RAISE EXCEPTION 'delivery failure case % of order %: it carries the reason of the shipment that failed',
                OLD.id, OLD.order_id USING ERRCODE = 'check_violation';
        END IF;
        IF OLD.released_at IS NOT NULL AND NEW.released_at IS DISTINCT FROM OLD.released_at AND NOT reopening THEN
            -- 17 §4.15: a decision released to the warehouse is no longer withdrawn (DELIVERY_FAILURE_ALREADY_RELEASED).
            RAISE EXCEPTION 'delivery failure case % of order %: it was released on %; that does not change', OLD.id,
                OLD.order_id, OLD.released_at USING ERRCODE = 'check_violation';
        END IF;
        IF OLD.released_at IS NULL AND NEW.released_at IS NOT NULL AND NEW.travels_with_batch_id IS NOT NULL
            AND NOT EXISTS (SELECT 1 FROM ordering.delivery_batch_release r
                             WHERE r.delivery_batch_id = NEW.travels_with_batch_id
                               AND r.released_at = NEW.released_at) THEN
            -- BR-42: goods riding with the next batch are released with it, in one step.
            RAISE EXCEPTION 'delivery failure case % of order %: goods riding with the next batch are released with '
                'it, in one step', OLD.id, OLD.order_id USING ERRCODE = 'check_violation';
        END IF;
        IF NEW.redelivery_shipment_id IS NOT NULL AND NEW.redelivery_shipment_id IS DISTINCT FROM OLD.redelivery_shipment_id
            AND NOT EXISTS (SELECT 1 FROM ordering.order_shipment s
                             WHERE s.id = NEW.redelivery_shipment_id AND s.order_id = NEW.order_id) THEN
            RAISE EXCEPTION 'delivery failure case % of order %: its redelivery is a shipment of that order', OLD.id,
                OLD.order_id USING ERRCODE = 'check_violation';
        END IF;
        -- The decision in force is the latest row of delivery_failure_decision not withdrawn; written before the case.
        IF NEW.status IN ('REDELIVERY', 'AWAITING_CUSTOMER') AND NEW.decided_at IS DISTINCT FROM OLD.decided_at
            AND NOT EXISTS (SELECT 1 FROM ordering.delivery_failure_decision d
                             WHERE d.case_id = NEW.id AND d.decided_at = NEW.decided_at AND d.withdrawn_at IS NULL
                               AND d.decision IN ('REDELIVER_SEPARATE', 'REDELIVER_WITH_NEXT_BATCH',
                                                  'REDELIVER_NEW_ADDRESS', 'HOLD_FOR_CUSTOMER')) THEN
            RAISE EXCEPTION 'delivery failure case % of order %: a decision is recorded before the case follows it',
                OLD.id, OLD.order_id USING ERRCODE = 'check_violation';
        END IF;
        RETURN NEW;
    END IF;
    IF TG_OP = 'INSERT' THEN
        SELECT s.order_id, s.status, s.delivery_batch_id, s.failure_reason, s.units_closed_at INTO shipment
          FROM ordering.order_shipment s WHERE s.id = NEW.shipment_id;
        IF NOT FOUND OR shipment.order_id <> NEW.order_id OR shipment.status <> 'RETURNED' THEN
            RAISE EXCEPTION 'delivery failure case of order %: shipment % is not a returned shipment of that order',
                NEW.order_id, NEW.shipment_id USING ERRCODE = 'check_violation';
        END IF;
        -- A shipment written before failure reasons were recorded has none: its case says OTHER.
        IF shipment.delivery_batch_id IS DISTINCT FROM NEW.delivery_batch_id
            OR coalesce(shipment.failure_reason, 'OTHER') <> NEW.failure_reason THEN
            RAISE EXCEPTION 'delivery failure case of order %: it carries its shipment''s delivery batch and failure reason',
                NEW.order_id USING ERRCODE = 'check_violation';
        END IF;
        IF NEW.status <> 'OPEN' THEN
            RAISE EXCEPTION 'delivery failure case of order %: it is opened OPEN, for Sales to decide', NEW.order_id
                USING ERRCODE = 'check_violation';
        END IF;
        IF NEW.receipt_id IS NULL THEN
            -- 17 §4.15 step 62: opened at the carrier's report, for a reason Sales decide, the goods on their way.
            IF shipment.units_closed_at IS NOT NULL OR NEW.failure_reason IN ('LOST', 'DAMAGED') THEN
                RAISE EXCEPTION 'delivery failure case of order %: only goods of a reason Sales decide, still on their '
                    'way back, open a case before their receipt', NEW.order_id USING ERRCODE = 'check_violation';
            END IF;
            RETURN NEW;
        END IF;
        SELECT r.receipt_type, r.status, r.return_shipment_id, r.customer_order_id, r.warehouse_id, r.receipt_number
          INTO receipt FROM procurement.goods_receipts r WHERE r.id = NEW.receipt_id;
        IF NOT FOUND OR receipt.receipt_type <> 'RETURN' OR receipt.status <> 'CLOSED'
            OR receipt.return_shipment_id IS DISTINCT FROM NEW.shipment_id
            OR receipt.customer_order_id IS DISTINCT FROM NEW.order_id
            OR receipt.warehouse_id IS DISTINCT FROM NEW.warehouse_id
            OR receipt.receipt_number IS DISTINCT FROM NEW.receipt_number THEN
            RAISE EXCEPTION 'delivery failure case of order %: receipt % is not the closed return receipt of shipment %',
                NEW.order_id, NEW.receipt_number, NEW.shipment_id USING ERRCODE = 'check_violation';
        END IF;
        -- A case opened at its receipt (every writer before this change): the answer period counts from its opening.
        NEW.goods_back_at := coalesce(NEW.goods_back_at, NEW.opened_at);
        RETURN NEW;
    END IF;
    -- The receipt of a case opened at the report: written once - also on a case Sales terminated meanwhile - with the
    -- warehouse the goods came back to.
    attaching := OLD.receipt_id IS NULL AND NEW.receipt_id IS NOT NULL;
    -- Review C1 (owner decision 1): a decision to deliver again withdrawn before its release - back to OPEN, every
    -- column of the decision cleared, nothing charged. Round 3 R3-4: goods riding with the next batch whose batch left
    -- without them are withdrawn the same way after their release (the release cleared too).
    withdrawing := OLD.status = 'REDELIVERY' AND NEW.status = 'OPEN';
    -- Round 6 m6-1: the answer period's restart point moves only with a missed-ride withdrawal, to its time.
    IF NEW.last_missed_ride_at IS DISTINCT FROM OLD.last_missed_ride_at AND NOT (withdrawing
            AND NEW.redelivery_withdrawn_reason = 'MISSED_RIDE'
            AND NEW.last_missed_ride_at = NEW.redelivery_withdrawn_at) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: the last missed ride is set only by a missed-ride '
            'withdrawal', OLD.id, OLD.order_id USING ERRCODE = 'check_violation';
    END IF;
    -- Round 4 R4-1 / m4-5: released and withdrawn only as a missed ride - its batch left - recorded as such. An
    -- order_shipment row exists only from its handover (handed_over_at NOT NULL), so the row of the batch is "some of
    -- it handed over"; "all of it" lives in fulfillment's shipments, which this schema does not read - the order
    -- service checks it (DeliveryBatchService.onItsWayOut, round 5 m5-2).
    IF withdrawing AND OLD.released_at IS NOT NULL AND (NEW.redelivery_withdrawn_reason IS DISTINCT FROM 'MISSED_RIDE'
            OR NOT EXISTS (SELECT 1 FROM ordering.order_shipment s
                            WHERE s.order_id = OLD.order_id AND s.delivery_batch_id = OLD.travels_with_batch_id)) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: a released redelivery is withdrawn only once its batch '
            'left without it', OLD.id, OLD.order_id USING ERRCODE = 'check_violation';
    END IF;
    IF withdrawing AND ((OLD.released_at IS NOT NULL AND OLD.redelivery_mode IS DISTINCT FROM 'WITH_NEXT_BATCH')
            OR NEW.released_at IS NOT NULL OR NEW.released_by IS NOT NULL OR NEW.decided_at IS NOT NULL
            OR NEW.decided_by IS NOT NULL OR NEW.decision_note IS NOT NULL OR NEW.decided_cause IS NOT NULL
            OR NEW.termination_basis IS NOT NULL OR NEW.redelivery_mode IS NOT NULL
            OR NEW.travels_with_batch_id IS NOT NULL OR NEW.failed_trip_fee IS NOT NULL
            OR NEW.fee_installment_id IS NOT NULL OR NEW.carrier_claim) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: only a redelivery not released is withdrawn, its whole '
            'decision cleared', OLD.id, OLD.order_id USING ERRCODE = 'check_violation';
    END IF;
    -- Round 3 R3-1/2/3 (owner): the fee of a redelivery is re-evaluated from the facts of its trip after REDELIVERED -
    -- PENDING, CHARGED (failed_trip_fee, fee_installment_id: the item in force) or DROPPED (redelivery_fee_cancelled_at)
    -- - as often as the facts change; only those columns move then, and the refund owed for a paid part never falls.
    settling := OLD.status = 'REDELIVERED' AND NEW.status = 'REDELIVERED' AND OLD.redelivery_mode IS NOT NULL
        AND (NEW.redelivery_fee_state IS DISTINCT FROM OLD.redelivery_fee_state
             OR NEW.failed_trip_fee IS DISTINCT FROM OLD.failed_trip_fee
             OR NEW.fee_installment_id IS DISTINCT FROM OLD.fee_installment_id
             OR NEW.redelivery_fee_cancelled_at IS DISTINCT FROM OLD.redelivery_fee_cancelled_at
             OR NEW.redelivery_fee_cancelled_item_id IS DISTINCT FROM OLD.redelivery_fee_cancelled_item_id);
    -- (The refund owed moving alone is not settling: only a refund or a void row moves it then, below.)
    -- Round 4 R4-4, round 5 m5-2: the refund owed falls to 0 only with Accounting's refund of that whole figure
    -- recorded in this transaction, and rises back only with a void of one recorded in this transaction (the rows are
    -- written before the case: created_at = NOW(), the transaction's own time).
    refunding := OLD.status = 'REDELIVERED' AND NOT settling
        AND ((OLD.redelivery_fee_refund_owed > 0 AND NEW.redelivery_fee_refund_owed = 0
              AND EXISTS (SELECT 1 FROM ordering.delivery_failure_fee_refund r
                           WHERE r.case_id = OLD.id AND r.amount = OLD.redelivery_fee_refund_owed
                             AND r.created_at = NOW()))
          OR (NEW.redelivery_fee_refund_owed > OLD.redelivery_fee_refund_owed
              AND EXISTS (SELECT 1 FROM ordering.delivery_failure_fee_refund_void v
                            JOIN ordering.delivery_failure_fee_refund r ON r.id = v.refund_id
                           WHERE r.case_id = OLD.id
                             AND r.amount = NEW.redelivery_fee_refund_owed - OLD.redelivery_fee_refund_owed
                             AND v.created_at = NOW())));
    -- A charge undone only adds what was paid on the item it cancels (round 5 m5-2): never lowers the figure.
    IF settling AND NEW.redelivery_fee_refund_owed < OLD.redelivery_fee_refund_owed THEN
        RAISE EXCEPTION 'delivery failure case % of order %: the refund owed falls only by a refund recorded', OLD.id,
            OLD.order_id USING ERRCODE = 'check_violation';
    END IF;
    IF (NOT settling AND NOT refunding AND (NEW.redelivery_fee_state IS DISTINCT FROM OLD.redelivery_fee_state
                              AND NOT (OLD.status = 'REDELIVERY' AND NEW.status = 'REDELIVERED')
                              OR NEW.redelivery_fee_cancelled_at IS DISTINCT FROM OLD.redelivery_fee_cancelled_at
                              OR NEW.redelivery_fee_cancelled_item_id IS DISTINCT FROM OLD.redelivery_fee_cancelled_item_id
                              OR NEW.redelivery_fee_refund_owed IS DISTINCT FROM OLD.redelivery_fee_refund_owed))
        -- m4-5: an item in force is replaced only through leaving CHARGED, which cancels it.
        OR (OLD.redelivery_fee_state = 'CHARGED' AND NEW.redelivery_fee_state = 'CHARGED'
            AND NEW.fee_installment_id IS DISTINCT FROM OLD.fee_installment_id) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: a redelivery fee moves only on a REDELIVERED case, by '
            'its trip''s facts or a refund recorded', OLD.id, OLD.order_id USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.receipt_id IS NOT NULL AND (NEW.receipt_id IS DISTINCT FROM OLD.receipt_id
            OR NEW.receipt_number IS DISTINCT FROM OLD.receipt_number
            OR NEW.goods_back_at IS DISTINCT FROM OLD.goods_back_at) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: its return receipt does not change', OLD.id, OLD.order_id
            USING ERRCODE = 'check_violation';
    END IF;
    IF attaching THEN
        SELECT r.receipt_type, r.status, r.return_shipment_id, r.customer_order_id, r.warehouse_id, r.receipt_number
          INTO receipt FROM procurement.goods_receipts r WHERE r.id = NEW.receipt_id;
        IF NOT FOUND OR receipt.receipt_type <> 'RETURN' OR receipt.status <> 'CLOSED'
            OR receipt.return_shipment_id IS DISTINCT FROM NEW.shipment_id
            OR receipt.customer_order_id IS DISTINCT FROM NEW.order_id
            OR receipt.warehouse_id IS DISTINCT FROM NEW.warehouse_id
            OR receipt.receipt_number IS DISTINCT FROM NEW.receipt_number THEN
            RAISE EXCEPTION 'delivery failure case % of order %: receipt % is not the closed return receipt of shipment %',
                OLD.id, OLD.order_id, NEW.receipt_number, NEW.shipment_id USING ERRCODE = 'check_violation';
        END IF;
    END IF;
    -- While its goods are on their way back an OPEN case follows its shipment's reason (corrected within the waiting
    -- reasons); from its receipt, or its decision, the reason is fixed.
    IF (NEW.failure_reason IS DISTINCT FROM OLD.failure_reason OR NEW.failure_note IS DISTINCT FROM OLD.failure_note)
        AND NOT (OLD.receipt_id IS NULL AND OLD.status = 'OPEN' AND NEW.failure_reason = (
                    SELECT coalesce(s.failure_reason, 'OTHER') FROM ordering.order_shipment s
                     WHERE s.id = NEW.shipment_id)) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: its failure reason is fixed', OLD.id, OLD.order_id
            USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.order_id IS DISTINCT FROM OLD.order_id OR NEW.shipment_id IS DISTINCT FROM OLD.shipment_id
        OR NEW.delivery_batch_id IS DISTINCT FROM OLD.delivery_batch_id
        OR (NEW.warehouse_id IS DISTINCT FROM OLD.warehouse_id AND NOT attaching)
        OR NEW.opened_at IS DISTINCT FROM OLD.opened_at THEN
        RAISE EXCEPTION 'delivery failure case % of order %: what it is about does not change', OLD.id, OLD.order_id
            USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.status IN ('REDELIVERED', 'CANCELLED') AND (NEW.status IS DISTINCT FROM OLD.status
            OR NEW.decided_at IS DISTINCT FROM OLD.decided_at OR NEW.decision_note IS DISTINCT FROM OLD.decision_note
            OR NEW.closed_at IS DISTINCT FROM OLD.closed_at OR NEW.closed_by IS DISTINCT FROM OLD.closed_by
            OR NEW.decided_cause IS DISTINCT FROM OLD.decided_cause
            OR NEW.termination_basis IS DISTINCT FROM OLD.termination_basis
            OR (NEW.failed_trip_fee IS DISTINCT FROM OLD.failed_trip_fee AND NOT settling)
            OR NEW.redelivery_shipment_id IS DISTINCT FROM OLD.redelivery_shipment_id
            OR NOT (attaching OR settling OR refunding)) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: it is % and does not change', OLD.id, OLD.order_id,
            OLD.status USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.status <> OLD.status AND NOT (
           (OLD.status = 'OPEN' AND NEW.status IN ('REDELIVERY', 'CANCELLED'))
        OR (OLD.status = 'REDELIVERY' AND NEW.status IN ('REDELIVERED', 'CANCELLED'))
        OR withdrawing) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: % -> % is not a transition', OLD.id, OLD.order_id,
            OLD.status, NEW.status USING ERRCODE = 'check_violation';
    END IF;
    -- The decision and the release are made once.
    IF OLD.decided_at IS NOT NULL AND NOT withdrawing AND (NEW.decided_at IS DISTINCT FROM OLD.decided_at
            OR NEW.decided_by IS DISTINCT FROM OLD.decided_by) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: it was decided on %; that does not change', OLD.id,
            OLD.order_id, OLD.decided_at USING ERRCODE = 'check_violation';
    END IF;
    -- Redelivery spec r2, review item 9: the cause Sales found and the footing of a termination are recorded once.
    IF (OLD.decided_cause IS NOT NULL AND NEW.decided_cause IS DISTINCT FROM OLD.decided_cause AND NOT withdrawing)
        OR (OLD.termination_basis IS NOT NULL AND NEW.termination_basis IS DISTINCT FROM OLD.termination_basis) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: the cause decided and the footing of its termination do '
            'not change', OLD.id, OLD.order_id USING ERRCODE = 'check_violation';
    END IF;
    -- Redelivery spec PR 2: the decision to deliver again - its mode, batch, fee, rate and VAT -
    -- is written once, with the decision; only the fee item comes later, at the handover.
    IF OLD.redelivery_mode IS NOT NULL AND NOT withdrawing
        AND (NEW.redelivery_mode IS DISTINCT FROM OLD.redelivery_mode
            OR NEW.travels_with_batch_id IS DISTINCT FROM OLD.travels_with_batch_id
            OR NEW.redelivery_fee_net IS DISTINCT FROM OLD.redelivery_fee_net
            OR NEW.redelivery_fee_tax_rate IS DISTINCT FROM OLD.redelivery_fee_tax_rate
            OR NEW.redelivery_fee_tax IS DISTINCT FROM OLD.redelivery_fee_tax) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: the decision to deliver again does not change', OLD.id,
            OLD.order_id USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.redelivery_mode IS NULL AND NEW.redelivery_mode IS NOT NULL AND NOT (
            OLD.status = 'OPEN' AND NEW.status = 'REDELIVERY') THEN
        RAISE EXCEPTION 'delivery failure case % of order %: a redelivery is decided on an OPEN case', OLD.id,
            OLD.order_id USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.redelivery_mode IS NULL AND NEW.travels_with_batch_id IS NOT NULL AND NOT EXISTS (
            SELECT 1 FROM ordering.delivery_batch b
              JOIN ordering.sales_contract sc ON sc.id = b.contract_id
              JOIN ordering.delivery_batch own ON own.id = NEW.delivery_batch_id AND own.contract_id = b.contract_id
             WHERE b.id = NEW.travels_with_batch_id AND sc.order_id = NEW.order_id AND b.seq > own.seq) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: it rides with a later batch of its own contract', OLD.id,
            OLD.order_id USING ERRCODE = 'check_violation';
    END IF;
    -- Review money m6 (invariant twice): a fee above 0 only on a contract that prints the failed-delivery clause - the
    -- reply days the clause states (FailedDeliveryReplyDays.printed).
    IF OLD.redelivery_mode IS NULL AND NEW.redelivery_fee_net > 0 AND NOT EXISTS (
            SELECT 1 FROM ordering.sales_contract sc
             WHERE sc.order_id = NEW.order_id AND sc.status <> 'CANCELLED'
               AND sc.failed_delivery_reply_days IS NOT NULL) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: a redelivery fee above 0 needs a contract with the '
            'failed-delivery clause', OLD.id, OLD.order_id USING ERRCODE = 'check_violation';
    END IF;
    -- Review C1 / S2 (owner decisions 1-2): goods ride with a batch not released yet, and are released in the same
    -- step as it - never alone, never after it left.
    IF OLD.redelivery_mode IS NULL AND NEW.travels_with_batch_id IS NOT NULL AND EXISTS (
            SELECT 1 FROM ordering.delivery_batch_release r WHERE r.delivery_batch_id = NEW.travels_with_batch_id) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: it rides with a batch not released yet', OLD.id,
            OLD.order_id USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.released_at IS NULL AND NEW.released_at IS NOT NULL AND NEW.travels_with_batch_id IS NOT NULL
        AND NOT EXISTS (SELECT 1 FROM ordering.delivery_batch_release r
                         WHERE r.delivery_batch_id = NEW.travels_with_batch_id AND r.released_at = NEW.released_at) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: goods riding with the next batch are released with it, in '
            'one step', OLD.id, OLD.order_id USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.failed_trip_fee IS NOT NULL AND NOT settling AND (NEW.failed_trip_fee IS DISTINCT FROM OLD.failed_trip_fee
            OR NEW.fee_installment_id IS DISTINCT FROM OLD.fee_installment_id) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: the fee of the failed trip does not change', OLD.id,
            OLD.order_id USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.released_at IS NOT NULL AND NOT withdrawing AND (NEW.released_at IS DISTINCT FROM OLD.released_at
            OR NEW.released_by IS DISTINCT FROM OLD.released_by) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: it was released on %; that does not change', OLD.id,
            OLD.order_id, OLD.released_at USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.redelivery_shipment_id IS NOT NULL AND NOT EXISTS (
            SELECT 1 FROM ordering.order_shipment s
             WHERE s.id = NEW.redelivery_shipment_id AND s.order_id = NEW.order_id) THEN
        RAISE EXCEPTION 'delivery failure case % of order %: its redelivery is a shipment of that order', OLD.id,
            OLD.order_id USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$function$;

-- 15 BR-35: a GT redelivery's fee item is opened at the decision and named by the decision, not by the case (the case's
-- fee columns are D58's). The deferred check of a FAILED_TRIP_FEE item accepts either owner.
CREATE OR REPLACE FUNCTION payment.check_delivery_failure_fee_item() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.milestone = 'FAILED_TRIP_FEE' AND NOT EXISTS (
            SELECT 1 FROM ordering.delivery_failure_case c
             WHERE c.fee_installment_id = NEW.id AND c.order_id = NEW.order_id AND c.failed_trip_fee = NEW.amount)
        AND NOT EXISTS (
            SELECT 1 FROM ordering.delivery_failure_decision d
              JOIN ordering.delivery_failure_case c ON c.id = d.case_id
             WHERE d.fee_installment_id = NEW.id AND c.order_id = NEW.order_id
               AND d.fee_net + d.fee_tax = NEW.amount) THEN
        RAISE EXCEPTION 'fee item % of contract %: no delivery failure case of its order owes it', NEW.seq,
            NEW.contract_number USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END;
$$;
