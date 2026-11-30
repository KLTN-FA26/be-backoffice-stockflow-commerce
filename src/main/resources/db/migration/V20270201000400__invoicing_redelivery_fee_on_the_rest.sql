-- =============================================================================
-- WF-05 redelivery spec PR 2, owner decisions 2026-12-01 (21 BR-16 to be updated): a redelivery whose trip was made -
-- its fee item opened at the handover - but which never arrived (it came back again, or was lost) leaves a charged
-- carriage its own trip's invoice will never carry. A charged carriage needs a VAT invoice, so the fee rides on the
-- order's next goods invoice drawn after it (as an address-change surcharge rides on the first invoice after the
-- change), or, when no delivery follows, on the invoice of the rest of the order's fees
-- (EInvoiceDrafts.drawUpShippingFeeRest) - still exactly once, still keyed by its case.
--
--   1. invoicing.einvoice_line_guard() from V20270131000320 (its latest body): an original naming no shipment may carry
--      REDELIVERY_FEE too; goods still never.
--   2. invoicing.einvoice_redelivery_fee_once() from V20270201000300: besides the original of the case's redelivery
--      shipment, any other original of the order - another delivery's, or the fee rest's - may carry the case's fee
--      once that trip ended undelivered (RETURNED, or its units closed as lost). Still once in force, by case, under
--      the order's invoicing lock.
--
-- No row is touched.
-- =============================================================================

-- 1. ---------------------------------------------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION invoicing.einvoice_line_guard() RETURNS trigger
    LANGUAGE plpgsql AS
$$
DECLARE
    invoice_id       UUID;
    invoice_status   TEXT;
    invoice_type     TEXT;
    invoice_basis    TEXT;
    invoice_shipment UUID;
BEGIN
    IF TG_OP = 'DELETE' THEN
        invoice_id := OLD.einvoice_id;
    ELSE
        invoice_id := NEW.einvoice_id;
    END IF;
    SELECT status, type, correction_basis, shipment_id INTO invoice_status, invoice_type, invoice_basis, invoice_shipment
      FROM invoicing.einvoice WHERE id = invoice_id FOR SHARE;
    IF invoice_status IS DISTINCT FROM 'DRAFT' THEN
        RAISE EXCEPTION 'the lines of an e-invoice change only while it is a draft (it is %)', invoice_status
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_einvoice_line_draft_only';
    END IF;
    IF TG_OP = 'UPDATE' AND NEW.einvoice_id <> OLD.einvoice_id THEN
        RAISE EXCEPTION 'a line stays on its e-invoice'
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_einvoice_line_draft_only';
    END IF;
    IF TG_OP <> 'DELETE' THEN
        -- An original, and a replacement, say what was delivered: nothing below zero. An adjustment may reduce (TT 91
        -- Điều 10 khoản 6 điểm c); one for a return, a trade discount or a failed delivery only reduces.
        IF invoice_type IN ('ORIGINAL', 'REPLACEMENT') AND NEW.quantity < 0 THEN
            RAISE EXCEPTION 'an original or replacement e-invoice has no line below zero'
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_einvoice_line_sign';
        END IF;
        IF invoice_basis IN ('RETURN', 'TRADE_DISCOUNT', 'DELIVERY_FAILED') AND (NEW.quantity > 0 OR NEW.kind = 'NOTE') THEN
            RAISE EXCEPTION 'an adjustment for a return, a trade discount or a failed delivery only reduces'
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_einvoice_line_sign';
        END IF;
        IF NEW.kind = 'NOTE' AND invoice_type <> 'ADJUSTMENT' THEN
            RAISE EXCEPTION 'only an adjustment has a note line'
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_einvoice_line_note';
        END IF;
        -- An original without a shipment invoices the rest of the order's fees: the shipping fee no delivery
        -- carried, a plate fee none did (BE-62), an address-change surcharge none did (§C3.2) and a redelivery fee
        -- whose trip never arrived (redelivery spec PR 2) - never goods, which are always a shipment's.
        IF invoice_type = 'ORIGINAL' AND invoice_shipment IS NULL
           AND (NEW.kind <> 'FEE'
                OR NEW.fee_kind NOT IN ('SHIPPING_FEE', 'PLATE_FEE', 'ADDRESS_CHANGE_FEE', 'REDELIVERY_FEE')) THEN
            RAISE EXCEPTION 'an e-invoice of an order''s fee rest carries fees only'
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_einvoice_shipping_fee_rest_lines';
        END IF;
    END IF;
    IF TG_OP = 'DELETE' THEN
        RETURN OLD;
    END IF;
    RETURN NEW;
END
$$;

-- 2. ---------------------------------------------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION invoicing.einvoice_redelivery_fee_once() RETURNS trigger
    LANGUAGE plpgsql AS
$$
DECLARE
    invoice    invoicing.einvoice%ROWTYPE;
    failure    RECORD;
    trip_status TEXT;
    trip_closed TIMESTAMPTZ;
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
    IF FOUND THEN
        SELECT s.status, s.units_closed_at INTO trip_status, trip_closed FROM ordering.order_shipment s
         WHERE s.id = failure.redelivery_shipment_id;
    END IF;
    IF NOT FOUND OR failure.order_id <> invoice.order_id OR failure.failed_trip_fee IS NULL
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
       AND l.delivery_failure_case_id = NEW.delivery_failure_case_id AND l.id <> NEW.id;
    IF carried > 0 THEN
        RAISE EXCEPTION 'order %: the redelivery fee of case % is on an invoice in force already; it is invoiced once',
            invoice.order_number, NEW.delivery_failure_case_id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_einvoice_redelivery_fee_once';
    END IF;
    RETURN NEW;
END
$$;

COMMENT ON FUNCTION invoicing.einvoice_redelivery_fee_once() IS
    'WF-05 redelivery spec PR 2 (21 BR-16; owner 2026-12-01): a REDELIVERY_FEE line on an original only for a case of '
    'its order charged at the redelivery handover, at its fee before VAT, on the original of the redelivery shipment - '
    'or, that trip ended undelivered, on the order''s next original (a delivery''s, or the fee rest''s) - and only while '
    'no invoice of the order in force '
    'carries a line of that case: each redelivery fee invoiced once, keyed by its case.';
