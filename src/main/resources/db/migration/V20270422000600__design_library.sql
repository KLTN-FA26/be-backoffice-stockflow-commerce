-- =============================================================================
-- The design library (kltn-docs 12 §4.13, BR-27, chốt lại 2026-12-23): the repeating backgrounds and the elements a
-- customer places in the studio, kept by the Sales Manager in the back office. Module: design.
--
-- An item is added as an SVG file. The file itself stays in the object store (source_key, prefix design-library/); the
-- row keeps what the studio paints: outlines and colours, read from the file by the server (SvgDrawingReader), never
-- sent by the browser.
--
-- An item is the original, a design holds a copy: placing an item copies its outlines into the design's document, so
-- an item is edited, given another file or deleted freely, and nothing here is referenced from a design.
--
--   drawing_key   SHA-256 of the outlines; names them in a design's document. Not unique: two items may share a drawing.
--   width/height  the drawing's frame, its longer side 1000. shapes: [{slot, rule, d}] in paint order.
--   colours       ["#RRGGBB"], one a slot, 1 to 4; colour_count is its length, for the list's filter and sort.
--   status        INACTIVE until someone shows it: a file is looked at before customers see it.
--
-- Groups are rows, not an enum: they are renamed, ordered and added on the same page. The thirteen the owner approved
-- (2026-12-23) are seeded; the items are not - they are uploaded through the page like any other.
-- =============================================================================

CREATE TABLE design.design_library_group (
    id               uuid                     NOT NULL,
    kind             character varying(16)    NOT NULL,
    name             character varying(60)    NOT NULL,
    sort_order       integer                  NOT NULL,
    version          bigint                   NOT NULL,
    created_at       timestamp with time zone NOT NULL,
    created_by       character varying(100),
    last_modified_at timestamp with time zone,
    last_modified_by character varying(100),
    CONSTRAINT pk_design_library_group PRIMARY KEY (id),
    CONSTRAINT uk_design_library_group_kind UNIQUE (id, kind),
    CONSTRAINT ck_design_library_group_kind CHECK (kind IN ('BACKGROUND', 'ELEMENT')),
    CONSTRAINT ck_design_library_group_name CHECK (btrim(name) <> '')
);

CREATE UNIQUE INDEX uk_design_library_group_name ON design.design_library_group (kind, lower(name));

CREATE TABLE design.design_library_item (
    id               uuid                     NOT NULL,
    kind             character varying(16)    NOT NULL,
    group_id         uuid                     NOT NULL,
    name             character varying(100)   NOT NULL,
    drawing_key      character varying(64)    NOT NULL,
    width            double precision         NOT NULL,
    height           double precision         NOT NULL,
    shapes           jsonb                    NOT NULL,
    colours          jsonb                    NOT NULL,
    colour_count     integer                  NOT NULL,
    source_key       character varying(500)   NOT NULL,
    source_name      character varying(255)   NOT NULL,
    source_size      bigint                   NOT NULL,
    source_sha256    character varying(64)    NOT NULL,
    status           character varying(16)    NOT NULL,
    sort_order       integer                  NOT NULL,
    version          bigint                   NOT NULL,
    created_at       timestamp with time zone NOT NULL,
    created_by       character varying(100),
    last_modified_at timestamp with time zone,
    last_modified_by character varying(100),
    CONSTRAINT pk_design_library_item PRIMARY KEY (id),
    -- The composite key keeps an element out of a background's group.
    CONSTRAINT fk_design_library_item_group FOREIGN KEY (group_id, kind)
        REFERENCES design.design_library_group (id, kind),
    CONSTRAINT uk_design_library_item_source UNIQUE (source_key),
    CONSTRAINT ck_design_library_item_kind CHECK (kind IN ('BACKGROUND', 'ELEMENT')),
    CONSTRAINT ck_design_library_item_status CHECK (status IN ('ACTIVE', 'INACTIVE')),
    CONSTRAINT ck_design_library_item_name CHECK (btrim(name) <> ''),
    CONSTRAINT ck_design_library_item_drawing CHECK (drawing_key ~ '^[0-9a-f]{64}$'),
    CONSTRAINT ck_design_library_item_frame CHECK (width > 0 AND width <= 1000 AND height > 0 AND height <= 1000),
    CONSTRAINT ck_design_library_item_shapes CHECK (jsonb_typeof(shapes) = 'array' AND shapes <> '[]'::jsonb),
    -- CASE, not AND: jsonb_array_length raises on anything but an array, and AND promises no order.
    CONSTRAINT ck_design_library_item_colours CHECK (colour_count BETWEEN 1 AND 4
        AND CASE WHEN jsonb_typeof(colours) = 'array' THEN jsonb_array_length(colours) = colour_count ELSE FALSE END),
    CONSTRAINT ck_design_library_item_source_key CHECK (source_key LIKE 'design-library/%'),
    CONSTRAINT ck_design_library_item_source_size CHECK (source_size > 0 AND source_size <= 1048576),
    CONSTRAINT ck_design_library_item_source_sha256 CHECK (source_sha256 ~ '^[0-9a-f]{64}$')
);

CREATE UNIQUE INDEX uk_design_library_item_name ON design.design_library_item (kind, lower(name));
CREATE INDEX ix_design_library_item_group ON design.design_library_item (group_id, kind);

INSERT INTO design.design_library_group (id, kind, name, sort_order, version, created_at, created_by)
SELECT gen_random_uuid(), g.kind, g.name, g.sort_order, 0, NOW(), 'flyway'
  FROM (VALUES ('BACKGROUND', 'Hình học', 10),
               ('BACKGROUND', 'Sóng và kẻ', 20),
               ('BACKGROUND', 'Lá và hoa', 30),
               ('BACKGROUND', 'Cà phê và trà', 40),
               ('BACKGROUND', 'Trái cây', 50),
               ('BACKGROUND', 'Lễ Tết và Giáng sinh', 60),
               ('ELEMENT', 'Hình cơ bản', 10),
               ('ELEMENT', 'Khung và nhãn', 20),
               ('ELEMENT', 'Mũi tên', 30),
               ('ELEMENT', 'Đồ uống và bánh', 40),
               ('ELEMENT', 'Lá và hoa', 50),
               ('ELEMENT', 'Biểu tượng liên hệ', 60),
               ('ELEMENT', 'Môi trường', 70)) AS g (kind, name, sort_order);
