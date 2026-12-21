-- =============================================================================
-- The redelivery fee is entered by the Accountant, not typed by Sales at the decision (owner decision 18/12/2026,
-- "bỏ hẳn phí vận chuyển": the unit price carries freight; only two fees of the customer's fault remain and the
-- Accountant prices both). Sales decide; a redelivery for the customer's fault under the failed-delivery clause
-- EXPECTS a fee, which the Accountant enters once, 0 allowed, through
-- POST /orders/{id}/delivery-failures/{caseId}/decisions/{decisionId}/fee. The FAILED_TRIP_FEE item opens at the entry
-- and is due from then (15 BR-35 moves from the decision to the entry). Nothing of the redelivery waits for it.
--
--   fee_expected    set at the decision: REDELIVER_% for the CUSTOMER's fault under a contract printing the clause
--                   (ordering.contract_charges_failed_delivery, 14 BR-50); never changes.
--   fee_entered_at  when the Accountant entered the fee (0 included) and who; NULL while pending or when none is
--   fee_entered_by  expected.
--
-- The fee columns (fee_net, fee_tax_rate, fee_tax, fee_installment_id, fee_entered_at, fee_entered_by) move exactly
-- once, from not entered to entered, on a decision that expects a fee and still stands (tg_delivery_failure_decision);
-- the clause is checked at that move now, not at the insert. A decision withdrawn before the entry charges nothing and
-- takes no fee afterwards; one withdrawn after keeps GT-44 as it was. payment.check_delivery_failure_fee_item needs no
-- change: the item is still charged before the decision row names it, checked at commit.
--
-- Rows written before: a fee above 0 was typed by Sales at the decision - it counts as expected and entered then, by
-- the decider; a redelivery of the customer's fault under the clause decided with 0 counts as entered at 0. Nothing old
-- is left pending.
--
-- And the permission sales-redelivery-fees READ / CREATE: ACCOUNTANT and SYSTEM_ADMIN; each role gaining it advances
-- app_role.version in this file (ADR-0008).
-- =============================================================================

ALTER TABLE ordering.delivery_failure_decision
    ADD COLUMN fee_expected   BOOLEAN     NOT NULL DEFAULT FALSE,
    ADD COLUMN fee_entered_at TIMESTAMPTZ NULL,
    ADD COLUMN fee_entered_by UUID        NULL,
    ADD CONSTRAINT fk_delivery_failure_decision_fee_entered_by FOREIGN KEY (fee_entered_by)
        REFERENCES identity.app_user (id);

-- The backfill writes only the new columns, which the trigger function of V20270401000600 does not look at.
UPDATE ordering.delivery_failure_decision d
   SET fee_expected = TRUE, fee_entered_at = d.decided_at, fee_entered_by = d.decided_by
  FROM ordering.delivery_failure_case c
 WHERE c.id = d.case_id
   AND (d.fee_net > 0
        OR (d.fault_group = 'CUSTOMER' AND d.decision LIKE 'REDELIVER_%'
            AND ordering.contract_charges_failed_delivery(c.order_id)));

ALTER TABLE ordering.delivery_failure_decision
    ADD CONSTRAINT ck_delivery_failure_decision_fee_entry CHECK (
        (fee_entered_at IS NULL) = (fee_entered_by IS NULL)
        AND (fee_entered_at IS NULL OR fee_expected)
        AND (NOT fee_expected OR (fault_group = 'CUSTOMER' AND decision LIKE 'REDELIVER_%'))
        AND (fee_net = 0 OR fee_entered_at IS NOT NULL));

-- Accounting's worklist (GET /orders/delivery-failures/fees-pending): exactly the decisions waiting for a fee.
CREATE INDEX ix_delivery_failure_decision_fee_pending ON ordering.delivery_failure_decision (decided_at)
    WHERE fee_expected AND fee_entered_at IS NULL AND withdrawn_at IS NULL;
CREATE INDEX ix_delivery_failure_decision_fee_entered_by ON ordering.delivery_failure_decision (fee_entered_by)
    WHERE fee_entered_by IS NOT NULL;

CREATE OR REPLACE FUNCTION ordering.check_delivery_failure_decision() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    failure RECORD;
    fee_moved BOOLEAN;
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
        -- Owner decision 18/12/2026: a decision is recorded with no fee; it expects one exactly for a redelivery of the
        -- customer's fault under the failed-delivery clause (14 BR-50), which the Accountant enters afterwards.
        IF NEW.fee_net <> 0 OR NEW.fee_tax <> 0 OR NEW.fee_tax_rate IS NOT NULL OR NEW.fee_installment_id IS NOT NULL
            OR NEW.fee_entered_at IS NOT NULL OR NEW.fee_entered_by IS NOT NULL THEN
            RAISE EXCEPTION 'delivery failure decision of case %: Sales decide, the Accountant enters the fee later',
                NEW.case_id USING ERRCODE = 'check_violation';
        END IF;
        IF NEW.fee_expected IS DISTINCT FROM (NEW.fault_group = 'CUSTOMER' AND NEW.decision LIKE 'REDELIVER_%'
                AND ordering.contract_charges_failed_delivery(failure.order_id)) THEN
            RAISE EXCEPTION 'delivery failure decision of case %: a fee is expected exactly for a redelivery of the '
                'customer''s fault under the failed-delivery clause', NEW.case_id USING ERRCODE = 'check_violation';
        END IF;
        RETURN NEW;
    END IF;
    fee_moved := NEW.fee_net IS DISTINCT FROM OLD.fee_net OR NEW.fee_tax_rate IS DISTINCT FROM OLD.fee_tax_rate
        OR NEW.fee_tax IS DISTINCT FROM OLD.fee_tax OR NEW.fee_installment_id IS DISTINCT FROM OLD.fee_installment_id
        OR NEW.fee_entered_at IS DISTINCT FROM OLD.fee_entered_at
        OR NEW.fee_entered_by IS DISTINCT FROM OLD.fee_entered_by;
    IF fee_moved AND NOT (OLD.fee_entered_at IS NULL AND NEW.fee_entered_at IS NOT NULL AND OLD.fee_expected
            AND OLD.withdrawn_at IS NULL AND NEW.withdrawn_at IS NULL) THEN
        RAISE EXCEPTION 'delivery failure decision %: its fee is entered once, on a decision in force that expects one',
            OLD.id USING ERRCODE = 'check_violation';
    END IF;
    -- 14 BR-50: a fee above 0 only under a contract that prints the failed-delivery clause - checked at the entry.
    IF fee_moved AND NEW.fee_net > 0 AND NOT ordering.contract_charges_failed_delivery(failure.order_id) THEN
        RAISE EXCEPTION 'delivery failure decision %: a redelivery fee above 0 needs a contract with the '
            'failed-delivery clause', OLD.id USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.id <> OLD.id OR NEW.case_id <> OLD.case_id OR NEW.seq <> OLD.seq OR NEW.decision <> OLD.decision
        OR NEW.fault_group <> OLD.fault_group OR NEW.basis_note <> OLD.basis_note
        OR NEW.termination_basis IS DISTINCT FROM OLD.termination_basis
        OR NEW.travels_with_batch_id IS DISTINCT FROM OLD.travels_with_batch_id
        OR NEW.address_amendment_id IS DISTINCT FROM OLD.address_amendment_id
        OR NEW.cancellation_fee IS DISTINCT FROM OLD.cancellation_fee
        OR NEW.cancellation_fee_bearer IS DISTINCT FROM OLD.cancellation_fee_bearer
        OR NEW.fee_expected <> OLD.fee_expected
        OR NEW.decided_by <> OLD.decided_by OR NEW.decided_at <> OLD.decided_at OR NEW.on_behalf <> OLD.on_behalf
        OR (OLD.withdrawn_at IS NOT NULL AND (NEW.withdrawn_at IS DISTINCT FROM OLD.withdrawn_at
            OR NEW.withdrawn_by IS DISTINCT FROM OLD.withdrawn_by
            OR NEW.withdrawn_reason IS DISTINCT FROM OLD.withdrawn_reason))
        OR (OLD.redelivery_shipment_id IS NOT NULL
            AND NEW.redelivery_shipment_id IS DISTINCT FROM OLD.redelivery_shipment_id)
        OR (NEW.withdrawn_at IS NOT NULL AND NEW.redelivery_shipment_id IS NOT NULL) THEN
        RAISE EXCEPTION 'delivery failure decision %: written once; only withdrawn, completed by its handover, or its '
            'fee entered', OLD.id USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;

-- A late entry (owner decision 18/12/2026): a fee entered after its redelivery shipment was delivered is not that
-- shipment's invoice's - it went without it - so another original of the order carries it, as when the trip never
-- arrived. Everything else is V20270402000600's rule unchanged.
CREATE OR REPLACE FUNCTION invoicing.einvoice_redelivery_fee_once() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
DECLARE
    invoice     invoicing.einvoice%ROWTYPE;
    failure     RECORD;
    decision    RECORD;
    trip_status TEXT;
    trip_closed TIMESTAMPTZ;
    trip_outcome TIMESTAMPTZ;
    carried     BIGINT;
    last_seq    INTEGER;
    late        BOOLEAN;
BEGIN
    IF NEW.fee_kind IS DISTINCT FROM 'REDELIVERY_FEE' THEN
        RETURN NEW;
    END IF;
    SELECT * INTO invoice FROM invoicing.einvoice WHERE id = NEW.einvoice_id;
    IF invoice.type IS DISTINCT FROM 'ORIGINAL' THEN
        -- A replacement restates its original and an adjustment corrects one: neither invoices the fee anew.
        RETURN NEW;
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended('einvoice-order:' || invoice.order_id, 0));
    IF NEW.delivery_failure_decision_id IS NOT NULL THEN
        -- P8: a GT case's fee, by its decision.
        SELECT d.case_id, d.fee_net, d.fee_installment_id, d.redelivery_shipment_id, d.withdrawn_at, d.seq,
               d.fee_entered_at, c.order_id, c.status AS case_status, fee.status AS fee_status
          INTO decision
          FROM ordering.delivery_failure_decision d
          JOIN ordering.delivery_failure_case c ON c.id = d.case_id
          LEFT JOIN payment.installment fee ON fee.id = d.fee_installment_id
         WHERE d.id = NEW.delivery_failure_decision_id;
        IF FOUND AND decision.redelivery_shipment_id IS NOT NULL THEN
            SELECT s.status, s.units_closed_at, s.outcome_at INTO trip_status, trip_closed, trip_outcome
              FROM ordering.order_shipment s
             WHERE s.id = decision.redelivery_shipment_id;
        END IF;
        SELECT MAX(d.seq) INTO last_seq FROM ordering.delivery_failure_decision d WHERE d.case_id = decision.case_id;
        -- Late: the trip delivered before the fee was entered. coalesce keeps every operand TRUE or FALSE, so a missing
        -- trip, outcome or entry never makes the refusal NULL (and so silently pass).
        late := coalesce(trip_status IN ('DELIVERED', 'DELIVERED_WITH_EXCEPTIONS')
                         AND decision.fee_entered_at > trip_outcome, FALSE);
        IF decision.case_id IS NULL OR decision.case_id <> NEW.delivery_failure_case_id
            OR decision.order_id <> invoice.order_id OR decision.fee_net <= 0 OR decision.fee_net <> NEW.amount
            OR decision.fee_status IS NOT DISTINCT FROM 'CANCELLED'
            OR NOT coalesce((invoice.shipment_id IS NOT DISTINCT FROM decision.redelivery_shipment_id AND NOT late)
                    OR (decision.redelivery_shipment_id IS NULL
                        AND (decision.withdrawn_at IS NOT NULL OR decision.seq < last_seq
                             OR decision.case_status IN ('REDELIVERED', 'CANCELLED')))
                    OR (decision.redelivery_shipment_id IS NOT NULL
                        AND trip_status NOT IN ('DELIVERED', 'DELIVERED_WITH_EXCEPTIONS')
                        AND (trip_status IN ('DELIVERY_FAILED', 'RETURNED') OR trip_closed IS NOT NULL))
                    OR (late AND invoice.shipment_id IS DISTINCT FROM decision.redelivery_shipment_id), FALSE) THEN
            RAISE EXCEPTION 'e-invoice % of order %: a redelivery fee line of a decision is its fee before VAT, of a case '
                            'of its order, on the original of the shipment that delivered again for it - or, that trip '
                            'not arriving or its fee entered after it delivered, on another original of its order',
                invoice.id, invoice.order_number
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_einvoice_redelivery_fee_once';
        END IF;
        SELECT count(*) INTO carried
          FROM invoicing.einvoice i
          JOIN invoicing.einvoice_line l ON l.einvoice_id = i.id
         WHERE i.order_id = invoice.order_id AND i.type IN ('ORIGINAL', 'REPLACEMENT')
           AND i.status NOT IN ('VOIDED_DRAFT', 'REPLACED') AND i.reversed_at IS NULL
           AND l.delivery_failure_decision_id = NEW.delivery_failure_decision_id AND l.id <> NEW.id;
        IF carried > 0 THEN
            RAISE EXCEPTION 'order %: the redelivery fee of decision % is on an invoice in force already; it is '
                            'invoiced once', invoice.order_number, NEW.delivery_failure_decision_id
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_einvoice_redelivery_fee_once';
        END IF;
        RETURN NEW;
    END IF;
    SELECT c.order_id, c.failed_trip_fee, c.redelivery_fee_net, c.redelivery_shipment_id,
           c.redelivery_fee_cancelled_at INTO failure
      FROM ordering.delivery_failure_case c WHERE c.id = NEW.delivery_failure_case_id;
    IF FOUND THEN
        SELECT s.status, s.units_closed_at INTO trip_status, trip_closed FROM ordering.order_shipment s
         WHERE s.id = failure.redelivery_shipment_id;
    END IF;
    IF NOT FOUND OR failure.order_id <> invoice.order_id OR failure.failed_trip_fee IS NULL
        OR failure.redelivery_fee_cancelled_at IS NOT NULL
        OR failure.redelivery_fee_net IS NULL OR failure.redelivery_fee_net <> NEW.amount
        OR NOT (invoice.shipment_id IS NOT DISTINCT FROM failure.redelivery_shipment_id
                OR (trip_status IS DISTINCT FROM 'DELIVERED'
                    AND (trip_status = 'RETURNED' OR trip_closed IS NOT NULL))) THEN
        RAISE EXCEPTION 'e-invoice % of order %: a redelivery fee line is the fee of a case of its order, charged at its '
                        'handover, at the fee before VAT, on the original of the shipment that carried the goods again '
                        '- or, that trip having ended undelivered, on another original of its order', invoice.id,
            invoice.order_number
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_einvoice_redelivery_fee_once';
    END IF;
    SELECT count(*) INTO carried
      FROM invoicing.einvoice i
      JOIN invoicing.einvoice_line l ON l.einvoice_id = i.id
     WHERE i.order_id = invoice.order_id AND i.type IN ('ORIGINAL', 'REPLACEMENT')
       AND i.status NOT IN ('VOIDED_DRAFT', 'REPLACED') AND i.reversed_at IS NULL
       AND l.delivery_failure_case_id = NEW.delivery_failure_case_id AND l.delivery_failure_decision_id IS NULL
       AND l.id <> NEW.id;
    IF carried > 0 THEN
        RAISE EXCEPTION 'order %: the redelivery fee of case % is on an invoice in force already; it is invoiced once',
            invoice.order_number, NEW.delivery_failure_case_id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_einvoice_redelivery_fee_once';
    END IF;
    RETURN NEW;
END
$$;

INSERT INTO identity.permission (id, code, resource, action, description, version, created_at, created_by)
VALUES (gen_random_uuid(), 'sales-redelivery-fees:READ', 'sales-redelivery-fees', 'READ',
        'Read the redelivery decisions of the customer''s fault whose fee is still to enter', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'sales-redelivery-fees:CREATE', 'sales-redelivery-fees', 'CREATE',
        'Enter the redelivery fee of a decision Sales made for the customer''s fault, once (0 allowed)', 0, NOW(),
        'flyway')
ON CONFLICT (code) DO NOTHING;

WITH grantee (role_code, permission_code) AS (
    VALUES ('ACCOUNTANT', 'sales-redelivery-fees:READ'),
           ('ACCOUNTANT', 'sales-redelivery-fees:CREATE'),
           ('SYSTEM_ADMIN', 'sales-redelivery-fees:READ'),
           ('SYSTEM_ADMIN', 'sales-redelivery-fees:CREATE')
),
granted AS (
    INSERT INTO identity.role_permission (id, role_id, permission_id, version, created_at, created_by)
    SELECT gen_random_uuid(), r.id, p.id, 0, NOW(), 'flyway'
      FROM grantee g
      JOIN identity.app_role r ON r.code = g.role_code
      JOIN identity.permission p ON p.code = g.permission_code
    ON CONFLICT (role_id, permission_id) DO NOTHING
    RETURNING role_id
)
UPDATE identity.app_role
   SET version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE id IN (SELECT DISTINCT role_id FROM granted);

COMMENT ON COLUMN ordering.delivery_failure_decision.fee_expected IS 'Owner decision 18/12/2026: the decision expects a redelivery fee the Accountant enters - a redelivery for the customer''s fault under the failed-delivery clause. Set at the decision, never changed.';
COMMENT ON COLUMN ordering.delivery_failure_decision.fee_entered_at IS 'When the Accountant entered the fee (0 included); with fee_entered_by. The fee columns move once, from NULL here to set.';
