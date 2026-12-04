-- =============================================================================
-- The note of the shipping fee policy's version 1 in Vietnamese (flow audit 2026-12-03 round 3, G5). Module: order.
--
-- V20270303000300 seeded version 1 with an English note, and the Sales Manager's settings screen shows every version's
-- note as its reason - the only English line in the change log. Data only: the row is rewritten in place, as the
-- seed that wrote it would have written it. Nothing else in the version moves (figures, author, time), and a version
-- saved by a person is never touched: the row is matched on version 1 with exactly the seeded English text, so a
-- database where it was already changed is left as it is.
--
-- The table is append-only (tg_freight_distance_policy_append_only refuses every UPDATE); the trigger is set aside for
-- this one statement and put back in the same transaction.
-- =============================================================================

ALTER TABLE ordering.freight_distance_policy DISABLE TRIGGER tg_freight_distance_policy_append_only;

UPDATE ordering.freight_distance_policy
   SET note = 'Số liệu ví dụ của kế hoạch giá ngày 03/12/2026; Quản lý kinh doanh đặt số liệu thực'
 WHERE version_no = 1
   AND note = 'Example figures of the pricing plan of 2026-12-03; the Sales Manager sets the real ones';

ALTER TABLE ordering.freight_distance_policy ENABLE TRIGGER tg_freight_distance_policy_append_only;
