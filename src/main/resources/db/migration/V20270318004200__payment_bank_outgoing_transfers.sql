-- =============================================================================
-- Money going out of the bank account is kept, and matched to the refunds the Accountant recorded (owner decision
-- 2026-12-05, "Làm theo bản mẫu và sửa docs 15": the bank ledger "Sổ dòng tiền" needs the account's movements in both
-- directions; the matching is rule L1).
--
-- Until now the bank feed kept incoming transfers only (V20270103000100: money going out is no customer's payment).
-- payment.bank_transaction now keeps OUTGOING transfers too. direction says which way (default IN, so every row kept
-- before is incoming); balance_after is SePay's own running balance after the transfer ("accumulated"), kept to compare
-- with the balance the ledger works out; refund_record_id is the refund the accountant recorded that this outgoing
-- transfer paid (matched by the bank's reference and the amount, never by its content). The checks say the same as the
-- aggregate: only an incoming transfer names a receipt or an installment, only an outgoing one a refund record, and
-- only an outgoing one waits for a refund (NO_REFUND_MATCHED).
--
-- Written for rows that exist: every kept transfer is IN; balance_after is back-filled from what SePay sent when that is a
-- number.
-- =============================================================================

-- ---- 1. payment.bank_transaction -------------------------------------------------------------------------------------

ALTER TABLE payment.bank_transaction
    ADD COLUMN direction character varying(3) DEFAULT 'IN' NOT NULL,
    ADD COLUMN balance_after numeric(19,4),
    ADD COLUMN refund_record_id uuid;

UPDATE payment.bank_transaction
   SET balance_after = (raw ->> 'accumulated')::numeric
 WHERE (raw ->> 'accumulated') ~ '^-?[0-9]{1,15}(\.[0-9]{1,4})?$';

ALTER TABLE payment.bank_transaction
    ADD CONSTRAINT fk_bank_transaction_refund_record FOREIGN KEY (refund_record_id) REFERENCES payment.refund_record (id),
    ADD CONSTRAINT ck_bank_transaction_direction CHECK (direction IN ('IN', 'OUT')),
    -- Only an incoming transfer pays installments; only an outgoing one pays a refund.
    ADD CONSTRAINT ck_bank_transaction_direction_links CHECK (
            (direction = 'IN' OR (receipt_id IS NULL AND installment_id IS NULL))
        AND (direction = 'OUT' OR refund_record_id IS NULL));

-- APPLIED is a receipt (incoming) or a refund record (outgoing) recorded against it, and only APPLIED names one.
ALTER TABLE payment.bank_transaction DROP CONSTRAINT ck_bank_transaction_applied;
ALTER TABLE payment.bank_transaction
    ADD CONSTRAINT ck_bank_transaction_applied
        CHECK ((status = 'APPLIED') = (receipt_id IS NOT NULL OR refund_record_id IS NOT NULL)),
    ADD CONSTRAINT ck_bank_transaction_one_link CHECK (receipt_id IS NULL OR refund_record_id IS NULL);

ALTER TABLE payment.bank_transaction DROP CONSTRAINT ck_bank_transaction_review_reason;
ALTER TABLE payment.bank_transaction
    ADD CONSTRAINT ck_bank_transaction_review_reason
        CHECK (review_reason IN ('NO_INSTALLMENT_NAMED', 'SEVERAL_INSTALLMENTS', 'INSTALLMENT_NOT_FOUND',
                                 'NOT_PAYABLE', 'OVERPAYMENT', 'OTHER_ACCOUNT', 'REFUSED', 'RECEIPT_VOIDED',
                                 'NO_REFUND_MATCHED')),
    -- An outgoing transfer waits for a refund and nothing else; an incoming one never does.
    ADD CONSTRAINT ck_bank_transaction_review_direction
        CHECK (review_reason IS NULL OR ((review_reason = 'NO_REFUND_MATCHED') = (direction = 'OUT')));

COMMENT ON TABLE payment.bank_transaction IS
    'A transfer the bank feed (SePay) reported on the company account, kept before it is matched (15 BR-02): an incoming '
    'one APPLIED as a receipt, NEEDS_REVIEW for the Accountant, or IGNORED with a reason; an outgoing one APPLIED to a '
    'refund record the Accountant recorded, or NEEDS_REVIEW (NO_REFUND_MATCHED), or IGNORED.';
COMMENT ON COLUMN payment.bank_transaction.direction IS
    'IN: money into the account; OUT: money out of it. amount is positive either way.';
COMMENT ON COLUMN payment.bank_transaction.balance_after IS
    'The account''s balance after this transfer as SePay reports it (accumulated); null when SePay sent none. Only for '
    'comparing with the ledger''s own running balance.';
COMMENT ON COLUMN payment.bank_transaction.refund_record_id IS
    'The refund record this outgoing transfer paid: same bank reference (BR-03 spelling rules), same amount, not matched '
    'to another transfer.';

CREATE UNIQUE INDEX uk_bank_transaction_refund_record ON payment.bank_transaction (refund_record_id)
    WHERE refund_record_id IS NOT NULL;
-- The ledger reads one account over a period.
CREATE INDEX ix_bank_transaction_account_time ON payment.bank_transaction (account_number, transaction_at);
-- An outgoing transfer waiting for its refund, found by the bank's reference as 15 BR-03 spells it.
CREATE INDEX ix_bank_transaction_out_waiting_reference
    ON payment.bank_transaction (upper(regexp_replace(bank_reference, '\s', '', 'g')))
 WHERE direction = 'OUT' AND status IN ('RECEIVED', 'NEEDS_REVIEW');
-- A recorded refund found by its statement reference spelled the same way.
CREATE INDEX ix_refund_record_reference_normalized
    ON payment.refund_record (upper(regexp_replace(reference, '\s', '', 'g')))
 WHERE status = 'RECORDED';
