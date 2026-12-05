-- =============================================================================
-- The copy of a signed contract made to be read and printed (owner decision of 2026-12-05, option A). Module: order.
--
--   ordering.sales_contract_signed_copy   one row per signed revision: the stored PDF that shows, in the room of each
--       party that signed electronically, a "ĐÃ KÝ" stamp (the sent paper, stamped, then its certificate page). It is
--       made the first time a signed contract is opened and kept, so every later view serves the same file.
--
-- It is NOT evidence. The signed file (ordering.sales_contract.signed_file_key, and the company's row of
-- ordering.sales_contract_signature) stays the legal original, untouched, and is what verification compares against.
-- A row's file never moves (UPDATE refused); a row may be deleted to have the copy made again, and leaves with its
-- contract.
-- =============================================================================

CREATE TABLE ordering.sales_contract_signed_copy (
    contract_id UUID         NOT NULL,
    revision    INT          NOT NULL,
    file_key    VARCHAR(512) NOT NULL,
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT NOW(),

    CONSTRAINT pk_sales_contract_signed_copy PRIMARY KEY (contract_id, revision),
    CONSTRAINT fk_sales_contract_signed_copy_contract FOREIGN KEY (contract_id)
        REFERENCES ordering.sales_contract (id) ON DELETE CASCADE,
    CONSTRAINT uk_sales_contract_signed_copy_file UNIQUE (file_key),
    CONSTRAINT ck_sales_contract_signed_copy_revision CHECK (revision >= 1),
    CONSTRAINT ck_sales_contract_signed_copy_file CHECK (char_length(btrim(file_key)) > 0)
);

COMMENT ON TABLE ordering.sales_contract_signed_copy IS
    'The stamped copy of a signed contract revision, made to be read and printed; not evidence - the signed file is the '
    'original. Its file never moves; a row may be deleted to have the copy made again.';

CREATE TRIGGER tg_sales_contract_signed_copy_kept
    BEFORE UPDATE ON ordering.sales_contract_signed_copy
    FOR EACH ROW EXECUTE FUNCTION platform.append_only();
