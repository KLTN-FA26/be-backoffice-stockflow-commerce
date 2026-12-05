-- =============================================================================
-- The stamped copy of a signed contract keeps its SHA-256, and a revision that gets no copy says so. Module: order.
--
--   ordering.sales_contract_signed_copy.sha256   the copy's SHA-256 (lower-case hex). The copy ends with the same
--       certificate page as the signed file, whose QR code asks the reader to check that the file is intact; a customer
--       who checks the copy they downloaded must be told it is the contract's, so the public check accepts this digest
--       as well as the signed file's (and says which one it was).
--   file_key NULL (and sha256 NULL)               no copy can be made of that revision: its paper was sent before the
--       signature rooms were marked. Remembered, so a view does not read both files and parse the PDF again every time;
--       the signed file is shown. A row may still be deleted to have the question asked again.
--
-- Copies made before their digest was kept are deleted: each is made again, with its digest, the next time it is
-- viewed (their files are left unnamed, for the orphaned-file sweeper). Only an unreleased branch made any.
-- =============================================================================

DELETE FROM ordering.sales_contract_signed_copy;

ALTER TABLE ordering.sales_contract_signed_copy
    ALTER COLUMN file_key DROP NOT NULL,
    ADD COLUMN sha256 VARCHAR(64),
    ADD CONSTRAINT ck_sales_contract_signed_copy_sha CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    ADD CONSTRAINT ck_sales_contract_signed_copy_made CHECK ((file_key IS NULL) = (sha256 IS NULL));

COMMENT ON TABLE ordering.sales_contract_signed_copy IS
    'The stamped copy of a signed contract revision, made to be read and printed; not evidence - the signed file is the '
    'original. Its file never moves; a row may be deleted to have the copy made again. A row with no file says the '
    'revision gets no copy (its paper has no marked signature rooms).';
COMMENT ON COLUMN ordering.sales_contract_signed_copy.sha256 IS
    'SHA-256 of the copy (lower-case hex), accepted by the public file check besides the signed file''s; NULL with '
    'file_key for a revision that gets no copy.';
