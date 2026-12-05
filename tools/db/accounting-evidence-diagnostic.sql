-- Read-only production diagnostic. Run with psql -v customer_id=<actual customer UUID>.
-- These queries never reconstruct historical balances from today's mutable installment amounts.
BEGIN TRANSACTION READ ONLY;
SELECT (now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date AS business_today;

SELECT milestone, count(*) AS unpaid_items,
       sum(amount - paid_amount - reduced_amount) AS unpaid,
       coalesce(sum(amount - paid_amount - reduced_amount)
           FILTER (WHERE due_date < (now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date), 0) AS overdue_now
  FROM payment.installment
 WHERE customer_id = :'customer_id'::uuid AND status NOT IN ('PAID', 'CANCELLED')
 GROUP BY milestone ORDER BY milestone;

SELECT i.id, i.contract_number, i.order_number, i.seq, i.name, i.milestone,
       i.amount, i.paid_amount, i.reduced_amount, i.due_date,
       i.amount - i.paid_amount - i.reduced_amount AS overdue_now
  FROM payment.installment i
 WHERE i.customer_id = :'customer_id'::uuid AND i.status NOT IN ('PAID', 'CANCELLED')
   AND i.due_date < (now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date
 ORDER BY i.due_date, i.id;

SELECT r.id AS review_id, c.contract_number, r.submitted_at, r.outcome,
       r.overdue_amount AS overdue_at_submission, r.exposure, r.credit_limit
  FROM ordering.contract_credit_review r
  JOIN ordering.sales_contract c ON c.id = r.contract_id
  JOIN ordering.customer_order o ON o.id = c.order_id
 WHERE o.customer_id = :'customer_id'::uuid
 ORDER BY r.submitted_at DESC;
ROLLBACK;
