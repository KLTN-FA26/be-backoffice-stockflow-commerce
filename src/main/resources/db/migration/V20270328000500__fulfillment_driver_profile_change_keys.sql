-- =============================================================================
-- Foreign keys for the driver profile change log (kltn-docs 09 BR-48; V20270328000200). Module: fulfillment.
--
-- As for the vehicle change log (V20270327000400): driver_profile_change keeps the profile as it stood after each
-- change, and its warehouse, the warehouse it left on a transfer and who changed it are real references (ADR-0007). A
-- warehouse is never deleted (it goes INACTIVE) and a user is disabled, not deleted, so a key costs the log nothing and
-- the orphan report (tools/db/orphan_check.sql section 3) has nothing to review. The rows written so far are the demo
-- seed's (V20270328000400) and point at existing rows.
-- =============================================================================

ALTER TABLE fulfillment.driver_profile_change
    ADD CONSTRAINT fk_driver_profile_change_warehouse FOREIGN KEY (warehouse_id) REFERENCES warehouse.warehouse (id),
    ADD CONSTRAINT fk_driver_profile_change_from_warehouse FOREIGN KEY (from_warehouse_id)
        REFERENCES warehouse.warehouse (id),
    ADD CONSTRAINT fk_driver_profile_change_changed_by FOREIGN KEY (changed_by_user_id)
        REFERENCES identity.app_user (id);
