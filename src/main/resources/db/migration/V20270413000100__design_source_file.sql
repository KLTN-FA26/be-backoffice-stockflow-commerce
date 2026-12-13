-- =============================================================================
-- A design's source files (design and print plan 2026-12-12, task 4.3; data design c15 and the source_files column
-- of c12; KE-HOACH §10 V22). Module: design.
--
-- A customer attaches the vector original of their artwork - Illustrator (AI), PDF, EPS, SVG or CorelDRAW (CDR) - to
-- a design of their own while it is a draft. The file is stored as uploaded, never parsed beyond its signature, never
-- re-rendered and never shown in a page: staff and the producer download it to separate colours from the original
-- logo. The image the customer places on the template is still a design_asset; asset_id may name the one drawn from
-- this file (an SVG turned into a PNG in the browser), in the same design (the composite key, as c14).
--
-- format is what the file is, judged by its extension and its first bytes together; content_type is the type the
-- server assigns to that format - the browser's own guess is not kept (a .cdr arrives as application/octet-stream or
-- nothing on most machines, a .ai as application/postscript, application/pdf or application/illustrator). The pair
-- is fixed (ck_design_source_file_type). AI keeps a type of its own, application/illustrator, so its download is saved
-- as .ai: an Illustrator file is a PDF or a PostScript file inside, and either type would rename it.
--
-- Rows are append-only, as design_asset's: a draft's file is never removed, a revision and a clone get their source's
-- files under the same ids (an insert, as copyAssets does), and an approval freezes the list into
-- design_snapshot.source_files. Only a DRAFT takes a new file (tg_design_source_file_draft), as only a draft takes an
-- image (kltn-docs 12 BR-07, BR-08).
--
-- ADD COLUMN with a constant default fills existing snapshots without an UPDATE, so immutable_design_snapshot does not
-- fire; a snapshot of the staff workflow (no layout) freezes no source file.
-- =============================================================================

CREATE TABLE design.design_source_file (
    draft_id      uuid                     NOT NULL,
    id            uuid                     NOT NULL,
    asset_id      uuid,
    format        character varying(8)     NOT NULL,
    storage_key   character varying(500)   NOT NULL,
    original_name character varying(255)   NOT NULL,
    content_type  character varying(100)   NOT NULL,
    size_bytes    bigint                   NOT NULL,
    checksum      character varying(64)    NOT NULL,
    upload_key    character varying(300),
    created_at    timestamp with time zone NOT NULL,
    created_by    character varying(100),
    CONSTRAINT pk_design_source_file PRIMARY KEY (draft_id, id),
    CONSTRAINT fk_design_source_file_draft FOREIGN KEY (draft_id) REFERENCES design.design_draft (id),
    CONSTRAINT fk_design_source_file_asset FOREIGN KEY (draft_id, asset_id)
        REFERENCES design.design_asset (draft_id, id),
    CONSTRAINT ck_design_source_file_format CHECK (format IN ('AI', 'PDF', 'EPS', 'SVG', 'CDR')),
    CONSTRAINT ck_design_source_file_type CHECK ((format, content_type) IN (
        ('AI', 'application/illustrator'), ('PDF', 'application/pdf'), ('EPS', 'application/postscript'),
        ('SVG', 'image/svg+xml'), ('CDR', 'application/vnd.corel-draw'))),
    CONSTRAINT ck_design_source_file_key CHECK (storage_key LIKE 'design-sources/%'),
    CONSTRAINT ck_design_source_file_size CHECK (size_bytes > 0 AND size_bytes <= 52428800),
    CONSTRAINT ck_design_source_file_checksum CHECK (checksum ~ '^[0-9a-f]{64}$'),
    CONSTRAINT ck_design_source_file_name CHECK (btrim(original_name) <> '')
);

-- A retry of an upload is answered with the file it made (as uk_design_asset_upload_key).
CREATE UNIQUE INDEX uk_design_source_file_upload_key ON design.design_source_file (draft_id, upload_key)
    WHERE upload_key IS NOT NULL;
-- The orphaned-file sweep's lookup. Not unique, as design_asset's is not: a revision and a clone share their source's
-- stored files under the same ids (data design c15 asked for a unique key, which copying cannot keep).
CREATE INDEX ix_design_source_file_storage_key ON design.design_source_file (storage_key);
-- fk_design_source_file_asset, from the image's side.
CREATE INDEX ix_design_source_file_asset ON design.design_source_file (draft_id, asset_id)
    WHERE asset_id IS NOT NULL;

CREATE TRIGGER tg_design_source_file_append_only BEFORE DELETE OR UPDATE ON design.design_source_file
    FOR EACH ROW EXECUTE FUNCTION platform.append_only();

-- Only a draft takes a new source file; the service checks it under the draft's row lock, this states it again.
CREATE FUNCTION design.check_design_source_file_draft() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM design.design_draft WHERE id = NEW.draft_id AND status = 'DRAFT') THEN
        RAISE EXCEPTION 'design %: only a draft takes a source file', NEW.draft_id USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER tg_design_source_file_draft BEFORE INSERT ON design.design_source_file
    FOR EACH ROW EXECUTE FUNCTION design.check_design_source_file_draft();

ALTER TABLE design.design_snapshot ADD COLUMN source_files jsonb DEFAULT '[]'::jsonb NOT NULL;

ALTER TABLE design.design_snapshot ADD CONSTRAINT ck_design_snapshot_source_files
    CHECK (jsonb_typeof(source_files) = 'array' AND (document IS NOT NULL OR source_files = '[]'::jsonb));
