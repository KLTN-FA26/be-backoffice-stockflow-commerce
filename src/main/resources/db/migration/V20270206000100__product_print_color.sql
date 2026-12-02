-- =============================================================================
-- product: a template's print colour replaces its colour mode and colour count (kltn-docs 01 §4.10, owner decision
-- 2026-12-02).
--
-- A template now says only whether a design may use any colour (FULL_COLOR) or black ink only (BLACK_ONLY); the
-- shop describes the design, the producer chooses inks and builds the print file, so CMYK/RGB and "at most N inks"
-- leave the template. Neither was enforced: the colour mode was printed on the production instruction, the colour
-- count was a non-blocking note in the studio.
--
-- 1. print_color is added, FULL_COLOR for every template already there - what each of them allowed until now.
-- 2. color_mode and max_colors go, with their checks. No archive: the values described nothing a design depended on.
--    An approved design's snapshot keeps the template it was approved on as JSON (design.design_snapshot), colour mode
--    and all; that JSON is frozen (kltn-docs 12 BR-08) and the studio reads a snapshot without printColor as
--    FULL_COLOR.
-- 3. The print version does not move: every template keeps printing what it printed, so no design waiting for review
--    has to be submitted again.
-- =============================================================================

ALTER TABLE product.customization_templates
    ADD COLUMN print_color character varying(16) DEFAULT 'FULL_COLOR' NOT NULL,
    ADD CONSTRAINT ck_customization_templates_print_color
        CHECK (print_color IN ('FULL_COLOR', 'BLACK_ONLY'));

ALTER TABLE product.customization_templates
    DROP CONSTRAINT ck_customization_templates_color_mode,
    DROP CONSTRAINT ck_customization_templates_colors,
    DROP COLUMN color_mode,
    DROP COLUMN max_colors;
