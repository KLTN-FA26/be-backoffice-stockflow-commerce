-- A quote is drawn up for one design project (flow audit 2026-12-03, design §2; kltn-docs 14 as changed): every carton
-- line of a quote is a customer SKU of a design that is in the quote's project now, so a quote, the order it becomes and
-- the chat around it read as one project. Quotes drawn up before projects existed keep going (decision 9.5): they carry
-- legacy_no_project and no project, Sales may bind a project to such a quote while it is a DRAFT, and nothing else.
--
-- What this adds to ordering.quote:
--   * project_id: the design project, a real foreign key (ADR-0007);
--   * legacy_no_project: the quote was drawn up before this rule and no single project could be found for it. It is a
--     trace and never changes; a quote is labelled "legacy" while project_id IS NULL.
--
-- The rules the table now says:
--   * ck_quote_project: a quote has a project unless it is a legacy one;
--   * tg_quote_project: the project is the quote customer's; a project is set from NULL only while the quote is a DRAFT,
--     never moved to another project, never cleared; legacy_no_project never changes;
--   * tg_quote_project_lines: once a project is bound to a legacy draft, every line on it is in the project. Deferred to
--     the commit: the draft is bound in the same edit that rewrites its lines, and Hibernate writes the quote row before
--     it deletes the lines left out, so an immediate check would judge lines that are on their way out;
--   * tg_quote_line_in_project: a line of a quote that has a project names a SKU of a design in that project now. The
--     check takes the design's draft row FOR SHARE, so a design being moved to another project (which locks that row
--     FOR UPDATE before it reads the quotes naming the design, DESIGN_ON_LIVE_QUOTE) and a line being written wait for
--     each other instead of both succeeding.
--
-- Backfill, on every database (decision 9.5): a line's project is found through its SKU (quote_line.sku ->
-- product.customer_skus -> design_snapshot -> design_draft.project_id) or, for a line drawn up before 4B-2, through its
-- design snapshot. A quote whose every line resolves to one and the same project of the quote's own customer gets that
-- project; any other quote (a line that resolves to nothing, lines of several projects, no line at all) is legacy.

ALTER TABLE ordering.quote
    ADD COLUMN project_id uuid,
    ADD COLUMN legacy_no_project boolean NOT NULL DEFAULT false;

ALTER TABLE ordering.quote
    ADD CONSTRAINT fk_quote_project FOREIGN KEY (project_id) REFERENCES design.design_project (id);

COMMENT ON COLUMN ordering.quote.project_id IS 'Flow audit 2026-12-03 §2: the design project the quote is drawn up for; every line names a SKU of a design in it. NULL only on a legacy quote';
COMMENT ON COLUMN ordering.quote.legacy_no_project IS 'Flow audit 2026-12-03 §2: drawn up before quotes had a project and no single project was found for it; never changes';

WITH line_project AS (
    SELECT l.quote_id, d.project_id
      FROM ordering.quote_line l
      LEFT JOIN product.customer_skus cs ON l.sku IS NOT NULL AND cs.sku = l.sku
      LEFT JOIN design.design_snapshot s ON s.id = COALESCE(cs.design_snapshot_id, l.design_snapshot_id)
      LEFT JOIN design.design_draft d ON d.id = s.draft_id
), resolved AS (
    SELECT lp.quote_id, (array_agg(lp.project_id))[1] AS project_id
      FROM line_project lp
     GROUP BY lp.quote_id
    HAVING count(*) = count(lp.project_id) AND count(DISTINCT lp.project_id) = 1
)
UPDATE ordering.quote q
   SET project_id = r.project_id
  FROM resolved r
  JOIN design.design_project p ON p.id = r.project_id
 WHERE q.id = r.quote_id
   AND p.customer_id = q.customer_id;

UPDATE ordering.quote SET legacy_no_project = true WHERE project_id IS NULL;

ALTER TABLE ordering.quote
    ADD CONSTRAINT ck_quote_project CHECK (project_id IS NOT NULL OR legacy_no_project);

CREATE INDEX ix_quote_project ON ordering.quote (project_id) WHERE project_id IS NOT NULL;

-- The SKUs of a quote's lines (or of one line) that are not of a design in the given project now. One function for a
-- line and for a whole quote, so the two triggers cannot disagree. FOR SHARE on design_draft is the lock described above.
CREATE OR REPLACE FUNCTION ordering.quote_lines_outside_project(p_quote_id uuid, p_project_id uuid, p_line_id uuid)
    RETURNS text
    LANGUAGE plpgsql
    AS $$
DECLARE
    outside text;
BEGIN
    PERFORM 1
       FROM ordering.quote_line l
       JOIN design.design_snapshot s ON s.id = COALESCE(
                (SELECT cs.design_snapshot_id FROM product.customer_skus cs WHERE cs.sku = l.sku), l.design_snapshot_id)
       JOIN design.design_draft d ON d.id = s.draft_id
      WHERE l.quote_id = p_quote_id AND (p_line_id IS NULL OR l.id = p_line_id)
        FOR SHARE OF d;
    SELECT string_agg(COALESCE(l.sku, l.blank_sku, '?'), ', ' ORDER BY l.line_no)
      INTO outside
      FROM ordering.quote_line l
     WHERE l.quote_id = p_quote_id AND (p_line_id IS NULL OR l.id = p_line_id)
       AND NOT EXISTS (
            SELECT 1
              FROM design.design_snapshot s
              JOIN design.design_draft d ON d.id = s.draft_id
             WHERE d.project_id = p_project_id
               AND s.id = COALESCE((SELECT cs.design_snapshot_id FROM product.customer_skus cs WHERE cs.sku = l.sku),
                                   l.design_snapshot_id));
    RETURN outside;
END;
$$;

CREATE OR REPLACE FUNCTION ordering.check_quote_project() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    owner   uuid;
BEGIN
    IF TG_OP = 'UPDATE' THEN
        IF NEW.legacy_no_project IS DISTINCT FROM OLD.legacy_no_project THEN
            RAISE EXCEPTION 'tg_quote_project: quote % keeps its legacy mark', OLD.quote_number
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_project';
        END IF;
        IF NEW.project_id IS DISTINCT FROM OLD.project_id
                AND (OLD.project_id IS NOT NULL OR OLD.status <> 'DRAFT' OR NEW.status <> 'DRAFT') THEN
            RAISE EXCEPTION 'tg_quote_project: quote % keeps its project; one is bound only to a legacy draft',
                    OLD.quote_number
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_project';
        END IF;
    END IF;
    IF NEW.project_id IS NULL THEN
        RETURN NEW;
    END IF;
    SELECT customer_id INTO owner FROM design.design_project WHERE id = NEW.project_id;
    IF owner IS DISTINCT FROM NEW.customer_id THEN
        RAISE EXCEPTION 'tg_quote_project: project % is not a project of the customer of quote %', NEW.project_id,
                NEW.quote_number
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_project';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER tg_quote_project
    BEFORE INSERT OR UPDATE OF project_id, customer_id, legacy_no_project ON ordering.quote
    FOR EACH ROW EXECUTE FUNCTION ordering.check_quote_project();

-- At the commit, the quote's project and lines as they are then: what the binding edit ends with.
CREATE OR REPLACE FUNCTION ordering.check_quote_project_lines() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    project uuid;
    quote_no text;
    outside text;
BEGIN
    SELECT q.project_id, q.quote_number INTO project, quote_no FROM ordering.quote q WHERE q.id = NEW.id;
    IF project IS NULL THEN
        RETURN NULL;
    END IF;
    outside := ordering.quote_lines_outside_project(NEW.id, project, NULL);
    IF outside IS NOT NULL THEN
        RAISE EXCEPTION 'tg_quote_project_lines: quote % has lines outside project %: %', quote_no, project, outside
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_project_lines';
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER tg_quote_project_lines
    AFTER UPDATE OF project_id ON ordering.quote DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (OLD.project_id IS DISTINCT FROM NEW.project_id)
    EXECUTE FUNCTION ordering.check_quote_project_lines();

-- AFTER the row is written, so the shared function reads the line it judges back by id.
CREATE OR REPLACE FUNCTION ordering.check_quote_line_in_project() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    project uuid;
    outside text;
BEGIN
    SELECT project_id INTO project FROM ordering.quote WHERE id = NEW.quote_id;
    IF project IS NULL THEN
        RETURN NULL;
    END IF;
    outside := ordering.quote_lines_outside_project(NEW.quote_id, project, NEW.id);
    IF outside IS NOT NULL THEN
        RAISE EXCEPTION 'tg_quote_line_in_project: % is not a SKU of a design in project %', outside, project
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_quote_line_in_project';
    END IF;
    RETURN NULL;
END;
$$;

CREATE TRIGGER tg_quote_line_in_project
    AFTER INSERT OR UPDATE OF sku, design_snapshot_id, quote_id ON ordering.quote_line
    FOR EACH ROW EXECUTE FUNCTION ordering.check_quote_line_in_project();
