-- =============================================================================
-- design: the Sales pre-review step is required, and a submission records the customer's commitment that they hold
-- the rights to the images (design-3d-print plan §11, task 2.14; task 3.6; data design THIET-KE-DU-LIEU.md i2).
-- Module: design.
--
-- From this version a submission waits for Sales first (SALES_REVIEW), Sales forward it (PENDING_REVIEW) or return it,
-- and only then does the coordinator decide. V20270411000100 left out the two rules that a submission going straight
-- to PENDING_REVIEW would have broken; they come here with the behaviour:
--   ck_design_review_round_design_order  the coordinator decides only a row Sales handled: an outcome needs a Sales
--                                        outcome (a Sales return writes both at once, ck_..._sales_return);
--   tg_design_draft_review_step          its PENDING_REVIEW branch: a design waiting for the coordinator has an open
--                                        round row Sales FORWARDED (the SALES_REVIEW branch is V20270411000100's).
--
-- And the round records the commitment (task 3.6): image_rights_terms names the wording the customer agreed to when
-- they submitted the round. Who and when are the round's own submitted_by and submitted_at - the commitment is part of
-- the submission, not a step of its own - and which round is the row. NOT NULL: no submission without it.
--
-- Rows written before this version (by the application between V20270411000100 and now; the demo seed has no round
-- rows, see V20270411000200) are backfilled first, in this file, because the NOT NULL and the CHECK below cannot wait
-- for a later demo file: a row Sales never saw is forwarded as V20270411000200 does it (by the customer's salesperson,
-- else the demo Sales Manager, at the round's submission), and a round gets the first wording. Data is demo data only
-- (QD-1).
-- =============================================================================

UPDATE design.design_review_round_design rd
   SET sales_outcome = 'FORWARDED', sales_decided_at = r.submitted_at,
       sales_decided_by = COALESCE(
           (SELECT c.sales_owner_id FROM design.design_draft d JOIN customer.customer c ON c.id = d.customer_id
             WHERE d.id = rd.draft_id),
           (SELECT u.id FROM identity.app_user u
              JOIN identity.user_role ur ON ur.user_id = u.id
              JOIN identity.app_role ar ON ar.id = ur.role_id
             WHERE ar.code = 'SALES_MANAGER' AND u.status = 'ACTIVE'
             ORDER BY u.username LIMIT 1),
           r.submitted_by)
  FROM design.design_review_round r, design.design_draft d
 WHERE r.id = rd.round_id
   AND d.id = rd.draft_id
   AND rd.sales_outcome IS NULL
   AND (rd.outcome IS NOT NULL OR d.status = 'PENDING_REVIEW');

-- The deferred review-step trigger queued a check per row updated; PostgreSQL alters no table with checks pending, so
-- they run now (on a database with rows; an empty one queues nothing).
SET CONSTRAINTS ALL IMMEDIATE;

ALTER TABLE design.design_review_round_design
    ADD CONSTRAINT ck_design_review_round_design_order CHECK (outcome IS NULL OR sales_outcome IS NOT NULL);

-- A design waiting for Sales has an open row Sales have not handled; one waiting for the coordinator an open row Sales
-- forwarded. Deferred to commit on both tables (V20270411000100), because a step writes the design and its row in
-- either order.
CREATE OR REPLACE FUNCTION design.check_draft_review_step() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    draft  uuid;
    status character varying;
BEGIN
    IF TG_TABLE_NAME = 'design_draft' THEN
        draft := NEW.id;
    ELSIF TG_OP = 'DELETE' THEN
        draft := OLD.draft_id;
    ELSE
        draft := NEW.draft_id;
    END IF;
    SELECT d.status INTO status FROM design.design_draft d WHERE d.id = draft;
    IF status = 'SALES_REVIEW' AND NOT EXISTS (
            SELECT 1 FROM design.design_review_round_design rd
             WHERE rd.draft_id = draft AND rd.outcome IS NULL AND rd.sales_outcome IS NULL) THEN
        RAISE EXCEPTION 'design %: waiting for Sales without an open review round row Sales have not handled', draft
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_design_draft_review_step';
    END IF;
    IF status = 'PENDING_REVIEW' AND NOT EXISTS (
            SELECT 1 FROM design.design_review_round_design rd
             WHERE rd.draft_id = draft AND rd.outcome IS NULL AND rd.sales_outcome = 'FORWARDED') THEN
        RAISE EXCEPTION 'design %: waiting for the coordinator without an open review round row Sales forwarded', draft
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_design_draft_review_step';
    END IF;
    RETURN NULL;
END
$$;

ALTER TABLE design.design_review_round ADD COLUMN image_rights_terms character varying(32);

UPDATE design.design_review_round SET image_rights_terms = 'IMAGE-RIGHTS/1' WHERE image_rights_terms IS NULL;
SET CONSTRAINTS ALL IMMEDIATE;

ALTER TABLE design.design_review_round
    ALTER COLUMN image_rights_terms SET NOT NULL,
    ADD CONSTRAINT ck_design_review_round_image_rights CHECK (image_rights_terms ~ '^[A-Z][A-Z0-9-]*/[0-9]{1,4}$');

COMMENT ON COLUMN design.design_review_round.image_rights_terms IS 'The wording of the commitment the customer agreed to when submitting the round: they hold the rights to every image of its designs (task 3.6). Who and when: submitted_by, submitted_at.';
