-- =============================================================================
-- Adversarial checks: the address-change surcharge is entered by the Accountant (V20270421006200; owner decision
-- 18/12/2026). A change after signing is recorded with no surcharge; the table stays append-only except for that one
-- entry, from not entered to entered, with who and when, every other column as it was. Needs the demo seed (a signed
-- contract). Rolled back at the end.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;
CREATE FUNCTION pg_temp.expect_fail(label TEXT, stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    BEGIN
        EXECUTE stmt;
        SET CONSTRAINTS ALL IMMEDIATE;
        SET CONSTRAINTS ALL DEFERRED;
    EXCEPTION WHEN OTHERS THEN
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

SELECT pg_temp.expect_true('every signed change written before has its surcharge entered (the backfill)',
    NOT EXISTS (SELECT 1 FROM ordering.order_address_change
                 WHERE contract_signed AND surcharge IS NOT NULL AND surcharge_entered_at IS NULL));
SELECT pg_temp.expect_true('the Accountant holds sales-address-change-fees READ and CREATE',
    (SELECT count(*) FROM identity.role_permission rp
       JOIN identity.app_role r ON r.id = rp.role_id JOIN identity.permission p ON p.id = rp.permission_id
      WHERE r.code = 'ACCOUNTANT'
        AND p.code IN ('sales-address-change-fees:READ', 'sales-address-change-fees:CREATE')) = 2);

CREATE TEMP TABLE fx AS
SELECT o.id AS order_id, (SELECT id FROM identity.app_user ORDER BY id LIMIT 1) AS user_id,
       gen_random_uuid() AS change_id, gen_random_uuid() AS draft_id,
       (SELECT m.id FROM chat.message m ORDER BY m.id LIMIT 1) AS message_id
  FROM ordering.customer_order o JOIN ordering.sales_contract c ON c.order_id = o.id
 WHERE c.signed_on IS NOT NULL ORDER BY o.id LIMIT 1;
SELECT pg_temp.expect_true('the demo has a signed order and a chat message',
    (SELECT count(*) FROM fx WHERE message_id IS NOT NULL) = 1);

CREATE FUNCTION pg_temp.change_sql(id UUID, signed BOOLEAN, surcharge TEXT, entered BOOLEAN) RETURNS TEXT
    LANGUAGE sql AS $f$
    SELECT format($$INSERT INTO ordering.order_address_change (id, order_id, order_status, new_recipient_name,
              new_phone, new_line1, new_ward_code, new_ward_name, new_province_code, new_province_name,
              new_country_code, changed_by, changed_at, contract_signed, note, evidence_message_id, surcharge,
              surcharge_entered_at, surcharge_entered_by)
              VALUES (%L, %L, 'PICKING', 'Kho B', '0907654321', '9 Hai Ba Trung', '26737', 'Da Kao', '79',
              'Ho Chi Minh', 'VN', %L, now(), %L, %L, %L, %s, %s, %s)$$,
           id, (SELECT order_id FROM fx), (SELECT user_id FROM fx), signed,
           CASE WHEN signed THEN 'customer agreed' END, CASE WHEN signed THEN (SELECT message_id FROM fx) END,
           coalesce(surcharge, 'NULL'), CASE WHEN entered THEN 'now()' ELSE 'NULL' END,
           CASE WHEN entered THEN quote_literal((SELECT user_id FROM fx)) ELSE 'NULL' END)
$f$;

-- 1. Recorded with no surcharge after signing; a surcharge always with its entry.
SELECT pg_temp.expect_fail('a surcharge is never without its entry',
    pg_temp.change_sql(gen_random_uuid(), true, '0', false));
SELECT pg_temp.expect_fail('an entry is never without its surcharge',
    pg_temp.change_sql(gen_random_uuid(), true, NULL, true));
SELECT pg_temp.expect_fail('a change before signing takes no surcharge',
    pg_temp.change_sql(gen_random_uuid(), false, '0', true));
SELECT pg_temp.expect_ok('a change after signing is recorded, its surcharge pending',
    pg_temp.change_sql((SELECT change_id FROM fx), true, NULL, false));
SELECT pg_temp.expect_ok('a change before signing is recorded with none',
    pg_temp.change_sql((SELECT draft_id FROM fx), false, NULL, false));

-- 2. The entry: the one update the table takes.
SELECT pg_temp.expect_fail('the note is never rewritten',
    format($$UPDATE ordering.order_address_change SET note = 'other' WHERE id = %L$$, (SELECT change_id FROM fx)));
SELECT pg_temp.expect_fail('nor rewritten with the entry',
    format($$UPDATE ordering.order_address_change SET note = 'other', surcharge = 0, surcharge_entered_at = now(),
              surcharge_entered_by = %L WHERE id = %L$$, (SELECT user_id FROM fx), (SELECT change_id FROM fx)));
SELECT pg_temp.expect_fail('a surcharge above 0 names its fee item',
    format($$UPDATE ordering.order_address_change SET surcharge = 100000, surcharge_tax_rate = 8,
              surcharge_tax_amount = 8000, surcharge_entered_at = now(), surcharge_entered_by = %L WHERE id = %L$$,
           (SELECT user_id FROM fx), (SELECT change_id FROM fx)));
SELECT pg_temp.expect_fail('a change before signing takes no entry',
    format($$UPDATE ordering.order_address_change SET surcharge = 0, surcharge_entered_at = now(),
              surcharge_entered_by = %L WHERE id = %L$$, (SELECT user_id FROM fx), (SELECT draft_id FROM fx)));
SELECT pg_temp.expect_ok('the Accountant enters 0',
    format($$UPDATE ordering.order_address_change SET surcharge = 0, surcharge_entered_at = now(),
              surcharge_entered_by = %L, version = version + 1 WHERE id = %L$$,
           (SELECT user_id FROM fx), (SELECT change_id FROM fx)));
SELECT pg_temp.expect_fail('an entered surcharge is not entered again',
    format($$UPDATE ordering.order_address_change SET surcharge = 5, surcharge_entered_at = now() WHERE id = %L$$,
           (SELECT change_id FROM fx)));
SELECT pg_temp.expect_fail('a change is not deleted',
    format($$DELETE FROM ordering.order_address_change WHERE id = %L$$, (SELECT change_id FROM fx)));

ROLLBACK;
