-- Sales take a sent quote back (flow audit 2026-12-03 §5, decision Q4; kltn-docs 14 §4.1, §5.1 as changed): SENT ->
-- DRAFT, the next revision, with a reason the customer reads. Until now a quote the customer had seen became a draft
-- again only when the customer asked for changes; a draft with sent_at is "being revised" either way, and the customer
-- keeps reading the offer last sent (Quote#revisingSentQuote). What this adds says why.
--
-- What this adds to ordering.quote:
--   * revision_cause: CUSTOMER_CHANGES (the customer asked for changes) or SALES_WITHDRAWN (Sales took it back), set
--     exactly while a quote the customer has seen is a draft again;
--   * revision_note: the reason Sales gave, which the customer reads; only with SALES_WITHDRAWN, never blank.
--
-- Every draft being revised today was reopened after the customer asked for changes - there was no other way back to
-- DRAFT - so it is marked CUSTOMER_CHANGES before the rule is added.

ALTER TABLE ordering.quote
    ADD COLUMN revision_cause varchar(20),
    ADD COLUMN revision_note varchar(2000);

COMMENT ON COLUMN ordering.quote.revision_cause IS 'Flow audit 2026-12-03 §5: why a quote the customer was sent is a draft again - CUSTOMER_CHANGES or SALES_WITHDRAWN; NULL otherwise';
COMMENT ON COLUMN ordering.quote.revision_note IS 'Flow audit 2026-12-03 §5: the reason Sales gave the customer when they took the sent quote back (SALES_WITHDRAWN only)';

UPDATE ordering.quote SET revision_cause = 'CUSTOMER_CHANGES' WHERE status = 'DRAFT' AND sent_at IS NOT NULL;

ALTER TABLE ordering.quote
    ADD CONSTRAINT ck_quote_revision_cause CHECK (
        (revision_cause IS NULL OR revision_cause IN ('CUSTOMER_CHANGES', 'SALES_WITHDRAWN'))
        AND ((status = 'DRAFT' AND sent_at IS NOT NULL) = (revision_cause IS NOT NULL))
        AND ((revision_cause IS NOT DISTINCT FROM 'SALES_WITHDRAWN')
             = (revision_note IS NOT NULL AND btrim(revision_note) <> '')));
