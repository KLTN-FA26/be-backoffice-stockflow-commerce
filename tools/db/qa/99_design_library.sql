-- =============================================================================
-- The studio's library (V20270422000600, V20270422000610; kltn-docs 12 §4.13, BR-27). Rolled back.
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

SELECT pg_temp.expect_true('DL0 the thirteen groups', (SELECT count(*) FILTER (WHERE kind = 'BACKGROUND') >= 6
    AND count(*) FILTER (WHERE kind = 'ELEMENT') >= 7 FROM design.design_library_group));
SELECT pg_temp.expect_true('DL0b both managing roles hold the five permissions, and nobody else', (
    SELECT count(*) = 10 AND bool_and(r.code IN ('SALES_MANAGER', 'SYSTEM_ADMIN'))
      FROM identity.role_permission rp
      JOIN identity.app_role r ON r.id = rp.role_id
      JOIN identity.permission p ON p.id = rp.permission_id
     WHERE p.resource = 'design-library'));

INSERT INTO design.design_library_group (id, kind, name, sort_order, version, created_at)
VALUES (md5('qa:library:background')::uuid, 'BACKGROUND', 'QA nền', 0, 0, NOW()),
       (md5('qa:library:element')::uuid, 'ELEMENT', 'QA hinh', 0, 0, NOW());

-- A statement inserting one element; each case changes one value of it.
CREATE FUNCTION pg_temp.item(item_name TEXT, grp TEXT DEFAULT 'element', colours TEXT DEFAULT '["#111111"]',
                             colour_count INT DEFAULT 1, status TEXT DEFAULT 'ACTIVE',
                             skey TEXT DEFAULT NULL, shapes TEXT DEFAULT '[{"slot":0,"rule":"nonzero","d":"M 0 0"}]',
                             width NUMERIC DEFAULT 1000, size BIGINT DEFAULT 10) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$INSERT INTO design.design_library_item (id, kind, group_id, name, drawing_key, width, height, shapes,
                         colours, colour_count, source_key, source_name, source_size, source_sha256, status, sort_order,
                         version, created_at)
                  VALUES (gen_random_uuid(), 'ELEMENT', %L, %L, repeat('a', 64), %s, 500, %L, %L, %s, %L, 'a.svg', %s,
                          repeat('b', 64), %L, 0, 0, NOW())$f$,
                  md5('qa:library:' || grp)::uuid, item_name, width, shapes, colours, colour_count,
                  coalesce(skey, 'design-library/2027/04/' || gen_random_uuid() || '.svg'), size, status)
$$;

SELECT pg_temp.expect_ok('DL1 an element in an element group', pg_temp.item('QA mui ten'));
SELECT pg_temp.expect_fail('DL2 an element in a background group', pg_temp.item('QA lạc nhóm', 'background'));
-- Without marks on purpose: the database runs on the C collation, whose lower() only folds a-z.
SELECT pg_temp.expect_fail('DL3 the same name in another case', pg_temp.item('QA MUI TEN'));
SELECT pg_temp.expect_fail('DL4 five colours', pg_temp.item('QA năm màu',
    colours => '["#111111","#222222","#333333","#444444","#555555"]', colour_count => 5));
SELECT pg_temp.expect_fail('DL5 a count that does not match its colours', pg_temp.item('QA đếm sai', colour_count => 2));
SELECT pg_temp.expect_fail('DL6 colours that are no list', pg_temp.item('QA không phải mảng', colours => '"#111111"'));
SELECT pg_temp.expect_fail('DL7 no shape', pg_temp.item('QA rỗng', shapes => '[]'));
SELECT pg_temp.expect_fail('DL8 a status that is none', pg_temp.item('QA trạng thái', status => 'DRAFT'));
SELECT pg_temp.expect_fail('DL9 a file kept elsewhere', pg_temp.item('QA chỗ khác', skey => 'design-assets/a.svg'));
SELECT pg_temp.expect_fail('DL10 a frame wider than 1000', pg_temp.item('QA quá khổ', width => 1000.5));
SELECT pg_temp.expect_fail('DL11 an empty file', pg_temp.item('QA tệp rỗng', size => 0));
SELECT pg_temp.expect_fail('DL12 a blank name', pg_temp.item('  '));
SELECT pg_temp.expect_fail('DL13 deleting a group that holds an item',
    $q$DELETE FROM design.design_library_group WHERE id = md5('qa:library:element')::uuid$q$);
SELECT pg_temp.expect_fail('DL14 a group named twice in its kind', $q$
    INSERT INTO design.design_library_group (id, kind, name, sort_order, version, created_at)
    VALUES (gen_random_uuid(), 'ELEMENT', 'qa HINH', 0, 0, NOW()) $q$);

-- Text templates (V20270424000100; BR-28).
SELECT pg_temp.expect_true('DL15 the five groups of texts',
    (SELECT count(*) >= 5 FROM design.design_library_group WHERE kind = 'TEXT'));
INSERT INTO design.design_library_group (id, kind, name, sort_order, version, created_at)
VALUES (md5('qa:library:text')::uuid, 'TEXT', 'QA chữ', 0, 0, NOW());
CREATE FUNCTION pg_temp.words(text_name TEXT, grp TEXT DEFAULT 'text', parts TEXT DEFAULT '[{"content":"A"}]',
                              colours TEXT DEFAULT '["#111111"]', colour_count INT DEFAULT 1,
                              fonts TEXT DEFAULT '{mali}', kind TEXT DEFAULT 'TEXT') RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$INSERT INTO design.design_library_text (id, kind, group_id, name, parts, colours, colour_count,
                         font_codes, status, sort_order, version, created_at)
                  VALUES (gen_random_uuid(), %L, %L, %L, %L, %L, %s, %L, 'ACTIVE', 0, 0, NOW())$f$,
                  kind, md5('qa:library:' || grp)::uuid, text_name, parts, colours, colour_count, fonts)
$$;
SELECT pg_temp.expect_ok('DL16 a text in a group of texts', pg_temp.words('QA cam on'));
SELECT pg_temp.expect_fail('DL17 a text in an element group', pg_temp.words('QA lạc', 'element'));
SELECT pg_temp.expect_fail('DL18 a text that calls itself an element', pg_temp.words('QA lạc', 'element',
    kind => 'ELEMENT'));
SELECT pg_temp.expect_fail('DL19 the same name in another case', pg_temp.words('QA CAM ON'));
SELECT pg_temp.expect_fail('DL20 no part', pg_temp.words('QA rỗng', parts => '[]'));
SELECT pg_temp.expect_fail('DL21 seven colours', pg_temp.words('QA bảy màu',
    colours => '["#1","#2","#3","#4","#5","#6","#7"]', colour_count => 7));
SELECT pg_temp.expect_fail('DL22 no font', pg_temp.words('QA không phông', fonts => '{}'));
ROLLBACK;
\echo 'PASS 99_design_library'
