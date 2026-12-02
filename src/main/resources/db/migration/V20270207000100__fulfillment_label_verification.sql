-- Shipping labels with a code of their own, and a one-step check (owner decisions LC-IN-0212, LC-KHOP-0212 as settled on
-- 2026-12-02; kltn-docs 08 §4 as changed): the label is issued when the check session starts, so a carton carries a label
-- while it is still TO_CHECK or CHECKED, and it becomes LABELED - "checked" - only when its LPN and the code of ITS label
-- have both been scanned and agree (08 BR-08). The order is locked against cancellation and a change of delivery address
-- when its first carton becomes LABELED, as before: issuing labels at the start of the session locks nothing, so
-- tg_package_label_locks_order is not touched here (owner decision LC-Q2, "keep it simple, do not lock").
--
-- What this adds to fulfillment.package:
--   * label_verified_version / _at / _by: which version of the label was scanned against the carton, when and by whom.
--     A reprint raises label_version past label_verified_version: the carton must be scanned against the new label again.
--   * legacy_label: the carton was labelled the old way (its label carried the LPN, scanned by nobody) and is not handed
--     over yet. It keeps working until its label is printed again, which clears the flag (V20270207000400 sets it).
--
-- The rules the table now says:
--   * a label is issued only for a measured carton (ck_package_label_measured): it prints the size and weight, and it is
--     issued before the carton is LABELED, so ck_package_labeled can no longer carry that rule alone;
--   * label_version only goes up, in every status (tg_package_carton), not only on a LABELED carton;
--   * a carton may go straight from TO_CHECK to LABELED: scanning the label of a carton whose LPN was not scanned yet
--     checks it in the same request.

ALTER TABLE fulfillment.package
    ADD COLUMN label_verified_version integer,
    ADD COLUMN label_verified_at timestamp with time zone,
    ADD COLUMN label_verified_by uuid,
    ADD COLUMN legacy_label boolean NOT NULL DEFAULT false;

ALTER TABLE fulfillment.package
    ADD CONSTRAINT fk_package_label_verified_by FOREIGN KEY (label_verified_by) REFERENCES identity.app_user(id);

COMMENT ON COLUMN fulfillment.package.label_verified_version IS 'LC-IN-0212: the version of the shipping label that was scanned against this carton''s LPN at the check station; the carton is checked only while it equals label_version (08 BR-08)';
COMMENT ON COLUMN fulfillment.package.legacy_label IS 'LC-CU-b: labelled the old way (the label carried the LPN, no label code was scanned) and not handed over yet; printing its label again clears it';

ALTER TABLE fulfillment.package
    ADD CONSTRAINT ck_package_label_verified CHECK (
        (label_verified_version IS NULL) = (label_verified_at IS NULL)
        AND (label_verified_at IS NULL) = (label_verified_by IS NULL)
        AND (label_verified_version IS NULL
             OR (label_verified_version >= 1 AND label_verified_version <= label_version))),
    ADD CONSTRAINT ck_package_label_measured CHECK (
        label_version = 0
        OR (weight_kg IS NOT NULL AND length_cm IS NOT NULL AND width_cm IS NOT NULL AND height_cm IS NOT NULL
            AND dim_weight_kg IS NOT NULL));

CREATE OR REPLACE FUNCTION fulfillment.check_package_carton() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    line      fulfillment.pick_line%ROWTYPE;
    pack_pick UUID;
BEGIN
    IF TG_OP = 'UPDATE' AND (NEW.pick_line_id IS DISTINCT FROM OLD.pick_line_id OR NEW.lpn IS DISTINCT FROM OLD.lpn
            OR (OLD.pick_line_id IS NOT NULL AND NEW.pack_id IS DISTINCT FROM OLD.pack_id)) THEN
        RAISE EXCEPTION 'tg_package_carton: package % keeps its carton, pick line and check session', OLD.label_code
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_package_carton';
    END IF;
    IF NEW.pick_line_id IS NULL THEN
        RETURN NEW;
    END IF;
    IF TG_OP = 'INSERT' THEN
        SELECT * INTO line FROM fulfillment.pick_line WHERE id = NEW.pick_line_id;
        SELECT pick_id INTO pack_pick FROM fulfillment.pack WHERE id = NEW.pack_id;
        IF line.pick_id IS DISTINCT FROM pack_pick OR line.status IS DISTINCT FROM 'PICKED'
                OR upper(line.lpn) IS DISTINCT FROM upper(NEW.lpn) THEN
            RAISE EXCEPTION 'tg_package_carton: carton % is not a carton picked for this task (08 BR-05)', NEW.lpn
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_package_carton';
        END IF;
        IF NEW.status <> 'TO_CHECK' THEN
            RAISE EXCEPTION 'tg_package_carton: carton % starts TO_CHECK, not %', NEW.lpn, NEW.status
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_package_carton';
        END IF;
        RETURN NEW;
    END IF;
    IF NEW.status IS DISTINCT FROM OLD.status AND NOT (
            (OLD.status = 'TO_CHECK' AND NEW.status IN ('CHECKED', 'LABELED', 'REMOVED'))
            OR (OLD.status = 'CHECKED' AND NEW.status IN ('LABELED', 'REMOVED'))
            OR (OLD.status = 'LABELED' AND NEW.status = 'REMOVED')) THEN
        RAISE EXCEPTION 'tg_package_carton: carton % does not go from % to % (08 §5.2)', NEW.lpn, OLD.status, NEW.status
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_package_carton';
    END IF;
    -- A label version goes up, in every status: the label of a carton is reprinted forward only.
    IF NEW.label_version < OLD.label_version THEN
        RAISE EXCEPTION 'tg_package_carton: the label of carton % is reprinted forward only', NEW.lpn
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_package_carton';
    END IF;
    RETURN NEW;
END
$$;
