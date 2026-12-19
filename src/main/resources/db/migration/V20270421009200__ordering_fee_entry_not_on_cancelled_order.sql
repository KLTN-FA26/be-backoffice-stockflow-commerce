-- =============================================================================
-- Decision of 19/12/2026: the Accountant enters no fee on a CANCELLED order - neither a redelivery fee
-- (POST /orders/{id}/delivery-failures/{caseId}/decisions/{decisionId}/fee) nor an address-change surcharge
-- (POST /orders/{id}/address-changes/{changeId}/surcharge); the services answer 409 ORDER_FEE_ENTRY_ORDER_CANCELLED
-- and the two pending lists leave such rows out. Orders in every other status, completed included, are unchanged.
--
-- Stated again here, in the two triggers that already guard each entry:
--   ordering.check_delivery_failure_decision          V20270421006100's function, with one more check on the entry;
--   ordering.check_order_address_change_surcharge_entry V20270421006200's function, refusing the entry on a cancelled
--                                                       order before its usual rule.
-- Nothing else changes; no row is touched.
-- =============================================================================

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
    -- Decision of 19/12/2026: no fee is entered on a cancelled order.
    IF fee_moved AND EXISTS (SELECT 1 FROM ordering.customer_order o
                              WHERE o.id = failure.order_id AND o.status = 'CANCELLED') THEN
        RAISE EXCEPTION 'delivery failure decision %: its order is cancelled and takes no fee', OLD.id
            USING ERRCODE = 'check_violation';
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

CREATE OR REPLACE FUNCTION ordering.check_order_address_change_surcharge_entry() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    entry CONSTANT TEXT[] := ARRAY['surcharge', 'surcharge_tax_rate', 'surcharge_tax_amount', 'fee_installment_id',
                                   'surcharge_entered_at', 'surcharge_entered_by', 'version', 'last_modified_at',
                                   'last_modified_by'];
BEGIN
    IF OLD.surcharge_entered_at IS NULL AND NEW.surcharge_entered_at IS NOT NULL
        AND EXISTS (SELECT 1 FROM ordering.customer_order o WHERE o.id = OLD.order_id AND o.status = 'CANCELLED') THEN
        RAISE EXCEPTION 'address change % of order %: the order is cancelled and takes no surcharge', OLD.id,
            OLD.order_id USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.contract_signed AND OLD.surcharge_entered_at IS NULL AND NEW.surcharge_entered_at IS NOT NULL
        AND to_jsonb(NEW) - entry = to_jsonb(OLD) - entry THEN
        RETURN NEW;
    END IF;
    RAISE EXCEPTION 'address change % of order %: append-only, but for its surcharge entered once after signing',
        OLD.id, OLD.order_id USING ERRCODE = 'check_violation';
END;
$$;
