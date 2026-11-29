-- =============================================================================
-- Role screens wave 2, LE (HOP-DONG-API-2 §C4): a load estimate of one delivery batch of an order, beside the estimate
-- of the whole order. The warehouse manager of the shipping warehouse estimates the trucks of the batch due next, not
-- only the order as a whole, because a scheduled order leaves one batch at a time (17 BR-29).
--
-- The batch is a narrowing of the ORDER source, not a source of its own: an estimate still belongs to its order (the
-- order's warehouse scopes it, the warehouse-change listener supersedes it with the order's other estimates), and the
-- batch says which part of the order it loads. delivery_batch_seq is kept beside the id so the estimate names the batch
-- as the order page does ("Đợt 2") without asking the order module.
--
-- One CURRENT estimate per source becomes one per (source, batch): the whole-order estimate and each batch's estimate
-- coexist, each superseded only by a newer estimate of the same part. coalesce() maps the whole order to the nil uuid,
-- which no batch has, so the whole order is one more key.
--
-- Existing rows are all whole-order estimates (delivery_batch_id NULL): ck_load_estimate_batch holds for them and the
-- new index keeps exactly the rows the old one did.
-- =============================================================================

ALTER TABLE fulfillment.load_estimate
    ADD COLUMN delivery_batch_id UUID,
    ADD COLUMN delivery_batch_seq SMALLINT,
    ADD CONSTRAINT ck_load_estimate_batch CHECK ((delivery_batch_id IS NULL) = (delivery_batch_seq IS NULL)),
    ADD CONSTRAINT fk_load_estimate_delivery_batch FOREIGN KEY (delivery_batch_id)
        REFERENCES ordering.delivery_batch (id) ON DELETE CASCADE;

DROP INDEX fulfillment.uk_load_estimate_current;
CREATE UNIQUE INDEX uk_load_estimate_current ON fulfillment.load_estimate
    (source_type, source_id, coalesce(delivery_batch_id, '00000000-0000-0000-0000-000000000000'::uuid))
    WHERE status = 'CURRENT';

CREATE INDEX ix_load_estimate_batch ON fulfillment.load_estimate (delivery_batch_id)
    WHERE delivery_batch_id IS NOT NULL;

COMMENT ON COLUMN fulfillment.load_estimate.delivery_batch_id IS
    'The delivery batch of the order this estimate loads; NULL: the whole order (HOP-DONG-API-2 LE).';
COMMENT ON COLUMN fulfillment.load_estimate.delivery_batch_seq IS
    'The batch''s number in its schedule, as the order page names it; set exactly with delivery_batch_id.';
