-- =============================================================================
-- Where the cartons of an order's last release go: DISPATCH, or a STAGING area (kltn-docs 07 §4.1, BR-03; decided
-- 2026-12-04). Module: order.
--
-- The release allocates the cartons, and among cartons received the same day it takes the ones nearest the walk. The
-- walk used to start at the dispatch area always, because the destination was chosen only later, when the pick task
-- was opened - so a task picking to a staging area got cartons near dispatch. The warehouse manager now chooses the
-- destination at the release; the walk starts there, and the task opened afterwards takes it as its default (it may
-- still be changed while the task is PENDING, without choosing the cartons again).
--
-- One row per order, the last release's: an order released by delivery batch has one release per batch, and the task
-- of a batch is opened after that batch's release. Nothing is kept for history; no row (an order released before this
-- migration) means DISPATCH, as before.
-- =============================================================================

CREATE TABLE ordering.order_release_destination (
    order_id              uuid        NOT NULL,
    destination           varchar(16) NOT NULL,
    staging_location_code varchar(64),
    chosen_at             timestamptz NOT NULL,
    chosen_by             uuid        NOT NULL,
    CONSTRAINT pk_order_release_destination PRIMARY KEY (order_id),
    CONSTRAINT fk_order_release_destination_order FOREIGN KEY (order_id)
        REFERENCES ordering.customer_order (id) ON DELETE CASCADE,
    CONSTRAINT fk_order_release_destination_chosen_by FOREIGN KEY (chosen_by) REFERENCES identity.app_user (id),
    CONSTRAINT fk_order_release_destination_staging FOREIGN KEY (staging_location_code)
        REFERENCES warehouse.storage_location (location_code) ON DELETE RESTRICT,
    CONSTRAINT ck_order_release_destination_kind CHECK (destination IN ('DISPATCH', 'STAGING')),
    CONSTRAINT ck_order_release_destination_staging
        CHECK ((destination = 'STAGING') = (staging_location_code IS NOT NULL))
);

COMMENT ON TABLE ordering.order_release_destination IS
    'Where the cartons of the order''s last release go: the walk that chooses them starts there, and the pick task opened afterwards takes it as its default destination.';
COMMENT ON COLUMN ordering.order_release_destination.staging_location_code IS
    'The STAGING area of the shipping warehouse; set exactly for a STAGING destination.';
