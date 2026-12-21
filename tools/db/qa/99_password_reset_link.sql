-- =============================================================================
-- Self-service password reset links (V20270422000201): digest only, short-lived, one end, one open per account.
-- Rolled back at the end.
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

INSERT INTO identity.app_user (id, username, email, password_hash, status, version, created_at)
VALUES (md5('qa:reset:user')::uuid, 'qa.reset@example.test', 'qa.reset@example.test', '{bcrypt}x', 'ACTIVE', 0, NOW());

\echo '--- password reset links (identity.password_reset_link)'
SELECT pg_temp.expect_ok('R1 an open link of 30 minutes', $q$
    INSERT INTO identity.password_reset_link (id, user_id, token_digest, issued_at, expires_at)
    VALUES (md5('qa:reset:l1')::uuid, md5('qa:reset:user')::uuid, repeat('a', 64), now(), now() + interval '30 minutes') $q$);
SELECT pg_temp.expect_fail('R2 a second open link of the same account', $q$
    INSERT INTO identity.password_reset_link (id, user_id, token_digest, issued_at, expires_at)
    VALUES (gen_random_uuid(), md5('qa:reset:user')::uuid, repeat('b', 64), now(), now() + interval '30 minutes') $q$);
SELECT pg_temp.expect_fail('R3 a raw token instead of a digest', $q$
    INSERT INTO identity.password_reset_link (id, user_id, token_digest, issued_at, expires_at)
    VALUES (gen_random_uuid(), md5('qa:reset:user')::uuid, rpad('AbC_-', 64, 'x'), now() - interval '1 hour',
            now() - interval '30 minutes') $q$);
SELECT pg_temp.expect_fail('R4 a link living longer than a day', $q$
    INSERT INTO identity.password_reset_link (id, user_id, token_digest, issued_at, expires_at, revoked_at)
    VALUES (gen_random_uuid(), md5('qa:reset:user')::uuid, repeat('c', 64), now(), now() + interval '25 hours', now()) $q$);
SELECT pg_temp.expect_fail('R5 a link expiring before it is issued', $q$
    INSERT INTO identity.password_reset_link (id, user_id, token_digest, issued_at, expires_at, revoked_at)
    VALUES (gen_random_uuid(), md5('qa:reset:user')::uuid, repeat('d', 64), now(), now() - interval '1 minute', now()) $q$);
SELECT pg_temp.expect_fail('R6 consumed after it expired', $q$
    UPDATE identity.password_reset_link SET consumed_at = expires_at WHERE id = md5('qa:reset:l1')::uuid $q$);
SELECT pg_temp.expect_fail('R7 consumed and revoked', $q$
    UPDATE identity.password_reset_link SET consumed_at = issued_at, revoked_at = issued_at
    WHERE id = md5('qa:reset:l1')::uuid $q$);
SELECT pg_temp.expect_fail('R8 revoked before it was issued', $q$
    UPDATE identity.password_reset_link SET revoked_at = issued_at - interval '1 second'
    WHERE id = md5('qa:reset:l1')::uuid $q$);
SELECT pg_temp.expect_fail('R9 a second link with the same digest', $q$
    INSERT INTO identity.password_reset_link (id, user_id, token_digest, issued_at, expires_at, revoked_at)
    VALUES (gen_random_uuid(), md5('qa:reset:user')::uuid, repeat('a', 64), now(), now() + interval '1 hour', now()) $q$);
SELECT pg_temp.expect_fail('R10 a link of no account', $q$
    INSERT INTO identity.password_reset_link (id, user_id, token_digest, issued_at, expires_at)
    VALUES (gen_random_uuid(), gen_random_uuid(), repeat('e', 64), now(), now() + interval '1 hour') $q$);
SELECT pg_temp.expect_ok('R11 revoked, then a new open link', $q$
    UPDATE identity.password_reset_link SET revoked_at = now() WHERE id = md5('qa:reset:l1')::uuid;
    INSERT INTO identity.password_reset_link (id, user_id, token_digest, issued_at, expires_at)
    VALUES (gen_random_uuid(), md5('qa:reset:user')::uuid, repeat('f', 64), now(), now() + interval '30 minutes') $q$);

ROLLBACK;
\echo 'PASS 99_password_reset_link'
