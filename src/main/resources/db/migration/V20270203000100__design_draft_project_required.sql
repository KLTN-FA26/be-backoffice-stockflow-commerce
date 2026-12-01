-- =============================================================================
-- design: every design is in a design project, and a customer's default project takes the designs started in none
-- (kltn-docs 12 BR-23.1, BR-23.2, BR-23.6; owner decisions 2026-12-01).
--
-- PR #481 (WF4 S08-1, 2026-11-26) let a design be started without a project, and a revision or a clone of such a
-- design stand alone too. The owner settled it the other way on 2026-12-01: kltn-docs 12 BR-23 holds, every design
-- belongs to exactly one project of its own customer, in every status. The application refuses a start or a copy with
-- no project again (CustomerDesignService.start, DesignProjectService.lockForCopy); this file states the rule a
-- second time in the table.
--
-- A customer does not have to pick or make a project before designing, though: a design started without one goes into
-- the customer's default project ("Thiết kế của tôi", design_project.is_default), made the first time it is needed
-- (DesignProjectService.lockDefaultForNewDesign). At most one default per customer (uk_design_project_default).
--
-- The designs already standing alone are put into a project of their customer first, as the application would:
--   - one project per customer and owner, "Thiết kế của tôi", at most 20 designs that are not archived
--     (DesignProjectRules.MAX_DESIGNS, B42): the 21st onwards go to "... 2", then 3. Archived designs count toward no
--     project and go into the first;
--   - the owner is the design's owner, else the customer's own account (a customer signs in with one account, 12
--     BR-01), else the owner of another project of the customer. A design none of these name has nobody who could
--     own its project: the migration stops and names it rather than invent an owner;
--   - a project holding only archived designs is created ARCHIVED, so the customer is not shown an empty open project;
--   - of a customer's open projects made here, the last (the one with room) becomes their default; a customer whose
--     designs were all in projects already gets a default the first time they start a design without one;
--   - a design keeps its status: tg_design_draft_project_while_pending refuses only a move OUT of a project while
--     PENDING_REVIEW, and fk_design_draft_project keeps the project the design's own customer's;
--   - the history says what the application would: PROJECT_CREATED on the project, ADDED_TO_PROJECT on each design
--     ("Project <id>"), by the project's owner.
--
-- Ids are md5 of a key, so a rebuilt database gets the same rows. A database with no stand-alone design changes only
-- the column.
-- =============================================================================

ALTER TABLE design.design_project ADD COLUMN is_default BOOLEAN NOT NULL DEFAULT FALSE;
CREATE UNIQUE INDEX uk_design_project_default ON design.design_project (customer_id) WHERE is_default;
COMMENT ON COLUMN design.design_project.is_default IS
    'The customer''s default project: where a design started without a project goes (kltn-docs 12 BR-23.2). At most '
    'one per customer (uk_design_project_default); an ordinary project otherwise.';

CREATE TEMP TABLE lone_design ON COMMIT DROP AS
SELECT d.id AS draft_id, d.customer_id, d.created_at, d.version, d.status,
       COALESCE(d.owner_user_id, c.user_id,
                (SELECT p.owner_user_id FROM design.design_project p
                  WHERE p.customer_id = d.customer_id ORDER BY p.created_at, p.id LIMIT 1)) AS owner_user_id
  FROM design.design_draft d
  JOIN customer.customer c ON c.id = d.customer_id
 WHERE d.project_id IS NULL;

DO $$
DECLARE
    nobody RECORD;
BEGIN
    SELECT draft_id, customer_id INTO nobody FROM lone_design WHERE owner_user_id IS NULL LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'Design % of customer % stands alone and nobody can own a project for it: it has no owner, '
            'the customer no account and no project', nobody.draft_id, nobody.customer_id;
    END IF;
END $$;

ALTER TABLE lone_design ADD COLUMN bucket INT;
UPDATE lone_design l
   SET bucket = n.bucket
  FROM (SELECT draft_id,
               (row_number() OVER (PARTITION BY customer_id, owner_user_id ORDER BY created_at, draft_id) - 1) / 20
                   AS bucket
          FROM lone_design
         WHERE status <> 'ARCHIVED') n
 WHERE l.draft_id = n.draft_id;
UPDATE lone_design SET bucket = 0 WHERE bucket IS NULL;

ALTER TABLE lone_design ADD COLUMN project_id UUID;
UPDATE lone_design
   SET project_id = md5('design-project-required:' || customer_id || ':' || owner_user_id || ':' || bucket)::uuid;

CREATE TEMP TABLE lone_project ON COMMIT DROP AS
SELECT project_id, customer_id, owner_user_id, bucket, min(created_at) AS created_at,
       bool_and(status = 'ARCHIVED') AS only_archived
  FROM lone_design
 GROUP BY project_id, customer_id, owner_user_id, bucket;

INSERT INTO design.design_project (id, customer_id, owner_user_id, name, description, status, archived_at, version,
                                   created_at, created_by)
SELECT project_id, customer_id, owner_user_id,
       'Thiết kế của tôi' || CASE WHEN bucket = 0 THEN '' ELSE ' ' || (bucket + 1) END,
       'Các thiết kế tạo khi chưa bắt buộc dự án, hệ thống gom vào đây; khách chuyển sang dự án khác được',
       CASE WHEN only_archived THEN 'ARCHIVED' ELSE 'ACTIVE' END,
       CASE WHEN only_archived THEN now() END, 0, created_at, 'flyway'
  FROM lone_project;

-- One default per customer: their last open project made here, the customer's own account's first.
UPDATE design.design_project dp
   SET is_default = TRUE
  FROM (SELECT DISTINCT ON (p.customer_id) p.project_id
          FROM lone_project p
          JOIN customer.customer c ON c.id = p.customer_id
         WHERE NOT p.only_archived
         ORDER BY p.customer_id, (p.owner_user_id = c.user_id) DESC NULLS LAST, p.bucket DESC) d
 WHERE dp.id = d.project_id;

INSERT INTO design.design_project_event (id, project_id, actor_id, event, notes, version, created_at, created_by)
SELECT md5('design-project-required:created:' || p.project_id)::uuid, p.project_id, p.owner_user_id,
       'PROJECT_CREATED', dp.name, 0, p.created_at, 'flyway'
  FROM lone_project p
  JOIN design.design_project dp ON dp.id = p.project_id;

UPDATE design.design_draft d
   SET project_id = l.project_id,
       last_modified_at = now(),
       last_modified_by = 'flyway'
  FROM lone_design l
 WHERE d.id = l.draft_id;

INSERT INTO design.design_decision (id, draft_id, actor_id, decision, notes, draft_version, version, created_at,
                                    created_by)
SELECT md5('design-project-required:join:' || l.draft_id)::uuid, l.draft_id, l.owner_user_id, 'ADDED_TO_PROJECT',
       'Project ' || l.project_id, l.version, 0, now(), 'flyway'
  FROM lone_design l;

ALTER TABLE design.design_draft ALTER COLUMN project_id SET NOT NULL;

COMMENT ON COLUMN design.design_draft.project_id IS
    'The design project the design belongs to: every design, in every status (kltn-docs 12 BR-23.1).';
