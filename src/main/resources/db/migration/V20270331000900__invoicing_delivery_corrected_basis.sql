-- =============================================================================
-- E-invoices follow the cartons received when the warehouse manager corrects a delivery (kltn-docs 21 §4.1, §4.4,
-- §4.5, BR-01, BR-19; open questions TT-9, G12; delivery round P6, data design P1a F; owner decision impl-giao-p6-q1 of
-- 11/12/2026). Module: invoicing.
--
--   1. correction_basis DELIVERY_CORRECTED (18 characters: the column widens to 24): the adjustment the system draws up
--      for the difference when a delivery's cartons received change after its original was issued - a decrease or an
--      increase (TT-9), at the original's unit price and VAT rate. No agreement is required; one may be attached as
--      evidence (q1, like DELIVERY_FAILED; ck_einvoice_agreement). It is the accountant's to issue or void.
--   2. Its direction. An adjustment that adds already exists (ERROR: lines above zero), so no direction column is
--      added (P1a F asked whether one was needed): an adjustment's direction is the sign of its lines. For
--      DELIVERY_CORRECTED it is stated: every line the same sign as the invoice's subtotal, and no note line
--      (ck_einvoice_delivery_corrected, einvoice_line_guard) - one adjustment is a decrease or an increase, never both;
--      a correction moving cartons from one line to another draws two.
--   3. einvoice_delivery_correction_wait: an original or a replacement at the provider when the delivery it invoices
--      was corrected (its cartons received changed): marked, and followed when the provider answers - issued, the
--      difference is adjusted; refused, the draft is drawn up again (EInvoiceDrafts.followCorrectedDelivery). One row
--      per invoice; deleted once followed.
--   4. Kept as a failed delivery's reduction is (the back office treats DELIVERY_CORRECTED as DELIVERY_FAILED): never
--      voided by hand - voided only under a void_reason_code, UNSENDABLE_REVERSAL (the accountant, when no provider
--      can send it) or DELIVERY_CORRECTED_BACK (the system, when the delivery is corrected again before it left)
--      (ck_einvoice_void_reason_code, tg_einvoice_reversal_kept in einvoice_guard, rewritten as V20261219000300 with
--      that one clause widened).
-- No row is touched.
-- =============================================================================

-- 1. --------------------------------------------------------------------------------------------------------------------
-- tg_einvoice_error_portal_record (V20261224000330) names the column in its UPDATE OF list: Postgres refuses to retype a
-- column a trigger definition depends on, so it is dropped and created again, unchanged, around the change.
DROP TRIGGER tg_einvoice_error_portal_record ON invoicing.einvoice;
ALTER TABLE invoicing.einvoice ALTER COLUMN correction_basis TYPE varchar(24);
CREATE CONSTRAINT TRIGGER tg_einvoice_error_portal_record
    AFTER INSERT OR UPDATE OF issued_via, correction_basis, status ON invoicing.einvoice DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION invoicing.check_einvoice_error_portal_record();

ALTER TABLE invoicing.einvoice DROP CONSTRAINT ck_einvoice_correction_basis;
ALTER TABLE invoicing.einvoice ADD CONSTRAINT ck_einvoice_correction_basis CHECK (
    (type = 'ORIGINAL' AND correction_basis IS NULL)
    OR (type = 'ADJUSTMENT' AND COALESCE(correction_basis, '') IN ('ERROR', 'RETURN', 'TRADE_DISCOUNT',
                                                                   'DELIVERY_FAILED', 'DELIVERY_CORRECTED'))
    OR (type = 'REPLACEMENT' AND COALESCE(correction_basis, '') = 'ERROR'));

ALTER TABLE invoicing.einvoice DROP CONSTRAINT ck_einvoice_agreement;
ALTER TABLE invoicing.einvoice ADD CONSTRAINT ck_einvoice_agreement CHECK (
    (agreement_file_key IS NULL AND agreement_number IS NULL AND agreement_date IS NULL)
    OR (agreement_file_key IS NOT NULL AND COALESCE(btrim(agreement_number), '') <> ''
        AND agreement_date IS NOT NULL AND correction_basis IN ('ERROR', 'DELIVERY_FAILED', 'DELIVERY_CORRECTED')));

-- 2. --------------------------------------------------------------------------------------------------------------------
-- Every basis but an error reduces only; a delivery corrected reduces or adds, one way per adjustment.
ALTER TABLE invoicing.einvoice DROP CONSTRAINT ck_einvoice_decrease;
ALTER TABLE invoicing.einvoice ADD CONSTRAINT ck_einvoice_decrease CHECK (
    correction_basis IS NULL OR correction_basis IN ('ERROR', 'DELIVERY_CORRECTED')
    OR (subtotal < 0 AND tax_total <= 0));
ALTER TABLE invoicing.einvoice ADD CONSTRAINT ck_einvoice_delivery_corrected CHECK (
    correction_basis IS DISTINCT FROM 'DELIVERY_CORRECTED'
    OR (subtotal < 0 AND tax_total <= 0) OR (subtotal > 0 AND tax_total >= 0));

COMMENT ON COLUMN invoicing.einvoice.correction_basis IS
    'WF-05 E4 (TT 91 Điều 10): why an adjustment or replacement exists - ERROR (khoản 1 điểm b, needs the agreement), RETURN (khoản 5 điểm c), TRADE_DISCOUNT (khoản 5 điểm b); HĐ-3: DELIVERY_FAILED, the system''s full reduction of an invoice whose delivery was corrected to a failure (agreement optional); P6: DELIVERY_CORRECTED, the system''s adjustment of the difference when a delivery''s cartons received were corrected - a decrease or an increase by the sign of its lines (agreement optional).';

-- As V20270202000400, and: a delivery corrected adjusts one way, with no note line.
CREATE OR REPLACE FUNCTION invoicing.einvoice_line_guard() RETURNS trigger
    LANGUAGE plpgsql AS
$$
DECLARE
    invoice_id       UUID;
    invoice_status   TEXT;
    invoice_type     TEXT;
    invoice_basis    TEXT;
    invoice_shipment UUID;
    invoice_subtotal NUMERIC;
BEGIN
    IF TG_OP = 'DELETE' THEN
        invoice_id := OLD.einvoice_id;
    ELSE
        invoice_id := NEW.einvoice_id;
    END IF;
    SELECT status, type, correction_basis, shipment_id, subtotal
      INTO invoice_status, invoice_type, invoice_basis, invoice_shipment, invoice_subtotal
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
        -- P6: the difference of a delivery corrected is one way - every line the sign of the invoice.
        IF invoice_basis = 'DELIVERY_CORRECTED'
           AND (NEW.kind = 'NOTE' OR sign(NEW.quantity) IS DISTINCT FROM sign(invoice_subtotal)) THEN
            RAISE EXCEPTION 'an adjustment for a corrected delivery reduces or adds, line by line the same way'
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

-- 3. --------------------------------------------------------------------------------------------------------------------
CREATE TABLE invoicing.einvoice_delivery_correction_wait (
    einvoice_id uuid                     NOT NULL,
    marked_at   timestamp with time zone NOT NULL,
    CONSTRAINT pk_einvoice_delivery_correction_wait PRIMARY KEY (einvoice_id),
    CONSTRAINT fk_einvoice_delivery_correction_wait_einvoice FOREIGN KEY (einvoice_id)
        REFERENCES invoicing.einvoice (id)
);

COMMENT ON TABLE invoicing.einvoice_delivery_correction_wait IS 'P6 (21 §4.4): an invoice at the provider when the cartons received of the delivery it invoices were corrected - followed when the provider answers (issued: the difference adjusted, DELIVERY_CORRECTED; refused: drawn up again). Deleted once followed.';

-- 4. --------------------------------------------------------------------------------------------------------------------
ALTER TABLE invoicing.einvoice DROP CONSTRAINT ck_einvoice_void_reason_code;
ALTER TABLE invoicing.einvoice
    ADD CONSTRAINT ck_einvoice_void_reason_code CHECK (
        void_reason_code IS NULL
        OR (void_reason_code IN ('UNSENDABLE_REVERSAL', 'DELIVERY_CORRECTED_BACK') AND status = 'VOIDED_DRAFT'
            AND correction_basis IN ('DELIVERY_FAILED', 'DELIVERY_CORRECTED')));

-- As V20261219000300, and: tg_einvoice_reversal_kept keeps a corrected delivery's adjustment too.
CREATE OR REPLACE FUNCTION invoicing.einvoice_guard() RETURNS trigger
    LANGUAGE plpgsql AS
$$
DECLARE
    identity_columns TEXT[] := ARRAY['id', 'code', 'type', 'order_id', 'order_number', 'shipment_id', 'customer_id',
                                     'original_einvoice_id', 'correction_basis', 'return_request_id', 'created_at',
                                     'created_by', 'delivered_on'];
    bookkeeping      TEXT[] := ARRAY['version', 'last_modified_at', 'last_modified_by'];
    content_columns  TEXT[] := ARRAY['contract_number', 'shipment_code', 'delivery_batch_id', 'issue_date',
                                     'seller_name', 'seller_tax_code', 'seller_address', 'buyer_name', 'buyer_tax_code',
                                     'buyer_address', 'buyer_email', 'currency', 'payment_method', 'subtotal',
                                     'tax_total', 'grand_total', 'amount_in_words', 'adjustment_reason',
                                     'agreement_file_key', 'agreement_number', 'agreement_date'];
    old_row          JSONB;
    new_row          JSONB;
    name             TEXT;
    corrected        invoicing.einvoice%ROWTYPE;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'e-invoice % is never deleted (status %)', OLD.code, OLD.status
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_einvoice_no_delete';
    END IF;
    old_row := to_jsonb(OLD);
    new_row := to_jsonb(NEW);
    FOREACH name IN ARRAY identity_columns LOOP
        IF old_row -> name IS DISTINCT FROM new_row -> name THEN
            RAISE EXCEPTION 'e-invoice %: % never changes', OLD.code, name
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_einvoice_identity';
        END IF;
    END LOOP;
    IF OLD.status IN ('VOIDED_DRAFT', 'REPLACED') THEN
        RAISE EXCEPTION 'e-invoice % is % and final', OLD.code, OLD.status
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_einvoice_final';
    END IF;
    -- WF-05 HĐ-3: reversed only by a live reduction of its failed delivery, written once. BE-29: the mark is taken
    -- back only when the delivery was corrected back to delivered before that reduction left - its reduction voided
    -- as DELIVERY_CORRECTED_BACK in this very transaction, and no other live reduction of a failed delivery naming it.
    IF NEW.reversed_at IS DISTINCT FROM OLD.reversed_at THEN
        IF NEW.reversed_at IS NULL THEN
            IF NOT EXISTS (SELECT 1 FROM invoicing.einvoice a
                            WHERE a.original_einvoice_id = OLD.id AND a.type = 'ADJUSTMENT'
                              AND a.correction_basis = 'DELIVERY_FAILED' AND a.status = 'VOIDED_DRAFT'
                              AND a.void_reason_code = 'DELIVERY_CORRECTED_BACK'
                              AND a.xmin = pg_current_xact_id()::xid)
               OR EXISTS (SELECT 1 FROM invoicing.einvoice a
                           WHERE a.original_einvoice_id = OLD.id AND a.type = 'ADJUSTMENT'
                             AND a.correction_basis = 'DELIVERY_FAILED' AND a.status <> 'VOIDED_DRAFT') THEN
                RAISE EXCEPTION 'e-invoice % stays reversed: its reduction was not voided as corrected back now', OLD.code
                    USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_einvoice_reversed_by';
            END IF;
        ELSIF OLD.reversed_at IS NOT NULL OR NOT EXISTS (
                SELECT 1 FROM invoicing.einvoice a
                 WHERE a.original_einvoice_id = OLD.id AND a.type = 'ADJUSTMENT'
                   AND a.correction_basis = 'DELIVERY_FAILED' AND a.status <> 'VOIDED_DRAFT') THEN
            RAISE EXCEPTION 'e-invoice % is reversed once, as the reduction of its failed delivery is drawn up', OLD.code
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_einvoice_reversed_by';
        END IF;
    END IF;
    IF OLD.status = 'ISSUED' THEN
        IF (old_row - bookkeeping - 'status' - 'adjusted' - 'reversed_at')
               IS DISTINCT FROM (new_row - bookkeeping - 'status' - 'adjusted' - 'reversed_at')
           OR NEW.status NOT IN ('ISSUED', 'REPLACED') OR (OLD.adjusted AND NOT NEW.adjusted) THEN
            RAISE EXCEPTION 'e-invoice % is issued and does not change', OLD.code
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_einvoice_issued_immutable';
        END IF;
        -- REPLACED is written as the replacement is issued, in the same transaction: the replacement is at the provider.
        IF NEW.status = 'REPLACED' AND NOT EXISTS (
                SELECT 1 FROM invoicing.einvoice r
                 WHERE r.original_einvoice_id = OLD.id AND r.type = 'REPLACEMENT' AND r.status = 'SUBMITTING') THEN
            RAISE EXCEPTION 'e-invoice % becomes REPLACED only as its replacement is issued', OLD.code
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_einvoice_replaced_by';
        END IF;
        -- "Has an adjustment" likewise: an adjustment naming it, or listing it, is being issued.
        IF NEW.adjusted AND NOT OLD.adjusted AND NOT EXISTS (
                SELECT 1 FROM invoicing.einvoice a
                 WHERE a.type = 'ADJUSTMENT' AND a.status = 'SUBMITTING'
                   AND (a.original_einvoice_id = OLD.id
                        OR EXISTS (SELECT 1 FROM invoicing.einvoice_adjustment_listing l
                                    WHERE l.einvoice_id = a.id AND l.listed_einvoice_id = OLD.id))) THEN
            RAISE EXCEPTION 'e-invoice % is flagged adjusted only as an adjustment of it is issued', OLD.code
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_einvoice_adjusted_by';
        END IF;
        RETURN NEW;
    END IF;
    IF NEW.status <> OLD.status AND NOT (
            (OLD.status = 'DRAFT' AND NEW.status IN ('SUBMITTING', 'VOIDED_DRAFT'))
            OR (OLD.status = 'SUBMITTING' AND NEW.status IN ('ISSUED', 'REJECTED'))
            OR (OLD.status = 'REJECTED' AND NEW.status = 'DRAFT')) THEN
        RAISE EXCEPTION 'e-invoice % cannot go from % to %', OLD.code, OLD.status, NEW.status
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_einvoice_transition';
    END IF;
    -- WF-05 HĐ-3: the reduction of a failed delivery is issued, never voided - the invoice it reduces no longer stands
    -- for its shipment, which may already carry its new original. Two exceptions, each with its code (Q-8, BE-10,
    -- BE-29): the accountant voids one no provider can send, to make it on the provider's portal and record it; the
    -- system voids one whose delivery was corrected back to delivered before it left (and takes the mark back).
    -- P6: a corrected delivery's adjustment (DELIVERY_CORRECTED) is kept the same way - the back office treats the two
    -- alike: voided only as unsendable by the accountant, or as corrected back by the system.
    IF NEW.status = 'VOIDED_DRAFT' AND OLD.status <> 'VOIDED_DRAFT'
       AND OLD.correction_basis IN ('DELIVERY_FAILED', 'DELIVERY_CORRECTED')
       AND NEW.void_reason_code IS DISTINCT FROM 'UNSENDABLE_REVERSAL'
       AND NEW.void_reason_code IS DISTINCT FROM 'DELIVERY_CORRECTED_BACK' THEN
        RAISE EXCEPTION 'e-invoice % adjusts an invoice whose delivery failed or was corrected: it is issued, not voided',
            OLD.code
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_einvoice_reversal_kept';
    END IF;
    -- A correction is issued only once the invoice it corrects carries the mark: REPLACED for a replacement, "has an
    -- adjustment" for an adjustment. The two are written together, the corrected invoice first.
    IF OLD.status = 'SUBMITTING' AND NEW.status = 'ISSUED' AND NEW.original_einvoice_id IS NOT NULL THEN
        SELECT * INTO corrected FROM invoicing.einvoice WHERE id = NEW.original_einvoice_id;
        IF (NEW.type = 'REPLACEMENT' AND corrected.status <> 'REPLACED')
           OR (NEW.type = 'ADJUSTMENT' AND NOT (corrected.status = 'ISSUED' AND corrected.adjusted)) THEN
            RAISE EXCEPTION 'e-invoice % is issued only with the invoice it corrects marked', OLD.code
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_einvoice_correction_marks_original';
        END IF;
    END IF;
    IF OLD.status <> 'DRAFT' THEN
        FOREACH name IN ARRAY content_columns LOOP
            IF old_row -> name IS DISTINCT FROM new_row -> name THEN
                RAISE EXCEPTION 'e-invoice % is %: % changes only on a draft', OLD.code, OLD.status, name
                    USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_einvoice_content';
            END IF;
        END LOOP;
    END IF;
    -- A transaction is one attempt: it changes only when a rejected invoice goes back to a draft for another. BE-30: a
    -- correction takes the symbol the provider numbered it under as it is recorded issued (SePay chooses the series of
    -- an adjustment or replacement itself, sandbox T-4); an original never does.
    IF OLD.status = 'SUBMITTING' AND (NEW.transaction_id IS DISTINCT FROM OLD.transaction_id
            OR NEW.attempt <> OLD.attempt OR NEW.template_code IS DISTINCT FROM OLD.template_code
            OR (NEW.symbol IS DISTINCT FROM OLD.symbol
                AND NOT (NEW.status = 'ISSUED' AND OLD.type <> 'ORIGINAL' AND NEW.symbol IS NOT NULL))
            OR NEW.provider IS DISTINCT FROM OLD.provider) THEN
        RAISE EXCEPTION 'e-invoice % is at the provider: its transaction and series do not change', OLD.code
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_einvoice_transaction';
    END IF;
    IF NEW.attempt < OLD.attempt THEN
        RAISE EXCEPTION 'e-invoice %: attempts only count up', OLD.code
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_einvoice_transaction';
    END IF;
    RETURN NEW;
END
$$;
