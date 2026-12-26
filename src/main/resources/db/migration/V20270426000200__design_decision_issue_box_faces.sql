-- =============================================================================
-- design: a return may name the lid or the base of a box (owner decision 2026-12-26; V20270426000100). Module: design.
--
-- A returned design points at the print area to fix (design.design_decision_issue.surface_code), and the codes allowed
-- are the print areas a template can have (product.print_areas.code), now with TOP and BOTTOM.
-- =============================================================================

ALTER TABLE design.design_decision_issue DROP CONSTRAINT ck_design_decision_issue_surface;
ALTER TABLE design.design_decision_issue ADD CONSTRAINT ck_design_decision_issue_surface
    CHECK (surface_code IS NULL OR surface_code IN ('BODY', 'FRONT', 'BACK', 'LEFT', 'RIGHT', 'TOP', 'BOTTOM'));
