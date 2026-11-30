-- =============================================================================
-- WF-05 redelivery spec PR 2 (kltn-docs 21 BR-16, 15 §4.10 step 31, D58 (4)): the redelivery fee is a charge for
-- carriage, so it is taxed and invoiced - one FEE line of a new kind, REDELIVERY_FEE, on the original of the shipment
-- that carried the returned goods again (not on the next batch's riding on the same vehicle), exactly once.
--
--   1. invoicing.einvoice_line.delivery_failure_case_id: the case the line is the fee of (cross-schema FK, ADR-0007).
--      The address-change surcharge is matched by its amount (V20270131000500 says why that was enough there); two
--      cases of one order may well cost the same, so a redelivery fee is matched by its case.
--   2. ck_einvoice_line_subject (from V20270131000320, its latest definition): REDELIVERY_FEE among the fee kinds, for no
--      SKU, and a line names a case exactly when it is a redelivery fee.
--   3. invoicing.einvoice_redelivery_fee_once(): a REDELIVERY_FEE line on an original only for a case of the invoice's
--      order whose fee item was opened (failed_trip_fee set), at the case's fee before VAT, on the original of the
--      case's redelivery shipment, and while no other line of that case is on an invoice of the order in force
--      (originals and replacements, not voided, not replaced, not reduced for a failed delivery - as invoicedOfOrder
--      counts them). A reversed original stops counting, so the shipment's next original carries the fee again. Takes
--      the order's invoicing lock first, as V20270131000500 does.
--
-- einvoice_line_guard is unchanged: an original without a shipment (the rest of an order's fees) still refuses any fee
-- kind but the shipping fee, plate fees and address-change surcharges - a redelivery fee is never a rest's (21 BR-16).
-- Old FAILED_TRIP_FEE rows: their cases have no redelivery_fee_net, so no line can be drawn for them. No row is touched.
-- =============================================================================

-- 1. ---------------------------------------------------------------------------------------------------------------
ALTER TABLE invoicing.einvoice_line ADD COLUMN delivery_failure_case_id UUID;
ALTER TABLE invoicing.einvoice_line ADD CONSTRAINT fk_einvoice_line_delivery_failure_case
    FOREIGN KEY (delivery_failure_case_id) REFERENCES ordering.delivery_failure_case (id) ON DELETE RESTRICT;
CREATE INDEX ix_einvoice_line_delivery_failure_case ON invoicing.einvoice_line (delivery_failure_case_id)
    WHERE delivery_failure_case_id IS NOT NULL;
COMMENT ON COLUMN invoicing.einvoice_line.delivery_failure_case_id IS
    'WF-05 redelivery spec PR 2 (21 BR-16): the delivery failure case a REDELIVERY_FEE line is the fee of; null on every '
    'other line. What makes the fee invoiced once (tg_einvoice_redelivery_fee_once).';

-- 2. ---------------------------------------------------------------------------------------------------------------
ALTER TABLE invoicing.einvoice_line
    DROP CONSTRAINT ck_einvoice_line_subject,
    ADD CONSTRAINT ck_einvoice_line_subject CHECK (
        ((kind = 'GOODS' AND fee_kind IS NULL AND order_line_id IS NOT NULL AND sku IS NOT NULL)
         OR (kind = 'FEE' AND fee_kind IN ('PLATE_FEE', 'SHIPPING_FEE', 'ADDRESS_CHANGE_FEE', 'REDELIVERY_FEE')
             AND order_line_id IS NULL AND units_per_carton IS NULL
             AND (fee_kind NOT IN ('ADDRESS_CHANGE_FEE', 'REDELIVERY_FEE') OR sku IS NULL))
         OR (kind = 'NOTE' AND fee_kind IS NULL AND order_line_id IS NULL AND sku IS NULL
             AND units_per_carton IS NULL AND quantity = 1 AND unit_price = 0 AND tax_rate = 0))
        AND (fee_kind IS NOT DISTINCT FROM 'REDELIVERY_FEE') = (delivery_failure_case_id IS NOT NULL));

-- 3. ---------------------------------------------------------------------------------------------------------------
CREATE FUNCTION invoicing.einvoice_redelivery_fee_once() RETURNS trigger
    LANGUAGE plpgsql AS
$$
DECLARE
    invoice    invoicing.einvoice%ROWTYPE;
    failure    RECORD;
    carried    BIGINT;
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
    SELECT c.order_id, c.failed_trip_fee, c.redelivery_fee_net, c.redelivery_shipment_id INTO failure
      FROM ordering.delivery_failure_case c WHERE c.id = NEW.delivery_failure_case_id;
    IF NOT FOUND OR failure.order_id <> invoice.order_id OR failure.failed_trip_fee IS NULL
        OR failure.redelivery_fee_net IS NULL OR failure.redelivery_fee_net <> NEW.amount
        OR invoice.shipment_id IS DISTINCT FROM failure.redelivery_shipment_id THEN
        RAISE EXCEPTION 'e-invoice % of order %: a redelivery fee line is the fee of a case of its order, charged at its '
                        'handover, at the fee before VAT, on the original of the shipment that carried the goods again',
            invoice.id, invoice.order_number
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_einvoice_redelivery_fee_once';
    END IF;
    SELECT count(*) INTO carried
      FROM invoicing.einvoice i
      JOIN invoicing.einvoice_line l ON l.einvoice_id = i.id
     WHERE i.order_id = invoice.order_id AND i.type IN ('ORIGINAL', 'REPLACEMENT')
       AND i.status NOT IN ('VOIDED_DRAFT', 'REPLACED') AND i.reversed_at IS NULL
       AND l.delivery_failure_case_id = NEW.delivery_failure_case_id AND l.id <> NEW.id;
    IF carried > 0 THEN
        RAISE EXCEPTION 'order %: the redelivery fee of case % is on an invoice in force already; it is invoiced once',
            invoice.order_number, NEW.delivery_failure_case_id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_einvoice_redelivery_fee_once';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_einvoice_redelivery_fee_once
    BEFORE INSERT OR UPDATE OF fee_kind, amount, einvoice_id, delivery_failure_case_id ON invoicing.einvoice_line
    FOR EACH ROW EXECUTE FUNCTION invoicing.einvoice_redelivery_fee_once();

COMMENT ON FUNCTION invoicing.einvoice_redelivery_fee_once() IS
    'WF-05 redelivery spec PR 2 (21 BR-16): a REDELIVERY_FEE line on an original only for a case of its order charged '
    'at the redelivery handover, at its fee before VAT, on the original of the redelivery shipment, and only while no '
    'invoice of the order in force carries a line of that case - each redelivery fee invoiced once, keyed by its case.';
