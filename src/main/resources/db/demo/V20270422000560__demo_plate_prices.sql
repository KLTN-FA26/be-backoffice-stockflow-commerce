-- =============================================================================
-- Demo: the price of one plate by print method (owner decision 2026-12-23), entered by the demo Sales Manager. The live
-- sets with no cost take it, as they do when the Sales Manager saves a price in the application; a set that has a cost
-- keeps it - it was agreed, or typed, before the list existed.
-- =============================================================================

DO $$
DECLARE
    manager UUID := (SELECT id FROM identity.app_user WHERE username = 'demo.truongkd');
    listed RECORD;
    waiting RECORD;
    row_id UUID;
BEGIN
    IF manager IS NULL THEN
        RAISE EXCEPTION 'demo.truongkd is missing: the plate prices have nobody to be entered by';
    END IF;
    FOR listed IN
        SELECT v.code, v.unit_price
          FROM (VALUES ('SCREEN', 250000), ('FLEXO', 500000), ('OFFSET', 400000), ('DRY_OFFSET', 450000))
               v (code, unit_price)
         ORDER BY v.code
    LOOP
        row_id := md5('demo:plate-price:' || listed.code)::uuid;
        INSERT INTO ordering.plate_price (id, method_code, unit_price, updated_by, created_at, created_by)
        VALUES (row_id, listed.code, listed.unit_price, manager, now(), manager::text);
        INSERT INTO ordering.plate_price_change (id, plate_price_id, action, method_code, unit_price_after, note,
                                                 changed_by, changed_at)
        VALUES (md5('demo:plate-price-change:' || listed.code)::uuid, row_id, 'CREATE', listed.code, listed.unit_price,
                'Giá khởi tạo', manager, now());
        FOR waiting IN
            SELECT s.id, s.plate_count FROM ordering.plate_set s
             WHERE s.method_code = listed.code AND s.status <> 'RETIRED' AND s.cost IS NULL AND s.plate_count > 0
             ORDER BY s.id
        LOOP
            INSERT INTO ordering.plate_set_change (id, plate_set_id, action, cost_before, cost_after, note, changed_by,
                                                   changed_at)
            VALUES (md5('demo:plate-change:listed:' || waiting.id)::uuid, waiting.id, 'COST_CORRECTED', NULL,
                    listed.unit_price * waiting.plate_count, 'Theo bảng giá khuôn', manager, now());
            UPDATE ordering.plate_set
               SET cost = listed.unit_price * waiting.plate_count, unit_price = listed.unit_price,
                   version = version + 1, last_modified_at = now(), last_modified_by = manager::text
             WHERE id = waiting.id;
        END LOOP;
    END LOOP;
END
$$;
