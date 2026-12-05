-- Delivery intent must not permit duplicates, unknown reminder kinds, missing dates or orphan installments.
\set ON_ERROR_STOP on
BEGIN;
CREATE FUNCTION pg_temp.reminder_expect_failure(stmt text, expected_state text) RETURNS void LANGUAGE plpgsql AS $$
DECLARE actual_state text;
BEGIN
    BEGIN
        EXECUTE stmt;
    EXCEPTION WHEN OTHERS THEN
        GET STACKED DIAGNOSTICS actual_state = RETURNED_SQLSTATE;
        IF actual_state = expected_state THEN RETURN; END IF;
        RAISE EXCEPTION 'Expected %, got %: %', expected_state, actual_state, SQLERRM;
    END;
    RAISE EXCEPTION 'Database accepted invalid reminder: %', stmt;
END $$;

DO $$
DECLARE installment uuid; first_id uuid := gen_random_uuid();
BEGIN
    SELECT id INTO STRICT installment FROM payment.installment ORDER BY id LIMIT 1;
    INSERT INTO payment.installment_reminder(id, installment_id, kind, due_date)
        VALUES (first_id, installment, 'ON_DATE', DATE '2099-01-01');
    PERFORM pg_temp.reminder_expect_failure(format(
        'INSERT INTO payment.installment_reminder(id, installment_id, kind, due_date) VALUES (gen_random_uuid(), %L, %L, %L)',
        installment, 'ON_DATE', '2099-01-01'), '23505');
    -- A moved date and a different kind are both new delivery intents.
    INSERT INTO payment.installment_reminder(id, installment_id, kind, due_date) VALUES
        (gen_random_uuid(), installment, 'ON_DATE', DATE '2099-01-02'),
        (gen_random_uuid(), installment, 'ONE_DAY_OVERDUE', DATE '2099-01-01');
    PERFORM pg_temp.reminder_expect_failure(format(
        'INSERT INTO payment.installment_reminder(id, installment_id, kind, due_date) VALUES (gen_random_uuid(), %L, %L, CURRENT_DATE)',
        installment, 'AUTO_CANCEL'), '23514');
    PERFORM pg_temp.reminder_expect_failure(format(
        'INSERT INTO payment.installment_reminder(id, installment_id, kind, due_date) VALUES (gen_random_uuid(), %L, %L, NULL)',
        installment, 'ON_DATE'), '23502');
    PERFORM pg_temp.reminder_expect_failure(
        'INSERT INTO payment.installment_reminder(id, installment_id, kind, due_date) VALUES (gen_random_uuid(), gen_random_uuid(), ''ON_DATE'', CURRENT_DATE)',
        '23503');
END $$;
ROLLBACK;
