-- =============================================================================
-- How many times the customer was reminded of a print sample round still waiting (audit P4, 2026-12-04).
--
-- The daily reminder (D134, last_reminded_on) asks the customer about a round they have not answered. From the third
-- reminder without an answer, whoever looks after the customer (their Sales owner, else the Sales Managers) is told in
-- the bell, once per round: the customer may not be reading the e-mails. The reminder claim counts each reminder in the
-- statement that sends it; rows already there start at what last_reminded_on says (0 never reminded, else 1).
-- A round the customer cannot answer - every SKU still waiting has no photo or video yet - is not reminded at all, so
-- it does not count either.
-- =============================================================================

ALTER TABLE ordering.production_order_sample_round
    ADD COLUMN reminder_count integer NOT NULL DEFAULT 0;

UPDATE ordering.production_order_sample_round SET reminder_count = 1 WHERE last_reminded_on IS NOT NULL;

ALTER TABLE ordering.production_order_sample_round
    ADD CONSTRAINT ck_production_order_sample_round_reminder_count
        CHECK (reminder_count >= 0 AND (reminder_count = 0) = (last_reminded_on IS NULL));

COMMENT ON COLUMN ordering.production_order_sample_round.reminder_count IS 'How many times the customer was reminded of the round while it waited (audit P4): from the third, Sales are told.';
