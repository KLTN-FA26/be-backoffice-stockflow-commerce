-- =============================================================================
-- Demo: the bank ledger, "Sổ dòng tiền" (owner decision 2026-12-05). Demo only (db/demo). Days are counted back from the
-- Vietnam business day the database is built on, as V20261128000200 does, so the ledger is the same whenever it is built.
--
-- What it holds, for the demo company account (the one application-local.yml and application-dev.yml configure,
-- 0071001234567, Vietcombank):
--   * the balance at the start of day 40 days back, typed by demo.ketoan from the bank statement: 1,200,000,000;
--   * every demo receipt received since then, as the incoming transfer SePay reported for it (APPLIED to that receipt),
--     with the true running balance SePay would have reported after it;
--   * money coming in that matches no installment: two transfers waiting for the Accountant and one ignored (the bank's
--     interest);
--   * money going out: a bank fee (ignored), a vehicle rental payment and a refund to a customer, both waiting for a
--     refund record (the demo has none, so they are "chưa khớp").
-- SePay's balances are worked out in the order the bank booked the transfers, so the ledger's closing balance equals
-- SePay's own and the reconciliation checks are green until the demo is changed.
-- =============================================================================

CREATE FUNCTION pg_temp.today() RETURNS DATE LANGUAGE sql STABLE AS
$$ SELECT (now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date $$;

CREATE FUNCTION pg_temp.at(day DATE, hhmi TEXT) RETURNS TIMESTAMPTZ LANGUAGE sql STABLE AS
$$ SELECT (day + hhmi::time) AT TIME ZONE 'Asia/Ho_Chi_Minh' $$;

INSERT INTO payment.bank_opening_balance (id, account_number, balance_on, balance, note, entered_by, entered_at, version,
                                          created_at, created_by)
SELECT md5('demo:bank-ledger:opening')::uuid, '0071001234567', pg_temp.today() - 40, 1200000000,
       'Sao kê tài khoản Vietcombank', u.id, pg_temp.at(pg_temp.today() - 40, '08:30'), 0,
       pg_temp.at(pg_temp.today() - 40, '08:30'), u.id::text
  FROM identity.app_user u WHERE u.username = 'demo.ketoan';

CREATE TEMP TABLE bank_ledger_demo ON COMMIT DROP AS
WITH receipts AS (
    -- Every demo receipt since the opening, as the transfer the bank reported for it, in the minutes after nine o'clock.
    SELECT r.id AS receipt_id, r.reference, r.amount, r.recorded_at,
           pg_temp.at(r.received_on, '09:00') + (row_number() OVER (PARTITION BY r.received_on ORDER BY r.reference)
                                                  - 1) * interval '7 minutes' AS at,
           (SELECT string_agg(DISTINCT i.contract_number || ' DOT' || i.seq, ' ')
              FROM payment.payment_receipt_line l JOIN payment.installment i ON i.id = l.installment_id
             WHERE l.receipt_id = r.id) AS content
      FROM payment.payment_receipt r
     WHERE r.status = 'RECORDED' AND r.currency = 'VND' AND r.received_on >= pg_temp.today() - 40
       AND r.received_on <= pg_temp.today()
), other AS (
    SELECT * FROM (VALUES
        ('IN',  'NEEDS_REVIEW', pg_temp.today() - 6, '14:12', 18500000, 'CONG TY TNHH BAO BI MINH ANH CHUYEN KHOAN THANH TOAN TIEN HANG', 'FT2634400011'),
        ('OUT', 'IGNORED',      pg_temp.today() - 5, '16:45',    55000, 'PHI QUAN LY TAI KHOAN THANG', 'FT2634500012'),
        ('IN',  'IGNORED',      pg_temp.today() - 4, '10:20',  1250000, 'TRA LAI TIEN GUI KHONG KY HAN', 'FT2634600013'),
        ('OUT', 'NEEDS_REVIEW', pg_temp.today() - 3, '11:05', 18000000, 'THANH TOAN TIEN THUE XE 51C-482.17 THANG 11', 'FT2634700014'),
        ('IN',  'NEEDS_REVIEW', pg_temp.today() - 2, '15:30',  4200000, 'NGUYEN THI LAN CK TIEN COC', 'FT2634800015'),
        ('OUT', 'NEEDS_REVIEW', pg_temp.today() - 1, '09:40',  4500000, 'HOAN TIEN KHACH HANG HUY DON', 'FT2634900016')
    ) AS t (direction, status, day, hhmi, amount, content, reference)
), everything AS (
    SELECT 'IN' AS direction, 'APPLIED' AS status, at, amount::numeric AS amount, COALESCE(content, reference) AS content,
           reference, receipt_id, recorded_at AS decided_at
      FROM receipts
    UNION ALL
    SELECT direction, status, pg_temp.at(day, hhmi), amount::numeric, content, reference, NULL, pg_temp.at(day, hhmi)
      FROM other
)
SELECT e.*, row_number() OVER (ORDER BY e.at, e.reference) AS n,
       1200000000 + SUM(CASE WHEN e.direction = 'IN' THEN e.amount ELSE -e.amount END)
           OVER (ORDER BY e.at, e.reference) AS balance_after
  FROM everything e;

INSERT INTO payment.bank_transaction (id, provider, provider_transaction_id, source, dedupe_key, direction, balance_after,
                                      account_number, amount, content, bank_reference, transaction_at, received_at, raw,
                                      status, review_reason, review_note, receipt_id, decided_at, reviewed_by, reviewed_at,
                                      ignore_reason, version, created_at, created_by)
SELECT md5('demo:bank-ledger:' || d.reference)::uuid, 'SEPAY', (93000000 + d.n)::text, 'WEBHOOK',
       CASE WHEN d.direction = 'OUT' THEN 'OUT:REF:' ELSE 'REF:' END || upper(d.reference), d.direction, d.balance_after,
       '0071001234567', d.amount, d.content, d.reference, d.at, d.at + interval '20 seconds',
       jsonb_build_object('id', 93000000 + d.n, 'gateway', 'Vietcombank',
                          'transactionDate', to_char(d.at AT TIME ZONE 'Asia/Ho_Chi_Minh', 'YYYY-MM-DD HH24:MI:SS'),
                          'accountNumber', '0071001234567', 'subAccount', '', 'code', NULL, 'content', d.content,
                          'transferType', lower(d.direction), 'description', 'BankAPINotify ' || d.content,
                          'transferAmount', d.amount, 'accumulated', d.balance_after, 'referenceCode', d.reference),
       d.status,
       CASE WHEN d.status = 'NEEDS_REVIEW' THEN CASE d.direction WHEN 'OUT' THEN 'NO_REFUND_MATCHED'
                                                                 ELSE 'NO_INSTALLMENT_NAMED' END END,
       CASE WHEN d.status = 'NEEDS_REVIEW' THEN CASE d.direction
            WHEN 'OUT' THEN 'No refund recorded with this bank reference and amount'
            ELSE 'The transfer''s content names no contract installment' END END,
       d.receipt_id, d.decided_at,
       CASE WHEN d.status = 'IGNORED' THEN u.id END, CASE WHEN d.status = 'IGNORED' THEN d.decided_at END,
       CASE WHEN d.status = 'IGNORED' THEN CASE d.direction
            WHEN 'OUT' THEN 'Phí ngân hàng, không phải hoàn tiền cho khách'
            ELSE 'Lãi tiền gửi của ngân hàng, không phải tiền của khách' END END,
       0, d.at + interval '20 seconds', 'bank-feed'
  FROM bank_ledger_demo d
  LEFT JOIN identity.app_user u ON u.username = 'demo.ketoan';
