-- P7b (14 BR-50; P1a D4): whether a contract lets a redelivery fee be charged is now its own term,
-- sales_contract.failed_delivery_fee_clause (V20270401000300); a contract from before the term keeps the old reading -
-- it prints the failed-delivery clause when it states the reply days. The decision's trigger (V20270401000100) reads
-- the same rule as DeliveryFailureService.decide.
CREATE OR REPLACE FUNCTION ordering.contract_charges_failed_delivery(p_order_id UUID) RETURNS BOOLEAN
    LANGUAGE sql STABLE AS $$
    SELECT EXISTS (SELECT 1 FROM ordering.sales_contract sc
                    WHERE sc.order_id = p_order_id AND sc.status <> 'CANCELLED'
                      AND coalesce(sc.failed_delivery_fee_clause, sc.failed_delivery_reply_days IS NOT NULL))
$$;

CREATE OR REPLACE FUNCTION ordering.check_delivery_failure_decision() RETURNS TRIGGER LANGUAGE plpgsql AS $$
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
        IF NEW.fee_net > 0 AND NOT ordering.contract_charges_failed_delivery(failure.order_id) THEN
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
