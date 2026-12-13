-- =============================================================================
-- design: a design's print method and layout, the colours counted at submission, the print rule frozen into the
-- approved snapshot, the fingerprint of the rule a rendered file was drawn under, structured return issues, colour-
-- reduced images, and the Sales pre-review step's columns (design-3d-print plan §4, §10, §11; data design
-- THIET-KE-DU-LIEU.md c9-c14, d, i; migration 2-A). Module: design, plus two SQL functions in product.
--
-- This is the first of three steps (f, "2-A / 2-B / 2-C"):
--   2-A (this file)  every column is added nullable, with every CHECK, foreign key, index and trigger that rows
--                    without a print choice already satisfy;
--   2-B (db/demo)    the demo designs and their snapshots get SCREEN, ONE_SIDE, 2 colours and the frozen rule;
--   2-C              the snapshot's print columns become NOT NULL and a submitted design must carry a print choice.
-- A database migrated without the demo seed (dev, prod) has no design rows and passes 2-C as it is.
--
-- What each new piece states (each also stated in Java, CLAUDE.md §7):
--   design_draft      print_method_code + print_layout: the customer's choice, NULL = not chosen; only on a design
--                     drawn on a template (ck_design_draft_print_choice). counted_colours + review_flags: what the
--                     machine counted at submission, together or not at all (ck_design_draft_print_count). The two
--                     columns copy the layout document's "print" block, kept equal by a deferred trigger
--                     (design.check_draft_print_block) because the document is another table.
--   design_artifact   print_rule_fingerprint: the rule a file was rendered under, present exactly when the file was
--                     rendered from the layout, as template_version is (ck_design_artifact_rendered_from).
--   design_snapshot   the approved print method and layout, the confirmed colour and plate counts, the reason an
--                     over-limit design was approved, and print_rule, the effective rule frozen as JSON.
--   design_decision   suggested_print_method_code / _layout on a return; every decision type listed, the two of the
--                     Sales step included; (id, decision) unique as the target of design_decision_issue's key.
--   design_decision_issue  the elements a return names, one row each, append-only.
--   design_asset      reduced_from_asset_id + reduced_colours: an image reduced to N colours from another of the same
--                     design (task 2.9).
--   design_review_round_design  the Sales step: sales_outcome FORWARDED / RETURNED, by whom, when.
--
-- Not here, on purpose (task 2.14 adds them with the Sales step's behaviour, V20270411000500): the CHECK that the
-- coordinator decides only a row Sales handled (ck_design_review_round_design_order) and the PENDING_REVIEW branch of
-- the review-step trigger (a PENDING_REVIEW design has an open round row Sales FORWARDED). Until the Sales step exists
-- a submission goes straight to PENDING_REVIEW with no Sales decision, and both would refuse it. The SALES_REVIEW
-- branch is here: nothing writes SALES_REVIEW yet, so it only fences the status in.
--
-- Rewritten because they compare PENDING_REVIEW (CLAUDE.md §7, Postgres does not track function bodies):
--   design.reject_project_change_while_pending  a design waiting for Sales is in a review round of its project just
--                                               as one waiting for the coordinator is, so it may not change project
--                                               either. No other SQL function names PENDING_REVIEW.
-- =============================================================================

-- -----------------------------------------------------------------------------
-- product: the print rule's fingerprint and the effective rule of one template, method and layout.
-- -----------------------------------------------------------------------------

-- The fingerprint of a print rule (data design d). The canonical string is
--
--   print-rule/1|<f1>|<f2>|...|<f23>
--
-- with these 23 values, in this order (the data design numbers them 1-22, safeTopMm and safeBottomMm sharing 20):
--    1 methodCode         2 printLayout       3 inkMode           4 maxColours        5 whiteInk
--    6 whiteCounts        7 whiteUnderbase    8 toneMode          9 minLineMm        10 minTextPt
--   11 minReverseLineMm  12 minReverseTextPt 13 specialInks      14 overLimitPolicy  15 taperedCupArtwork
--   16 frameWidthMm      17 frameHeightMm    18 seamMode         19 seamGapMm        20 safeTopMm
--   21 safeBottomMm      22 safeSideMm       23 bleedMm
--
-- each written as:
--   - a millimetre or point value (minLineMm, minTextPt, minReverseLineMm, minReverseTextPt, frameWidthMm,
--     frameHeightMm, seamGapMm, safeTopMm, safeBottomMm, safeSideMm, bleedMm): numeric(10,2) as text, always two
--     decimals, rounded half away from zero ("60" and "60.00" -> 60.00; 0.355 -> 0.36);
--   - maxColours: an integer as text ("3");
--   - a boolean (whiteInk, whiteCounts, whiteUnderbase, specialInks): "true" or "false";
--   - any other value: the text as it is;
--   - a value that is absent, JSON null or the empty string: "-".
-- The hash is SHA-256 of that string in UTF-8, lower-case hex (64 characters). Names, the customer note, the sort
-- order, the status, the product type, the sources, the template and its print version are not in it (data design d).
-- The Java twin in the product module builds the same string; a parity test keeps the two equal. The prefix moves to
-- print-rule/2 when the list changes, and every file rendered under /1 is then outdated on purpose.
--
-- IMMUTABLE although convert_to is STABLE: the conversion to UTF-8 of a UTF-8 database never changes, as
-- ck_design_document_checksum already relies on.
CREATE FUNCTION product.print_rule_fingerprint(rule jsonb) RETURNS character varying
    LANGUAGE sql IMMUTABLE PARALLEL SAFE
    AS $$
SELECT encode(sha256(convert_to(concat_ws('|', 'print-rule/1',
    COALESCE(NULLIF(rule ->> 'methodCode', ''), '-'),
    COALESCE(NULLIF(rule ->> 'printLayout', ''), '-'),
    COALESCE(NULLIF(rule ->> 'inkMode', ''), '-'),
    COALESCE((NULLIF(rule ->> 'maxColours', ''))::numeric::int::text, '-'),
    COALESCE((NULLIF(rule ->> 'whiteInk', ''))::boolean::text, '-'),
    COALESCE((NULLIF(rule ->> 'whiteCounts', ''))::boolean::text, '-'),
    COALESCE((NULLIF(rule ->> 'whiteUnderbase', ''))::boolean::text, '-'),
    COALESCE(NULLIF(rule ->> 'toneMode', ''), '-'),
    COALESCE((NULLIF(rule ->> 'minLineMm', ''))::numeric(10,2)::text, '-'),
    COALESCE((NULLIF(rule ->> 'minTextPt', ''))::numeric(10,2)::text, '-'),
    COALESCE((NULLIF(rule ->> 'minReverseLineMm', ''))::numeric(10,2)::text, '-'),
    COALESCE((NULLIF(rule ->> 'minReverseTextPt', ''))::numeric(10,2)::text, '-'),
    COALESCE((NULLIF(rule ->> 'specialInks', ''))::boolean::text, '-'),
    COALESCE(NULLIF(rule ->> 'overLimitPolicy', ''), '-'),
    COALESCE(NULLIF(rule ->> 'taperedCupArtwork', ''), '-'),
    COALESCE((NULLIF(rule ->> 'frameWidthMm', ''))::numeric(10,2)::text, '-'),
    COALESCE((NULLIF(rule ->> 'frameHeightMm', ''))::numeric(10,2)::text, '-'),
    COALESCE(NULLIF(rule ->> 'seamMode', ''), '-'),
    COALESCE((NULLIF(rule ->> 'seamGapMm', ''))::numeric(10,2)::text, '-'),
    COALESCE((NULLIF(rule ->> 'safeTopMm', ''))::numeric(10,2)::text, '-'),
    COALESCE((NULLIF(rule ->> 'safeBottomMm', ''))::numeric(10,2)::text, '-'),
    COALESCE((NULLIF(rule ->> 'safeSideMm', ''))::numeric(10,2)::text, '-'),
    COALESCE((NULLIF(rule ->> 'bleedMm', ''))::numeric(10,2)::text, '-')), 'UTF8')), 'hex')::character varying
$$;

COMMENT ON FUNCTION product.print_rule_fingerprint(jsonb) IS 'Data design d: SHA-256 hex of print-rule/1 and the 23 rule values joined by |, numbers as numeric(10,2) text, maxColours as an integer, booleans true/false, empty as -. The migration V20270411000100 states the exact format.';

-- The effective print rule of a template for one method and layout (data design d, steps 1-7), as the JSON a
-- snapshot freezes: the 23 fingerprint values, plus methodName, customerNote, productTypeCode, productTypeName and the
-- source of every overridable value. NULL when the template does not offer that method and layout: the method is
-- unknown or INACTIVE, the layout unknown, no exception switches the cell on and no cell of the template's type
-- allows it, or the resulting cell lacks the geometry of its shape (a cup on one or two sides without a frame width,
-- a cup all round without a seam, a bag with a frame or a seam: INCOMPLETE).
--
--   1. the template: its variant, its shape (product.print_shape_of) and its model's material;
--   2. its type: the variant's manual type when ACTIVE and of the template's shape, else - only when the variant has
--      no manual type - the ACTIVE type of that shape and material;
--   3. the method x layout cell of that type, and the variant's exception for the method and layout;
--   4. each value: the exception's, else the cell's, else the method's (margins default to 0);
--   5. the exception decides on or off; without one, a cell means on;
--   6. a BLACK_ONLY template prints one colour and no white, until print_color is dropped (wave 5);
--   7. the geometry check of step 7, and the merged values themselves: a GAP seam inherited from the cell with a 0 mm
--      width overridden by the exception is impossible (Java: PrintCellValues refuses it, Problem.VALUES).
--
-- Not here: the frames' fit in the template's own printable band (Java's Problem.BAND), which depends on each model's
-- measures; only Java checks it. So this function may offer an option Java drops for that reason, and it is never what
-- freezes a snapshot: the design module freezes the Java rule at approval (design PrintRules). The demo backfill builds
-- the demo snapshots' rule with it, the adversarial SQL checks against it, and PrintRuleSqlParityIntegrationTest keeps
-- the two equal - values, sources and fingerprint - on every demo template, exceptions included. The sources have the
-- Java shape (PrintRuleResolver): "allowed", every method value, and a geometry value only when the exception or the
-- cell declares it.
CREATE FUNCTION product.effective_print_rule(p_template_id uuid, p_method_code character varying,
                                             p_print_layout character varying) RETURNS jsonb
    LANGUAGE sql STABLE
    AS $$
WITH t AS (
    SELECT ct.variant_id, ct.print_color,
           product.print_shape_of(ct.model_params_json ->> 'kind') AS shape,
           ct.model_params_json ->> 'material'                     AS material
      FROM product.customization_templates ct
     WHERE ct.id = p_template_id
),
typ AS (
    SELECT pt.id, pt.code, pt.name
      FROM t
      JOIN product.print_variant_types vt ON vt.variant_id = t.variant_id
      JOIN product.print_product_types pt ON pt.id = vt.print_product_type_id
     WHERE pt.status = 'ACTIVE' AND pt.shape = t.shape
    UNION ALL
    SELECT pt.id, pt.code, pt.name
      FROM t
      JOIN product.print_product_type_materials m
        ON m.shape = t.shape AND m.material = t.material AND m.type_status = 'ACTIVE'
      JOIN product.print_product_types pt ON pt.id = m.print_product_type_id
     WHERE NOT EXISTS (SELECT 1 FROM product.print_variant_types vt WHERE vt.variant_id = t.variant_id)
),
cell AS (
    SELECT t.shape, t.print_color = 'BLACK_ONLY' AS black_only, pm.code, pm.name, pm.customer_note, pm.ink_mode,
           pm.max_colours AS m_max, pm.white_ink, pm.white_counts, pm.white_underbase, pm.tone_mode, pm.min_line_mm,
           pm.min_text_pt, pm.min_reverse_line_mm, pm.min_reverse_text_pt, pm.special_inks, pm.over_limit_policy,
           pm.tapered_cup_artwork, typ.code AS type_code, typ.name AS type_name,
           r.id AS r_id, x.id AS x_id,
           r.max_colours AS r_max, r.frame_width_mm AS r_fw, r.frame_height_mm AS r_fh, r.seam_mode AS r_sm,
           r.seam_gap_mm AS r_sg, r.safe_top_mm AS r_st, r.safe_bottom_mm AS r_sb, r.safe_side_mm AS r_ss,
           r.bleed_mm AS r_bl,
           x.max_colours AS x_max, x.frame_width_mm AS x_fw, x.frame_height_mm AS x_fh, x.seam_mode AS x_sm,
           x.seam_gap_mm AS x_sg, x.safe_top_mm AS x_st, x.safe_bottom_mm AS x_sb, x.safe_side_mm AS x_ss,
           x.bleed_mm AS x_bl
      FROM t
      JOIN product.print_methods pm ON pm.code = p_method_code AND pm.status = 'ACTIVE'
      LEFT JOIN typ ON TRUE
      LEFT JOIN product.print_method_rules r
             ON r.print_method_id = pm.id AND r.print_product_type_id = typ.id AND r.print_layout = p_print_layout
      LEFT JOIN product.print_variant_rules x
             ON x.variant_id = t.variant_id AND x.print_method_id = pm.id AND x.print_layout = p_print_layout
     WHERE p_print_layout IN ('ONE_SIDE', 'TWO_SIDES', 'FULL_WRAP')
       AND COALESCE(x.allowed, r.id IS NOT NULL)
),
val AS (
    SELECT c.*,
           CASE WHEN c.black_only THEN 1 ELSE COALESCE(c.x_max, c.r_max, c.m_max) END AS max_colours,
           c.white_ink AND NOT c.black_only                                         AS white_ink_v,
           c.white_counts AND NOT c.black_only                                      AS white_counts_v,
           c.white_underbase AND NOT c.black_only                                   AS white_underbase_v,
           COALESCE(c.x_fw, c.r_fw)       AS frame_width_mm,
           COALESCE(c.x_fh, c.r_fh)       AS frame_height_mm,
           COALESCE(c.x_sm, c.r_sm)       AS seam_mode,
           COALESCE(c.x_sg, c.r_sg)       AS seam_gap_mm,
           COALESCE(c.x_st, c.r_st, 0)    AS safe_top_mm,
           COALESCE(c.x_sb, c.r_sb, 0)    AS safe_bottom_mm,
           COALESCE(c.x_ss, c.r_ss, 0)    AS safe_side_mm,
           COALESCE(c.x_bl, c.r_bl, 0)    AS bleed_mm
      FROM cell c
)
SELECT jsonb_build_object(
           'methodCode', v.code, 'printLayout', p_print_layout, 'inkMode', v.ink_mode,
           'maxColours', v.max_colours, 'whiteInk', v.white_ink_v, 'whiteCounts', v.white_counts_v,
           'whiteUnderbase', v.white_underbase_v, 'toneMode', v.tone_mode, 'minLineMm', v.min_line_mm,
           'minTextPt', v.min_text_pt, 'minReverseLineMm', v.min_reverse_line_mm,
           'minReverseTextPt', v.min_reverse_text_pt, 'specialInks', v.special_inks,
           'overLimitPolicy', v.over_limit_policy, 'taperedCupArtwork', v.tapered_cup_artwork,
           'frameWidthMm', v.frame_width_mm, 'frameHeightMm', v.frame_height_mm, 'seamMode', v.seam_mode,
           'seamGapMm', v.seam_gap_mm, 'safeTopMm', v.safe_top_mm, 'safeBottomMm', v.safe_bottom_mm,
           'safeSideMm', v.safe_side_mm, 'bleedMm', v.bleed_mm,
           'methodName', v.name, 'customerNote', v.customer_note, 'productTypeCode', v.type_code,
           'productTypeName', v.type_name,
           'sources', jsonb_build_object(
               'allowed', CASE WHEN v.x_id IS NOT NULL THEN 'EXCEPTION' ELSE 'MATRIX' END,
               'maxColours', CASE WHEN v.black_only THEN 'TEMPLATE' WHEN v.x_max IS NOT NULL THEN 'EXCEPTION'
                                  WHEN v.r_max IS NOT NULL THEN 'MATRIX' ELSE 'METHOD' END,
               'whiteInk', CASE WHEN v.black_only THEN 'TEMPLATE' ELSE 'METHOD' END,
               'whiteCounts', CASE WHEN v.black_only THEN 'TEMPLATE' ELSE 'METHOD' END,
               'whiteUnderbase', CASE WHEN v.black_only THEN 'TEMPLATE' ELSE 'METHOD' END,
               'inkMode', 'METHOD', 'toneMode', 'METHOD', 'minLineMm', 'METHOD', 'minTextPt', 'METHOD',
               'minReverseLineMm', 'METHOD', 'minReverseTextPt', 'METHOD', 'specialInks', 'METHOD',
               'overLimitPolicy', 'METHOD', 'taperedCupArtwork', 'METHOD')
           || jsonb_strip_nulls(jsonb_build_object(
               'frameWidthMm', CASE WHEN v.x_fw IS NOT NULL THEN 'EXCEPTION' WHEN v.r_fw IS NOT NULL THEN 'MATRIX' END,
               'frameHeightMm', CASE WHEN v.x_fh IS NOT NULL THEN 'EXCEPTION' WHEN v.r_fh IS NOT NULL THEN 'MATRIX' END,
               'seamMode', CASE WHEN v.x_sm IS NOT NULL THEN 'EXCEPTION' WHEN v.r_sm IS NOT NULL THEN 'MATRIX' END,
               'seamGapMm', CASE WHEN v.x_sg IS NOT NULL THEN 'EXCEPTION' WHEN v.r_sg IS NOT NULL THEN 'MATRIX' END,
               'safeTopMm', CASE WHEN v.x_st IS NOT NULL THEN 'EXCEPTION' WHEN v.r_st IS NOT NULL THEN 'MATRIX' END,
               'safeBottomMm', CASE WHEN v.x_sb IS NOT NULL THEN 'EXCEPTION' WHEN v.r_sb IS NOT NULL THEN 'MATRIX' END,
               'safeSideMm', CASE WHEN v.x_ss IS NOT NULL THEN 'EXCEPTION' WHEN v.r_ss IS NOT NULL THEN 'MATRIX' END,
               'bleedMm', CASE WHEN v.x_bl IS NOT NULL THEN 'EXCEPTION' WHEN v.r_bl IS NOT NULL THEN 'MATRIX' END)))
  FROM val v
 WHERE ((v.shape = 'CUP' AND p_print_layout IN ('ONE_SIDE', 'TWO_SIDES')) = (v.frame_width_mm IS NOT NULL))
   AND ((v.shape = 'CUP' AND p_print_layout = 'FULL_WRAP') = (v.seam_mode IS NOT NULL))
   AND (v.frame_height_mm IS NULL OR v.shape = 'CUP')
   AND ((v.seam_mode IS NULL) = (v.seam_gap_mm IS NULL))
   AND (v.seam_mode IS DISTINCT FROM 'GAP' OR v.seam_gap_mm > 0)
$$;

COMMENT ON FUNCTION product.effective_print_rule(uuid, character varying, character varying) IS 'Data design d, steps 1-7: the effective print rule of a template for a method and layout, as a snapshot freezes it; NULL when not offered or INCOMPLETE.';


-- -----------------------------------------------------------------------------
-- design_draft: the print choice, the submission's count, the Sales step's status.
-- -----------------------------------------------------------------------------

ALTER TABLE design.design_draft
    ADD COLUMN print_method_code character varying(32),
    ADD COLUMN print_layout      character varying(16),
    ADD COLUMN counted_colours   smallint,
    ADD COLUMN review_flags      jsonb,
    -- By code, not id (data design h3): the layout document and the snapshot's frozen rule name the code too, so the
    -- deferred trigger below compares within design.
    ADD CONSTRAINT fk_design_draft_print_method FOREIGN KEY (print_method_code)
        REFERENCES product.print_methods (code) ON DELETE RESTRICT,
    ADD CONSTRAINT ck_design_draft_print_choice CHECK (
        ((print_method_code IS NULL) = (print_layout IS NULL))
        AND (print_layout IS NULL OR print_layout IN ('ONE_SIDE', 'TWO_SIDES', 'FULL_WRAP'))
        AND (template_id IS NOT NULL OR print_method_code IS NULL)),
    ADD CONSTRAINT ck_design_draft_print_count CHECK (
        ((counted_colours IS NULL) = (review_flags IS NULL))
        AND (counted_colours IS NULL OR counted_colours >= 0)
        AND (review_flags IS NULL OR jsonb_typeof(review_flags) = 'array'));

-- The Sales step (data design i1): SALES_REVIEW comes between DRAFT and PENDING_REVIEW, and a design waiting for
-- Sales was submitted, so it has a submission time like one waiting for the coordinator.
ALTER TABLE design.design_draft DROP CONSTRAINT ck_design_draft_status;
ALTER TABLE design.design_draft ADD CONSTRAINT ck_design_draft_status
    CHECK (status IN ('DRAFT', 'SALES_REVIEW', 'PENDING_REVIEW', 'APPROVED', 'ARCHIVED'));
ALTER TABLE design.design_draft DROP CONSTRAINT ck_design_draft_review_requested;
ALTER TABLE design.design_draft ADD CONSTRAINT ck_design_draft_review_requested
    CHECK (status NOT IN ('SALES_REVIEW', 'PENDING_REVIEW') OR template_id IS NULL OR review_requested_at IS NOT NULL);

-- The admin screen's "designs using this method" and "waiting designs affected" counts, and the foreign key.
CREATE INDEX ix_design_draft_print_method ON design.design_draft (print_method_code, status)
    WHERE print_method_code IS NOT NULL;
-- Sales' queue, filtered to the customers a salesperson looks after (read from customer at query time, never copied).
CREATE INDEX ix_design_draft_sales_queue ON design.design_draft (customer_id, review_requested_at, id)
    WHERE status = 'SALES_REVIEW';

COMMENT ON COLUMN design.design_draft.print_method_code IS 'The print method the customer chose (product.print_methods.code); NULL = not chosen. Equal to the layout document''s print.methodCode (tg_design_draft_print_block).';
COMMENT ON COLUMN design.design_draft.print_layout IS 'ONE_SIDE, TWO_SIDES or FULL_WRAP, with print_method_code.';
COMMENT ON COLUMN design.design_draft.counted_colours IS 'Colours the machine counted at submission, by the method''s white rule; set while the design waits for Sales or the coordinator and once approved.';
COMMENT ON COLUMN design.design_draft.review_flags IS 'The submission''s "needs checking" flags, [{rule, surfaceCode, elementId, estimated, limit}]; an empty array passed by itself. With counted_colours.';

-- A design waiting for Sales is in a review round of its project, as one waiting for the coordinator is.
CREATE OR REPLACE FUNCTION design.reject_project_change_while_pending() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF OLD.status IN ('SALES_REVIEW', 'PENDING_REVIEW') AND OLD.project_id IS NOT NULL
        AND NEW.project_id IS DISTINCT FROM OLD.project_id THEN
        RAISE EXCEPTION 'A design waiting for review cannot change project'
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_design_draft_project_while_pending';
    END IF;
    RETURN NEW;
END;
$$;

-- The draft's print columns copy its layout document's "print" block. They live in two tables, so the equality is a
-- trigger, deferred to commit: a save writes the document and the draft in either order. A draft without a document
-- (one started before the studio, every demo design) is not checked; a document without a print block (schema
-- version 1) requires both columns NULL. Reads only design: the method is named by its code on both sides.
CREATE FUNCTION design.check_draft_print_block() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    draft        uuid;
    method_code  character varying;
    layout       character varying;
    doc          text;
BEGIN
    IF TG_TABLE_NAME = 'design_draft' THEN
        draft := NEW.id;
    ELSE
        draft := NEW.draft_id;
    END IF;
    SELECT d.print_method_code, d.print_layout, dd.document INTO method_code, layout, doc
      FROM design.design_draft d
      LEFT JOIN design.design_document dd ON dd.draft_id = d.id
     WHERE d.id = draft;
    IF doc IS NULL THEN
        RETURN NULL;
    END IF;
    IF (doc::jsonb #>> '{print,methodCode}') IS DISTINCT FROM method_code
       OR (doc::jsonb #>> '{print,layout}') IS DISTINCT FROM layout THEN
        RAISE EXCEPTION 'design %: the print method and layout (%, %) are not the layout document''s print block',
            draft, method_code, layout
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_design_draft_print_block';
    END IF;
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER tg_design_draft_print_block
    AFTER INSERT OR UPDATE OF print_method_code, print_layout ON design.design_draft
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION design.check_draft_print_block();

CREATE CONSTRAINT TRIGGER tg_design_document_print_block
    AFTER INSERT OR UPDATE OF document ON design.design_document
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION design.check_draft_print_block();


-- -----------------------------------------------------------------------------
-- design_artifact: the fingerprint of the rule a rendered file was drawn under.
-- -----------------------------------------------------------------------------

DO $$
DECLARE
    rendered uuid;
BEGIN
    SELECT id INTO rendered FROM design.design_artifact WHERE document_checksum IS NOT NULL LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'design artifact % was rendered from a layout and has no print rule fingerprint: rebuild the database (QD-1)',
            rendered;
    END IF;
END
$$;

ALTER TABLE design.design_artifact
    ADD COLUMN print_rule_fingerprint character varying(64),
    ADD CONSTRAINT ck_design_artifact_print_rule_fingerprint
        CHECK (print_rule_fingerprint IS NULL OR print_rule_fingerprint ~ '^[0-9a-f]{64}$');
ALTER TABLE design.design_artifact DROP CONSTRAINT ck_design_artifact_rendered_from;
ALTER TABLE design.design_artifact ADD CONSTRAINT ck_design_artifact_rendered_from
    CHECK ((document_checksum IS NULL) = (template_version IS NULL)
           AND (document_checksum IS NULL) = (print_rule_fingerprint IS NULL));

COMMENT ON COLUMN design.design_artifact.print_rule_fingerprint IS 'product.print_rule_fingerprint of the effective rule the file was rendered under; present exactly when it was rendered from the layout (document_checksum), as template_version.';


-- -----------------------------------------------------------------------------
-- design_snapshot: what was approved to print, frozen (immutable_design_snapshot already refuses every UPDATE).
-- -----------------------------------------------------------------------------

ALTER TABLE design.design_snapshot
    ADD COLUMN print_method_code character varying(32),
    ADD COLUMN print_layout      character varying(16),
    ADD COLUMN colour_count      smallint,
    ADD COLUMN plate_count       smallint,
    ADD COLUMN over_limit_reason character varying(500),
    ADD COLUMN print_rule        jsonb,
    ADD CONSTRAINT fk_design_snapshot_print_method FOREIGN KEY (print_method_code)
        REFERENCES product.print_methods (code) ON DELETE RESTRICT,
    ADD CONSTRAINT ck_design_snapshot_print_layout CHECK (print_layout IN ('ONE_SIDE', 'TWO_SIDES', 'FULL_WRAP')),
    -- The frozen rule carries every fingerprint value, and is the rule of the method and layout approved. The limit
    -- and the policy the two checks below read are a number and a string, never JSON null: a NULL comparison would
    -- pass a CHECK, so every branch is COALESCEd to false. A NULL rule is the row before 2-C (NOT NULL there).
    ADD CONSTRAINT ck_design_snapshot_print_rule CHECK (
        print_rule IS NULL
        OR COALESCE(
            jsonb_typeof(print_rule) = 'object'
            AND print_rule ?& ARRAY['methodCode', 'printLayout', 'inkMode', 'maxColours', 'whiteInk', 'whiteCounts',
                                    'whiteUnderbase', 'toneMode', 'minLineMm', 'minTextPt', 'minReverseLineMm',
                                    'minReverseTextPt', 'specialInks', 'overLimitPolicy', 'taperedCupArtwork',
                                    'frameWidthMm', 'frameHeightMm', 'seamMode', 'seamGapMm', 'safeTopMm',
                                    'safeBottomMm', 'safeSideMm', 'bleedMm']
            AND jsonb_typeof(print_rule -> 'maxColours') = 'number'
            AND jsonb_typeof(print_rule -> 'overLimitPolicy') = 'string'
            AND print_rule ->> 'methodCode' = print_method_code
            AND print_rule ->> 'printLayout' = print_layout, FALSE)),
    -- White that does not count and a white underbase each add a plate: at most two more plates than colours.
    ADD CONSTRAINT ck_design_snapshot_colours CHECK (
        colour_count BETWEEN 0 AND 12
        AND plate_count BETWEEN GREATEST(colour_count, 1) AND colour_count + 2),
    -- A reason exactly when over the frozen limit, and only under a method that sends such a design to review.
    ADD CONSTRAINT ck_design_snapshot_over_limit CHECK (
        (print_rule IS NULL AND colour_count IS NULL AND over_limit_reason IS NULL)
        OR COALESCE(
            ((over_limit_reason IS NOT NULL) = (colour_count > (print_rule ->> 'maxColours')::int))
            AND (over_limit_reason IS NULL
                 OR (print_rule ->> 'overLimitPolicy' = 'REVIEW' AND btrim(over_limit_reason) <> '')), FALSE));

-- The foreign key; "approved designs by method" on the admin screen and the production summary (3.8).
CREATE INDEX ix_design_snapshot_print_method ON design.design_snapshot (print_method_code);

COMMENT ON COLUMN design.design_snapshot.print_method_code IS 'The print method approved; always the draft''s at approval (staff do not change it, owner decision 2026-12-14).';
COMMENT ON COLUMN design.design_snapshot.colour_count IS 'Colours the Production Coordinator confirmed, by the method''s white rule.';
COMMENT ON COLUMN design.design_snapshot.plate_count IS 'Plates or screens, white and white underbase included.';
COMMENT ON COLUMN design.design_snapshot.over_limit_reason IS 'Why a design over the colour limit was approved (REVIEW methods only); NULL when within it.';
COMMENT ON COLUMN design.design_snapshot.print_rule IS 'The effective print rule frozen at approval (product.effective_print_rule; the keys of data design d).';


-- -----------------------------------------------------------------------------
-- design_decision: every decision type, the suggested method of a return, and structured return issues.
-- -----------------------------------------------------------------------------

-- The list grows by the Sales step's two (data design i3); the name ck_design_decision_type is kept (the data design
-- calls it ck_design_decision_decision, but it already exists under this name since the baseline).
ALTER TABLE design.design_decision DROP CONSTRAINT ck_design_decision_type;
ALTER TABLE design.design_decision ADD CONSTRAINT ck_design_decision_type CHECK (decision IN (
    'CREATED', 'DERIVED_FROM_SNAPSHOT', 'PREFLIGHT_FAILED', 'SUBMITTED_FOR_REVIEW', 'RETURNED', 'APPROVED',
    'ARCHIVED', 'QUOTE_REQUESTED', 'ADDED_TO_PROJECT', 'REMOVED_FROM_PROJECT', 'SALES_FORWARDED', 'SALES_RETURNED'));

ALTER TABLE design.design_decision
    ADD COLUMN suggested_print_method_code character varying(32),
    ADD COLUMN suggested_print_layout      character varying(16),
    -- The target of design_decision_issue's composite key: an issue pins the kind of decision it belongs to.
    ADD CONSTRAINT uk_design_decision_kind UNIQUE (id, decision),
    ADD CONSTRAINT fk_design_decision_suggested_method FOREIGN KEY (suggested_print_method_code)
        REFERENCES product.print_methods (code) ON DELETE RESTRICT,
    -- Sales or the coordinator may suggest another method when returning a design; nothing else carries one.
    ADD CONSTRAINT ck_design_decision_suggestion CHECK (
        ((suggested_print_method_code IS NULL) = (suggested_print_layout IS NULL))
        AND (suggested_print_method_code IS NULL OR decision IN ('RETURNED', 'SALES_RETURNED'))
        AND (suggested_print_layout IS NULL OR suggested_print_layout IN ('ONE_SIDE', 'TWO_SIDES', 'FULL_WRAP')));

CREATE INDEX ix_design_decision_suggested_method ON design.design_decision (suggested_print_method_code)
    WHERE suggested_print_method_code IS NOT NULL;

COMMENT ON COLUMN design.design_decision.suggested_print_method_code IS 'The print method Sales or the coordinator suggested when returning the design; with suggested_print_layout.';

CREATE TABLE design.design_decision_issue (
    decision_id  uuid                   NOT NULL,
    position     smallint               NOT NULL,
    decision     character varying(40)  NOT NULL,
    rule         character varying(40)  NOT NULL,
    surface_code character varying(50),
    element_id   character varying(100),
    note         character varying(500),
    CONSTRAINT pk_design_decision_issue PRIMARY KEY (decision_id, position),
    CONSTRAINT fk_design_decision_issue_decision FOREIGN KEY (decision_id, decision)
        REFERENCES design.design_decision (id, decision),
    CONSTRAINT ck_design_decision_issue_decision CHECK (decision IN ('RETURNED', 'SALES_RETURNED')),
    -- Only the format: the rules grow with the preflight in Java, and a list here would need a migration each time.
    CONSTRAINT ck_design_decision_issue_rule CHECK (rule ~ '^[A-Z][A-Z0-9_]{1,39}$'),
    CONSTRAINT ck_design_decision_issue_surface CHECK (surface_code IS NULL
                                                      OR surface_code IN ('BODY', 'FRONT', 'BACK', 'LEFT', 'RIGHT')),
    CONSTRAINT ck_design_decision_issue_element CHECK (element_id IS NULL
                                                      OR (surface_code IS NOT NULL AND btrim(element_id) <> '')),
    CONSTRAINT ck_design_decision_issue_position CHECK (position >= 0),
    CONSTRAINT ck_design_decision_issue_note CHECK (note IS NULL OR btrim(note) <> '')
);

CREATE TRIGGER tg_design_decision_issue_append_only BEFORE UPDATE OR DELETE ON design.design_decision_issue
    FOR EACH ROW EXECUTE FUNCTION platform.append_only();

COMMENT ON TABLE design.design_decision_issue IS 'Data design c13: the elements a return (RETURNED by the coordinator, SALES_RETURNED by Sales) names, in display order. Append-only.';
COMMENT ON COLUMN design.design_decision_issue.surface_code IS 'NULL = an issue of the whole design.';
COMMENT ON COLUMN design.design_decision_issue.element_id IS 'NULL = an issue of the whole surface or design.';


-- -----------------------------------------------------------------------------
-- design_asset: an image reduced to N colours from another of the same design (task 2.9).
-- -----------------------------------------------------------------------------

ALTER TABLE design.design_asset
    ADD COLUMN reduced_from_asset_id uuid,
    ADD COLUMN reduced_colours       smallint,
    -- The key is (draft_id, id), so the original is of the same design.
    ADD CONSTRAINT fk_design_asset_reduced_from FOREIGN KEY (draft_id, reduced_from_asset_id)
        REFERENCES design.design_asset (draft_id, id),
    ADD CONSTRAINT ck_design_asset_reduced CHECK (
        ((reduced_from_asset_id IS NULL) = (reduced_colours IS NULL))
        AND (reduced_colours IS NULL OR reduced_colours BETWEEN 1 AND 12)
        AND reduced_from_asset_id IS DISTINCT FROM id);

-- "Use the original" and the files sent with the original.
CREATE INDEX ix_design_asset_reduced_from ON design.design_asset (draft_id, reduced_from_asset_id)
    WHERE reduced_from_asset_id IS NOT NULL;

COMMENT ON COLUMN design.design_asset.reduced_from_asset_id IS 'The image this one was reduced from, in the same design; NULL = uploaded by the customer.';


-- -----------------------------------------------------------------------------
-- design_review_round_design: the Sales step (data design i2).
-- -----------------------------------------------------------------------------

ALTER TABLE design.design_review_round_design
    ADD COLUMN sales_outcome    character varying(20),
    ADD COLUMN sales_decided_at timestamp with time zone,
    ADD COLUMN sales_decided_by uuid,
    ADD CONSTRAINT fk_design_review_round_design_sales_decided_by FOREIGN KEY (sales_decided_by)
        REFERENCES identity.app_user (id),
    ADD CONSTRAINT ck_design_review_round_design_sales CHECK (
        (sales_outcome IS NULL) = (sales_decided_at IS NULL)
        AND (sales_outcome IS NULL) = (sales_decided_by IS NULL)
        AND (sales_outcome IS NULL OR sales_outcome IN ('FORWARDED', 'RETURNED'))),
    -- Sales returning a design closes its row: the round no longer waits for the coordinator on it.
    ADD CONSTRAINT ck_design_review_round_design_sales_return CHECK (
        sales_outcome IS DISTINCT FROM 'RETURNED'
        OR COALESCE(outcome = 'RETURNED' AND decided_at = sales_decided_at, FALSE));

-- A Sales decision is written once: the coordinator's step and the round's history read it as it was. A CHECK cannot
-- see the old value. (DesignReviewRoundDesignJpaEntity refuses a second Sales decision too: requireWithSales.)
CREATE TRIGGER tg_design_review_round_design_sales_frozen BEFORE UPDATE ON design.design_review_round_design
    FOR EACH ROW EXECUTE FUNCTION platform.forbid_update_of('sales_outcome', 'sales_decided_at', 'sales_decided_by');

CREATE INDEX ix_design_review_round_design_sales_decided_by ON design.design_review_round_design (sales_decided_by)
    WHERE sales_decided_by IS NOT NULL;

COMMENT ON COLUMN design.design_review_round_design.sales_outcome IS 'FORWARDED to the coordinator or RETURNED to the customer by Sales; NULL = Sales have not handled it.';

-- A design waiting for Sales has an open row of a review round that Sales have not handled yet. Two tables, so a
-- deferred trigger on both. Task 2.14 adds the PENDING_REVIEW branch (an open row Sales FORWARDED) with the step's
-- behaviour; see the file header.
CREATE FUNCTION design.check_draft_review_step() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    drafts uuid[];
    draft  uuid;
    status character varying;
BEGIN
    -- A row moved to another design (draft_id changed) leaves the old design as well as reaching the new one: both
    -- are checked.
    IF TG_TABLE_NAME = 'design_draft' THEN
        drafts := ARRAY[NEW.id];
    ELSIF TG_OP = 'DELETE' THEN
        drafts := ARRAY[OLD.draft_id];
    ELSIF TG_OP = 'UPDATE' THEN
        drafts := ARRAY[NEW.draft_id, OLD.draft_id];
    ELSE
        drafts := ARRAY[NEW.draft_id];
    END IF;
    FOREACH draft IN ARRAY drafts LOOP
        SELECT d.status INTO status FROM design.design_draft d WHERE d.id = draft;
        IF status = 'SALES_REVIEW' AND NOT EXISTS (
                SELECT 1 FROM design.design_review_round_design rd
                 WHERE rd.draft_id = draft AND rd.outcome IS NULL AND rd.sales_outcome IS NULL) THEN
            RAISE EXCEPTION 'design %: waiting for Sales without an open review round row Sales have not handled', draft
                USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_design_draft_review_step';
        END IF;
    END LOOP;
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER tg_design_draft_review_step
    AFTER INSERT OR UPDATE OF status ON design.design_draft
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION design.check_draft_review_step();

CREATE CONSTRAINT TRIGGER tg_design_review_round_design_review_step
    AFTER INSERT OR UPDATE OR DELETE ON design.design_review_round_design
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION design.check_draft_review_step();
