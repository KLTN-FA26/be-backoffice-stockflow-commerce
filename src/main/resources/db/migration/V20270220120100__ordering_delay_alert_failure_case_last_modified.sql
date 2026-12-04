-- =============================================================================
-- When a delay alert and a delivery failure case last changed (owner decision SORT-CA-0303). Module: ordering.
--
-- Every list now comes by coalesce(last_modified_at, created_at) DESC, id DESC (SORT-COL-0303), so the case a coordinator
-- just handled is the first on the screen. These two tables had no last_modified_at: a delay alert has no created_at
-- either (opened_at is when it began), a delivery failure case has created_at but never said when it was last worked on.
-- Both take the two audit columns every other table of the schema carries (AuditableEntity): last_modified_at and
-- last_modified_by. Written by the application on every update (DelayAlertRepositoryAdapter.close,
-- DeliveryFailureCasesAdapter.save); nothing here is a trigger.
--
-- Backfill: the latest moment the row itself records - a case: opened, decided, released, redelivered, closed, its fee
-- cancelled or its redelivery withdrawn, a refund of its fee recorded or voided; an alert: opened or closed. A row that
-- says nothing later keeps its creation (a case) or its opening (an alert) - which is what the sort falls back to.
-- last_modified_by stays NULL: nobody recorded who.
--
-- tg_delivery_failure_case refuses any change to a REDELIVERED or CANCELLED case, so it is off for the one backfill, as
-- V20270202000100 turned it off for goods_back_at; the backfill touches only the new column.
-- =============================================================================

ALTER TABLE ordering.delay_alert
    ADD COLUMN last_modified_at TIMESTAMPTZ,
    ADD COLUMN last_modified_by VARCHAR(100);

UPDATE ordering.delay_alert
   SET last_modified_at = GREATEST(opened_at, closed_at);

ALTER TABLE ordering.delivery_failure_case
    ADD COLUMN last_modified_at TIMESTAMPTZ,
    ADD COLUMN last_modified_by VARCHAR(100);

ALTER TABLE ordering.delivery_failure_case DISABLE TRIGGER tg_delivery_failure_case;
UPDATE ordering.delivery_failure_case c
   SET last_modified_at = GREATEST(c.created_at, c.opened_at, c.decided_at, c.released_at, c.redelivered_at, c.closed_at,
                                   c.redelivery_fee_cancelled_at, c.redelivery_withdrawn_at, c.last_missed_ride_at,
                                   (SELECT max(r.recorded_at) FROM ordering.delivery_failure_fee_refund r
                                     WHERE r.case_id = c.id),
                                   (SELECT max(v.voided_at) FROM ordering.delivery_failure_fee_refund_void v
                                      JOIN ordering.delivery_failure_fee_refund r ON r.id = v.refund_id
                                     WHERE r.case_id = c.id));
ALTER TABLE ordering.delivery_failure_case ENABLE TRIGGER tg_delivery_failure_case;
