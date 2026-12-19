-- =============================================================================
-- Adversarial checks + happy paths: a producer's address point picked with Goong (V20270421009300, owner decision
-- 2026-12-19) - ck_producer_coordinates_range / _pair / _address - and the demo producers' points
-- (db/demo V20270421009400). Rolled back at the end.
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
END $$;

CREATE FUNCTION pg_temp.expect_true(label TEXT, condition BOOLEAN) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF condition IS NOT TRUE THEN
        RAISE EXCEPTION 'FAIL  %', label;
    END IF;
    RAISE NOTICE 'ok    %', label;
END $$;

\echo '--- a producer address point (V20270421009300)'
SELECT pg_temp.expect_fail('PC1 a latitude with no longitude', $q$
    INSERT INTO ordering.producer (id, code, name, channel, address, latitude)
    VALUES (gen_random_uuid(), 'QA-PC1', 'Xuong', 'PDF', 'KCN Amata', 10.957) $q$);
SELECT pg_temp.expect_fail('PC2 a longitude with no latitude', $q$
    INSERT INTO ordering.producer (id, code, name, channel, address, longitude)
    VALUES (gen_random_uuid(), 'QA-PC2', 'Xuong', 'PDF', 'KCN Amata', 106.874) $q$);
SELECT pg_temp.expect_fail('PC3 a latitude above 90', $q$
    INSERT INTO ordering.producer (id, code, name, channel, address, latitude, longitude)
    VALUES (gen_random_uuid(), 'QA-PC3', 'Xuong', 'PDF', 'KCN Amata', 90.000001, 106) $q$);
SELECT pg_temp.expect_fail('PC4 a latitude below -90', $q$
    INSERT INTO ordering.producer (id, code, name, channel, address, latitude, longitude)
    VALUES (gen_random_uuid(), 'QA-PC4', 'Xuong', 'PDF', 'KCN Amata', -90.5, 106) $q$);
SELECT pg_temp.expect_fail('PC5 a longitude above 180', $q$
    INSERT INTO ordering.producer (id, code, name, channel, address, latitude, longitude)
    VALUES (gen_random_uuid(), 'QA-PC5', 'Xuong', 'PDF', 'KCN Amata', 10, 180.000001) $q$);
SELECT pg_temp.expect_fail('PC6 a longitude below -180', $q$
    INSERT INTO ordering.producer (id, code, name, channel, address, latitude, longitude)
    VALUES (gen_random_uuid(), 'QA-PC6', 'Xuong', 'PDF', 'KCN Amata', 10, -181) $q$);
SELECT pg_temp.expect_fail('PC7 a point with no address', $q$
    INSERT INTO ordering.producer (id, code, name, channel, latitude, longitude)
    VALUES (gen_random_uuid(), 'QA-PC7', 'Xuong', 'PDF', 10.957, 106.874) $q$);
SELECT pg_temp.expect_ok('PC8 an address with its point; the edges of the range', $q$
    INSERT INTO ordering.producer (id, code, name, channel, address, latitude, longitude)
    VALUES (md5('qa-pc:a')::uuid, 'QA-PC8', 'Xuong', 'PDF', 'KCN Amata', 10.957, 106.874),
           (md5('qa-pc:b')::uuid, 'QA-PC8B', 'Xuong', 'PDF', 'Edge', -90, 180),
           (md5('qa-pc:c')::uuid, 'QA-PC8C', 'Xuong', 'PDF', 'Edge', 90, -180) $q$);
SELECT pg_temp.expect_ok('PC9 an address with no point (a producer of before)', $q$
    INSERT INTO ordering.producer (id, code, name, channel, address)
    VALUES (gen_random_uuid(), 'QA-PC9', 'Xuong', 'PDF', 'KCN Tan Tao') $q$);
SELECT pg_temp.expect_fail('PC10 the point dropped by halves', $q$
    UPDATE ordering.producer SET longitude = NULL WHERE id = md5('qa-pc:a')::uuid $q$);
SELECT pg_temp.expect_fail('PC11 the address taken away from under its point', $q$
    UPDATE ordering.producer SET address = NULL WHERE id = md5('qa-pc:a')::uuid $q$);
SELECT pg_temp.expect_true('PC12 kept at 6 decimal places',
    (SELECT latitude = 10.957000 AND scale(latitude) = 6 FROM ordering.producer WHERE id = md5('qa-pc:a')::uuid));

\echo '--- the demo producers (db/demo V20270421009400)'
SELECT pg_temp.expect_true('PC13 every producer with an address has its point, inside Vietnam, when the demo seed ran',
    NOT EXISTS (SELECT 1 FROM ordering.producer WHERE code IN ('INDN', 'INLX'))
    OR NOT EXISTS (SELECT 1 FROM ordering.producer
                    WHERE code IN ('INDN', 'INLX') AND address IS NOT NULL
                      AND (latitude IS NULL OR latitude NOT BETWEEN 6 AND 24 OR longitude NOT BETWEEN 102 AND 118)));

\echo '--- the producer form asks Goong (V20270421009500)'
SELECT pg_temp.expect_true('PC14 every role that registers or edits producers may ask for address suggestions',
    NOT EXISTS (SELECT 1 FROM identity.role_permission rp JOIN identity.permission p ON p.id = rp.permission_id
                 WHERE p.code IN ('sales-producers:CREATE', 'sales-producers:UPDATE')
                   AND NOT EXISTS (SELECT 1 FROM identity.role_permission g
                                     JOIN identity.permission s ON s.id = g.permission_id
                                    WHERE g.role_id = rp.role_id AND s.code = 'address-suggestions:READ')));
SELECT pg_temp.expect_true('PC15 the Production Coordinator holds it',
    EXISTS (SELECT 1 FROM identity.role_permission rp JOIN identity.permission p ON p.id = rp.permission_id
              JOIN identity.app_role r ON r.id = rp.role_id
             WHERE r.code = 'PRODUCTION_COORDINATOR' AND p.code = 'address-suggestions:READ'));

ROLLBACK;
