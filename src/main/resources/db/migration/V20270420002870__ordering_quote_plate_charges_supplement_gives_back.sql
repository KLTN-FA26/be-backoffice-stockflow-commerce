-- =============================================================================
-- ordering: a supplement's added SKU pays its own plate fee for a making its order gives back (QUYET-DINH-16-12 C7 M1;
-- SOAT-CODE-14). Module: order. Java says it first (PlateFees.givenBackOn, read by QuoteService's plate verdicts and
-- the draft's prefill; SupplementApplication keeps such a set CARRIED by the order, charged again).
--
--   ordering.check_quote_plate_charges (V20270420002810's function, one exception)
--       BR-Q24 lets a supplement charge a making that is CARRIED, not OWED, only when it is carried by the order the
--       supplement amends, not made, and no SKU the order had and keeps (a KEEP or CHANGE line of the supplement)
--       prints with it: applying the supplement would give it back, and the added SKU's fee pays for it instead - the
--       order stays the carrier. Any other making carried stays uncharged, as before.
-- No rows change: the function is read at a quote's sending only.
-- =============================================================================

CREATE OR REPLACE FUNCTION ordering.check_quote_plate_charges(quote_id UUID, number VARCHAR) RETURNS void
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
            OR (s.plate_reuse = 'REUSABLE' AND s.fee_state <> 'OWED'
                -- SOAT-CODE-14 M1: a supplement's order gives back, when applied, a making it carries, not made, that
                -- no SKU it had and keeps (a KEEP or CHANGE line) prints with - the SKU it adds pays for it again
                AND NOT (s.fee_state = 'CARRIED' AND s.status = 'NOT_MADE'
                         -- EXISTS, not "= (SELECT amends_order_id)": on a quote amending nothing that reads NULL
                         -- and would let the whole refusal through
                         AND EXISTS (SELECT 1 FROM ordering.quote q
                                      WHERE q.id = check_quote_plate_charges.quote_id
                                        AND q.amends_order_id = s.fee_order_id)
                         AND NOT EXISTS (SELECT 1 FROM ordering.quote_line l
                                           JOIN ordering.plate_set_sku p ON p.sku = l.sku
                                          CROSS JOIN LATERAL ordering.plate_set_printing(p.plate_set_id) c
                                          WHERE l.quote_id = check_quote_plate_charges.quote_id
                                            AND l.line_role IN ('KEEP', 'CHANGE') AND c.id = s.id))))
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

COMMENT ON FUNCTION ordering.check_quote_plate_charges(UUID, VARCHAR) IS 'B2.5, SOAT-CODE-8 #1/#3, SOAT-CODE-9 #1, QUYET-DINH-16-12 C5, SOAT-CODE-14 M1: at sending, each plate fee charged is the sum of its makings; each making a set not retired a SKU of the line prints with (down the chain of bases), the customer''s, at the cost entered, owed (fee_state OWED, made yet or not) - or, on a supplement, carried by the order it amends, not made and printed by no SKU the order keeps; a kept set charged once on the quote.';
