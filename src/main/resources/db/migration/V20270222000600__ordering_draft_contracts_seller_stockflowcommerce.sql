-- =============================================================================
-- Draft contracts drawn up for the demo company An Phát take the company's own name (owner 2026-12-03).
--
-- local, dev and deploy/docker-compose.yml no longer fall back to 'CÔNG TY TNHH SẢN XUẤT BAO BÌ AN PHÁT': the papers are
-- headed by the company itself, 'CÔNG TY TNHH STOCKFLOWCOMMERCE', with its logo. A contract keeps the seller it was
-- drawn up with (ordering.sales_contract.seller_*), so without this a quotation would be headed by StockFlowCommerce
-- while the draft contract of the same sale still named An Phát.
--
-- The same rule as V20261221000100: only DRAFT rows, and only rows that carry exactly the old fallback (name and its
-- made-up tax code). A sent or signed contract keeps the seller it was sent with, as a real one would; a deployment
-- that set its own SELLER_* matches nothing here. The tax code, address and representative are the fallback's own and
-- stay. E-invoices are left alone: an issued one freezes its seller, a draft takes the seller again when drawn up.
-- =============================================================================

UPDATE ordering.sales_contract
SET seller_name      = 'CÔNG TY TNHH STOCKFLOWCOMMERCE',
    version          = version + 1,
    last_modified_at = NOW(),
    last_modified_by = 'flyway'
WHERE status = 'DRAFT'
  AND seller_tax_code = '0312345678'
  AND seller_name = 'CÔNG TY TNHH SẢN XUẤT BAO BÌ AN PHÁT';
