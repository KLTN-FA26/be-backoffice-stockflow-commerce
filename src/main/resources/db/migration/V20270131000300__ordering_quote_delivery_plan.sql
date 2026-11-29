-- =============================================================================
-- Role screens, wave 2, QF (HOP-DONG-API-2 §C1; QUYET-DINH C1): the delivery plan a quote's shipping fee is priced
-- for - in how many deliveries the goods are expected to go, and to which province. Advice only: the contract's
-- schedule is agreed on its own (Sales is warned when it differs, never stopped) and the order's address is chosen at
-- conversion, never checked against this province.
--
--   planned_delivery_batches  1..20, ContractTerms.MAX_ROWS: a contract has no more batches than that
--   delivery_province_code    the province as an address names it (customer.address.province_code), with its name:
--   delivery_province_name    both or neither, never blank
--
-- Changed with the rest of the offer, only while the quote is a DRAFT (Quote.revise). The offer as sent keeps them in
-- the quote's history JSON, which the customer reads; an offer sent before this file has none (null).
--
-- No backfill: every existing quote had no plan.
-- =============================================================================

ALTER TABLE ordering.quote
    ADD COLUMN planned_delivery_batches smallint     NULL,
    ADD COLUMN delivery_province_code   varchar(20)  NULL,
    ADD COLUMN delivery_province_name   varchar(120) NULL,
    ADD CONSTRAINT ck_quote_planned_delivery_batches
        CHECK (planned_delivery_batches IS NULL OR planned_delivery_batches BETWEEN 1 AND 20),
    ADD CONSTRAINT ck_quote_delivery_province
        CHECK ((delivery_province_code IS NULL) = (delivery_province_name IS NULL)
               AND (delivery_province_code IS NULL
                    OR (btrim(delivery_province_code) <> '' AND btrim(delivery_province_name) <> '')));

COMMENT ON COLUMN ordering.quote.planned_delivery_batches IS 'HOP-DONG-API-2 QF: in how many deliveries the goods are expected to go (1..20), the plan the shipping fee was priced for. Advice: the contract schedule may differ (warned, not refused). Null = none given.';
COMMENT ON COLUMN ordering.quote.delivery_province_code IS 'HOP-DONG-API-2 QF: the province the goods are expected to go to, as an address names it; with delivery_province_name, both or neither. Never checked against the order''s address.';
COMMENT ON COLUMN ordering.quote.delivery_province_name IS 'HOP-DONG-API-2 QF: the name of delivery_province_code.';
