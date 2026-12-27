-- =============================================================================
-- Finished samples of the design library (kltn-docs 12 §4.13 steps 51-53, BR-30, chốt lại 2026-12-27). Module: design.
--
-- The thirty samples customers start from were code of the storefront; they become rows staff can add to, change, order,
-- hide and delete. The seed is the next migration.
--
-- design_library_sample_drawing   the outlines samples are made of, under what names them (LibraryDrawing.key). Only
--   ever added to: a studio that has a sample open can fetch its drawings whatever became of the sample.
-- design_library_sample           one sample (LibrarySample), checked by the server (LibrarySampleRules).
--   cup_place … bag_place         where it stands for that kind of product, the lowest first; NULL when not offered.
--   colours                       {A, B, C, D: "#RRGGBB"}
--   pieces                        [{role, name, inks, drawingKey, width, height, room} or {role, name, inks, text}];
--                                 the keys point at design_library_sample_drawing.
-- =============================================================================

CREATE TABLE design.design_library_sample_drawing (
    drawing_key  character varying(64)    NOT NULL,
    width        double precision         NOT NULL,
    height       double precision         NOT NULL,
    shapes       jsonb                    NOT NULL,
    colour_count integer                  NOT NULL,
    created_at   timestamp with time zone NOT NULL,
    CONSTRAINT pk_design_library_sample_drawing PRIMARY KEY (drawing_key),
    CONSTRAINT ck_design_library_sample_drawing_key CHECK (drawing_key ~ '^[0-9a-f]{64}$'),
    CONSTRAINT ck_design_library_sample_drawing_frame CHECK (width > 0 AND width <= 1000 AND height > 0 AND height <= 1000),
    CONSTRAINT ck_design_library_sample_drawing_colours CHECK (colour_count BETWEEN 1 AND 4),
    CONSTRAINT ck_design_library_sample_drawing_shapes CHECK (
        CASE WHEN jsonb_typeof(shapes) = 'array' THEN jsonb_array_length(shapes) >= 1 ELSE FALSE END)
);

CREATE TABLE design.design_library_sample (
    id               uuid                     NOT NULL,
    name             character varying(100)   NOT NULL,
    layout           character varying(16)    NOT NULL,
    cup_place        integer,
    bowl_place       integer,
    box_place        integer,
    bag_place        integer,
    colours          jsonb                    NOT NULL,
    face             character varying(16)    NOT NULL,
    name_ink         character varying(8)     NOT NULL,
    line_ink         character varying(8)     NOT NULL,
    label_style      character varying(16),
    label_fill       character varying(8),
    label_line       character varying(8),
    spaced           boolean                  NOT NULL,
    say_small        boolean                  NOT NULL,
    pieces           jsonb                    NOT NULL,
    status           character varying(16)    NOT NULL,
    version          bigint                   NOT NULL,
    created_at       timestamp with time zone NOT NULL,
    created_by       character varying(100),
    last_modified_at timestamp with time zone,
    last_modified_by character varying(100),
    CONSTRAINT pk_design_library_sample PRIMARY KEY (id),
    CONSTRAINT ck_design_library_sample_name CHECK (btrim(name) <> ''),
    CONSTRAINT ck_design_library_sample_layout CHECK (layout IN ('LABEL', 'RING', 'STAND', 'BAND', 'WORDS')),
    CONSTRAINT ck_design_library_sample_status CHECK (status IN ('ACTIVE', 'INACTIVE')),
    CONSTRAINT ck_design_library_sample_places CHECK (num_nonnulls(cup_place, bowl_place, box_place, bag_place) >= 1
        AND coalesce(cup_place, 0) BETWEEN 0 AND 9999 AND coalesce(bowl_place, 0) BETWEEN 0 AND 9999
        AND coalesce(box_place, 0) BETWEEN 0 AND 9999 AND coalesce(bag_place, 0) BETWEEN 0 AND 9999),
    CONSTRAINT ck_design_library_sample_colours CHECK (
        CASE WHEN jsonb_typeof(colours) = 'object' THEN colours ?& ARRAY['A', 'B', 'C', 'D'] ELSE FALSE END),
    CONSTRAINT ck_design_library_sample_face CHECK (face IN ('sans', 'block', 'slab', 'narrow', 'elegant', 'bookish',
                                                             'friendly', 'round', 'brush', 'script')),
    CONSTRAINT ck_design_library_sample_inks CHECK (name_ink IN ('A', 'B', 'C', 'D', 'PAPER')
        AND line_ink IN ('A', 'B', 'C', 'D', 'PAPER')),
    -- A label has all three, anything else none.
    CONSTRAINT ck_design_library_sample_label CHECK (
        num_nonnulls(label_style, label_fill, label_line) = CASE WHEN layout = 'LABEL' THEN 3 ELSE 0 END
        AND coalesce(label_style, 'ROUND') IN ('ROUND', 'PLAQUE')
        AND coalesce(label_fill, 'A') IN ('A', 'B', 'C', 'D', 'PAPER')
        AND coalesce(label_line, 'A') IN ('A', 'B', 'C', 'D', 'PAPER')),
    CONSTRAINT ck_design_library_sample_pieces CHECK (jsonb_typeof(pieces) = 'array')
);

CREATE UNIQUE INDEX uk_design_library_sample_name ON design.design_library_sample (lower(name));
