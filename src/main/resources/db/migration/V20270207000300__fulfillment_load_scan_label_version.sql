-- LC-REPRINT-XE: loading takes the code of the shipping label, and the label may be printed again after the carton is on
-- the vehicle. The vehicle's row for the carton says which version of its label was scanned; the handover is signed only
-- when every carton on the vehicle was scanned at its latest version (09 BR-18). NULL: scanned before labels had a code.

ALTER TABLE fulfillment.dispatch_load_package
    ADD COLUMN scanned_label_version integer,
    ADD CONSTRAINT ck_dispatch_load_package_label_version CHECK (scanned_label_version IS NULL
        OR scanned_label_version >= 1);

COMMENT ON COLUMN fulfillment.dispatch_load_package.scanned_label_version IS 'LC-REPRINT-XE: the version of the carton''s shipping label scanned when it was loaded (or loaded again after a reprint); NULL for a carton loaded before labels had a code';
