-- LC-CU-b: a carton labelled the old way - a label that carried its LPN, scanned by nobody - and not handed over yet
-- needs its label printed again: nothing says which label was stuck on it, and loading now takes the label's own code.
-- Printing it again (the check station's reprint, still open to a LABELED carton) raises its version, gives it a
-- code-carrying label and clears the flag. No code needs to be made for it: label_code is NOT NULL and unique already,
-- and the new label's code is label_code-V<version + 1>.
--
-- "Not handed over yet": in no shipment, or in one that is still READY_TO_DISPATCH. A shipment that left (HANDED_OVER,
-- DELIVERED, DELIVERY_FAILED, RETURNED) is history, and a CANCELLED one has no live carton.
-- Cartons still TO_CHECK or CHECKED have no label on production and need no migration: the station prints one.

UPDATE fulfillment.package p
   SET legacy_label = true
 WHERE p.pick_line_id IS NOT NULL
   AND p.status = 'LABELED'
   AND p.label_version > 0
   AND (p.shipment_id IS NULL
        OR EXISTS (SELECT 1 FROM fulfillment.shipment s
                    WHERE s.id = p.shipment_id AND s.status = 'READY_TO_DISPATCH'));
