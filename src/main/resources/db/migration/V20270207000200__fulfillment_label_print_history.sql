-- LC-IN-0212 / LC-REPRINT: every print of a carton's shipping label is kept - the first one, each reprint with its
-- reason, and (once, from the day this shipped) the label of a carton that was already labelled the old way. The carton
-- row holds only the current label; this is what was printed before it, who printed it and why (08 BR-08).

CREATE TABLE fulfillment.package_label_print (
    id uuid NOT NULL,
    package_id uuid NOT NULL,
    label_code character varying(48) NOT NULL,
    label_version integer NOT NULL,
    printed_at timestamp with time zone NOT NULL,
    printed_by uuid,
    kind character varying(24) NOT NULL,
    reason character varying(16),
    version bigint DEFAULT 0 NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    created_by character varying(100),
    last_modified_at timestamp with time zone,
    last_modified_by character varying(100),
    CONSTRAINT pk_package_label_print PRIMARY KEY (id),
    CONSTRAINT uk_package_label_print_version UNIQUE (package_id, label_version),
    CONSTRAINT fk_package_label_print_package FOREIGN KEY (package_id) REFERENCES fulfillment.package(id)
        ON DELETE RESTRICT,
    CONSTRAINT fk_package_label_print_printed_by FOREIGN KEY (printed_by) REFERENCES identity.app_user(id),
    CONSTRAINT ck_package_label_print_version CHECK (label_version >= 1),
    CONSTRAINT ck_package_label_print_kind CHECK (kind IN ('FIRST', 'REPRINT', 'LEGACY_MIGRATION')),
    CONSTRAINT ck_package_label_print_reason CHECK (
        reason IS NULL OR (kind = 'REPRINT' AND reason IN ('TORN', 'LOST', 'UNREADABLE', 'SPEC_CHANGED', 'OTHER')))
);

CREATE INDEX ix_package_label_print_code ON fulfillment.package_label_print (label_code);

COMMENT ON TABLE fulfillment.package_label_print IS 'LC-REPRINT: one row per printed version of a shipping carton''s label, with who printed it and, for a reprint, why';

-- The label each carton already has, so that its history starts at the version it is on now.
INSERT INTO fulfillment.package_label_print (id, package_id, label_code, label_version, printed_at, printed_by, kind)
SELECT gen_random_uuid(), p.id, p.label_code, p.label_version, COALESCE(p.labeled_at, now()), p.labeled_by,
       'LEGACY_MIGRATION'
  FROM fulfillment.package p
 WHERE p.pick_line_id IS NOT NULL AND p.label_version > 0;
