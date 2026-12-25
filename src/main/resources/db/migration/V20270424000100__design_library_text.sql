-- =============================================================================
-- Text templates of the design library (kltn-docs 12 §4.13 steps 48-49, BR-28, chốt lại 2026-12-24). Module: design.
--
-- A template is a cluster of parts, each one run of text in one format, composed in the back office: there is no file
-- behind it, so it has a table of its own beside design_library_item and shares the groups.
--
--   parts        [{content, fontCode, sizePt, bold, italic, align, letterSpacingEm, lineHeight, slot, outline, xMm,
--                yMm}] in paint order, checked by the server (TextTemplateRules). The origin is the cluster's centre;
--                xMm is the edge the part is aligned to, yMm its middle.
--   colours      ["#RRGGBB"], one a slot, 1 to 6, each used; colour_count is its length, for the list and the studio.
--   font_codes   the fonts its parts use, for the list's filter; sorted, no code twice.
--   status       INACTIVE until someone shows it.
--
-- The five groups are seeded; the templates are not - they are added through the page like any other item.
-- =============================================================================

ALTER TABLE design.design_library_group DROP CONSTRAINT ck_design_library_group_kind;
ALTER TABLE design.design_library_group ADD CONSTRAINT ck_design_library_group_kind
    CHECK (kind IN ('BACKGROUND', 'ELEMENT', 'TEXT'));

CREATE TABLE design.design_library_text (
    id               uuid                     NOT NULL,
    -- Only for the composite key: a text is listed under a group of texts.
    kind             character varying(16)    NOT NULL,
    group_id         uuid                     NOT NULL,
    name             character varying(100)   NOT NULL,
    parts            jsonb                    NOT NULL,
    colours          jsonb                    NOT NULL,
    colour_count     integer                  NOT NULL,
    font_codes       text[]                   NOT NULL,
    status           character varying(16)    NOT NULL,
    sort_order       integer                  NOT NULL,
    version          bigint                   NOT NULL,
    created_at       timestamp with time zone NOT NULL,
    created_by       character varying(100),
    last_modified_at timestamp with time zone,
    last_modified_by character varying(100),
    CONSTRAINT pk_design_library_text PRIMARY KEY (id),
    CONSTRAINT fk_design_library_text_group FOREIGN KEY (group_id, kind)
        REFERENCES design.design_library_group (id, kind),
    CONSTRAINT ck_design_library_text_kind CHECK (kind = 'TEXT'),
    CONSTRAINT ck_design_library_text_status CHECK (status IN ('ACTIVE', 'INACTIVE')),
    CONSTRAINT ck_design_library_text_name CHECK (btrim(name) <> ''),
    -- CASE, not AND: jsonb_array_length raises on anything but an array, and AND promises no order.
    CONSTRAINT ck_design_library_text_parts CHECK (
        CASE WHEN jsonb_typeof(parts) = 'array' THEN jsonb_array_length(parts) BETWEEN 1 AND 40 ELSE FALSE END),
    CONSTRAINT ck_design_library_text_colours CHECK (colour_count BETWEEN 1 AND 6
        AND CASE WHEN jsonb_typeof(colours) = 'array' THEN jsonb_array_length(colours) = colour_count ELSE FALSE END),
    CONSTRAINT ck_design_library_text_fonts CHECK (cardinality(font_codes) >= 1)
);

CREATE UNIQUE INDEX uk_design_library_text_name ON design.design_library_text (lower(name));
CREATE INDEX ix_design_library_text_group ON design.design_library_text (group_id, kind);

INSERT INTO design.design_library_group (id, kind, name, sort_order, version, created_at, created_by)
SELECT gen_random_uuid(), 'TEXT', g.name, g.sort_order, 0, NOW(), 'flyway'
  FROM (VALUES ('Lời chào và cảm ơn', 10),
               ('Cà phê và trà', 20),
               ('Lễ Tết và Giáng sinh', 30),
               ('Khuyến mãi', 40),
               ('Tên quán và khẩu hiệu', 50)) AS g (name, sort_order);
