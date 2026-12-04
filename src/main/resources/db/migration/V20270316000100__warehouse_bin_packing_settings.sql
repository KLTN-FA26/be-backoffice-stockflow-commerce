-- =============================================================================
-- Per-warehouse bin packing settings (owner decision 2026-12-04; kltn-docs 05 BR-03, 06 §4.6, C43 re-decided).
--
-- 1. warehouse.warehouse.utilization_factor becomes the putaway fill limit as well as the capacity board's factor: a
--    bin takes cartons only while their volume stays within this share of its computed volume. It is kept in
--    [0.7, 1] - below 70% a bin would be refused long before its cartons crowd it. A warehouse set below 0.7 is
--    raised to 0.7 here (every database holds demo data only, QD-1). The aggregate states the same bound
--    (Warehouse.changeUtilizationFactor).
--
-- 2. warehouse.warehouse.bin_clearance_mm: the gap the trial packing keeps between cartons and to a bin's walls in
--    this warehouse, whole millimetres 0..50, 10 by default (the system-wide value it replaces). The aggregate states
--    the bound again (Warehouse.changeBinClearance).
--
-- No permission changes: whoever may update the warehouse sets both.
-- =============================================================================

UPDATE warehouse.warehouse SET utilization_factor = 0.7 WHERE utilization_factor < 0.7;

ALTER TABLE warehouse.warehouse DROP CONSTRAINT ck_warehouse_utilization_factor;
ALTER TABLE warehouse.warehouse
    ADD CONSTRAINT ck_warehouse_utilization_factor CHECK (utilization_factor >= 0.7 AND utilization_factor <= 1);

COMMENT ON COLUMN warehouse.warehouse.utilization_factor IS
    'Share of the bins'' computed volume the capacity board counts and putaway fills a bin to, [0.7, 1] '
    '(kltn-docs 06 §4.6, C43 as re-decided 2026-12-04)';

ALTER TABLE warehouse.warehouse ADD COLUMN bin_clearance_mm integer NOT NULL DEFAULT 10;
ALTER TABLE warehouse.warehouse
    ADD CONSTRAINT ck_warehouse_bin_clearance_mm CHECK (bin_clearance_mm BETWEEN 0 AND 50);

COMMENT ON COLUMN warehouse.warehouse.bin_clearance_mm IS
    'Gap the trial packing keeps between cartons and to a bin''s walls, mm, 0..50 (2026-12-04)';
