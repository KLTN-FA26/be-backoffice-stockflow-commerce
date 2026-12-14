-- P7b - the contract's shortfall terms (kltn-docs 14 BR-28, BR-50; 17 §4.16; P1a D4; owner decisions
-- impl-giao-p7-q2, q3 and impl-giao-p7-nguong-dung-sai, 11/12/2026).
--
-- A delivery short of cartons through the seller's fault is put right by a "Giao thiếu N thùng" card: within a small
-- threshold the shortfall is reduced off the order (bắt buộc bớt); above it the customer chooses within a number of
-- days. Sales enter both per contract when drawing it up, and the contract prints them:
--   * the threshold IS the existing quantity_tolerance_percent ("Dung sai số lượng (%)", 0-10) - kept under its name,
--     its meaning now the small-shortfall threshold; no new column;
--   * shortfall_choice_days: the days the customer has to choose (1-30, 7 unless Sales type another);
--   * failed_delivery_fee_clause: whether the contract prints the clause that lets a redelivery after the customer's
--     failure be charged (17 §4.15 step 64; a fee above 0 needs it).
--
-- GT-27: a contract signed before 10/12/2026 applies none of it - every contract SENT or further at this migration
-- keeps both columns NULL, and NULL shortfall_choice_days is what "a contract of before the rule" means to the order
-- module (no threshold, nothing reduced by itself when the card is overdue, Sales reminded only). A DRAFT is not signed
-- yet: it is given the standard terms (7 days, the clause printed) here, so every contract signed from now on carries
-- them - the same values Sales would get drawing it up today, so no draft becomes non-standard by it. A CANCELLED
-- contract keeps NULL.
--
-- Like the other terms of the paper, both are written on a DRAFT only (tg_sales_contract_shortfall_terms); the
-- terms review (QĐ-4) treats a value other than the standard one as a non-standard term (ContractAgreement.deviates).

ALTER TABLE ordering.sales_contract
    ADD COLUMN shortfall_choice_days INTEGER,
    ADD COLUMN failed_delivery_fee_clause BOOLEAN;

ALTER TABLE ordering.sales_contract
    ADD CONSTRAINT ck_sales_contract_shortfall_choice_days
        CHECK (shortfall_choice_days IS NULL OR (shortfall_choice_days >= 1 AND shortfall_choice_days <= 30)),
    -- Both, or neither: a contract is of the rule or of before it.
    ADD CONSTRAINT ck_sales_contract_shortfall_terms
        CHECK ((shortfall_choice_days IS NULL) = (failed_delivery_fee_clause IS NULL));

-- The drafts of today are signed after the rule: the standard terms. The update touches DRAFT rows only, which every
-- lock of a contract's terms lets through. The deferred check of a contract's schedule and plan
-- (tg_sales_contract_terms_update) is off for this one statement: it reads neither column, and a draft left stale by a
-- supplement (content_stale_since) is Sales' to redo, not this migration's to refuse.
ALTER TABLE ordering.sales_contract DISABLE TRIGGER tg_sales_contract_terms_update;
UPDATE ordering.sales_contract
   SET shortfall_choice_days = 7, failed_delivery_fee_clause = TRUE
 WHERE status = 'DRAFT';
ALTER TABLE ordering.sales_contract ENABLE TRIGGER tg_sales_contract_terms_update;

CREATE FUNCTION ordering.check_sales_contract_shortfall_terms() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    -- Written on a draft only, as every term the paper prints; once sent they are what the customer signs.
    IF (NEW.shortfall_choice_days IS DISTINCT FROM OLD.shortfall_choice_days
            OR NEW.failed_delivery_fee_clause IS DISTINCT FROM OLD.failed_delivery_fee_clause)
        AND OLD.status <> 'DRAFT' THEN
        RAISE EXCEPTION 'sales contract %: its shortfall terms are written on a draft only', OLD.contract_number
            USING ERRCODE = 'check_violation';
    END IF;
    -- GT-27 stated once more: a draft drawn up from now on is never left without them.
    IF OLD.shortfall_choice_days IS NOT NULL AND NEW.shortfall_choice_days IS NULL THEN
        RAISE EXCEPTION 'sales contract %: its shortfall terms are not removed', OLD.contract_number
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_sales_contract_shortfall_terms
    BEFORE UPDATE OF shortfall_choice_days, failed_delivery_fee_clause ON ordering.sales_contract
    FOR EACH ROW EXECUTE FUNCTION ordering.check_sales_contract_shortfall_terms();

COMMENT ON COLUMN ordering.sales_contract.quantity_tolerance_percent IS
    'Dung sai số lượng (%), 0-10, NULL = the configured default. Since P7b (impl-giao-p7-nguong-dung-sai) the '
    'small-shortfall threshold: a shortfall through the seller''s fault at or under it is reduced off the order; '
    'not applied on a contract with shortfall_choice_days NULL (signed before 10/12/2026, GT-27).';
COMMENT ON COLUMN ordering.sales_contract.shortfall_choice_days IS
    'P7b (14 BR-50, GT-19): days the customer has to choose on a shortfall card above the threshold, 1-30; NULL on a '
    'contract of before the rule (GT-27).';
COMMENT ON COLUMN ordering.sales_contract.failed_delivery_fee_clause IS
    'P7b (14 BR-50): the contract prints the clause charging a redelivery after the customer''s failure; NULL on a '
    'contract of before the rule (GT-27), which reads failed_delivery_reply_days for it.';
