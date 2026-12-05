-- Before this correction APPLIED retained a review hint (or null), rather than the successful match.
-- Repair evidence only, from the receipt already recorded; no financial rows are changed.
--
-- Money coming in only: a transfer going out (V20270318004200) is APPLIED to a refund record with receipt_id NULL,
-- and ck_bank_transaction_direction_links keeps its installment_id NULL - it must never be given a customer's
-- installment here. The join on receipt_id already drops it; the guard says so and survives a later edit of the join.
--
-- The receipt -> transfer link stays bank_transaction.receipt_id alone (BankTransactionLog.transfersOfReceipts): no
-- second provenance table, so there is one computation of "which transfer was this receipt recorded from".
UPDATE payment.bank_transaction b
   SET customer_id = r.customer_id,
       installment_id = (SELECT CASE WHEN count(DISTINCT l.installment_id) = 1
                                     THEN (array_agg(DISTINCT l.installment_id))[1] END
                           FROM payment.payment_receipt_line l WHERE l.receipt_id = r.id),
       version = b.version + 1
  FROM payment.payment_receipt r
 WHERE b.status = 'APPLIED' AND b.direction = 'IN' AND b.receipt_id IS NOT NULL AND b.receipt_id = r.id;
