-- =============================================================================
-- Cancelling an order after a card's "Giảm số thùng" (shortage choice card, kltn-docs 17 §4.14 step 58): the reduction's
-- settlement already made part of what was collected refundable, so the cancellation refunds only what is left of it
-- (15 BR-14: what the settlements of an order make refundable never exceeds what was collected; the trigger
-- payment.check_order_settlement says it for every kind).
--
-- ck_order_settlement_surplus read "surplus = collected" for ORDER_CANCELLED, which only holds when nothing was made
-- refundable before: it is "at most collected" now (collected - what earlier settlements made refundable, never below 0).
-- The fee is still worked out on all that was collected (ck_order_settlement_fee_terms), and ck_order_settlement_fee_split
-- still splits the surplus into fee covered and refundable.
-- =============================================================================

ALTER TABLE payment.order_settlement DROP CONSTRAINT ck_order_settlement_surplus;
ALTER TABLE payment.order_settlement ADD CONSTRAINT ck_order_settlement_surplus CHECK (
    (kind = 'ORDER_CANCELLED' AND source_id = order_id AND closed_amount = 0 AND reduced_amount = 0
        AND surplus_amount <= collected_amount)
    OR (kind = 'REMAINDER_CLOSED' AND closed_amount > 0 AND reduced_amount - carried_to_fee_amount <= closed_amount
        AND surplus_amount = closed_amount - (reduced_amount - carried_to_fee_amount)
        AND surplus_amount <= collected_amount AND fee_percent IS NULL)
    OR (kind IN ('GOODS_RETURNED', 'SHIPMENT_RETURNED') AND closed_amount > 0 AND reduced_amount <= closed_amount
        AND surplus_amount = closed_amount - reduced_amount AND surplus_amount <= collected_amount
        AND fee_amount = 0 AND fee_percent IS NULL AND fee_reason IS NULL));
