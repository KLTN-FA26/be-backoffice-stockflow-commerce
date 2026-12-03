-- =============================================================================
-- A contract's signer is a name with a title (flow audit 2026-12-03, L14; owner decision F7). Module: ordering.
--
-- Sales typed the signers by hand, with nothing prefilled and nothing checked, and the papers came out with the name
-- and the title in each other's box, or a name with no title. From now on a draft is drawn up with the two legal
-- representatives as its signers, and a signer named on a DRAFT has both a name and a title
-- (ContractAgreement.requireTitledSigners says it first; this CHECK says it again).
--
-- Only DRAFT rows: a contract sent is frozen (tg_sales_contract_transition) and keeps what it printed - its paper filled
-- a missing title with the representative's (ContractEvidence.sellerSigner / buyerSigner). The drafts are backfilled
-- with exactly that, so what they will print does not change.
-- =============================================================================

UPDATE ordering.sales_contract
   SET seller_signer_title = seller_representative_title
 WHERE status = 'DRAFT'
   AND seller_signer_name IS NOT NULL
   AND seller_signer_title IS NULL;

UPDATE ordering.sales_contract
   SET buyer_signer_title = buyer_representative_title
 WHERE status = 'DRAFT'
   AND buyer_signer_name IS NOT NULL
   AND buyer_signer_title IS NULL;

ALTER TABLE ordering.sales_contract
    ADD CONSTRAINT ck_sales_contract_signer_titled CHECK (
        status <> 'DRAFT'
        OR ((seller_signer_name IS NULL OR seller_signer_title IS NOT NULL)
            AND (buyer_signer_name IS NULL OR buyer_signer_title IS NOT NULL)));

COMMENT ON CONSTRAINT ck_sales_contract_signer_titled ON ordering.sales_contract IS
    'F7 / L14: a signer named on a draft has a title too; a contract sent keeps what it printed.';
