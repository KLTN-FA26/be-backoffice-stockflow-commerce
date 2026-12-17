-- =============================================================================
-- ordering: a plate fee charges every making its SKU prints with, once per making (SOAT-CODE-8 #1, #2, #3, #5;
-- SOAT-CODE-9 #1; coordinator choices C1, C3 of QUYET-DINH-16-12). Module: order. Java says it first (PlateFeeRule,
-- QuoteService.plateCharges / recordPlateFees, PlateSetService.recordFees); this file states what the database sees.
--
-- 1. quote_fee_line_making: the makings a plate fee line is charged for, in order (seq 0 = the one the line's
--    plate_set_id / plate_cause name). A revision printing on a base pays for its own plates and for a base made
--    again that nobody pays yet; one fee line per SKU carries them, its plate_cost (the floor) their sum. Written while
--    the quote is a DRAFT, kept as sent (tg_quote_fee_line_making_frozen). The charged lines sent before this file get
--    their one making from the line's columns. A charged line whose floor was 0 (a backfilled set's 0-dong placeholder,
--    which V20270420002800 turned into "no cost") has no making to name: its charge is cleared, the line kept as a fee
--    of the amount agreed, as a fee sent before the rule is (SOAT-CODE-12 F10: no charged line left unreadable).
--
-- 2. quote_fee_line.amount_prefilled: Sales left the plate fee at the amount the system prefilled - it follows the
--    plates' cost when the coordinator corrects it (SOAT-CODE-8 #2); a fee Sales typed is kept and judged against the
--    new floor. Only a priced plate fee (ck_quote_fee_line_prefilled).
--
-- 3. At sending (quote_send_ready's BR-Q24 block, now ordering.check_quote_plate_charges): each charged line's makings
--    sum to its floor and begin with the set it names; each making's set is one a SKU of the line prints with (its
--    set, or a base down the chain: ordering.plate_set_printing), not the company's to bear, at the cost the
--    coordinator entered (never a placeholder: SOAT-CODE-8 #3), and owed - a kept set not retired whose fee state is
--    OWED (V20270420002800, QUYET-DINH-16-12 C5: the stored fact, the twin of PlateSet.feeOwed; no history is read); a
--    PER_RUN set not retired. A kept set is charged once on the quote.
--    The block is swapped inside the function as it stands when this file runs (pg_get_functiondef), not rewritten:
--    another lane's later body of quote_send_ready keeps its own blocks. The swap fails loudly if the block is not
--    found.
--
-- 4. tg_quote_plate_fee_recorded (replaced): at the conversion the order carries the fee of every kept set any making
--    of the quote names (fee_order_id = converted_order_id). With tg_plate_set_transition (a fee order is never moved,
--    a retired set takes none) this is "one making, one order".
-- =============================================================================

-- 1. The makings ---------------------------------------------------------------------------------------------------------

CREATE TABLE ordering.quote_fee_line_making (
    quote_fee_line_id UUID          NOT NULL,
    seq               INTEGER       NOT NULL,
    plate_set_id      UUID          NOT NULL,
    plate_cause       VARCHAR(24)   NOT NULL,
    plate_cost        NUMERIC(19,0) NOT NULL,
    CONSTRAINT pk_quote_fee_line_making PRIMARY KEY (quote_fee_line_id, seq),
    CONSTRAINT uk_quote_fee_line_making_set UNIQUE (quote_fee_line_id, plate_set_id),
    CONSTRAINT ck_quote_fee_line_making CHECK (seq >= 0 AND plate_cost > 0
        AND plate_cause IN ('NEW_DESIGN', 'PARTIAL', 'PER_RUN', 'REMAKE_EXPIRED', 'REMAKE_WORN', 'REMAKE_WORKSHOP',
                            'REMAKE_PRODUCER', 'BACKFILL')),
    CONSTRAINT fk_quote_fee_line_making_line FOREIGN KEY (quote_fee_line_id)
        REFERENCES ordering.quote_fee_line (id) ON DELETE CASCADE,
    CONSTRAINT fk_quote_fee_line_making_set FOREIGN KEY (plate_set_id)
        REFERENCES ordering.plate_set (id) ON DELETE RESTRICT
);
CREATE INDEX ix_quote_fee_line_making_set ON ordering.quote_fee_line_making (plate_set_id);

COMMENT ON TABLE ordering.quote_fee_line_making IS 'SOAT-CODE-9 #1: the makings of plate sets a plate fee line is charged for, seq 0 the one the line names; their costs sum to the line''s plate_cost (the floor). Written while the quote is a DRAFT, kept as sent.';

INSERT INTO ordering.quote_fee_line_making (quote_fee_line_id, seq, plate_set_id, plate_cause, plate_cost)
SELECT f.id, 0, f.plate_set_id, f.plate_cause, f.plate_cost
  FROM ordering.quote_fee_line f
 WHERE f.plate_set_id IS NOT NULL AND f.plate_cost > 0;

-- SOAT-CODE-12 F10: a charge at a floor of 0 names no making - cleared, the fee kept as agreed (frozen rules off).
ALTER TABLE ordering.quote_fee_line DISABLE TRIGGER USER;
UPDATE ordering.quote_fee_line
   SET plate_set_id = NULL, plate_cause = NULL, plate_cost = NULL, plate_floor = NULL, price_zone = NULL
 WHERE plate_set_id IS NOT NULL AND plate_cost = 0;
ALTER TABLE ordering.quote_fee_line ENABLE TRIGGER USER;

CREATE FUNCTION ordering.check_quote_fee_line_making() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    line ordering.quote_fee_line;
    quote_status VARCHAR(32);
    number VARCHAR(64);
BEGIN
    SELECT * INTO line FROM ordering.quote_fee_line
     WHERE id = CASE WHEN TG_OP = 'DELETE' THEN OLD.quote_fee_line_id ELSE NEW.quote_fee_line_id END;
    IF NOT FOUND THEN
        RETURN CASE WHEN TG_OP = 'DELETE' THEN OLD ELSE NEW END;   -- the line goes, and its makings with it
    END IF;
    SELECT q.status, q.quote_number INTO quote_status, number FROM ordering.quote q WHERE q.id = line.quote_id;
    IF quote_status IS DISTINCT FROM 'DRAFT' THEN
        RAISE EXCEPTION 'quote % is %: what its plate fees are charged for is kept as sent', number, quote_status
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_fee_line_making_frozen';
    END IF;
    IF TG_OP <> 'DELETE' AND line.kind <> 'PLATE_FEE' THEN
        RAISE EXCEPTION 'quote %: only a plate fee is charged for a making', number
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_fee_line_making_frozen';
    END IF;
    RETURN CASE WHEN TG_OP = 'DELETE' THEN OLD ELSE NEW END;
END
$$;

CREATE TRIGGER tg_quote_fee_line_making_frozen BEFORE INSERT OR UPDATE OR DELETE ON ordering.quote_fee_line_making
    FOR EACH ROW EXECUTE FUNCTION ordering.check_quote_fee_line_making();

-- 2. Left as prefilled ---------------------------------------------------------------------------------------------------

ALTER TABLE ordering.quote_fee_line
    ADD COLUMN amount_prefilled BOOLEAN NOT NULL DEFAULT FALSE,
    ADD CONSTRAINT ck_quote_fee_line_prefilled CHECK (NOT amount_prefilled
        OR (kind = 'PLATE_FEE' AND amount IS NOT NULL));

COMMENT ON COLUMN ordering.quote_fee_line.amount_prefilled IS 'SOAT-CODE-8 #2: Sales left the plate fee at the amount the system prefilled (the plates'' cost): it follows a corrected cost at the next edit or send. False for a fee Sales typed, which is kept and judged against the new floor.';

-- 3. What a quote's plate charges may name, at sending ------------------------------------------------------------------
-- (Every making a SQL reader charges is read from plate_set.fee_state - here, and PlateUsageQuery.borne for the margin
-- report: one stored fact, no second derivation.)

CREATE FUNCTION ordering.check_quote_plate_charges(quote_id UUID, number VARCHAR) RETURNS void
    LANGUAGE plpgsql
    AS $$
DECLARE
    fee_sku VARCHAR(64);
BEGIN
    -- The makings of each charged line: they begin with the set the line names and cost what the line's floor says.
    SELECT f.sku INTO fee_sku FROM ordering.quote_fee_line f
     WHERE f.quote_id = check_quote_plate_charges.quote_id AND f.kind = 'PLATE_FEE' AND f.plate_set_id IS NOT NULL
       AND (NOT EXISTS (SELECT 1 FROM ordering.quote_fee_line_making m
                         WHERE m.quote_fee_line_id = f.id AND m.seq = 0 AND m.plate_set_id = f.plate_set_id
                           AND m.plate_cause = f.plate_cause)
            OR f.plate_cost IS DISTINCT FROM (SELECT sum(m.plate_cost) FROM ordering.quote_fee_line_making m
                                               WHERE m.quote_fee_line_id = f.id))
     ORDER BY f.sku LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'quote %: the plate fee of % is not the sum of the makings it is charged for (SOAT-CODE-9 #1)',
            number, fee_sku USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_plate_fee_once';
    END IF;
    -- BR-Q24: each making prints the SKU, is the customer's, at the cost entered, and nobody pays it yet.
    SELECT f.sku INTO fee_sku FROM ordering.quote_fee_line f
      JOIN ordering.quote_fee_line_making m ON m.quote_fee_line_id = f.id
      JOIN ordering.plate_set s ON s.id = m.plate_set_id
     WHERE f.quote_id = check_quote_plate_charges.quote_id AND f.kind = 'PLATE_FEE'
       AND (NOT EXISTS (SELECT 1 FROM ordering.plate_set_sku p
                          CROSS JOIN LATERAL ordering.plate_set_printing(p.plate_set_id) c
                         WHERE p.sku = f.sku AND c.id = s.id)
            OR s.company_borne
            OR s.cost IS NULL OR s.cost <> m.plate_cost
            OR s.status = 'RETIRED'
            OR (s.plate_reuse = 'REUSABLE' AND s.fee_state <> 'OWED'))
     ORDER BY f.sku LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'quote %: the plate fee of % charges a making it must not (BR-Q24)', number, fee_sku
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_plate_fee_once';
    END IF;
    -- One making, one charge: a kept set is charged on one line of the quote.
    SELECT f.sku INTO fee_sku FROM ordering.quote_fee_line f
      JOIN ordering.quote_fee_line_making m ON m.quote_fee_line_id = f.id
      JOIN ordering.plate_set s ON s.id = m.plate_set_id AND s.plate_reuse = 'REUSABLE'
     WHERE f.quote_id = check_quote_plate_charges.quote_id
       AND EXISTS (SELECT 1 FROM ordering.quote_fee_line g
                     JOIN ordering.quote_fee_line_making n ON n.quote_fee_line_id = g.id
                    WHERE g.quote_id = f.quote_id AND g.id <> f.id AND n.plate_set_id = m.plate_set_id)
     ORDER BY f.sku LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'quote %: the plate fee of % charges a making another plate fee of the quote charges',
            number, fee_sku USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_plate_fee_once';
    END IF;
END
$$;

COMMENT ON FUNCTION ordering.check_quote_plate_charges(UUID, VARCHAR) IS 'B2.5, SOAT-CODE-8 #1/#3, SOAT-CODE-9 #1, QUYET-DINH-16-12 C5: at sending, each plate fee charged is the sum of its makings; each making a set not retired a SKU of the line prints with (down the chain of bases), the customer''s, at the cost entered, owed (fee_state OWED, made yet or not); a kept set charged once on the quote.';

DO $swap$
DECLARE
    body TEXT := pg_get_functiondef('ordering.quote_send_ready()'::regprocedure);
    block TEXT := '-- B2\.5 \(BR-Q24\): the charged set prints the SKU.*?CONSTRAINT = ''tg_quote_plate_fee_once'';\s*END IF;';
    swapped TEXT;
BEGIN
    swapped := regexp_replace(body, block, '-- B2.5 (BR-Q24; SOAT-CODE-8, SOAT-CODE-9): every making each plate fee '
        || 'is charged for (V20270420002810).' || chr(10)
        || '    PERFORM ordering.check_quote_plate_charges(NEW.id, NEW.quote_number);');
    IF swapped = body THEN
        RAISE EXCEPTION 'quote_send_ready: its BR-Q24 plate block was not found - fold check_quote_plate_charges in';
    END IF;
    EXECUTE swapped;
END
$swap$;

-- 4. The order a quote becomes carries every making it charges -----------------------------------------------------------

CREATE OR REPLACE FUNCTION ordering.check_quote_plate_fee_recorded() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    fee_sku VARCHAR(64);
BEGIN
    SELECT f.sku INTO fee_sku FROM ordering.quote_fee_line f
      JOIN ordering.quote_fee_line_making m ON m.quote_fee_line_id = f.id
      JOIN ordering.plate_set s ON s.id = m.plate_set_id
     WHERE f.quote_id = NEW.id AND f.kind = 'PLATE_FEE' AND s.plate_reuse = 'REUSABLE'
       AND s.fee_order_id IS DISTINCT FROM NEW.converted_order_id
     ORDER BY f.sku LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'quote %: its order does not carry the plate fee of % (BR-Q24)', NEW.quote_number, fee_sku
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_plate_fee_recorded';
    END IF;
    RETURN NULL;
END
$$;
