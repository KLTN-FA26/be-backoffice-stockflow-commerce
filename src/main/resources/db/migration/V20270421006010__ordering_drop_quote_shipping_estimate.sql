-- =============================================================================
-- The quote's shipping estimate goes (owner decision 18/12/2026, "bỏ hẳn phí vận chuyển"): there is no shipping fee
-- line anywhere, the unit cost the Accountant enters carries freight, and the quote rework of 18/12 had already removed
-- the endpoints, the permission (V20270421002000) and every reader. ordering.quote_shipping_estimate kept the estimates
-- Sales asked for and the one each revision was sent with; nothing reads or writes it any more, the application no
-- longer maps it, and the demo seed's rows (V20270420002900) are demo data only (QD-1: no archive).
--
-- Dropped with its append-only trigger, CHECKs, indexes and foreign keys (all on the table itself); no function or
-- view names it. The adversarial checks of its rules went with it (tools/db/qa).
-- =============================================================================

DROP TABLE ordering.quote_shipping_estimate;
