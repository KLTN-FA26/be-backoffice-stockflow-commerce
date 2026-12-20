-- =============================================================================
-- The per-SKU cost requests go (quote rework 18/12; THIET-KE-BE D17, §2 L2 item 5). Module: order, identity.
--
-- A cost is now entered on a pricing request (V20270421000100 ... 000300): Sales confirm the request, the coordinator
-- confirms it can be met, the Accountant enters one cost per line. The per-SKU cost request - opened for a SKU a quote request
-- or a draft quote asked a price for, fulfilled by whichever SKU-level sheet priced its counts - has no reason left: no
-- quote is drafted before its cost, and a SKU-level sheet no longer prices anything (L2 closes them, D4). Removed as a
-- feature (QD-1: the VPS data is rebuilt on deploy, no archive):
--
--   ordering.cost_request_source, ordering.cost_request   rows deleted, then dropped with their triggers and indexes
--   ordering.check_cost_request()                          dropped (its trigger went with the table)
--   ordering.check_cost_request_source_withdrawn_frozen()  dropped (likewise)
--   ordering.is_carton_counts(INTEGER[])                   dropped: ck_cost_request_source_cartons was its only user
--   identity.permission sales-cost-requests:*              deleted with their grants; every role that held one has
--                                                          app_role.version advanced in the same statement (ADR-0008)
--
-- Kept: ordering.check_customer_sku_matches() (shared: the cost sheets' trigger uses it too) and
-- ordering.pricing_policy.cost_request_due_hours (its name kept: since V20270421000600 it is the pricing request's
-- costing step). Every SQL function of every migration was searched for the two tables: only the three functions above
-- name them (V20270420000300, V20270420002300).
-- =============================================================================

-- 1. The rows, then the tables (the sources first: they point at the requests) -------------------------------------

DELETE FROM ordering.cost_request_source;
DELETE FROM ordering.cost_request;

DROP TABLE ordering.cost_request_source;
DROP TABLE ordering.cost_request;

-- 2. Their functions ---------------------------------------------------------------------------------------------

DROP FUNCTION ordering.check_cost_request();
DROP FUNCTION ordering.check_cost_request_source_withdrawn_frozen();
DROP FUNCTION ordering.is_carton_counts(INTEGER[]);

-- 3. The cost requests' permission ---------------------------------------------------------------------------------

WITH lost AS (
    DELETE FROM identity.role_permission rp
    USING identity.permission p
    WHERE rp.permission_id = p.id
      AND p.resource = 'sales-cost-requests'
    RETURNING rp.role_id
)
UPDATE identity.app_role r
   SET version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE r.id IN (SELECT DISTINCT role_id FROM lost);

DELETE FROM identity.permission WHERE resource = 'sales-cost-requests';
