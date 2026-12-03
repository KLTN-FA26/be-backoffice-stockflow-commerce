-- Owner decision LC-KHOA2-0212 (2026-12-02), "drop it entirely": shipping labels lock nothing. Neither issuing a label at
-- the start of the check session nor scanning it against its carton locks the order against cancellation or a change of
-- its delivery address any more; every other rule on cancelling and on the address (after dispatch, by status) stays.
--
-- Removed here, the two places the database held that lock:
--   * tg_package_label_locks_order: a LABELED carton needed an order with first_labeled_at set;
--   * tg_order_label_lock (ordering.guard_order_label_lock): once first_labeled_at was set it froze the order's
--     delivery address, and refused to set it on a held order.
-- And every order that was locked by a label is unlocked: first_labeled_at is cleared (it is not written any more).
-- The cut-off that replaces it (LC-HUY-0212 / LC-SAUXEP: cancel and address change are refused once the order's first carton is
-- scanned onto a truck) is application logic, not part of this migration; nothing replaces the label lock here, the
-- other state checks stay as they are.
-- The column stays, for history and for the clients that still read it.

DROP TRIGGER IF EXISTS tg_package_label_locks_order ON fulfillment.package;
DROP FUNCTION IF EXISTS fulfillment.check_package_label_locks_order();

DROP TRIGGER IF EXISTS tg_order_label_lock ON ordering.customer_order;
DROP FUNCTION IF EXISTS ordering.guard_order_label_lock();

UPDATE ordering.customer_order SET first_labeled_at = NULL WHERE first_labeled_at IS NOT NULL;
