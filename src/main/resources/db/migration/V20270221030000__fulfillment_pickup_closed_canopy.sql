-- =============================================================================
-- The pickup preset is a pickup with a closed, high canopy (owner decision 2026-12-03: vehicle types are closed boxes,
-- "dạng thùng đóng kín"). Module: fulfillment.
--
-- The baseline inserted PICKUP as an open bed: 1500 x 1140 x 500 mm inner, so a carton of 60 x 40 x 50 cm could not be
-- stacked and one pickup took 4 or 5 of them. With a canopy the inner height is 1050 mm; the length (1500), the width
-- between the wheel arches (1140) and the payload (800 kg) stay as they were.
--
-- Only a row that still carries the old preset geometry is changed: length, width, height, gusset and door exactly as
-- the baseline wrote them. A warehouse manager who already edited any of them has chosen the figures, and is left
-- alone. The name stays "Pickup truck (xe bán tải)". The door columns stay NULL, as for every non-container type: the
-- solver reads NULL as "no door limit" (Bin.doorW / doorH), which is right for a canopy that opens at the back as wide
-- and as high as the box. The gusset stays 0 (ck_vehicle_type_gusset_fits needs it below the new height anyway).
--
-- Load plans already computed keep their result; nothing is recomputed. version is raised so a form opened on the old
-- figures does not overwrite the new ones without a conflict.
-- =============================================================================

UPDATE fulfillment.vehicle_type
   SET inner_height_mm  = 1050,
       version          = version + 1,
       last_modified_at = now(),
       last_modified_by = 'flyway'
 WHERE code = 'PICKUP'
   AND kind = 'PICKUP'
   AND inner_length_mm = 1500
   AND inner_width_mm  = 1140
   AND inner_height_mm = 500
   AND gusset_mm       = 0
   AND door_width_mm  IS NULL
   AND door_height_mm IS NULL;
