-- Before this correction APPLIED retained a review hint (or null), rather than the successful match.
-- Repair evidence only, from the receipt already recorded; no financial rows are changed.
UPDATE payment.bank_transaction b
   SET customer_id = r.customer_id,
       installment_id = (SELECT CASE WHEN count(DISTINCT l.installment_id) = 1
                                     THEN (array_agg(DISTINCT l.installment_id))[1] END
                           FROM payment.payment_receipt_line l WHERE l.receipt_id = r.id),
       version = b.version + 1
  FROM payment.payment_receipt r
 WHERE b.status = 'APPLIED' AND b.receipt_id = r.id;

-- A void clears bank_transaction.receipt_id so it can be assigned again. The original receipt must still name its
-- bank evidence afterwards. Keep the append-only provenance separately from that current assignment.
CREATE TABLE payment.bank_receipt_origin (
    receipt_id uuid PRIMARY KEY REFERENCES payment.payment_receipt(id),
    bank_transaction_id uuid NOT NULL REFERENCES payment.bank_transaction(id),
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX ix_bank_receipt_origin_transaction ON payment.bank_receipt_origin(bank_transaction_id);
INSERT INTO payment.bank_receipt_origin(receipt_id, bank_transaction_id)
SELECT receipt_id, id FROM payment.bank_transaction WHERE status = 'APPLIED';
