-- B3.3, the margin report (THIET-KE k.7; order :: api QuoteMargins): what its one statement reads by, indexed.
--
-- * the quotes basis takes the quotes sent in a period (ordering.quote.sent_at, no index before: a range over every
--   quote ever drawn up otherwise). A draft never sent has no sent_at; a draft sent before and sent back has one but is
--   not reported, so the index leaves out drafts.
-- * the orders basis takes the standard quotes converted in a period (converted_at, no index before), then every
--   converted quote of those orders - supplements included, which uk_quote_converted_order (STANDARD only) does not
--   cover.
-- * the plate cost borne by the company reads the MADE history row naming a production order of the order:
--   plate_set_change had no index on production_order_id.
-- Indexes only: nothing changes what a row may hold.

CREATE INDEX ix_quote_sent_at ON ordering.quote (sent_at)
    WHERE sent_at IS NOT NULL AND status <> 'DRAFT';

CREATE INDEX ix_quote_converted_at ON ordering.quote (converted_at)
    WHERE kind = 'STANDARD' AND status = 'CONVERTED';

CREATE INDEX ix_quote_converted_order_any ON ordering.quote (converted_order_id)
    WHERE converted_order_id IS NOT NULL;

CREATE INDEX ix_plate_set_change_made_by ON ordering.plate_set_change (production_order_id)
    WHERE action = 'MADE' AND production_order_id IS NOT NULL;
