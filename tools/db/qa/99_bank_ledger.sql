-- =============================================================================
-- The bank ledger, "Sổ dòng tiền" (V20270318004200 and V20270318004300; owner decision 2026-12-05): payment.bank_transaction keeps money
-- going out as well as money coming in, an outgoing transfer is matched to a refund record and never to a receipt or an
-- installment; payment.bank_opening_balance holds the balance the Accountant types for the start of a day; the grants of
-- payment-bank-ledger. Needs the demo seed (a user). Rolled back at the end.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;

CREATE FUNCTION pg_temp.expect_fail_like(label TEXT, fragment TEXT, stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    BEGIN
        EXECUTE stmt;
        SET CONSTRAINTS ALL IMMEDIATE;
        SET CONSTRAINTS ALL DEFERRED;
    EXCEPTION WHEN OTHERS THEN
        IF position(fragment IN SQLERRM) = 0 THEN
            RAISE EXCEPTION 'FAIL  %: refused, but for another reason: %', label, SQLERRM;
        END IF;
        RAISE NOTICE 'ok    %  [%]', label, left(SQLERRM, 110);
        RETURN;
    END;
    RAISE EXCEPTION 'FAIL  %: the database accepted it', label;
END $$;

CREATE FUNCTION pg_temp.expect_ok(label TEXT, stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    EXECUTE stmt;
    SET CONSTRAINTS ALL IMMEDIATE;
    SET CONSTRAINTS ALL DEFERRED;
    RAISE NOTICE 'ok    %', label;
EXCEPTION WHEN OTHERS THEN
    RAISE EXCEPTION 'FAIL  %: %', label, SQLERRM;
END $$;

CREATE FUNCTION pg_temp.expect_true(label TEXT, condition BOOLEAN) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF condition IS NOT TRUE THEN
        RAISE EXCEPTION 'FAIL  %', label;
    END IF;
    RAISE NOTICE 'ok    %', label;
END $$;

-- A transfer as the feed keeps it: RECEIVED, nothing decided, going the way given.
CREATE FUNCTION pg_temp.kept(key TEXT, way TEXT) RETURNS void LANGUAGE sql AS $$
    INSERT INTO payment.bank_transaction (id, provider, provider_transaction_id, source, dedupe_key, direction,
        account_number, amount, content, bank_reference, transaction_at, received_at, raw, status, version, created_at)
    VALUES (md5('qa:bl:' || key)::uuid, 'SEPAY', 'qa-bl-' || key, 'WEBHOOK',
        CASE WHEN way = 'OUT' THEN 'OUT:' ELSE '' END || 'REF:QABL' || upper(key), way, '0071001234567',
        500000, 'x', 'QABL' || upper(key), NOW(), NOW(), '{}'::jsonb, 'RECEIVED', 0, NOW())
$$;

\echo '--- money going out is kept'
SELECT pg_temp.expect_ok('BL1 a transfer going out, kept RECEIVED', $q$ SELECT pg_temp.kept('out1', 'OUT') $q$);
SELECT pg_temp.expect_ok('BL2 a transfer coming in, kept RECEIVED', $q$ SELECT pg_temp.kept('in1', 'IN') $q$);
SELECT pg_temp.expect_ok('BL3 a row kept without a direction is incoming (every row kept before the ledger)', $q$
    INSERT INTO payment.bank_transaction (id, provider, provider_transaction_id, source, dedupe_key, amount,
        transaction_at, received_at, raw, status, version, created_at)
    VALUES (md5('qa:bl:nodir')::uuid, 'SEPAY', 'qa-bl-nodir', 'WEBHOOK', 'REF:QABLNODIR', 1000, NOW(), NOW(), '{}',
            'RECEIVED', 0, NOW()) $q$);
SELECT pg_temp.expect_true('BL4 ... and says IN', (SELECT direction = 'IN' FROM payment.bank_transaction
                                                    WHERE id = md5('qa:bl:nodir')::uuid));
SELECT pg_temp.expect_fail_like('BL5 a direction that is neither', 'ck_bank_transaction_direction', $q$
    UPDATE payment.bank_transaction SET direction = 'UP' WHERE id = md5('qa:bl:in1')::uuid $q$);
SELECT pg_temp.expect_ok('BL6 SePay''s balance after it, a negative one too (an overdraft)', $q$
    UPDATE payment.bank_transaction SET balance_after = -250000.5 WHERE id = md5('qa:bl:out1')::uuid $q$);
SELECT pg_temp.expect_ok('BL7 an outgoing transfer and an incoming one with the same bank reference are two rows', $q$
    INSERT INTO payment.bank_transaction (id, provider, provider_transaction_id, source, dedupe_key, direction, amount,
        bank_reference, transaction_at, received_at, raw, status, version, created_at)
    VALUES (gen_random_uuid(), 'SEPAY', 'qa-bl-same', 'WEBHOOK', 'REF:QABLOUT1', 'IN', 500000, 'QABLOUT1', NOW(),
            NOW(), '{}', 'RECEIVED', 0, NOW()) $q$);

\echo '--- an outgoing transfer is no installment''s payment'
SELECT pg_temp.expect_fail_like('BL10 a receipt named by money going out', 'ck_bank_transaction_direction_links', $q$
    UPDATE payment.bank_transaction SET status = 'APPLIED', decided_at = NOW(),
           receipt_id = (SELECT id FROM payment.payment_receipt ORDER BY id LIMIT 1)
     WHERE id = md5('qa:bl:out1')::uuid $q$);
SELECT pg_temp.expect_fail_like('BL11 an installment hinted for money going out', 'ck_bank_transaction_direction_links', $q$
    UPDATE payment.bank_transaction SET installment_id = (SELECT id FROM payment.installment ORDER BY id LIMIT 1)
     WHERE id = md5('qa:bl:out1')::uuid $q$);
SELECT pg_temp.expect_fail_like('BL12 a refund record named by money coming in', 'ck_bank_transaction_direction_links', $q$
    UPDATE payment.bank_transaction SET status = 'APPLIED', decided_at = NOW(), refund_record_id = gen_random_uuid()
     WHERE id = md5('qa:bl:in1')::uuid $q$);
SELECT pg_temp.expect_fail_like('BL13 money going out APPLIED to nothing', 'ck_bank_transaction_applied', $q$
    UPDATE payment.bank_transaction SET status = 'APPLIED', decided_at = NOW() WHERE id = md5('qa:bl:out1')::uuid $q$);
SELECT pg_temp.expect_fail_like('BL14 a refund record named while the transfer waits', 'ck_bank_transaction_applied', $q$
    UPDATE payment.bank_transaction SET refund_record_id = gen_random_uuid() WHERE id = md5('qa:bl:out1')::uuid $q$);
SELECT pg_temp.expect_fail_like('BL15 a refund record that does not exist', 'fk_bank_transaction_refund_record', $q$
    UPDATE payment.bank_transaction SET status = 'APPLIED', decided_at = NOW(), refund_record_id = gen_random_uuid()
     WHERE id = md5('qa:bl:out1')::uuid $q$);
DO $d$ BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_indexes WHERE schemaname = 'payment' AND indexname = 'uk_bank_transaction_refund_record'
                      AND indexdef LIKE 'CREATE UNIQUE INDEX%' AND indexdef LIKE '%WHERE (refund_record_id IS NOT NULL)') THEN
        RAISE EXCEPTION 'FAIL  one refund record is not held to one transfer by a unique index';
    END IF;
    RAISE NOTICE 'ok    BL16 one refund record, one transfer: a unique index on refund_record_id';
END $d$;

\echo '--- an outgoing transfer waits for a refund, nothing else'
SELECT pg_temp.expect_fail_like('BL20 money coming in waiting for a refund', 'ck_bank_transaction_review_direction', $q$
    UPDATE payment.bank_transaction SET status = 'NEEDS_REVIEW', decided_at = NOW(),
           review_reason = 'NO_REFUND_MATCHED', review_note = 'why' WHERE id = md5('qa:bl:in1')::uuid $q$);
SELECT pg_temp.expect_fail_like('BL21 money going out waiting for an installment', 'ck_bank_transaction_review_direction', $q$
    UPDATE payment.bank_transaction SET status = 'NEEDS_REVIEW', decided_at = NOW(),
           review_reason = 'OVERPAYMENT', review_note = 'why' WHERE id = md5('qa:bl:out1')::uuid $q$);
SELECT pg_temp.expect_ok('BL22 money going out waits for a refund, with why', $q$
    UPDATE payment.bank_transaction SET status = 'NEEDS_REVIEW', decided_at = NOW(),
           review_reason = 'NO_REFUND_MATCHED', review_note = 'No refund recorded with this bank reference and amount'
     WHERE id = md5('qa:bl:out1')::uuid $q$);
SELECT pg_temp.expect_ok('BL23 ... and the Accountant ignores it, with why', $q$
    UPDATE payment.bank_transaction SET status = 'IGNORED', review_reason = NULL, review_note = NULL,
           ignore_reason = 'Bank fee', reviewed_by = (SELECT id FROM identity.app_user ORDER BY id LIMIT 1),
           reviewed_at = NOW() WHERE id = md5('qa:bl:out1')::uuid $q$);

\echo '--- the balance the Accountant types'
SELECT pg_temp.expect_ok('BL30 a balance for the start of a day', $q$
    INSERT INTO payment.bank_opening_balance (id, account_number, balance_on, balance, note, entered_by, entered_at,
                                              version, created_at)
    VALUES (md5('qa:bl:open1')::uuid, '0071001234567', DATE '2026-03-01', 1204500000, 'Bank statement',
            (SELECT id FROM identity.app_user ORDER BY id LIMIT 1), NOW(), 0, NOW()) $q$);
SELECT pg_temp.expect_fail_like('BL31 two figures for one account and day', 'uk_bank_opening_balance_day', $q$
    INSERT INTO payment.bank_opening_balance (id, account_number, balance_on, balance, entered_by, entered_at, version,
                                              created_at)
    VALUES (gen_random_uuid(), '0071001234567', DATE '2026-03-01', 1, (SELECT id FROM identity.app_user ORDER BY id
            LIMIT 1), NOW(), 0, NOW()) $q$);
SELECT pg_temp.expect_ok('BL32 the same day of another account', $q$
    INSERT INTO payment.bank_opening_balance (id, account_number, balance_on, balance, entered_by, entered_at, version,
                                              created_at)
    VALUES (gen_random_uuid(), '0071009999999', DATE '2026-03-01', -5000, (SELECT id FROM identity.app_user ORDER BY id
            LIMIT 1), NOW(), 0, NOW()) $q$);
SELECT pg_temp.expect_fail_like('BL33 a fraction of a dong', 'ck_bank_opening_balance_whole', $q$
    UPDATE payment.bank_opening_balance SET balance = 10.5 WHERE id = md5('qa:bl:open1')::uuid $q$);
SELECT pg_temp.expect_fail_like('BL34 a blank note', 'ck_bank_opening_balance_note', $q$
    UPDATE payment.bank_opening_balance SET note = '  ' WHERE id = md5('qa:bl:open1')::uuid $q$);
SELECT pg_temp.expect_fail_like('BL35 a blank account', 'ck_bank_opening_balance_account', $q$
    UPDATE payment.bank_opening_balance SET account_number = ' ' WHERE id = md5('qa:bl:open1')::uuid $q$);
SELECT pg_temp.expect_fail_like('BL36 typed by nobody', 'fk_bank_opening_balance_entered_by', $q$
    UPDATE payment.bank_opening_balance SET entered_by = gen_random_uuid() WHERE id = md5('qa:bl:open1')::uuid $q$);

\echo '--- who holds payment-bank-ledger'
DO $d$ BEGIN
    IF (SELECT array_agg(p.action ORDER BY p.action) FROM identity.permission p WHERE p.resource = 'payment-bank-ledger')
           <> ARRAY['EXPORT', 'READ', 'UPDATE', 'VIEW_PAGE']::varchar[] THEN
        RAISE EXCEPTION 'FAIL  payment-bank-ledger is not VIEW_PAGE, READ, EXPORT and UPDATE';
    END IF;
    IF (SELECT array_agg(DISTINCT r.code ORDER BY r.code) FROM identity.role_permission rp
          JOIN identity.app_role r ON r.id = rp.role_id JOIN identity.permission p ON p.id = rp.permission_id
         WHERE p.resource = 'payment-bank-ledger') <> ARRAY['ACCOUNTANT', 'SYSTEM_ADMIN']::varchar[] THEN
        RAISE EXCEPTION 'FAIL  the bank ledger is not the Accountant''s and the System Admin''s alone';
    END IF;
    IF (SELECT count(*) FROM identity.role_permission rp JOIN identity.permission p ON p.id = rp.permission_id
         WHERE p.resource = 'payment-bank-ledger') <> 8 THEN
        RAISE EXCEPTION 'FAIL  the two roles do not hold all four permissions of the bank ledger';
    END IF;
    RAISE NOTICE 'ok    BL37 the bank ledger is the Accountant''s and the System Admin''s alone, all four permissions';
END $d$;

ROLLBACK;
\echo 'PASS 99_bank_ledger'
