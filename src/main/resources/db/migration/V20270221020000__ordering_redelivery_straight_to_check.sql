-- WF-05 redelivery (team decision 2026-12-03): goods delivered again on a trip of their own whose cartons all still
-- wait in the dispatch area they came back to skip picking. Released - at Sales' decision, or by the warehouse manager
-- when that could not happen then - their task is opened with every carton taken where it waits, and the order goes
-- straight to the carton check (kltn-docs 17 §4.15). The order keeps its status (PARTIALLY_FULFILLED): the back office
-- reads this flag to show it at the carton check, marked as a redelivery.
--
-- Written once, at the release, by the release's own transaction (DeliveryFailureCases.releasedStraightToCheck); a
-- case not released, or one riding with the next batch (whose batch is picked anyway), never carries it.

ALTER TABLE ordering.delivery_failure_case
    ADD COLUMN straight_to_check BOOLEAN NOT NULL DEFAULT FALSE;

ALTER TABLE ordering.delivery_failure_case
    ADD CONSTRAINT ck_delivery_failure_case_straight_to_check CHECK (
        NOT straight_to_check
        OR (released_at IS NOT NULL AND redelivery_mode = 'OWN_TRIP'));

COMMENT ON COLUMN ordering.delivery_failure_case.straight_to_check IS
    'WF-05 2026-12-03: released on a trip of its own with every carton still in the dispatch area - picked where it '
    'waits at the release, the order at the carton check; never set otherwise.';
