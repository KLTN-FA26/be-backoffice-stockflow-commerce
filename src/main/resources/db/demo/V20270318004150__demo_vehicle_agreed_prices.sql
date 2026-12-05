-- =============================================================================
-- Demo: the agreed vehicle price of the demo trips handed over before prices were recorded at booking (09 decision
-- 02/12/2026), so the finance overview's "Chi trả" (owner decision 2026-12-05) reads what a real month costs. The
-- prices are the vehicle types' usual hire before VAT; a trip keeps any price already recorded.
-- =============================================================================

UPDATE fulfillment.dispatch_load
   SET booked_price    = (ARRAY [1650000, 1850000, 2200000, 2400000, 3100000])[1 + (abs(hashtext(code)) % 5)],
       booked_price_at = COALESCE(booked_at, dispatched_at)
 WHERE dispatched_at IS NOT NULL
   AND booked_price IS NULL;
