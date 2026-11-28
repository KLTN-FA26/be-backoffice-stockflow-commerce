-- =============================================================================
-- Shortage choice card, "ship part, close the rest" (kltn-docs 17 §4.14 step 58, §4.8 step 33; owner decision
-- UNH-CR-1129): the rest may be closed only once the warehouse has finished checking the cartons of the batch that can
-- go. The order's status cannot tell it - a later batch of an order already PARTIALLY_FULFILLED looks "checked" before
-- its check is done - so the card remembers when the partial check was completed. Module: order.
-- =============================================================================

ALTER TABLE ordering.shortage_card ADD COLUMN partial_check_completed_at TIMESTAMPTZ;

-- Stated twice (ShortageCard#partialCheckCompleted): only a card whose execution started has its check done.
ALTER TABLE ordering.shortage_card ADD CONSTRAINT ck_shortage_card_partial_check CHECK (
    partial_check_completed_at IS NULL OR execution_started_at IS NOT NULL);

COMMENT ON COLUMN ordering.shortage_card.partial_check_completed_at IS
    'SHIP_PART_CLOSE_REST: when the warehouse completed the check of the cartons that can go (after execution_started_at); '
    'the rest of the order is closed from this moment only.';
