-- =============================================================================
-- Role screens, wave 2, §C3.2 (HOP-DONG-API-2; QUYET-DINH C3 as revised 29/11): the shipping surcharge of a change of the
-- delivery address after signing is a charge for carriage, taxed and invoiced as the order's shipping fee line. It
-- goes on an e-invoice as a FEE line of its own kind, ADDRESS_CHANGE_FEE: no SKU, no order line, quantity 1, the
-- STANDARD rate of the invoice's day. It rides whole on the first original drawn up after the change (which is the
-- order's first: the change precedes the first label), and - once the deliveries are over and no original in force
-- carries it - on the invoice of the rest of the order's fees, beside the shipping fee and plate fees no delivery
-- carried (EInvoiceDrafts.drawUpShippingFeeRest). Counted by amount, as the shipping fee is: no new column links a line
-- to the change.
--
--   fee_kind                 varchar(16) -> varchar(32): 'ADDRESS_CHANGE_FEE' is 18 characters. Widening keeps every
--                            row; nothing else reads the length.
--   ck_einvoice_line_subject from V20261120000500 (its latest definition), with ADDRESS_CHANGE_FEE among the fee kinds,
--                            and such a line names no SKU.
--   invoicing.einvoice_line_guard() from V20261219000500 (its latest body): an original naming no shipment - the rest
--                            of the order's fees - may carry the surcharge too; goods still not.
-- =============================================================================

ALTER TABLE invoicing.einvoice_line
    ALTER COLUMN fee_kind TYPE varchar(32);

ALTER TABLE invoicing.einvoice_line
    DROP CONSTRAINT ck_einvoice_line_subject,
    ADD CONSTRAINT ck_einvoice_line_subject CHECK (
        (kind = 'GOODS' AND fee_kind IS NULL AND order_line_id IS NOT NULL AND sku IS NOT NULL)
        OR (kind = 'FEE' AND fee_kind IN ('PLATE_FEE', 'SHIPPING_FEE', 'ADDRESS_CHANGE_FEE') AND order_line_id IS NULL
            AND units_per_carton IS NULL AND (fee_kind <> 'ADDRESS_CHANGE_FEE' OR sku IS NULL))
        OR (kind = 'NOTE' AND fee_kind IS NULL AND order_line_id IS NULL AND sku IS NULL
            AND units_per_carton IS NULL AND quantity = 1 AND unit_price = 0 AND tax_rate = 0));

-- As V20261219000500, and: an original without a shipment may carry the address-change surcharge too (§C3.2).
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
        -- carried, a plate fee none did (BE-62) and an address-change surcharge none did (§C3.2) - never goods, which
        -- are always a shipment's.
        IF invoice_type = 'ORIGINAL' AND invoice_shipment IS NULL
           AND (NEW.kind <> 'FEE' OR NEW.fee_kind NOT IN ('SHIPPING_FEE', 'PLATE_FEE', 'ADDRESS_CHANGE_FEE')) THEN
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
