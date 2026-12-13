-- =============================================================================
-- Demo: the print choice of the demo designs (design-3d-print plan; data design THIET-KE-DU-LIEU.md e and i2;
-- migration 2-B). Runs between V20270411000100 (the columns, nullable) and V20270411000300 (NOT NULL): Flyway merges
-- db/migration and db/demo into one sequence by version, so on a database with the demo seed this file sits between
-- the two; without the demo seed (dev, prod) there are no design rows and 2-C passes as it is.
--
-- Every demo design is approved on the paper cup template LY-GIAY-DEMO-12OZ (model paper-white, which matches the
-- print product type CUP_PAPER_WHITE by itself) and its spec says "2 Pantone colours": it was printed by screen on one
-- side. So each submitted or approved design drawn on a template without a print choice gets SCREEN, ONE_SIDE, 2
-- colours counted and no flag, and its snapshot gets the same method and layout, 2 colours, 2 plates (a white paper
-- cup needs no white ink) and the effective rule of its template frozen (product.effective_print_rule).
--
-- Rows are chosen by what they lack, not by an id list, so a demo design added later is covered too. The snapshot is
-- immutable (immutable_design_snapshot): the trigger is off for exactly the one UPDATE, as V20270131000600 does.
--
-- The Sales step (i2): every review round row that exists - returned by the coordinator or not - was forwarded by
-- Sales when its round was submitted, by the customer's salesperson, else the demo Sales Manager. The demo has no review round rows today; the statement is
-- kept for any later demo file's.
-- =============================================================================

UPDATE design.design_draft
   SET print_method_code = 'SCREEN', print_layout = 'ONE_SIDE', counted_colours = 2, review_flags = '[]'::jsonb,
       last_modified_by = 'flyway'
 WHERE status IN ('SALES_REVIEW', 'PENDING_REVIEW', 'APPROVED')
   AND template_id IS NOT NULL
   AND print_method_code IS NULL;

ALTER TABLE design.design_snapshot DISABLE TRIGGER immutable_design_snapshot;

UPDATE design.design_snapshot s
   SET print_method_code = d.print_method_code, print_layout = d.print_layout, colour_count = 2, plate_count = 2,
       over_limit_reason = NULL,
       print_rule = product.effective_print_rule(d.template_id, d.print_method_code, d.print_layout)
  FROM design.design_draft d
 WHERE d.id = s.draft_id
   AND s.print_method_code IS NULL
   AND d.print_method_code IS NOT NULL;

ALTER TABLE design.design_snapshot ENABLE TRIGGER immutable_design_snapshot;

UPDATE design.design_review_round_design rd
   SET sales_outcome = 'FORWARDED', sales_decided_at = r.submitted_at,
       sales_decided_by = COALESCE(
           (SELECT c.sales_owner_id FROM design.design_draft d JOIN customer.customer c ON c.id = d.customer_id
             WHERE d.id = rd.draft_id),
           (SELECT u.id FROM identity.app_user u
              JOIN identity.user_role ur ON ur.user_id = u.id
              JOIN identity.app_role ar ON ar.id = ur.role_id
             WHERE ar.code = 'SALES_MANAGER' AND u.status = 'ACTIVE'
             ORDER BY u.username LIMIT 1))
  FROM design.design_review_round r
 WHERE r.id = rd.round_id
   AND rd.sales_outcome IS NULL;

DO $$
DECLARE
    stray uuid;
BEGIN
    -- The cell the demo designs were printed under exists, and each of their templates matches CUP_PAPER_WHITE.
    IF NOT EXISTS (SELECT 1 FROM product.print_method_rules r
                     JOIN product.print_methods pm ON pm.id = r.print_method_id
                     JOIN product.print_product_types pt ON pt.id = r.print_product_type_id
                    WHERE pm.code = 'SCREEN' AND pt.code = 'CUP_PAPER_WHITE' AND r.print_layout = 'ONE_SIDE') THEN
        RAISE EXCEPTION 'the cell SCREEN x CUP_PAPER_WHITE x ONE_SIDE is missing';
    END IF;
    SELECT s.id INTO stray FROM design.design_snapshot s
     WHERE s.print_rule IS NULL OR s.print_rule ->> 'productTypeCode' IS DISTINCT FROM 'CUP_PAPER_WHITE'
     LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'demo snapshot % has no print rule of CUP_PAPER_WHITE', stray;
    END IF;
    SELECT rd.draft_id INTO stray FROM design.design_review_round_design rd
     WHERE rd.sales_outcome IS NULL LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'review round row of design % has no Sales decision', stray;
    END IF;
END
$$;
