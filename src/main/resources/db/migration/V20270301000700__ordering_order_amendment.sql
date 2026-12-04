-- =============================================================================
-- An order amended by an accepted supplementary quote (flow audit 2026-12-03 §6.4, step 6). Module: order.
--
-- order_amendment       one row per supplement applied to an order: the totals before and after, the contract and the
--                       revision it reopened. UNIQUE(supplement_quote_id) is the idempotency key of the application:
--                       a supplement accepted twice amends the order once.
-- tg_order_amending     inserting that row marks, for its transaction only, the order being amended
--                       (set_config(..., true), the pattern of tg_order_placing in V20270301000500), and
--                       tg_order_line_frozen lets that transaction write the order's lines while the order is a DRAFT or
--                       PENDING_CONTRACT. Hibernate inserts new lines before it updates the order row back to DRAFT, so
--                       the order status alone cannot be what lets the amendment through.
-- delivery batch lines  of a removed order line go with it (ON DELETE CASCADE): the order's contract is a DRAFT when it
--                       is amended. A CANCELLED contract's batch lines may go only under the marker; any other contract
--                       still refuses (check_sales_contract_draft).
-- content_stale_since   an amended DRAFT contract whose schedule or payment plan the system could not redo by itself
--                       (several batches, a plan that no longer adds up). check_sales_contract_terms lets such a DRAFT
--                       commit with its cartons or its total off, and nothing else: ck_sales_contract_content_stale keeps
--                       the column to a DRAFT, so a contract is never sent while it is off.
-- change_cause          why a sent revision ended: the customer's change request, or a supplement applied to the order.
-- =============================================================================

CREATE TABLE ordering.order_amendment (
    id                  uuid          NOT NULL,
    order_id            uuid          NOT NULL,
    supplement_quote_id uuid          NOT NULL,
    contract_id         uuid,
    contract_revision   integer,
    total_before        numeric(19,4) NOT NULL,
    total_after         numeric(19,4) NOT NULL,
    summary             jsonb         NOT NULL,
    applied_at          timestamp with time zone NOT NULL,
    applied_by          uuid          NOT NULL,
    CONSTRAINT pk_order_amendment PRIMARY KEY (id),
    CONSTRAINT fk_order_amendment_order FOREIGN KEY (order_id) REFERENCES ordering.customer_order (id),
    CONSTRAINT fk_order_amendment_quote FOREIGN KEY (supplement_quote_id) REFERENCES ordering.quote (id),
    CONSTRAINT fk_order_amendment_contract FOREIGN KEY (contract_id) REFERENCES ordering.sales_contract (id),
    CONSTRAINT fk_order_amendment_applied_by FOREIGN KEY (applied_by) REFERENCES identity.app_user (id),
    CONSTRAINT uk_order_amendment_quote UNIQUE (supplement_quote_id),
    CONSTRAINT ck_order_amendment_contract CHECK ((contract_id IS NULL) = (contract_revision IS NULL)
        AND (contract_revision IS NULL OR contract_revision >= 1)),
    CONSTRAINT ck_order_amendment_totals CHECK (total_before >= 0 AND total_after >= 0),
    CONSTRAINT ck_order_amendment_summary CHECK (jsonb_typeof(summary) = 'object')
);

CREATE INDEX ix_order_amendment_order ON ordering.order_amendment (order_id, applied_at);

COMMENT ON TABLE ordering.order_amendment IS 'Flow audit 2026-12-03 §6.4: a supplementary quote applied to its order; one per supplement.';

CREATE FUNCTION ordering.order_amending_key(order_id uuid) RETURNS text
    LANGUAGE sql IMMUTABLE AS $$
    SELECT 'ordering.amending_' || replace(order_id::text, '-', '')
$$;

-- The supplement belongs to the order it amends, and it is a supplement.
CREATE FUNCTION ordering.check_order_amendment() RETURNS trigger
    LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM ordering.quote q
                    WHERE q.id = NEW.supplement_quote_id AND q.kind = 'SUPPLEMENT'
                      AND q.amends_order_id = NEW.order_id) THEN
        RAISE EXCEPTION 'tg_order_amendment: quote % is not a supplement of order %', NEW.supplement_quote_id,
                NEW.order_id USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_order_amendment';
    END IF;
    IF NEW.contract_id IS NOT NULL AND NOT EXISTS (
           SELECT 1 FROM ordering.sales_contract c WHERE c.id = NEW.contract_id AND c.order_id = NEW.order_id) THEN
        RAISE EXCEPTION 'tg_order_amendment: contract % is not the contract of order %', NEW.contract_id, NEW.order_id
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_order_amendment';
    END IF;
    PERFORM set_config(ordering.order_amending_key(NEW.order_id), 'on', true);
    RETURN NEW;
END
$$;

COMMENT ON FUNCTION ordering.check_order_amendment() IS 'Flow audit 2026-12-03 §6.4: checks the amendment names a supplement of its order, and marks, for the inserting transaction only, the order it amends, so tg_order_line_frozen lets that transaction write the order''s lines.';

CREATE TRIGGER tg_order_amendment BEFORE INSERT ON ordering.order_amendment
    FOR EACH ROW EXECUTE FUNCTION ordering.check_order_amendment();
-- An amendment is history: written once, never changed.
CREATE FUNCTION ordering.forbid_order_amendment_change() RETURNS trigger
    LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'tg_order_amendment_kept: an order amendment is written once' USING ERRCODE = 'check_violation',
        CONSTRAINT = 'tg_order_amendment_kept';
END
$$;
CREATE TRIGGER tg_order_amendment_kept BEFORE UPDATE OR DELETE ON ordering.order_amendment
    FOR EACH ROW EXECUTE FUNCTION ordering.forbid_order_amendment_change();

CREATE OR REPLACE FUNCTION ordering.check_order_line_frozen() RETURNS trigger
    LANGUAGE plpgsql AS $$
DECLARE
    the_order uuid := CASE WHEN TG_OP = 'INSERT' THEN NEW.order_id ELSE OLD.order_id END;
    order_status text;
BEGIN
    IF TG_OP = 'UPDATE'
       AND NEW.order_id IS NOT DISTINCT FROM OLD.order_id
       AND NEW.sku IS NOT DISTINCT FROM OLD.sku
       AND NEW.quantity IS NOT DISTINCT FROM OLD.quantity
       AND NEW.unit_price IS NOT DISTINCT FROM OLD.unit_price
       AND NEW.currency IS NOT DISTINCT FROM OLD.currency
       AND NEW.cartons IS NOT DISTINCT FROM OLD.cartons
       AND NEW.units_per_carton IS NOT DISTINCT FROM OLD.units_per_carton
       AND NEW.uom_conversion_id IS NOT DISTINCT FROM OLD.uom_conversion_id
       AND NEW.tax_rate IS NOT DISTINCT FROM OLD.tax_rate
       AND NEW.tax_amount IS NOT DISTINCT FROM OLD.tax_amount
       AND NEW.batch_cartons IS NOT DISTINCT FROM OLD.batch_cartons
       AND NEW.shipping_surcharge_per_carton IS NOT DISTINCT FROM OLD.shipping_surcharge_per_carton
       AND NEW.requested_delivery_date IS NOT DISTINCT FROM OLD.requested_delivery_date THEN
        RETURN NEW;
    END IF;
    SELECT o.status::text INTO order_status FROM ordering.customer_order o WHERE o.id = the_order;
    IF NOT FOUND OR order_status = 'DRAFT' THEN
        RETURN CASE WHEN TG_OP = 'DELETE' THEN OLD ELSE NEW END;
    END IF;
    -- Not a DRAFT: only the transaction placing the order writes its lines, or the one applying a supplementary quote
    -- to it while its contract waits for the customer (the order goes back to DRAFT in the same transaction).
    IF current_setting(ordering.order_placing_key(the_order), true) IS NOT DISTINCT FROM 'on' THEN
        RETURN CASE WHEN TG_OP = 'DELETE' THEN OLD ELSE NEW END;
    END IF;
    IF order_status = 'PENDING_CONTRACT'
       AND current_setting(ordering.order_amending_key(the_order), true) IS NOT DISTINCT FROM 'on' THEN
        RETURN CASE WHEN TG_OP = 'DELETE' THEN OLD ELSE NEW END;
    END IF;
    RAISE EXCEPTION 'tg_order_line_frozen: order % is %, its lines change only while it is a DRAFT (flow audit 2026-12-03 §6.2)',
            the_order, order_status
        USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_order_line_frozen';
END
$$;

COMMENT ON FUNCTION ordering.check_order_line_frozen() IS 'Flow audit 2026-12-03 §6.2, §6.4: an order''s lines are inserted, deleted or changed in their commercial columns only while the order is a DRAFT, by the transaction placing it with them, or by the one applying a supplementary quote to it (order_amendment).';

-- Batch lines of a removed order line go with it.
ALTER TABLE ordering.delivery_batch_line DROP CONSTRAINT fk_delivery_batch_line_order_line;
ALTER TABLE ordering.delivery_batch_line
    ADD CONSTRAINT fk_delivery_batch_line_order_line FOREIGN KEY (order_line_id)
        REFERENCES ordering.order_line (id) ON DELETE CASCADE;

CREATE OR REPLACE FUNCTION ordering.check_sales_contract_draft() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    the_contract UUID;
    the_status   VARCHAR(16);
    the_number   VARCHAR(40);
    the_order    UUID;
BEGIN
    IF TG_TABLE_NAME = 'delivery_batch_line' THEN
        SELECT b.contract_id INTO the_contract FROM ordering.delivery_batch b
         WHERE b.id = CASE WHEN TG_OP = 'DELETE' THEN OLD.delivery_batch_id ELSE NEW.delivery_batch_id END;
    ELSE
        the_contract := CASE WHEN TG_OP = 'DELETE' THEN OLD.contract_id ELSE NEW.contract_id END;
    END IF;
    SELECT c.status, c.contract_number, c.order_id INTO the_status, the_number, the_order
      FROM ordering.sales_contract c WHERE c.id = the_contract;
    IF FOUND AND the_status <> 'DRAFT' THEN
        -- A cancelled contract binds nobody: the batch line of an order line a supplement removes goes with that line.
        IF TG_OP = 'DELETE' AND TG_TABLE_NAME = 'delivery_batch_line' AND the_status = 'CANCELLED'
           AND current_setting(ordering.order_amending_key(the_order), true) IS NOT DISTINCT FROM 'on' THEN
            RETURN OLD;
        END IF;
        RAISE EXCEPTION 'sales contract %: the schedule and payment plan of a % contract do not change (14 BR-14)',
            the_number, the_status USING ERRCODE = 'check_violation';
    END IF;
    RETURN CASE WHEN TG_OP = 'DELETE' THEN OLD ELSE NEW END;
END
$$;

ALTER TABLE ordering.sales_contract
    ADD COLUMN content_stale_since timestamp with time zone,
    ADD CONSTRAINT ck_sales_contract_content_stale CHECK (content_stale_since IS NULL OR status = 'DRAFT');

COMMENT ON COLUMN ordering.sales_contract.content_stale_since IS 'Flow audit 2026-12-03 §6.4: when a supplementary quote changed the order and the schedule or payment plan could not be redone by itself; cleared when Sales save the contract again. A contract is never sent while it is set.';

-- The terms of a contract (14 BR-23, BR-13, 15 BR-12), as in the baseline, except that a DRAFT marked stale by an
-- amendment may have its cartons over the batches or its plan total off the order's until Sales save it again.
CREATE OR REPLACE FUNCTION ordering.check_sales_contract_terms() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    the_contract UUID;
    contract     RECORD;
    order_total  NUMERIC;
    planned      NUMERIC;
    batches      INTEGER;
    installments INTEGER;
    bad          TEXT;
    credit_ok    BOOLEAN;
    sending      BOOLEAN := false;
    stale        BOOLEAN;
BEGIN
    IF TG_TABLE_NAME = 'sales_contract' THEN
        the_contract := NEW.id;
        -- Only the contract's own row has a status: PL/pgSQL does not stop at the first false operand.
        IF TG_OP = 'UPDATE' THEN
            sending := OLD.status = 'DRAFT' AND NEW.status = 'SENT';
        END IF;
    ELSIF TG_TABLE_NAME = 'delivery_batch_line' THEN
        SELECT b.contract_id INTO the_contract FROM ordering.delivery_batch b
         WHERE b.id = CASE WHEN TG_OP = 'DELETE' THEN OLD.delivery_batch_id ELSE NEW.delivery_batch_id END;
    ELSE
        the_contract := CASE WHEN TG_OP = 'DELETE' THEN OLD.contract_id ELSE NEW.contract_id END;
    END IF;
    SELECT c.id, c.contract_number, c.order_id, c.status, c.content_stale_since INTO contract
      FROM ordering.sales_contract c WHERE c.id = the_contract;
    IF NOT FOUND OR contract.status = 'CANCELLED' THEN
        -- Gone with its contract, or cancelled: a cancelled contract binds nobody.
        RETURN NULL;
    END IF;
    stale := contract.status = 'DRAFT' AND contract.content_stale_since IS NOT NULL;

    -- BR-23: batches 1..n, each with cartons; the cartons of every order line over the batches make the line; a batch
    -- starts no earlier than the one before. A stale DRAFT may have an empty batch or a line's cartons off.
    SELECT count(*) INTO batches FROM ordering.delivery_batch b WHERE b.contract_id = the_contract;
    IF batches = 0 OR batches <> (SELECT max(seq) FROM ordering.delivery_batch WHERE contract_id = the_contract) THEN
        RAISE EXCEPTION 'sales contract %: the delivery batches are numbered 1 to n, at least one (14 BR-23)',
            contract.contract_number USING ERRCODE = 'check_violation';
    END IF;
    IF NOT stale THEN
        SELECT string_agg(b.seq::text, ', ') INTO bad FROM ordering.delivery_batch b
         WHERE b.contract_id = the_contract
           AND NOT EXISTS (SELECT 1 FROM ordering.delivery_batch_line l WHERE l.delivery_batch_id = b.id);
        IF bad IS NOT NULL THEN
            RAISE EXCEPTION 'sales contract %: delivery batch % carries no cartons (14 BR-23)', contract.contract_number,
                bad USING ERRCODE = 'check_violation';
        END IF;
        SELECT string_agg(ol.sku, ', ') INTO bad
          FROM ordering.order_line ol
          LEFT JOIN (SELECT l.order_line_id, sum(l.cartons) AS cartons
                       FROM ordering.delivery_batch_line l
                       JOIN ordering.delivery_batch b ON b.id = l.delivery_batch_id
                      WHERE b.contract_id = the_contract
                      GROUP BY l.order_line_id) s ON s.order_line_id = ol.id
         WHERE ol.order_id = contract.order_id
           AND ol.cartons IS DISTINCT FROM s.cartons;
        IF bad IS NOT NULL THEN
            RAISE EXCEPTION 'sales contract %: the cartons over the batches are not the order''s for % (14 BR-23)',
                contract.contract_number, bad USING ERRCODE = 'check_violation';
        END IF;
    END IF;
    IF EXISTS (SELECT 1 FROM ordering.delivery_batch_line l
                 JOIN ordering.delivery_batch b ON b.id = l.delivery_batch_id
                 JOIN ordering.order_line ol ON ol.id = l.order_line_id
                WHERE b.contract_id = the_contract AND ol.order_id <> contract.order_id) THEN
        RAISE EXCEPTION 'sales contract %: a delivery batch names a line of another order', contract.contract_number
            USING ERRCODE = 'check_violation';
    END IF;
    IF EXISTS (SELECT 1 FROM ordering.delivery_batch b
                 JOIN ordering.delivery_batch p ON p.contract_id = b.contract_id AND p.seq = b.seq - 1
                WHERE b.contract_id = the_contract AND b.window_start < p.window_start) THEN
        RAISE EXCEPTION 'sales contract %: a delivery batch starts before the one before it (14 BR-23)',
            contract.contract_number USING ERRCODE = 'check_violation';
    END IF;
    IF contract.status <> 'DRAFT' AND EXISTS (SELECT 1 FROM ordering.delivery_batch b
                                                WHERE b.contract_id = the_contract AND b.window_start IS NULL) THEN
        RAISE EXCEPTION 'sales contract %: every delivery batch has its window once sent (14 BR-23)',
            contract.contract_number USING ERRCODE = 'check_violation';
    END IF;

    -- BR-13: installments 1..n adding up to the order's total with tax; a batch named is one of this contract's. A
    -- stale DRAFT may add up to the order's total before the amendment.
    SELECT count(*), coalesce(sum(i.amount), 0) INTO installments, planned
      FROM ordering.contract_payment_installment i WHERE i.contract_id = the_contract;
    SELECT o.total_amount INTO order_total FROM ordering.customer_order o WHERE o.id = contract.order_id;
    IF installments = 0
        OR installments <> (SELECT max(seq) FROM ordering.contract_payment_installment WHERE contract_id = the_contract)
    THEN
        RAISE EXCEPTION 'sales contract %: the installments are numbered 1 to n, at least one (14 BR-13)',
            contract.contract_number USING ERRCODE = 'check_violation';
    END IF;
    IF planned <> order_total AND NOT stale THEN
        RAISE EXCEPTION 'sales contract %: the installments add up to %, the order''s total with tax is % (14 BR-13)',
            contract.contract_number, planned, order_total USING ERRCODE = 'check_violation';
    END IF;
    IF EXISTS (SELECT 1 FROM ordering.contract_payment_installment i
                 JOIN ordering.delivery_batch b ON b.id = i.delivery_batch_id
                WHERE i.contract_id = the_contract AND b.contract_id <> the_contract) THEN
        RAISE EXCEPTION 'sales contract %: an installment names a delivery batch of another contract',
            contract.contract_number USING ERRCODE = 'check_violation';
    END IF;
    -- 15 BR-12: paying after delivery is credit, and only accounting grants credit. Checked while the plan can change,
    -- and when the contract is sent: the customer is offered no credit accounting took back meanwhile.
    IF (contract.status = 'DRAFT' OR sending)
        AND EXISTS (SELECT 1 FROM ordering.contract_payment_installment i
                     WHERE i.contract_id = the_contract AND i.milestone = 'AFTER_DELIVERY')
    THEN
        SELECT bool_or(cp.credit_limit > 0) INTO credit_ok
          FROM (SELECT p.credit_limit FROM customer.credit_profile p
                  JOIN ordering.customer_order o ON o.customer_id = p.customer_id
                 WHERE o.id = contract.order_id FOR SHARE OF p) AS cp;
        IF NOT coalesce(credit_ok, false) THEN
            RAISE EXCEPTION 'sales contract %: an installment after delivery needs credit accounting approved (15 BR-12)',
                contract.contract_number USING ERRCODE = 'check_violation';
        END IF;
    END IF;
    RETURN NULL;
END
$$;

-- Why a sent revision ended. Every change request recorded so far was the customer's.
ALTER TABLE ordering.sales_contract_revision ADD COLUMN change_cause character varying(16);
UPDATE ordering.sales_contract_revision SET change_cause = 'CUSTOMER_REQUEST' WHERE change_request_reason IS NOT NULL;
ALTER TABLE ordering.sales_contract_revision
    ADD CONSTRAINT ck_sales_contract_revision_cause CHECK (
        (change_cause IS NULL) = (change_request_reason IS NULL)
        AND (change_cause IS NULL OR change_cause IN ('CUSTOMER_REQUEST', 'SUPPLEMENT')));

-- A writer that knows only the customer's change request (every one before this file) records the reason alone: the
-- cause is then the customer's. Fires before tg_sales_contract_revision_kept (names in order), which lets NULL become a
-- value once.
CREATE FUNCTION ordering.default_revision_cause() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF NEW.change_request_reason IS NOT NULL AND NEW.change_cause IS NULL THEN
        NEW.change_cause := 'CUSTOMER_REQUEST';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_sales_contract_revision_cause BEFORE INSERT OR UPDATE ON ordering.sales_contract_revision
    FOR EACH ROW EXECUTE FUNCTION ordering.default_revision_cause();

COMMENT ON COLUMN ordering.sales_contract_revision.change_cause IS 'Flow audit 2026-12-03 §6.4: CUSTOMER_REQUEST, or SUPPLEMENT when a supplementary quote applied to the order ended the revision';

DROP TRIGGER tg_sales_contract_revision_kept ON ordering.sales_contract_revision;
CREATE TRIGGER tg_sales_contract_revision_kept BEFORE UPDATE ON ordering.sales_contract_revision
    FOR EACH ROW EXECUTE FUNCTION platform.forbid_update_of('contract_id', 'revision', 'sent_document_key', 'sent_at',
        'sent_by', 'change_request_reason', 'change_requested_at', 'change_requested_by', 'sign_deadline_notified_at',
        'change_cause');
