-- =============================================================================
-- Role screens, wave 2, BE-2 review (business m4; technical m3): an address-change surcharge is invoiced at most once.
--
-- Why. HOP-DONG-API-2 §C3.2 puts each change's surcharge whole on the first original drawn up after it - since the
-- review, one ADDRESS_CHANGE_FEE line per change, carrying exactly the VAT that change's fee item collected - and on the
-- invoice of the rest of the order's fees when no delivery carried it. Only Java said "once" (FeeAllocation
-- .addressChangesToCarry, under the order's invoicing lock): a defect that drew up two originals both carrying a change
-- - a rest invoice and a delivery's original, say - would invoice the surcharge twice, and the schema would take it.
-- The plate fee has tg_einvoice_rest_plate_once (V20261224000210) for exactly this; CLAUDE.md §7 states an invariant
-- twice.
--
-- What this does: tg_einvoice_address_change_fee_once refuses an ADDRESS_CHANGE_FEE line on an original when the
-- order's invoices in force - originals and replacements, not voided, not replaced, not reduced to nothing for a failed
-- delivery (reversed_at), as invoicedOfOrder counts them - would then carry more lines of that amount than the order
-- has address changes with that surcharge. Lines carry no reference to their change (none was added in
-- V20270131000320); a change is matched by its amount, as the application matches it, so the rule is the
-- application's own. A replacement restates its original and an adjustment corrects one: neither is checked.
--
-- The check takes the order's invoicing lock (einvoice-order:<order>, EInvoiceRepositoryAdapter.lockOrder) first - the
-- application already holds it while it draws up, so it waits for nothing there - so two transactions writing the same
-- order's lines cannot both pass on what the other has not committed.
--
-- No row is touched: the trigger looks only at lines written after it.
-- =============================================================================

CREATE OR REPLACE FUNCTION invoicing.einvoice_address_change_fee_once() RETURNS trigger
    LANGUAGE plpgsql AS
$$
DECLARE
    invoice invoicing.einvoice%ROWTYPE;
    changes BIGINT;
    carried BIGINT;
BEGIN
    IF NEW.fee_kind IS DISTINCT FROM 'ADDRESS_CHANGE_FEE' THEN
        RETURN NEW;
    END IF;
    SELECT * INTO invoice FROM invoicing.einvoice WHERE id = NEW.einvoice_id;
    IF invoice.type IS DISTINCT FROM 'ORIGINAL' THEN
        RETURN NEW;
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended('einvoice-order:' || invoice.order_id, 0));
    SELECT count(*) INTO changes
      FROM ordering.order_address_change c
     WHERE c.order_id = invoice.order_id AND c.surcharge > 0 AND c.surcharge = NEW.amount;
    SELECT count(*) INTO carried
      FROM invoicing.einvoice i
      JOIN invoicing.einvoice_line l ON l.einvoice_id = i.id
     WHERE i.order_id = invoice.order_id AND i.type IN ('ORIGINAL', 'REPLACEMENT')
       AND i.status NOT IN ('VOIDED_DRAFT', 'REPLACED') AND i.reversed_at IS NULL
       AND l.fee_kind = 'ADDRESS_CHANGE_FEE' AND l.amount = NEW.amount AND l.id <> NEW.id;
    IF carried + 1 > changes THEN
        RAISE EXCEPTION 'order % has % address change(s) with a surcharge of %, and its invoices in force already carry % '
                        'such line(s): a surcharge is invoiced once', invoice.order_number, changes, NEW.amount, carried
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_einvoice_address_change_fee_once';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_einvoice_address_change_fee_once
    BEFORE INSERT OR UPDATE OF fee_kind, amount, einvoice_id ON invoicing.einvoice_line
    FOR EACH ROW EXECUTE FUNCTION invoicing.einvoice_address_change_fee_once();

COMMENT ON FUNCTION invoicing.einvoice_address_change_fee_once() IS
    'Role screens wave 2 (HOP-DONG-API-2 §C3.2; BE-2 review m4): an ADDRESS_CHANGE_FEE line on an original only while the order''s invoices in force carry fewer lines of that amount than the order has address changes with that surcharge - each change''s surcharge invoiced once.';
