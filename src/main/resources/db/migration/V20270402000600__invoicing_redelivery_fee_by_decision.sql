-- P8 (kltn-docs 15 §4.10, BR-35; 21 BR-16; GT-30; P7 hand-over): the redelivery fee of a GT delivery failure case
-- (P7a) is due at Sales' decision, and a case decided again has a fee item per decision. Each such fee is invoiced once,
-- by its decision: on the original of the shipment that delivered again for it; when that trip will not arrive (the
-- decision withdrawn before it left, the case decided again or closed without it, the trip failed again, came back or
-- was lost) on another original of the order - the next goods invoice, or the rest's. A case decided before P7a (D58)
-- keeps its one fee, invoiced once by case, as before.
--
-- Only adds: a nullable column; every existing line names no decision and is checked as before.

ALTER TABLE invoicing.einvoice_line ADD COLUMN delivery_failure_decision_id UUID;

-- ADR-0007: a real foreign key across schemas.
ALTER TABLE invoicing.einvoice_line
    ADD CONSTRAINT fk_einvoice_line_delivery_failure_decision FOREIGN KEY (delivery_failure_decision_id)
        REFERENCES ordering.delivery_failure_decision (id) ON DELETE RESTRICT;

ALTER TABLE invoicing.einvoice_line
    ADD CONSTRAINT ck_einvoice_line_decision CHECK (
        delivery_failure_decision_id IS NULL OR fee_kind = 'REDELIVERY_FEE');

CREATE INDEX ix_einvoice_line_delivery_failure_decision ON invoicing.einvoice_line (delivery_failure_decision_id)
    WHERE delivery_failure_decision_id IS NOT NULL;

CREATE OR REPLACE FUNCTION invoicing.einvoice_redelivery_fee_once() RETURNS TRIGGER
    LANGUAGE plpgsql AS
$$
DECLARE
    invoice     invoicing.einvoice%ROWTYPE;
    failure     RECORD;
    decision    RECORD;
    trip_status TEXT;
    trip_closed TIMESTAMPTZ;
    carried     BIGINT;
    last_seq    INTEGER;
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
               c.order_id, c.status AS case_status, fee.status AS fee_status
          INTO decision
          FROM ordering.delivery_failure_decision d
          JOIN ordering.delivery_failure_case c ON c.id = d.case_id
          LEFT JOIN payment.installment fee ON fee.id = d.fee_installment_id
         WHERE d.id = NEW.delivery_failure_decision_id;
        IF FOUND AND decision.redelivery_shipment_id IS NOT NULL THEN
            SELECT s.status, s.units_closed_at INTO trip_status, trip_closed FROM ordering.order_shipment s
             WHERE s.id = decision.redelivery_shipment_id;
        END IF;
        SELECT MAX(d.seq) INTO last_seq FROM ordering.delivery_failure_decision d WHERE d.case_id = decision.case_id;
        IF decision.case_id IS NULL OR decision.case_id <> NEW.delivery_failure_case_id
            OR decision.order_id <> invoice.order_id OR decision.fee_net <= 0 OR decision.fee_net <> NEW.amount
            OR decision.fee_status IS NOT DISTINCT FROM 'CANCELLED'
            OR NOT (invoice.shipment_id IS NOT DISTINCT FROM decision.redelivery_shipment_id
                    OR (decision.redelivery_shipment_id IS NULL
                        AND (decision.withdrawn_at IS NOT NULL OR decision.seq < last_seq
                             OR decision.case_status IN ('REDELIVERED', 'CANCELLED')))
                    OR (decision.redelivery_shipment_id IS NOT NULL
                        AND trip_status NOT IN ('DELIVERED', 'DELIVERED_WITH_EXCEPTIONS')
                        AND (trip_status IN ('DELIVERY_FAILED', 'RETURNED') OR trip_closed IS NOT NULL))) THEN
            RAISE EXCEPTION 'e-invoice % of order %: a redelivery fee line of a decision is its fee before VAT, of a case '
                            'of its order, on the original of the shipment that delivered again for it - or, that trip '
                            'not arriving, on another original of its order', invoice.id, invoice.order_number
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

DROP TRIGGER tg_einvoice_redelivery_fee_once ON invoicing.einvoice_line;
CREATE TRIGGER tg_einvoice_redelivery_fee_once
    BEFORE INSERT OR UPDATE OF fee_kind, amount, einvoice_id, delivery_failure_case_id, delivery_failure_decision_id
    ON invoicing.einvoice_line
    FOR EACH ROW EXECUTE FUNCTION invoicing.einvoice_redelivery_fee_once();
