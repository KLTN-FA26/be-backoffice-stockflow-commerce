-- =============================================================================
-- The consolidation switch as each load plan was created under it (VC-13; HOP-DONG-API §1.11, §2.3). The switch
-- (fulfillment.consolidation_setting, V20270204000110) applies to plans created afterwards only, so each plan keeps the
-- value it was born with and every later check of the plan reads this column, never the switch: a plan holding two
-- customers' goods stays valid when the switch goes off, and a plan created while it was off stays one customer to one
-- address after it goes on.
--
-- Plans made before the switch existed ran as "consolidation allowed" (one vehicle could carry several orders), so they
-- read true. The default is dropped at once: a plan written without saying which rule it was created under is refused,
-- rather than silently taking one.
-- =============================================================================

ALTER TABLE fulfillment.load_plan ADD COLUMN consolidation_allowed BOOLEAN NOT NULL DEFAULT TRUE;
ALTER TABLE fulfillment.load_plan ALTER COLUMN consolidation_allowed DROP DEFAULT;
COMMENT ON COLUMN fulfillment.load_plan.consolidation_allowed IS 'VC-13: the consolidation switch as it stood when the plan was created; false = one customer to one address per plan. Plans made before the switch existed: true.';
