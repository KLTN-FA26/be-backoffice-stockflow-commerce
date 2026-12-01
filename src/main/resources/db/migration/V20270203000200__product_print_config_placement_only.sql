-- =============================================================================
-- product: a print configuration describes where the artwork sits, nothing for the press (kltn-docs 01 §4.10, 12 §3,
-- owner decision 2026-12-01).
--
-- The shop is not the producer: the customer designs on the print area and previews in 3D, the shop hands the producer a
-- file that says where the artwork is, and the producer builds the press's file - bleed, die line, glue flap, a bag's
-- flat sheet, white underlay, colour separation. So a template keeps no safe margin and no bleed per print area, a cup
-- no glue flap (its band closes exactly once round the cup), and a bag no glue flap and no bottom fold.
--
-- What changes in the rows:
--   - product.print_areas loses safe_margin_mm and bleed_mm (and ck_print_areas_margins with them);
--   - a cup's model_params_json loses seamMm and a bag's glueFlapMm and bottomFoldMm; an annular sector's shape_json
--     loses seamMm;
--   - a cup's print area is measured again without the flap: a straight wall is pi x top diameter wide; a conical one
--     is the bounding box of its band over its sweep alone, the arithmetic CupGeometry.box does (the extremes of an
--     arc lie at its ends or on an axis), rounded to 0.01 mm as the application stores it;
--   - every template's print version moves on (the template's version with it, as any write's does): the files a
--     draft or a design waiting for review were rendered against no longer fit, so the customer renders them again
--     (DesignSubmissionService, DesignReviewService) - the design file has no bleed now. Approved designs keep their
--     snapshot.
-- =============================================================================

UPDATE product.customization_templates
   SET model_params_json = model_params_json - 'seamMm' - 'glueFlapMm' - 'bottomFoldMm',
       print_version = print_version + 1,
       version = version + 1,
       last_modified_at = now(),
       last_modified_by = 'flyway'
 WHERE model_params_json IS NOT NULL;

UPDATE product.customization_templates
   SET print_version = print_version + 1,
       version = version + 1,
       last_modified_at = now(),
       last_modified_by = 'flyway'
 WHERE model_params_json IS NULL;

-- A cup's band, without the glue flap.
WITH cup AS (
    SELECT a.id,
           (t.model_params_json ->> 'topDiameterMm')::numeric / 2 AS rt,
           (t.model_params_json ->> 'bottomDiameterMm')::numeric / 2 AS rb,
           (t.model_params_json ->> 'heightMm')::numeric AS h,
           (t.model_params_json ->> 'bandTopOffsetMm')::numeric AS top_off,
           (t.model_params_json ->> 'bandBottomOffsetMm')::numeric AS bottom_off
      FROM product.print_areas a
      JOIN product.customization_templates t ON t.id = a.template_id
     WHERE t.model_params_json ->> 'kind' = 'parametric-cup'
), band AS (
    SELECT id, rt, rb,
           sqrt(h * h + (rt - rb) * (rt - rb)) AS slant,
           top_off, bottom_off
      FROM cup
), cone AS (
    SELECT id, rt, rb, slant,
           CASE WHEN rt - rb >= 0.5 THEN rt * slant / (rt - rb) END AS outer_r,
           top_off, bottom_off
      FROM band
), sized AS (
    SELECT id,
           CASE WHEN outer_r IS NULL THEN round(pi()::numeric * 2 * rt, 2)
                ELSE round(((outer_r - top_off)
                             * sin(least(pi() * rt / outer_r, pi() / 2)) * 2)::numeric, 2) END AS width_mm,
           CASE WHEN outer_r IS NULL THEN round(slant - top_off - bottom_off, 2)
                ELSE round(((outer_r - top_off)
                             - least((outer_r - slant + bottom_off) * cos(pi() * rt / outer_r),
                                     (outer_r - top_off) * cos(pi() * rt / outer_r)))::numeric, 2) END AS height_mm
      FROM cone
)
UPDATE product.print_areas a
   SET width_mm = s.width_mm,
       height_mm = s.height_mm,
       shape_json = a.shape_json - 'seamMm'
  FROM sized s
 WHERE a.id = s.id;

ALTER TABLE product.print_areas DROP COLUMN safe_margin_mm, DROP COLUMN bleed_mm;
