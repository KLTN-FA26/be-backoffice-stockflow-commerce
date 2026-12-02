-- =============================================================================
-- Coordinates of an address (kltn-docs 18 BR-13, 14 BR-24, 17 BR-32; V20270201000100-300): every table
-- that keeps a point refuses half a point, an unknown source and a point outside Vietnam, and a labelled order's
-- point is locked with the rest of its delivery address (tg_order_label_lock). Needs the demo seed; rolled back.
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

-- G0: nothing is backfilled (18 BR-13, open question G15) - every row the seed wrote has no point.
SELECT pg_temp.expect_true('G0 no address of the seed has a point',
    NOT EXISTS (SELECT 1 FROM customer.address WHERE latitude IS NOT NULL OR geo_source IS NOT NULL)
    AND NOT EXISTS (SELECT 1 FROM ordering.customer_order WHERE shipping_latitude IS NOT NULL));

-- The address book.
SELECT pg_temp.expect_ok('G1 an address gets a whole Goong point', $q$
    UPDATE customer.address SET latitude = 21.180561, longitude = 105.762390, geo_source = 'GOONG'
     WHERE id = (SELECT id FROM customer.address ORDER BY id LIMIT 1) $q$);
SELECT pg_temp.expect_fail('G2 a latitude alone', $q$
    UPDATE customer.address SET longitude = NULL WHERE id = (SELECT id FROM customer.address ORDER BY id LIMIT 1) $q$);
SELECT pg_temp.expect_fail('G3 a point with no source', $q$
    UPDATE customer.address SET geo_source = NULL WHERE id = (SELECT id FROM customer.address ORDER BY id LIMIT 1) $q$);
SELECT pg_temp.expect_fail('G4 a source other than GOONG', $q$
    UPDATE customer.address SET geo_source = 'GOOGLE' WHERE id = (SELECT id FROM customer.address ORDER BY id LIMIT 1) $q$);
SELECT pg_temp.expect_fail('G5 latitude and longitude swapped (outside Vietnam)', $q$
    UPDATE customer.address SET latitude = 105.762390, longitude = 21.180561
     WHERE id = (SELECT id FROM customer.address ORDER BY id LIMIT 1) $q$);
SELECT pg_temp.expect_fail('G6 a source with no point', $q$
    UPDATE customer.address SET latitude = NULL, longitude = NULL
     WHERE id = (SELECT id FROM customer.address ORDER BY id LIMIT 1) $q$);
SELECT pg_temp.expect_ok('G7 the point cleared whole (the text was edited after the pick)', $q$
    UPDATE customer.address SET latitude = NULL, longitude = NULL, geo_source = NULL
     WHERE id = (SELECT id FROM customer.address ORDER BY id LIMIT 1) $q$);

-- The order's snapshot, before its first label.
SELECT pg_temp.expect_ok('G8 an unlabelled order takes a whole shipping point', $q$
    UPDATE ordering.customer_order
       SET shipping_latitude = 10.776889, shipping_longitude = 106.700806, shipping_geo_source = 'GOONG'
     WHERE id = (SELECT id FROM ordering.customer_order WHERE first_labeled_at IS NULL ORDER BY id LIMIT 1) $q$);
SELECT pg_temp.expect_fail('G9 half a shipping point', $q$
    UPDATE ordering.customer_order SET shipping_longitude = NULL
     WHERE id = (SELECT id FROM ordering.customer_order WHERE first_labeled_at IS NULL ORDER BY id LIMIT 1) $q$);
SELECT pg_temp.expect_fail('G10 half a billing point', $q$
    UPDATE ordering.customer_order SET billing_latitude = 10.776889
     WHERE id = (SELECT id FROM ordering.customer_order ORDER BY id LIMIT 1) $q$);

-- 17 BR-16: once labelled, the point is part of the locked delivery address.
SELECT pg_temp.expect_true('G11 the seed has a labelled order',
    EXISTS (SELECT 1 FROM ordering.customer_order WHERE first_labeled_at IS NOT NULL));
SELECT pg_temp.expect_fail('G12 a labelled order''s point does not change', $q$
    UPDATE ordering.customer_order
       SET shipping_latitude = 10.776889, shipping_longitude = 106.700806, shipping_geo_source = 'GOONG'
     WHERE id = (SELECT id FROM ordering.customer_order WHERE first_labeled_at IS NOT NULL ORDER BY id LIMIT 1) $q$);

-- An address change keeps the point of each side (the history is append-only: rows are inserted).
SELECT pg_temp.expect_fail('G13 half a point on the new side of an address change', $q$
    INSERT INTO ordering.order_address_change (id, order_id, order_status, new_recipient_name, new_phone, new_line1,
           new_ward_code, new_ward_name, new_province_code, new_province_name, new_country_code, changed_by,
           changed_at, new_latitude)
    SELECT gen_random_uuid(), o.id, o.status, 'Kho', '0901234567', 'Lô CN3', '10507', 'Quang Minh', '01', 'Hà Nội',
           'VN', (SELECT id FROM identity.app_user ORDER BY id LIMIT 1), NOW(), 21.180561
      FROM ordering.customer_order o ORDER BY o.id LIMIT 1 $q$);
SELECT pg_temp.expect_ok('G13b a whole point on the new side, none on the previous', $q$
    INSERT INTO ordering.order_address_change (id, order_id, order_status, new_recipient_name, new_phone, new_line1,
           new_ward_code, new_ward_name, new_province_code, new_province_name, new_country_code, changed_by,
           changed_at, new_latitude, new_longitude, new_geo_source)
    SELECT gen_random_uuid(), o.id, o.status, 'Kho', '0901234567', 'Lô CN3', '10507', 'Quang Minh', '01', 'Hà Nội',
           'VN', (SELECT id FROM identity.app_user ORDER BY id LIMIT 1), NOW(), 21.180561, 105.762390, 'GOONG'
      FROM ordering.customer_order o ORDER BY o.id LIMIT 1 $q$);

-- The grant (V20270201000400): whoever may enter an address may ask for suggestions.
SELECT pg_temp.expect_true('G17 every role that edits an address book may ask for suggestions',
    NOT EXISTS (SELECT 1 FROM identity.role_permission rp JOIN identity.permission p ON p.id = rp.permission_id
                 WHERE p.code IN ('customer-addresses:CREATE', 'customer-addresses:UPDATE',
                                  'sales-order-addresses:UPDATE')
                   AND NOT EXISTS (SELECT 1 FROM identity.role_permission g
                                     JOIN identity.permission s ON s.id = g.permission_id
                                    WHERE g.role_id = rp.role_id AND s.code = 'address-suggestions:READ')));

ROLLBACK;
\echo 'PASS 99_address_geo'
