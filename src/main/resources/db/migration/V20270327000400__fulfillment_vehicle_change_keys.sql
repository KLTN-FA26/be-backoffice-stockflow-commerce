-- =============================================================================
-- Foreign keys for the vehicle change log (kltn-docs 09 BR-48; V20270327000100). Module: fulfillment.
--
-- fulfillment.vehicle_change keeps the vehicle as it stood after each change. Its type, its warehouse, the warehouse it
-- left on a transfer and who changed it are real references (ADR-0007): a vehicle type and a warehouse are never deleted
-- (types are retired, warehouses go INACTIVE), and a user is disabled, not deleted, so a key costs the log nothing and
-- the orphan report (tools/db/orphan_check.sql section 3) has nothing left to review. The log rows written so far are
-- the demo seed's and point at existing rows.
-- =============================================================================

ALTER TABLE fulfillment.vehicle_change
    ADD CONSTRAINT fk_vehicle_change_vehicle_type FOREIGN KEY (vehicle_type_id) REFERENCES fulfillment.vehicle_type (id),
    ADD CONSTRAINT fk_vehicle_change_warehouse FOREIGN KEY (warehouse_id) REFERENCES warehouse.warehouse (id),
    ADD CONSTRAINT fk_vehicle_change_from_warehouse FOREIGN KEY (from_warehouse_id) REFERENCES warehouse.warehouse (id),
    ADD CONSTRAINT fk_vehicle_change_changed_by FOREIGN KEY (changed_by_user_id) REFERENCES identity.app_user (id);
