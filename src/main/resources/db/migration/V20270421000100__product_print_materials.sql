-- =============================================================================
-- Print materials as data (product owner, 2026-12-20): the materials a print product type takes and a template's
-- model is made of were a list in the code (PrintConfigRules), so a new material meant a release of three
-- applications. They are rows now, managed by the print-method admin like the types.
--
-- A material is the code a 3D model names on its print meshes (stock:<code>), a name, the shape it is for, and its
-- base (tone): WHITE - white is the stock, so white artwork is no ink there (design PrintColours); DARK - a light
-- colour barely shows on it, the studio warns; OTHER - neither (clear plastics: white is an ink). An optional customer
-- note is shown to the customer in the studio, in place of the kraft tint the flat preview used to paint.
--
-- Code and shape never change (a model file and a type's materials name the code); a material is never deleted, it goes
-- INACTIVE: no new model may use it, what already uses it keeps working. Every change is a print_rule_changes row of
-- the new tier MATERIAL.
-- =============================================================================

CREATE TABLE product.print_materials (
    id               uuid                     NOT NULL,
    code             character varying(32)    NOT NULL,
    name             character varying(100)   NOT NULL,
    shape            character varying(8)     NOT NULL,
    tone             character varying(8)     NOT NULL,
    customer_note    character varying(300),
    status           character varying(16)    DEFAULT 'ACTIVE' NOT NULL,
    sort_order       integer                  DEFAULT 0 NOT NULL,
    version          bigint                   DEFAULT 0 NOT NULL,
    created_at       timestamp with time zone DEFAULT now() NOT NULL,
    created_by       character varying(100),
    last_modified_at timestamp with time zone,
    last_modified_by character varying(100),
    CONSTRAINT pk_print_materials PRIMARY KEY (id),
    CONSTRAINT uk_print_materials_code UNIQUE (code),
    -- Target of fk_print_product_type_materials_material: a type takes only materials of its own shape.
    CONSTRAINT uk_print_materials_code_shape UNIQUE (code, shape),
    CONSTRAINT ck_print_materials_code CHECK (code ~ '^[a-z0-9]+(-[a-z0-9]+)*$'),
    CONSTRAINT ck_print_materials_name CHECK (btrim(name) <> '' AND name = btrim(name)),
    CONSTRAINT ck_print_materials_customer_note CHECK (customer_note IS NULL
        OR (btrim(customer_note) <> '' AND customer_note = btrim(customer_note))),
    CONSTRAINT ck_print_materials_shape CHECK (shape IN ('CUP', 'BAG')),
    CONSTRAINT ck_print_materials_tone CHECK (tone IN ('WHITE', 'DARK', 'OTHER')),
    CONSTRAINT ck_print_materials_status CHECK (status IN ('ACTIVE', 'INACTIVE'))
);
CREATE UNIQUE INDEX uk_print_materials_name ON product.print_materials (lower(name));

CREATE TRIGGER tg_print_materials_frozen BEFORE UPDATE ON product.print_materials
    FOR EACH ROW EXECUTE FUNCTION platform.forbid_update_of('code', 'shape');

COMMENT ON TABLE product.print_materials IS 'The materials a 3D model''s print meshes name (stock:<code>) and a print product type takes. Never deleted: INACTIVE (no new model may use it). Code and shape never change.';
COMMENT ON COLUMN product.print_materials.tone IS 'WHITE: white is the stock, white artwork is no ink; DARK: light colours barely show, the studio warns; OTHER: neither.';
COMMENT ON COLUMN product.print_materials.customer_note IS 'Shown to the customer in the studio beside the colour disclaimer; NULL = none.';

-- The six materials the code knew, with the bases its rules gave them (white paper and white kraft left white bare;
-- kraft and brown kraft were warned about light colours).
INSERT INTO product.print_materials (id, code, name, shape, tone, customer_note, sort_order) VALUES
    ('01a29500-0000-7000-8000-000000000001', 'paper-white', 'Giấy trắng', 'CUP', 'WHITE', NULL, 10),
    ('01a29500-0000-7000-8000-000000000002', 'kraft', 'Giấy kraft', 'CUP', 'DARK',
     'Trên giấy kraft, màu in sẽ tối và trầm hơn; màu trắng hoặc rất nhạt có thể không lên rõ.', 20),
    ('01a29500-0000-7000-8000-000000000003', 'pet-clear', 'Nhựa PET trong', 'CUP', 'OTHER', NULL, 30),
    ('01a29500-0000-7000-8000-000000000004', 'pp', 'Nhựa PP', 'CUP', 'OTHER', NULL, 40),
    ('01a29500-0000-7000-8000-000000000005', 'kraft-brown', 'Kraft nâu', 'BAG', 'DARK',
     'Trên giấy kraft nâu, màu in sẽ tối và trầm hơn; màu trắng hoặc rất nhạt có thể không lên rõ.', 50),
    ('01a29500-0000-7000-8000-000000000006', 'kraft-white', 'Kraft trắng', 'BAG', 'WHITE', NULL, 60);

-- A type takes only materials that exist, for its own shape.
ALTER TABLE product.print_product_type_materials
    ADD CONSTRAINT fk_print_product_type_materials_material FOREIGN KEY (material, shape)
        REFERENCES product.print_materials (code, shape);
COMMENT ON COLUMN product.print_product_type_materials.material IS 'A print material code of the type''s shape (product.print_materials).';

-- The history: a sixth tier, MATERIAL, naming its material by id.
ALTER TABLE product.print_rule_changes ADD COLUMN print_material_id uuid;
ALTER TABLE product.print_rule_changes DROP CONSTRAINT ck_print_rule_changes_tier;
ALTER TABLE product.print_rule_changes ADD CONSTRAINT ck_print_rule_changes_tier
    CHECK (tier IN ('METHOD', 'PRODUCT_TYPE', 'MATRIX_CELL', 'VARIANT_RULE', 'VARIANT_TYPE', 'MATERIAL'));
ALTER TABLE product.print_rule_changes DROP CONSTRAINT ck_print_rule_changes_subject;
ALTER TABLE product.print_rule_changes ADD CONSTRAINT ck_print_rule_changes_subject CHECK (
    (tier = 'METHOD' AND print_method_id IS NOT NULL AND print_product_type_id IS NULL AND variant_id IS NULL
        AND print_layout IS NULL AND print_material_id IS NULL)
    OR (tier = 'PRODUCT_TYPE' AND print_product_type_id IS NOT NULL AND print_method_id IS NULL
        AND variant_id IS NULL AND print_layout IS NULL AND print_material_id IS NULL)
    OR (tier = 'MATRIX_CELL' AND print_method_id IS NOT NULL AND print_product_type_id IS NOT NULL
        AND print_layout IS NOT NULL AND variant_id IS NULL AND print_material_id IS NULL)
    OR (tier = 'VARIANT_RULE' AND variant_id IS NOT NULL AND print_method_id IS NOT NULL
        AND print_layout IS NOT NULL AND print_product_type_id IS NULL AND print_material_id IS NULL)
    OR (tier = 'VARIANT_TYPE' AND variant_id IS NOT NULL AND print_method_id IS NULL
        AND print_product_type_id IS NULL AND print_layout IS NULL AND print_material_id IS NULL)
    OR (tier = 'MATERIAL' AND print_material_id IS NOT NULL AND print_method_id IS NULL
        AND print_product_type_id IS NULL AND variant_id IS NULL AND print_layout IS NULL));
COMMENT ON COLUMN product.print_rule_changes.print_material_id IS 'Tier MATERIAL: the print material changed (no key, so the row keeps its history).';
