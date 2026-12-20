-- =============================================================================
-- The coordinator's step's due time (quote rework 2026-12-18; THIET-KE-BE §1.1, §2 L0). Module: order.
--
-- A pricing request waits for the Production Coordinator first (AWAITING_ROUTE), then for the Accountant
-- (AWAITING_COST). Each step has its own due time in working hours of BusinessHours.standard(): route_due_hours for the
-- coordinator's feasibility confirmation (the column's name kept from the routing step it replaced, owner 20/12),
-- counted from Sales' confirmation; cost_request_due_hours (its name kept) for the costing step, counted from the
-- feasibility confirmation. Eight hours is one working day, as for the costing step.
-- =============================================================================

ALTER TABLE ordering.pricing_policy
    ADD COLUMN route_due_hours SMALLINT NOT NULL DEFAULT 8,
    ADD CONSTRAINT ck_pricing_policy_route_due_hours CHECK (route_due_hours BETWEEN 1 AND 240);

COMMENT ON COLUMN ordering.pricing_policy.route_due_hours IS 'Quote rework 18/12: a pricing request''s feasibility confirmation by the coordinator (20/12; name kept from the routing step) is due this many working hours after Sales confirm it.';
COMMENT ON COLUMN ordering.pricing_policy.cost_request_due_hours IS 'The costing step of a pricing request is due this many working hours after the coordinator confirmed it feasible (name kept from the cost requests it was made for).';
