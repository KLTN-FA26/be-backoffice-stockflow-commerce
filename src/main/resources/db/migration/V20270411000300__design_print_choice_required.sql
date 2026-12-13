-- =============================================================================
-- design: a submitted or approved design carries its print choice, and every snapshot what was approved to print
-- (data design THIET-KE-DU-LIEU.md c9, c12; migration 2-C). Module: design.
--
-- After V20270411000100 added the columns and V20270411000200 (demo only) filled the demo designs, nothing may lack
-- them any more:
--   - design_snapshot.print_method_code, print_layout, colour_count, plate_count and print_rule become NOT NULL
--     (over_limit_reason stays nullable: NULL means within the limit; source_files is NOT NULL since V20270413000100);
--   - ck_design_draft_print_submitted: a design waiting for Sales or the coordinator, or approved, and drawn on a
--     template, has a print choice and the colours counted at its submission; any other has no count. A design
--     without a template is the form before the studio (ck_design_draft_template still allows it) and is left alone.
--
-- A database migrated without the demo seed (dev, prod, a migration test) has no such rows and passes as it is. A
-- database holding designs the backfill did not reach stops here and names one: the data is demo data only, rebuild it
-- (QD-1), as V20270203000100 does.
--
-- Not here: ck_design_review_round_design_order (the coordinator decides only a row Sales handled), which task 2.14
-- adds with the Sales step's behaviour (V20270411000500).
-- =============================================================================

DO $$
DECLARE
    stray uuid;
BEGIN
    SELECT id INTO stray FROM design.design_draft
     WHERE status IN ('SALES_REVIEW', 'PENDING_REVIEW', 'APPROVED') AND template_id IS NOT NULL
       AND (print_method_code IS NULL OR counted_colours IS NULL)
     LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'design % is submitted or approved without a print choice: rebuild the database (QD-1)', stray;
    END IF;
    SELECT id INTO stray FROM design.design_draft
     WHERE status NOT IN ('SALES_REVIEW', 'PENDING_REVIEW', 'APPROVED') AND counted_colours IS NOT NULL
     LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'design % is not submitted but has counted colours: rebuild the database (QD-1)', stray;
    END IF;
    SELECT id INTO stray FROM design.design_snapshot
     WHERE print_method_code IS NULL OR print_layout IS NULL OR colour_count IS NULL OR plate_count IS NULL
        OR print_rule IS NULL
     LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'design snapshot % has no print method, colours or frozen rule: rebuild the database (QD-1)',
            stray;
    END IF;
    SELECT id INTO stray FROM design.design_artifact
     WHERE document_checksum IS NOT NULL AND print_rule_fingerprint IS NULL
     LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'design artifact % was rendered from a layout without a print rule fingerprint: rebuild the database (QD-1)',
            stray;
    END IF;
END
$$;

ALTER TABLE design.design_snapshot
    ALTER COLUMN print_method_code SET NOT NULL,
    ALTER COLUMN print_layout SET NOT NULL,
    ALTER COLUMN colour_count SET NOT NULL,
    ALTER COLUMN plate_count SET NOT NULL,
    ALTER COLUMN print_rule SET NOT NULL;

ALTER TABLE design.design_draft ADD CONSTRAINT ck_design_draft_print_submitted CHECK (
    (status NOT IN ('SALES_REVIEW', 'PENDING_REVIEW', 'APPROVED') OR template_id IS NULL
     OR (print_method_code IS NOT NULL AND counted_colours IS NOT NULL))
    AND (status IN ('SALES_REVIEW', 'PENDING_REVIEW', 'APPROVED') OR counted_colours IS NULL));
