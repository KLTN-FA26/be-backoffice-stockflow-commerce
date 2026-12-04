-- =============================================================================
-- Carton check by printing, not by scanning (owner decisions XUAT3-KT = innut, XUAT2-KT-BO = nhanbang, 04/12/2026;
-- kltn-docs 08 §4 as changed by SPEC "In thay quet"). The labels of a session print as ONE set - every 100 x 150 mm label
-- and the "print all" sheet in one PDF - and "Da kiem thung" (packing-completion) needs that set printed once and the
-- current version of every carton's label printed. Nobody scans a carton to check it any more, so what the scans used to
-- prove (label_verified_*) is replaced by what the print records:
--
--   * fulfillment.package.label_printed_version / _at / _by: which version of the carton's label was last printed, when
--     and by whom. A reprint raises label_version past label_printed_version, so the carton "needs its label printed
--     again" until it is printed (an address change does the same). NULL: a label never printed.
--   * fulfillment.pack_print_set: one row per print of a session's set (append-only, like tracking_milestone): the
--     session's completion is refused while it has none (PACK_PRINT_SET_NOT_PRINTED).
--
-- No trigger change: check_package_carton() (V20270207000100) already lets a carton go from TO_CHECK straight to LABELED,
-- which is what the completion does now; ck_package_checked / ck_package_labeled keep asking checked_at / checked_by of
-- a LABELED carton, which the completion sets when the carton was never scanned. The scan columns (label_verified_*,
-- legacy_label) stay for history and for the loading scan until that goes.
-- =============================================================================

ALTER TABLE fulfillment.package
    ADD COLUMN label_printed_version integer,
    ADD COLUMN label_printed_at timestamp with time zone,
    ADD COLUMN label_printed_by uuid;

ALTER TABLE fulfillment.package
    ADD CONSTRAINT fk_package_label_printed_by FOREIGN KEY (label_printed_by) REFERENCES identity.app_user(id);

-- Every carton that has a label was printed by the old flow (the web printed the session's labels right after the start),
-- at the version it has now, by whoever issued it, when it was issued - except a label that an address change printed
-- again and nobody has scanned yet: its new version was never printed, so it stays "to print" (what needs_reprint said
-- before: the version a SPEC_CHANGED reprint made and that no scan verified).
UPDATE fulfillment.package p
   SET label_printed_version = p.label_version,
       label_printed_at = p.labeled_at,
       label_printed_by = p.labeled_by
 WHERE p.pick_line_id IS NOT NULL
   AND p.label_version > 0
   AND NOT EXISTS (SELECT 1 FROM fulfillment.package_label_print h
                    WHERE h.package_id = p.id AND h.label_version = p.label_version AND h.reason = 'SPEC_CHANGED'
                      AND p.label_verified_version IS DISTINCT FROM p.label_version);

ALTER TABLE fulfillment.package
    ADD CONSTRAINT ck_package_label_printed CHECK (
        (label_printed_version IS NULL) = (label_printed_at IS NULL)
        AND (label_printed_at IS NULL) = (label_printed_by IS NULL)
        AND (label_printed_version IS NULL
             OR (label_printed_version >= 1 AND label_printed_version <= label_version)));

COMMENT ON COLUMN fulfillment.package.label_printed_version IS 'XUAT3-KT: the version of the shipping label that was printed last (print set or single print); the carton needs its label printed again while it differs from label_version, and NULL means never printed (08 BR-08)';
COMMENT ON COLUMN fulfillment.package.label_printed_at IS 'XUAT3-KT: when that version was printed';
COMMENT ON COLUMN fulfillment.package.label_printed_by IS 'XUAT3-KT: who printed it';

CREATE TABLE fulfillment.pack_print_set (
    id uuid NOT NULL,
    pack_id uuid NOT NULL,
    printed_at timestamp with time zone NOT NULL,
    printed_by uuid NOT NULL,
    carton_count integer NOT NULL,
    version bigint DEFAULT 0 NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    created_by character varying(100),
    last_modified_at timestamp with time zone,
    last_modified_by character varying(100),
    CONSTRAINT pk_pack_print_set PRIMARY KEY (id),
    CONSTRAINT ck_pack_print_set_count CHECK (carton_count > 0),
    CONSTRAINT fk_pack_print_set_pack FOREIGN KEY (pack_id) REFERENCES fulfillment.pack(id) ON DELETE RESTRICT,
    CONSTRAINT fk_pack_print_set_printed_by FOREIGN KEY (printed_by) REFERENCES identity.app_user(id)
);

CREATE INDEX ix_pack_print_set_pack ON fulfillment.pack_print_set (pack_id, printed_at);

CREATE TRIGGER tg_pack_print_set_append_only BEFORE DELETE OR UPDATE ON fulfillment.pack_print_set
    FOR EACH ROW EXECUTE FUNCTION platform.append_only();

COMMENT ON TABLE fulfillment.pack_print_set IS 'XUAT3-KT: one print of a check session''s whole set (every shipping label plus the print-all sheet, one PDF); the session is completed only once it has one. Append-only.';
COMMENT ON COLUMN fulfillment.pack_print_set.carton_count IS 'How many cartons'' labels the set carried';
