-- =============================================================================
-- The freight origin goes (owner decision 2026-12-05, kltn-docs D146). Module: order.
--
-- Why: V20270322000100 copied every warehouse's freight origin - text and point - into warehouse.warehouse, and the
-- shipping fee's road distance now starts from the warehouse's own point. Nothing reads ordering.freight_origin any
-- more, and the only reader of freight_origin_change was the "Lịch sử đổi điểm xuất phát" screen, removed with it.
-- A removed feature is dropped, with no archive (CLAUDE.md section 7, owner decision QD-1); who sets a warehouse's
-- address is in the audit log from now on.
--
-- Kept: ordering.freight_road_distance (distances per point pair, still found from the copied points) and
-- quote_shipping_estimate.freight_origin_key (the key is the same string, read from the warehouse).
-- No SQL function names these tables: guard_freight_origin_set_once is their own trigger's, dropped here.
-- =============================================================================

DROP TABLE ordering.freight_origin_change;
DROP TABLE ordering.freight_origin;
DROP FUNCTION ordering.guard_freight_origin_set_once();
