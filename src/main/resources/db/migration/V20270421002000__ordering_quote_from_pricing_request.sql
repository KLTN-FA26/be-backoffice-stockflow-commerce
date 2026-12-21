-- =============================================================================
-- A quote is drawn from a costed pricing request, and only so (quote rework 18/12; THIET-KE-BE D4, D8, D9, D12, D16,
-- §2 L2; ADR-0022). Module: order, identity.
--
-- 1. The SKU-level cost sheets of before (no pricing request) are CLOSED: a quote prices from its request's sheets only
--    (D4). From now on a sheet in force names its request (ck_sku_cost_sheet_in_force_of_request). Superseded and
--    closed sheets stay: the bands snapshotted on sent quotes point at them.
-- 2. A quote never sent that names no pricing request is cancelled - it could never be sent again (QD-1: the VPS data is
--    rebuilt on deploy; no archive). Written as Quote.cancel and the review adapter write it: status CANCELLED with a
--    reason, a history row, its pending price review WITHDRAWN. Quotes once sent, accepted or converted stay as they
--    are, with their freight: the orders they became keep confirming, shipping and invoicing as before (D8).
-- 3. quote_send_ready() rewritten whole from its live body (V20270420002150, with V20270420002810's swap of the BR-Q24
--    block for check_quote_plate_charges): the origin warehouse and the per-line shipping surcharge are no longer
--    asked for; a quote is sent only with its pricing request - QUOTED (not superseded nor cancelled: rebase first),
--    every line not KEEP pricing one of its lines (same SKU and cartons), every one of its lines priced, each banded
--    break read off a sheet of that request; a standard quote also with the request's batches and splits, one price
--    break per line at its cartons, no surcharge and no SHIPPING_FEE. Every band / plate / review / D1 block is kept.
-- 4. tg_quote_no_freight: a standard quote drawn from a request carries no freight of its own - no origin warehouse, no
--    shipping surcharge on a line, no SHIPPING_FEE line: the unit cost the Accountant entered includes it (D8). A
--    supplement's KEEP lines keep their order's freight (an order of before may have some).
-- 5. sales-quote-shipping-estimates:* goes with the estimate (its endpoints were removed), grants first; every role that
--    held one has app_role.version advanced in the same statement (ADR-0008).
-- =============================================================================

-- 1. The SKU-level sheets close ------------------------------------------------------------------------------------

UPDATE ordering.sku_cost_sheet
   SET status = 'CLOSED', closed_at = now()
 WHERE pricing_request_id IS NULL AND status = 'ACTIVE';

ALTER TABLE ordering.sku_cost_sheet
    ADD CONSTRAINT ck_sku_cost_sheet_in_force_of_request CHECK (status <> 'ACTIVE' OR pricing_request_id IS NOT NULL);

COMMENT ON CONSTRAINT ck_sku_cost_sheet_in_force_of_request ON ordering.sku_cost_sheet IS 'Quote rework 18/12 (D4): a sheet in force costs a line of a pricing request; the SKU-level sheets of before are CLOSED.';

-- 2. Unsent quotes with no request are cancelled ---------------------------------------------------------------------

CREATE TEMPORARY TABLE quote_rework_cancelled ON COMMIT DROP AS
SELECT q.id, q.revision, q.status
  FROM ordering.quote q
 WHERE q.pricing_request_id IS NULL AND q.sent_at IS NULL AND q.status = 'DRAFT';

UPDATE ordering.quote_price_review r
   SET outcome = 'WITHDRAWN', decided_at = now(), decided_by = r.submitted_by,
       reason = 'Quote rework 18/12: a quote is drawn from a costed pricing request'
  FROM quote_rework_cancelled c
 WHERE r.quote_id = c.id AND r.outcome = 'PENDING';

UPDATE ordering.quote q
   SET status = 'CANCELLED', price_review = 'NONE',
       cancellation_reason = 'Quote rework 18/12: a quote is drawn from a costed pricing request; draw it again from one',
       version = q.version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
  FROM quote_rework_cancelled c
 WHERE q.id = c.id;

INSERT INTO ordering.quote_status_history (id, quote_id, revision, from_status, to_status, reason, offer, changed_at,
                                           changed_by)
SELECT gen_random_uuid(), c.id, c.revision, c.status, 'CANCELLED',
       'Quote rework 18/12: a quote is drawn from a costed pricing request', NULL, now(), NULL
  FROM quote_rework_cancelled c;

-- 3. quote_send_ready(), whole ---------------------------------------------------------------------------------------

CREATE OR REPLACE FUNCTION ordering.quote_send_ready() RETURNS trigger
    LANGUAGE plpgsql AS $$
DECLARE
    missing_line INTEGER;
    fee_sku VARCHAR(64);
    approved UUID;
    request ordering.pricing_request%ROWTYPE;
BEGIN
    IF NEW.delivery_line1 IS NULL THEN
        RAISE EXCEPTION 'quote %: no delivery address to send it with (VC-7)', NEW.quote_number
            USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.planned_delivery_batches IS NULL THEN
        RAISE EXCEPTION 'quote %: no planned delivery batches to send it with (VC-10)', NEW.quote_number
            USING ERRCODE = 'check_violation';
    END IF;
    SELECT l.line_no INTO missing_line FROM ordering.quote_line l
     WHERE l.quote_id = NEW.id AND l.cartons IS NOT NULL AND l.batch_cartons IS NULL
     ORDER BY l.line_no LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'quote % line %: no cartons per batch (VC-10)', NEW.quote_number, missing_line
            USING ERRCODE = 'check_violation';
    END IF;
    -- Quote rework 18/12 (D9, D12, D16): drawn from its pricing request, which a newer revision has not replaced.
    SELECT * INTO request FROM ordering.pricing_request r WHERE r.id = NEW.pricing_request_id;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'quote %: no pricing request to send it from (D9)', NEW.quote_number
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_send_ready';
    END IF;
    IF request.status <> 'QUOTED' THEN
        RAISE EXCEPTION 'quote %: its pricing request % revision % is %, not QUOTED (D12: rebase first)',
            NEW.quote_number, request.request_number, request.revision_no, request.status
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_send_ready';
    END IF;
    SELECT l.line_no INTO missing_line FROM ordering.quote_line l
      LEFT JOIN ordering.pricing_request_line p ON p.id = l.pricing_request_line_id
     WHERE l.quote_id = NEW.id AND l.cartons IS NOT NULL AND l.line_role IS DISTINCT FROM 'KEEP'
       AND (p.id IS NULL OR p.pricing_request_id <> request.id OR p.sku <> l.sku OR p.cartons <> l.cartons
            OR (NEW.kind = 'STANDARD' AND p.batch_cartons <> l.batch_cartons))
     ORDER BY l.line_no LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'quote % line %: not a line of its pricing request %, as the request has it (D9)',
            NEW.quote_number, missing_line, request.request_number
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_send_ready';
    END IF;
    SELECT p.line_no INTO missing_line FROM ordering.pricing_request_line p
     WHERE p.pricing_request_id = request.id
       AND NOT EXISTS (SELECT 1 FROM ordering.quote_line l
                        WHERE l.quote_id = NEW.id AND l.pricing_request_line_id = p.id)
     ORDER BY p.line_no LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'quote %: line % of its pricing request % is not priced (D9)', NEW.quote_number, missing_line,
            request.request_number USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_send_ready';
    END IF;
    IF NEW.kind = 'STANDARD' THEN
        IF NEW.planned_delivery_batches <> request.batch_count THEN
            RAISE EXCEPTION 'quote %: % delivery batches, its pricing request % has % (D9)', NEW.quote_number,
                NEW.planned_delivery_batches, request.request_number, request.batch_count
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_send_ready';
        END IF;
        SELECT l.line_no INTO missing_line FROM ordering.quote_line l
         WHERE l.quote_id = NEW.id AND l.cartons IS NOT NULL
           AND (l.shipping_surcharge_per_carton IS NOT NULL
                OR (SELECT count(*) FROM ordering.quote_price_tier t WHERE t.quote_line_id = l.id) > 1
                OR EXISTS (SELECT 1 FROM ordering.quote_price_tier t
                            WHERE t.quote_line_id = l.id AND t.min_quantity <> l.cartons))
         ORDER BY l.line_no LIMIT 1;
        IF FOUND THEN
            RAISE EXCEPTION 'quote % line %: one price at its cartons and no shipping surcharge (D8, §1.5)',
                NEW.quote_number, missing_line USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_send_ready';
        END IF;
    END IF;
    SELECT l.line_no INTO missing_line FROM ordering.quote_line l
      JOIN ordering.quote_price_tier t ON t.quote_line_id = l.id
      JOIN ordering.sku_cost_sheet s ON s.id = t.cost_sheet_id
     WHERE l.quote_id = NEW.id AND l.cartons IS NOT NULL AND l.line_role IS DISTINCT FROM 'KEEP'
       AND s.pricing_request_id IS DISTINCT FROM request.id
     ORDER BY l.line_no LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'quote % line %: a price break banded on a cost sheet not of its pricing request (D4)',
            NEW.quote_number, missing_line USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_send_ready';
    END IF;
    SELECT l.line_no INTO missing_line FROM ordering.quote_line l
      JOIN ordering.quote_price_tier t ON t.quote_line_id = l.id
     WHERE l.quote_id = NEW.id AND l.cartons IS NOT NULL AND l.line_role IS DISTINCT FROM 'KEEP'
       AND t.band_snapshot_at IS NULL
     ORDER BY l.line_no LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'quote % line %: a price break with no price band taken (B2.3, BR-Q12)', NEW.quote_number,
            missing_line USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_send_ready';
    END IF;
    -- SOAT-CODE-6 #3 (QuoteFloorCheck.measuredAt): the charged break of a line - the largest first carton not above
    -- its SKU's cartons over every line - is read at those cartons, every other break at its own first carton; the
    -- cost break it names is the sheet's largest not above that quantity.
    SELECT r.line_no INTO missing_line FROM (
        SELECT l.line_no, t.min_quantity, t.cost_sheet_id, t.cost_break_cartons, tot.cartons AS sku_cartons,
               max(t.min_quantity) FILTER (WHERE t.min_quantity <= tot.cartons)
                   OVER (PARTITION BY t.quote_line_id) AS charged
          FROM ordering.quote_line l
          JOIN ordering.quote_price_tier t ON t.quote_line_id = l.id
          JOIN (SELECT q.sku, sum(q.cartons) AS cartons FROM ordering.quote_line q
                 WHERE q.quote_id = NEW.id AND q.cartons IS NOT NULL GROUP BY q.sku) tot ON tot.sku = l.sku
         WHERE l.quote_id = NEW.id AND l.cartons IS NOT NULL AND l.line_role IS DISTINCT FROM 'KEEP') r
     WHERE r.cost_break_cartons IS DISTINCT FROM (
               SELECT max(b.min_cartons) FROM ordering.sku_cost_break b
                WHERE b.cost_sheet_id = r.cost_sheet_id
                  AND b.min_cartons <= CASE WHEN r.min_quantity = r.charged THEN r.sku_cartons ELSE r.min_quantity END)
     ORDER BY r.line_no LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'quote % line %: a price break banded at a cost break other than the one of the cartons it is read at (SOAT-CODE-6 #3)',
            NEW.quote_number, missing_line USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_send_ready';
    END IF;
    -- B2.5: every plate fee of the quote's own SKUs is charged for a set.
    SELECT f.sku INTO fee_sku FROM ordering.quote_fee_line f
      JOIN ordering.quote_line l ON l.quote_id = f.quote_id AND l.sku = f.sku
     WHERE f.quote_id = NEW.id AND f.kind = 'PLATE_FEE' AND l.cartons IS NOT NULL
       AND (l.line_role IS NULL OR l.line_role = 'ADD') AND f.plate_set_id IS NULL
     ORDER BY f.sku LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'quote %: the plate fee of % names no plate set it is charged for (B2.5, c.13)',
            NEW.quote_number, fee_sku USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_send_ready';
    END IF;
    -- B2.5 (BR-Q24; SOAT-CODE-8, SOAT-CODE-9): every making each plate fee is charged for (V20270420002810).
    PERFORM ordering.check_quote_plate_charges(NEW.id, NEW.quote_number);
    SELECT r.id INTO approved FROM ordering.quote_price_review r
     WHERE r.quote_id = NEW.id AND r.revision = NEW.revision AND r.outcome = 'APPROVED'
     ORDER BY r.decided_at DESC, r.id DESC LIMIT 1;
    SELECT l.line_no INTO missing_line FROM ordering.quote_line l
      JOIN ordering.quote_price_tier t ON t.quote_line_id = l.id
     WHERE l.quote_id = NEW.id AND t.price_zone IN ('BELOW_FLOOR', 'BELOW_COST')
    UNION ALL
    SELECT l.line_no FROM ordering.quote_fee_line f
      JOIN ordering.quote_line l ON l.quote_id = f.quote_id AND l.sku = f.sku
     WHERE f.quote_id = NEW.id AND f.price_zone = 'BELOW_FLOOR'
     ORDER BY 1 LIMIT 1;
    IF FOUND AND approved IS NULL THEN
        RAISE EXCEPTION 'quote % line %: priced below its floor with no approved price review of revision % (BR-Q11)',
            NEW.quote_number, missing_line, NEW.revision
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_send_ready';
    END IF;
    -- D1: sent through an approval, it carries the figures that approval measured - every banded break the APPROVED
    -- line of its line and first carton, every charged plate fee the APPROVED plate-fee line of its SKU.
    IF approved IS NOT NULL THEN
        SELECT l.line_no INTO missing_line FROM ordering.quote_line l
          JOIN ordering.quote_price_tier t ON t.quote_line_id = l.id
         WHERE l.quote_id = NEW.id AND t.band_snapshot_at IS NOT NULL
           AND NOT EXISTS (SELECT 1 FROM ordering.quote_price_review_line a
                            WHERE a.review_id = approved AND a.stage = 'APPROVED' AND a.kind = 'GOODS'
                              AND a.line_no = l.line_no AND a.min_cartons = t.min_quantity
                              AND a.cost_sheet_id = t.cost_sheet_id AND a.unit_cost = t.unit_cost
                              AND a.floor_price = t.floor_unit_price AND a.suggested_price = t.suggested_unit_price
                              AND a.price = t.unit_price AND a.price_zone = t.price_zone)
        UNION ALL
        SELECT l.line_no FROM ordering.quote_fee_line f
          JOIN ordering.quote_line l ON l.quote_id = f.quote_id AND l.sku = f.sku
         WHERE f.quote_id = NEW.id AND f.plate_set_id IS NOT NULL
           AND NOT EXISTS (SELECT 1 FROM ordering.quote_price_review_line a
                            WHERE a.review_id = approved AND a.stage = 'APPROVED' AND a.kind = 'PLATE_FEE'
                              AND a.sku = f.sku AND a.unit_cost = f.plate_cost AND a.price = f.amount
                              AND a.price_zone = f.price_zone)
         ORDER BY 1 LIMIT 1;
        IF FOUND THEN
            RAISE EXCEPTION 'quote % line %: sent with figures other than those its price review approved (D1)',
                NEW.quote_number, missing_line
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_send_ready';
        END IF;
    END IF;
    RETURN NEW;
END
$$;

COMMENT ON FUNCTION ordering.quote_send_ready() IS 'VC-7, VC-10, B2.3, B2.5, D1, SOAT-CODE-6 #3, quote rework 18/12 (D4, D8, D9, D12): a quote becomes SENT only with its delivery address, planned batches, every carton line''s batches, its pricing request QUOTED with every line not KEEP pricing one of its lines (same SKU, cartons and - standard - split) and every one of its lines priced, each banded break off a sheet of that request; a standard quote with the request''s batches, one price per line at its cartons and no surcharge; a price band on every break of a line that is not KEEP, every plate charge (check_quote_plate_charges), an approved price review of the revision when a break or a plate fee is below its floor, and, sent through an approval, exactly the figures that approval measured (Quote.requireSendable and QuoteService.send / approvePrice say it first).';

-- 4. No freight on a standard quote drawn from a request -------------------------------------------------------------

CREATE FUNCTION ordering.check_quote_no_freight() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    quote ordering.quote%ROWTYPE;
    quote_key UUID;
BEGIN
    -- Two statements, not a CASE: PL/pgSQL resolves NEW.quote_id even in a branch not taken, and a quote row has none.
    IF TG_TABLE_NAME = 'quote' THEN
        quote_key := NEW.id;
    ELSE
        quote_key := NEW.quote_id;
    END IF;
    SELECT * INTO quote FROM ordering.quote q WHERE q.id = quote_key;
    IF NOT FOUND OR quote.pricing_request_id IS NULL OR quote.kind <> 'STANDARD' THEN
        RETURN NULL;
    END IF;
    IF quote.origin_warehouse_id IS NOT NULL
       OR EXISTS (SELECT 1 FROM ordering.quote_line l
                   WHERE l.quote_id = quote.id AND l.shipping_surcharge_per_carton IS NOT NULL)
       OR EXISTS (SELECT 1 FROM ordering.quote_fee_line f
                   WHERE f.quote_id = quote.id AND f.kind = 'SHIPPING_FEE') THEN
        RAISE EXCEPTION 'quote %: drawn from a pricing request, it carries no freight of its own - no origin warehouse, '
            'shipping surcharge or shipping fee: the unit cost includes it (D8)', quote.quote_number
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_no_freight';
    END IF;
    RETURN NULL;
END
$$;

COMMENT ON FUNCTION ordering.check_quote_no_freight() IS 'Quote rework 18/12 (D8): a standard quote drawn from a pricing request has no origin warehouse, no per-line shipping surcharge and no SHIPPING_FEE line; checked at commit, whichever row the flush writes first. A supplement''s KEEP lines keep their order''s freight.';

CREATE CONSTRAINT TRIGGER tg_quote_no_freight AFTER INSERT OR UPDATE OF pricing_request_id, origin_warehouse_id, kind
    ON ordering.quote DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ordering.check_quote_no_freight();
CREATE CONSTRAINT TRIGGER tg_quote_no_freight AFTER INSERT OR UPDATE OF shipping_surcharge_per_carton, quote_id
    ON ordering.quote_line DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ordering.check_quote_no_freight();
CREATE CONSTRAINT TRIGGER tg_quote_no_freight AFTER INSERT OR UPDATE OF kind, quote_id
    ON ordering.quote_fee_line DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ordering.check_quote_no_freight();

-- 5. The shipping estimate's permission goes -------------------------------------------------------------------------

WITH lost AS (
    DELETE FROM identity.role_permission rp
     USING identity.permission p
     WHERE rp.permission_id = p.id AND p.resource = 'sales-quote-shipping-estimates'
    RETURNING rp.role_id
)
UPDATE identity.app_role r
   SET version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE r.id IN (SELECT DISTINCT role_id FROM lost);

DELETE FROM identity.permission WHERE resource = 'sales-quote-shipping-estimates';
