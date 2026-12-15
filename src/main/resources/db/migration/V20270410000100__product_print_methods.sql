-- =============================================================================
-- product: the print configuration - print methods, print product types, the method x type matrix, a variant's
-- exceptions and manual type, and the history of all five (design-3d-print plan 2026-12-12 §3, §10; data design
-- THIET-KE-DU-LIEU.md c1-c8; owner decisions 2026-12-14). Module: product.
--
-- Five tiers decide what a customer may print on a template, the most specific winning:
--
--   1. print_methods                  what a print technology can do at all (inks, colours, white, thinnest line).
--   2. print_product_types            a kind of product for the print rules ("PET plastic cup"), CUP or BAG; a
--      print_product_type_materials   template's model joins the ACTIVE type of its shape and material by itself.
--   3. print_method_rules             the matrix cell: method M prints on type T in layout L, with its frame, seam,
--                                     safe margins and bleed. No row = not allowed.
--   4. print_variant_rules            a catalogue variant's exception: switch a cell off, switch one on, or override a
--                                     value; always with a reason.
--   5. print_variant_types            a variant put in a type by hand: a row is a manual choice, no row is the
--                                     automatic match. No NULL stands for "automatic".
--
-- print_rule_changes keeps every create, change and removal of the five, append-only, with who, when and the row
-- before and after as JSON. platform.audit_log is not that log: it is purged after 180 days, written outside the
-- transaction and free text (the precedent is ordering.plate_fee_default_change).
--
-- Configuration is never deleted: a method or a type goes INACTIVE, and its code never changes (a layout document, a
-- frozen snapshot and design's foreign key name a method by its code). A type's shape never changes either: every
-- matrix cell declared for it is geometry of that shape.
--
-- Invariants stated twice (CLAUDE.md §7): each CHECK here is also a rule of the product module's aggregates
-- (PrintMethod, PrintProductType, PrintCellValues, PrintVariantRule); the two that span tables are triggers:
--   - one ACTIVE type per (shape, material): the material rows carry their type's status through a composite foreign
--     key ON UPDATE CASCADE, and a partial unique index refuses the second - re-activating a type whose material an
--     ACTIVE type already has fails on the type's own UPDATE;
--   - a variant put by hand in a type of one shape has no template whose model is of the other shape
--     (product.check_print_variant_type_shape, on both tables, under the variant's advisory lock).
-- =============================================================================

-- The one place that maps a model's kind to a print shape. A new product shape (a box) adds a branch here and widens
-- ck_print_product_types_shape; nothing else in the schema knows the kinds.
CREATE FUNCTION product.print_shape_of(kind text) RETURNS character varying
    LANGUAGE sql IMMUTABLE PARALLEL SAFE
    AS $$
SELECT CASE kind WHEN 'parametric-cup' THEN 'CUP' WHEN 'parametric-bag' THEN 'BAG' END::character varying
$$;

COMMENT ON FUNCTION product.print_shape_of(text) IS 'The print shape (CUP, BAG) of a template model''s kind (model_params_json->>''kind''); NULL for any other. The only mapping from kind to shape.';

-- 1. Print methods -----------------------------------------------------------------------------------------------

CREATE TABLE product.print_methods (
    id                  uuid                     NOT NULL,
    code                character varying(32)    NOT NULL,
    name                character varying(100)   NOT NULL,
    ink_mode            character varying(16)    NOT NULL,
    max_colours         smallint                 NOT NULL,
    white_ink           boolean                  NOT NULL,
    white_counts        boolean                  NOT NULL,
    white_underbase     boolean                  NOT NULL,
    tone_mode           character varying(8)     NOT NULL,
    min_line_mm         numeric(6,2)             NOT NULL,
    min_text_pt         numeric(6,2)             NOT NULL,
    min_reverse_line_mm numeric(6,2)             NOT NULL,
    min_reverse_text_pt numeric(6,2)             NOT NULL,
    special_inks        boolean                  DEFAULT false NOT NULL,
    over_limit_policy   character varying(8)     DEFAULT 'BLOCK' NOT NULL,
    tapered_cup_artwork character varying(16)    DEFAULT 'FLAT_DEVELOPED' NOT NULL,
    customer_note       character varying(200),
    status              character varying(16)    DEFAULT 'ACTIVE' NOT NULL,
    sort_order          integer                  DEFAULT 0 NOT NULL,
    version             bigint                   DEFAULT 0 NOT NULL,
    created_at          timestamp with time zone DEFAULT now() NOT NULL,
    created_by          character varying(100),
    last_modified_at    timestamp with time zone,
    last_modified_by    character varying(100),
    CONSTRAINT pk_print_methods PRIMARY KEY (id),
    CONSTRAINT uk_print_methods_code UNIQUE (code),
    CONSTRAINT ck_print_methods_code CHECK (code ~ '^[A-Z][A-Z0-9_]{1,31}$'),
    CONSTRAINT ck_print_methods_name CHECK (btrim(name) <> '' AND name = btrim(name)),
    CONSTRAINT ck_print_methods_ink_mode CHECK (ink_mode IN ('SPOT', 'PROCESS', 'PROCESS_SPOT')),
    CONSTRAINT ck_print_methods_max_colours CHECK (max_colours BETWEEN 1 AND 12),
    -- CMYK needs four plates.
    CONSTRAINT ck_print_methods_process CHECK (ink_mode = 'SPOT' OR max_colours >= 4),
    CONSTRAINT ck_print_methods_white CHECK (white_ink OR (NOT white_counts AND NOT white_underbase)),
    CONSTRAINT ck_print_methods_tone_mode CHECK (tone_mode IN ('SOLID', 'TINT', 'PHOTO')),
    CONSTRAINT ck_print_methods_thresholds CHECK (min_line_mm > 0 AND min_text_pt > 0 AND min_reverse_line_mm > 0
                                                  AND min_reverse_text_pt > 0),
    CONSTRAINT ck_print_methods_policy CHECK (over_limit_policy IN ('BLOCK', 'REVIEW')),
    CONSTRAINT ck_print_methods_tapered CHECK (tapered_cup_artwork IN ('FLAT_DEVELOPED', 'RECT_MEDIAN')),
    CONSTRAINT ck_print_methods_customer_note CHECK (customer_note IS NULL
                                                     OR (btrim(customer_note) <> '' AND customer_note = btrim(customer_note))),
    CONSTRAINT ck_print_methods_status CHECK (status IN ('ACTIVE', 'INACTIVE'))
);
-- A customer picks a method by its name: two names that differ only in case are a typing mistake.
CREATE UNIQUE INDEX uk_print_methods_name ON product.print_methods (lower(name));

-- A CHECK cannot see the old value; a layout document, a frozen snapshot and design's foreign key name the code.
CREATE TRIGGER tg_print_methods_code_frozen BEFORE UPDATE ON product.print_methods
    FOR EACH ROW EXECUTE FUNCTION platform.forbid_update_of('code');

COMMENT ON TABLE product.print_methods IS 'Design-3d-print plan §3.1: a print technology and what it can print at all - the lowest tier of the print rules. Never deleted: INACTIVE. The code never changes.';
COMMENT ON COLUMN product.print_methods.max_colours IS 'Colours one design may use, 1-12; a matrix cell or a variant exception may override it.';
COMMENT ON COLUMN product.print_methods.white_counts IS 'Whether white ink counts as one of the colours.';
COMMENT ON COLUMN product.print_methods.white_underbase IS 'Whether white may be laid under other colours.';
COMMENT ON COLUMN product.print_methods.over_limit_policy IS 'BLOCK: a design over the colour limit cannot be submitted; REVIEW: it goes to review with the reason stated.';
COMMENT ON COLUMN product.print_methods.tapered_cup_artwork IS 'The artwork shape for a tapered cup: FLAT_DEVELOPED (the unrolled sector) or RECT_MEDIAN (a rectangle along the median circumference; owner decision N1).';
COMMENT ON COLUMN product.print_methods.customer_note IS 'A short note shown to the customer beside the method; NULL = none.';

-- 2. Print product types and their materials ---------------------------------------------------------------------

CREATE TABLE product.print_product_types (
    id               uuid                     NOT NULL,
    code             character varying(32)    NOT NULL,
    name             character varying(100)   NOT NULL,
    shape            character varying(8)     NOT NULL,
    status           character varying(16)    DEFAULT 'ACTIVE' NOT NULL,
    sort_order       integer                  DEFAULT 0 NOT NULL,
    version          bigint                   DEFAULT 0 NOT NULL,
    created_at       timestamp with time zone DEFAULT now() NOT NULL,
    created_by       character varying(100),
    last_modified_at timestamp with time zone,
    last_modified_by character varying(100),
    CONSTRAINT pk_print_product_types PRIMARY KEY (id),
    CONSTRAINT uk_print_product_types_code UNIQUE (code),
    -- Targets of the composite foreign keys that copy the shape (and the status) into the child rows.
    CONSTRAINT uk_print_product_types_shape UNIQUE (id, shape),
    CONSTRAINT uk_print_product_types_shape_status UNIQUE (id, shape, status),
    CONSTRAINT ck_print_product_types_code CHECK (code ~ '^[A-Z][A-Z0-9_]{1,31}$'),
    CONSTRAINT ck_print_product_types_name CHECK (btrim(name) <> '' AND name = btrim(name)),
    CONSTRAINT ck_print_product_types_shape CHECK (shape IN ('CUP', 'BAG')),
    CONSTRAINT ck_print_product_types_status CHECK (status IN ('ACTIVE', 'INACTIVE'))
);
CREATE UNIQUE INDEX uk_print_product_types_name ON product.print_product_types (lower(name));

-- Changing the shape would make every cell declared for a cup wrong.
CREATE TRIGGER tg_print_product_types_frozen BEFORE UPDATE ON product.print_product_types
    FOR EACH ROW EXECUTE FUNCTION platform.forbid_update_of('code', 'shape');

COMMENT ON TABLE product.print_product_types IS 'Design-3d-print plan §3.2: a kind of product for the print rules (a PET plastic cup). A template''s model joins the ACTIVE type of its shape and material, unless its variant was put in a type by hand. Never deleted: INACTIVE. Code and shape never change.';
COMMENT ON COLUMN product.print_product_types.shape IS 'CUP or BAG: product.print_shape_of(model_params_json->>''kind'').';

CREATE TABLE product.print_product_type_materials (
    print_product_type_id uuid                  NOT NULL,
    shape                 character varying(8)  NOT NULL,
    type_status           character varying(16) NOT NULL,
    material              character varying(32) NOT NULL,
    CONSTRAINT pk_print_product_type_materials PRIMARY KEY (print_product_type_id, material),
    CONSTRAINT ck_print_product_type_materials_material CHECK (material ~ '^[a-z0-9]+(-[a-z0-9]+)*$'),
    CONSTRAINT fk_print_product_type_materials_type FOREIGN KEY (print_product_type_id, shape, type_status)
        REFERENCES product.print_product_types (id, shape, status) ON UPDATE CASCADE ON DELETE CASCADE
);
-- One ACTIVE type per (shape, material): the automatic match is never ambiguous. Also the index of that match.
CREATE UNIQUE INDEX uk_print_product_type_materials_active ON product.print_product_type_materials (shape, material)
    WHERE type_status = 'ACTIVE';

COMMENT ON TABLE product.print_product_type_materials IS 'The model materials a print product type takes by itself. shape and type_status are the type''s, kept true by the composite foreign key (ON UPDATE CASCADE); uk_print_product_type_materials_active allows one ACTIVE type per (shape, material). Value rows of the type, written with its version.';
COMMENT ON COLUMN product.print_product_type_materials.material IS 'A model material code (paper-white, pet-clear); which codes exist per shape is the code''s list (PrintConfigRules), the database checks the format.';

-- 3. The matrix: method x type x layout --------------------------------------------------------------------------

CREATE TABLE product.print_method_rules (
    id                    uuid                     NOT NULL,
    print_method_id       uuid                     NOT NULL,
    print_product_type_id uuid                     NOT NULL,
    shape                 character varying(8)     NOT NULL,
    print_layout          character varying(16)    NOT NULL,
    max_colours           smallint,
    frame_width_mm        numeric(10,2),
    frame_height_mm       numeric(10,2),
    seam_mode             character varying(8),
    seam_gap_mm           numeric(10,2),
    safe_top_mm           numeric(10,2)            DEFAULT 0 NOT NULL,
    safe_bottom_mm        numeric(10,2)            DEFAULT 0 NOT NULL,
    safe_side_mm          numeric(10,2)            DEFAULT 0 NOT NULL,
    bleed_mm              numeric(10,2)            DEFAULT 0 NOT NULL,
    version               bigint                   DEFAULT 0 NOT NULL,
    created_at            timestamp with time zone DEFAULT now() NOT NULL,
    created_by            character varying(100),
    last_modified_at      timestamp with time zone,
    last_modified_by      character varying(100),
    CONSTRAINT pk_print_method_rules PRIMARY KEY (id),
    CONSTRAINT uk_print_method_rules_cell UNIQUE (print_method_id, print_product_type_id, print_layout),
    CONSTRAINT ck_print_method_rules_layout CHECK (print_layout IN ('ONE_SIDE', 'TWO_SIDES', 'FULL_WRAP')),
    CONSTRAINT ck_print_method_rules_max_colours CHECK (max_colours IS NULL OR max_colours BETWEEN 1 AND 12),
    -- A cup printed on one or two sides prints in frames of a declared width; a bag has no frame.
    CONSTRAINT ck_print_method_rules_frame CHECK (
        ((shape = 'CUP' AND print_layout IN ('ONE_SIDE', 'TWO_SIDES')) = (frame_width_mm IS NOT NULL))
        AND (frame_height_mm IS NULL OR shape = 'CUP')
        AND (frame_width_mm IS NULL OR frame_width_mm > 0)
        AND (frame_height_mm IS NULL OR frame_height_mm > 0)),
    -- No size is above 2000 mm, as no template's measure is (PrintRules.MAX_MM, PrintConfigRules).
    CONSTRAINT ck_print_method_rules_max_size CHECK (
        COALESCE(frame_width_mm, 0) <= 2000 AND COALESCE(frame_height_mm, 0) <= 2000
        AND COALESCE(seam_gap_mm, 0) <= 2000 AND safe_top_mm <= 2000 AND safe_bottom_mm <= 2000
        AND safe_side_mm <= 2000 AND bleed_mm <= 2000),
    -- A cup printed all round meets itself at a seam: a gap, an overlap or a glued flap. Nothing else has one.
    CONSTRAINT ck_print_method_rules_seam CHECK (
        ((shape = 'CUP' AND print_layout = 'FULL_WRAP') = (seam_mode IS NOT NULL))
        AND ((seam_mode IS NULL) = (seam_gap_mm IS NULL))
        AND (seam_mode IS NULL OR seam_mode IN ('GAP', 'OVERLAP', 'GLUE'))
        AND (seam_gap_mm IS NULL OR seam_gap_mm >= 0)
        AND (seam_mode IS DISTINCT FROM 'GAP' OR seam_gap_mm > 0)),
    CONSTRAINT ck_print_method_rules_safe CHECK (safe_top_mm >= 0 AND safe_bottom_mm >= 0 AND safe_side_mm >= 0
                                                 AND bleed_mm >= 0),
    -- The cell is part of the method's aggregate, as a print area is its template's.
    CONSTRAINT fk_print_method_rules_method FOREIGN KEY (print_method_id) REFERENCES product.print_methods (id)
        ON DELETE CASCADE,
    CONSTRAINT fk_print_method_rules_type FOREIGN KEY (print_product_type_id, shape)
        REFERENCES product.print_product_types (id, shape) ON DELETE RESTRICT
);
-- The effective rule of a template reads the cells of its type; the admin's "product types" tab too.
CREATE INDEX ix_print_method_rules_type ON product.print_method_rules (print_product_type_id, print_layout);

COMMENT ON TABLE product.print_method_rules IS 'Design-3d-print plan §3.2: the matrix cell - method M prints on type T in layout L, with its geometry. No row = not allowed. NULL max_colours = the method''s.';
COMMENT ON COLUMN product.print_method_rules.shape IS 'The type''s shape, copied through fk_print_method_rules_type so the geometry checks can see it.';
COMMENT ON COLUMN product.print_method_rules.frame_height_mm IS 'Cups only; NULL = as tall as the printable band measured on the model.';
COMMENT ON COLUMN product.print_method_rules.seam_gap_mm IS 'With seam_mode: the gap left (GAP, above 0), the overlap or the glued flap width.';
COMMENT ON COLUMN product.print_method_rules.bleed_mm IS 'Bleed around the print area (owner decision N2, 2026-12-14); 0 = none.';

-- 4. A variant's exceptions --------------------------------------------------------------------------------------

CREATE TABLE product.print_variant_rules (
    id               uuid                     NOT NULL,
    variant_id       uuid                     NOT NULL,
    print_method_id  uuid                     NOT NULL,
    print_layout     character varying(16)    NOT NULL,
    allowed          boolean                  NOT NULL,
    max_colours      smallint,
    frame_width_mm   numeric(10,2),
    frame_height_mm  numeric(10,2),
    seam_mode        character varying(8),
    seam_gap_mm      numeric(10,2),
    safe_top_mm      numeric(10,2),
    safe_bottom_mm   numeric(10,2),
    safe_side_mm     numeric(10,2),
    bleed_mm         numeric(10,2),
    reason           character varying(200)   NOT NULL,
    version          bigint                   DEFAULT 0 NOT NULL,
    created_at       timestamp with time zone DEFAULT now() NOT NULL,
    created_by       character varying(100),
    last_modified_at timestamp with time zone,
    last_modified_by character varying(100),
    CONSTRAINT pk_print_variant_rules PRIMARY KEY (id),
    CONSTRAINT uk_print_variant_rules_cell UNIQUE (variant_id, print_method_id, print_layout),
    CONSTRAINT ck_print_variant_rules_layout CHECK (print_layout IN ('ONE_SIDE', 'TWO_SIDES', 'FULL_WRAP')),
    -- Switching a cell off overrides nothing.
    CONSTRAINT ck_print_variant_rules_off CHECK (allowed OR (max_colours IS NULL AND frame_width_mm IS NULL
        AND frame_height_mm IS NULL AND seam_mode IS NULL AND seam_gap_mm IS NULL AND safe_top_mm IS NULL
        AND safe_bottom_mm IS NULL AND safe_side_mm IS NULL AND bleed_mm IS NULL)),
    CONSTRAINT ck_print_variant_rules_values CHECK (
        (max_colours IS NULL OR max_colours BETWEEN 1 AND 12)
        AND (frame_width_mm IS NULL OR frame_width_mm > 0)
        AND (frame_height_mm IS NULL OR frame_height_mm > 0)
        AND (seam_mode IS NULL OR seam_mode IN ('GAP', 'OVERLAP', 'GLUE'))
        AND (seam_mode IS NULL OR seam_gap_mm IS NOT NULL)
        AND (seam_gap_mm IS NULL OR seam_gap_mm >= 0)
        AND (seam_mode IS DISTINCT FROM 'GAP' OR seam_gap_mm > 0)
        AND (safe_top_mm IS NULL OR safe_top_mm >= 0)
        AND (safe_bottom_mm IS NULL OR safe_bottom_mm >= 0)
        AND (safe_side_mm IS NULL OR safe_side_mm >= 0)
        AND (bleed_mm IS NULL OR bleed_mm >= 0)
        -- No size is above 2000 mm (PrintRules.MAX_MM).
        AND COALESCE(frame_width_mm, 0) <= 2000 AND COALESCE(frame_height_mm, 0) <= 2000
        AND COALESCE(seam_gap_mm, 0) <= 2000 AND COALESCE(safe_top_mm, 0) <= 2000
        AND COALESCE(safe_bottom_mm, 0) <= 2000 AND COALESCE(safe_side_mm, 0) <= 2000
        AND COALESCE(bleed_mm, 0) <= 2000),
    CONSTRAINT ck_print_variant_rules_reason CHECK (btrim(reason) <> '' AND reason = btrim(reason)),
    CONSTRAINT fk_print_variant_rules_variant FOREIGN KEY (variant_id) REFERENCES product.variants (id)
        ON DELETE CASCADE,
    CONSTRAINT fk_print_variant_rules_method FOREIGN KEY (print_method_id) REFERENCES product.print_methods (id)
        ON DELETE RESTRICT
);
CREATE INDEX ix_print_variant_rules_method ON product.print_variant_rules (print_method_id, print_layout);

COMMENT ON TABLE product.print_variant_rules IS 'Design-3d-print plan §3.2: a catalogue variant''s exception to the matrix - allowed = false switches a cell off, true switches one on or overrides its values (NULL = the cell''s). Whether a switched-on cell has the geometry its shape needs depends on the variant''s type, which may change: the effective rule drops an incomplete one and reports it (INCOMPLETE).';

-- 5. A variant put in a type by hand -----------------------------------------------------------------------------

CREATE TABLE product.print_variant_types (
    id                    uuid                     NOT NULL,
    variant_id            uuid                     NOT NULL,
    print_product_type_id uuid                     NOT NULL,
    version               bigint                   DEFAULT 0 NOT NULL,
    created_at            timestamp with time zone DEFAULT now() NOT NULL,
    created_by            character varying(100),
    last_modified_at      timestamp with time zone,
    last_modified_by      character varying(100),
    CONSTRAINT pk_print_variant_types PRIMARY KEY (id),
    CONSTRAINT uk_print_variant_types_variant UNIQUE (variant_id),
    CONSTRAINT fk_print_variant_types_variant FOREIGN KEY (variant_id) REFERENCES product.variants (id)
        ON DELETE CASCADE,
    CONSTRAINT fk_print_variant_types_type FOREIGN KEY (print_product_type_id)
        REFERENCES product.print_product_types (id) ON DELETE RESTRICT
);
CREATE INDEX ix_print_variant_types_type ON product.print_variant_types (print_product_type_id);

COMMENT ON TABLE product.print_variant_types IS 'Design-3d-print plan §10 V3: a catalogue variant put in a print product type by hand. A row is the manual choice; no row is the automatic match by the model''s shape and material. On the variant, not the template, so a new template of the variant keeps it. An INACTIVE type gives no print option even when chosen by hand.';

-- The manual type and the variant's templates agree on the shape. The invariant spans three tables, so it is a
-- trigger on the two that can break it; both take the variant's lock first, so a type and a template written at the
-- same time by two transactions are serialised and the second one sees the first.
CREATE FUNCTION product.check_print_variant_type_shape() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    type_code  character varying;
    type_shape character varying;
BEGIN
    PERFORM pg_advisory_xact_lock(hashtextextended('print-variant-shape:' || NEW.variant_id, 0));
    SELECT pt.code, pt.shape INTO type_code, type_shape
      FROM product.print_variant_types vt
      JOIN product.print_product_types pt ON pt.id = vt.print_product_type_id
     WHERE vt.variant_id = NEW.variant_id;
    IF NOT FOUND THEN
        RETURN NULL;
    END IF;
    IF EXISTS (SELECT 1 FROM product.customization_templates ct
                WHERE ct.variant_id = NEW.variant_id
                  AND ct.model_params_json IS NOT NULL
                  AND product.print_shape_of(ct.model_params_json ->> 'kind') IS DISTINCT FROM type_shape) THEN
        RAISE EXCEPTION 'variant %: it is put in print product type % (%), and a template of it has a model of another shape',
            NEW.variant_id, type_code, type_shape
            USING ERRCODE = 'check_violation', CONSTRAINT = 'tg_print_variant_types_shape';
    END IF;
    RETURN NULL;
END
$$;

COMMENT ON FUNCTION product.check_print_variant_type_shape() IS 'AFTER trigger on print_variant_types and customization_templates: a variant put by hand in a print product type has no template whose model is of another shape. Under the advisory lock print-variant-shape:<variant_id>.';

CREATE TRIGGER tg_print_variant_types_shape AFTER INSERT OR UPDATE OF variant_id, print_product_type_id
    ON product.print_variant_types FOR EACH ROW EXECUTE FUNCTION product.check_print_variant_type_shape();

CREATE TRIGGER tg_customization_templates_print_shape AFTER INSERT OR UPDATE OF variant_id, model_params_json
    ON product.customization_templates FOR EACH ROW EXECUTE FUNCTION product.check_print_variant_type_shape();

-- 6. The history of the five tiers -------------------------------------------------------------------------------

CREATE TABLE product.print_rule_changes (
    id                    uuid                     NOT NULL,
    change_set_id         uuid                     NOT NULL,
    tier                  character varying(16)    NOT NULL,
    action                character varying(8)     NOT NULL,
    print_method_id       uuid,
    print_product_type_id uuid,
    variant_id            uuid,
    print_layout          character varying(16),
    before                jsonb,
    after                 jsonb,
    reason                character varying(500),
    changed_by            uuid                     NOT NULL,
    changed_at            timestamp with time zone NOT NULL,
    created_at            timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT pk_print_rule_changes PRIMARY KEY (id),
    CONSTRAINT ck_print_rule_changes_tier CHECK (tier IN ('METHOD', 'PRODUCT_TYPE', 'MATRIX_CELL', 'VARIANT_RULE',
                                                          'VARIANT_TYPE')),
    CONSTRAINT ck_print_rule_changes_action CHECK (action IN ('CREATE', 'UPDATE', 'DELETE')),
    -- Each tier names exactly what identifies its row; no key to the row, so a removed row keeps its history.
    CONSTRAINT ck_print_rule_changes_subject CHECK (
        (tier = 'METHOD' AND print_method_id IS NOT NULL AND print_product_type_id IS NULL AND variant_id IS NULL
            AND print_layout IS NULL)
        OR (tier = 'PRODUCT_TYPE' AND print_product_type_id IS NOT NULL AND print_method_id IS NULL
            AND variant_id IS NULL AND print_layout IS NULL)
        OR (tier = 'MATRIX_CELL' AND print_method_id IS NOT NULL AND print_product_type_id IS NOT NULL
            AND print_layout IS NOT NULL AND variant_id IS NULL)
        OR (tier = 'VARIANT_RULE' AND variant_id IS NOT NULL AND print_method_id IS NOT NULL
            AND print_layout IS NOT NULL AND print_product_type_id IS NULL)
        OR (tier = 'VARIANT_TYPE' AND variant_id IS NOT NULL AND print_method_id IS NULL
            AND print_product_type_id IS NULL AND print_layout IS NULL)),
    CONSTRAINT ck_print_rule_changes_layout CHECK (print_layout IS NULL
                                                   OR print_layout IN ('ONE_SIDE', 'TWO_SIDES', 'FULL_WRAP')),
    CONSTRAINT ck_print_rule_changes_shape CHECK (
        (action = 'CREATE' AND before IS NULL AND after IS NOT NULL)
        OR (action = 'DELETE' AND before IS NOT NULL AND after IS NULL)
        OR (action = 'UPDATE' AND before IS NOT NULL AND after IS NOT NULL AND before <> after)),
    CONSTRAINT ck_print_rule_changes_json CHECK ((before IS NULL OR jsonb_typeof(before) = 'object')
                                                 AND (after IS NULL OR jsonb_typeof(after) = 'object')),
    CONSTRAINT ck_print_rule_changes_reason CHECK (reason IS NULL OR btrim(reason) <> ''),
    CONSTRAINT fk_print_rule_changes_by FOREIGN KEY (changed_by) REFERENCES identity.app_user (id)
);
-- The history tab: a ledger keeps its own order (newest first), not the list default.
CREATE INDEX ix_print_rule_changes_at ON product.print_rule_changes (changed_at DESC, id DESC);
-- One method's history, its cells and exceptions included.
CREATE INDEX ix_print_rule_changes_method ON product.print_rule_changes (print_method_id, changed_at DESC)
    WHERE print_method_id IS NOT NULL;
-- "Look a variant up".
CREATE INDEX ix_print_rule_changes_variant ON product.print_rule_changes (variant_id, changed_at DESC)
    WHERE variant_id IS NOT NULL;

CREATE TRIGGER tg_print_rule_changes_append_only BEFORE UPDATE OR DELETE ON product.print_rule_changes
    FOR EACH ROW EXECUTE FUNCTION platform.append_only();

COMMENT ON TABLE product.print_rule_changes IS 'Design-3d-print plan §3.3: every create, change and removal of a print method, product type, matrix cell, variant exception or manual variant type, with who, when and the row before and after (camelCase keys, as the API). change_set_id groups the rows of one save. No key to the row. Append-only.';
