-- =============================================================================
-- Adversarial checks: P7c - a shortfall settled by a reduction or a make-up delivery (V20270401000800,
-- V20270401000900; kltn-docs 17 §4.6 step 20, §4.16 steps 71-74, BR-40, BR-41; GT-12, GT-20; TT-9). The cartons
-- reduced and made up are settled on the delivery with exceptions' lines, exactly as its cards say, never more than it
-- carried; an order is DELIVERED only once nothing of such a delivery is missing and every make-up was delivered; a
-- make-up's warehouse, batch and release are written once; its holds and its pick are a make-up's. Needs the demo seed
-- (its trip H, delivered with exceptions: 5 cartons carried, 3 received). Rolled back at the end.
-- =============================================================================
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

CREATE TEMP TABLE fx AS
SELECT s.id AS shipment_id, s.order_id, s.delivery_batch_id, l.order_line_id, o.status AS order_status,
       o.shipping_warehouse_id AS warehouse_id,
       (SELECT id FROM identity.app_user ORDER BY id LIMIT 1) AS user_id,
       (SELECT id FROM ordering.order_shipment WHERE status = 'DELIVERED' ORDER BY id LIMIT 1) AS delivered_id,
       gen_random_uuid() AS card_id, gen_random_uuid() AS reduction_id
  FROM ordering.order_shipment s
  JOIN ordering.order_shipment_line l ON l.shipment_id = s.id
  JOIN ordering.customer_order o ON o.id = s.order_id
 WHERE s.status = 'DELIVERED_WITH_EXCEPTIONS' ORDER BY s.id, l.order_line_id LIMIT 1;
SELECT pg_temp.expect_true('the demo has a delivery with exceptions of a shipped order, 2 cartons missing',
    (SELECT count(*) FROM fx) = 1 AND (SELECT order_status FROM fx) = 'SHIPPED'
    AND (SELECT (sl.quantity / ol.units_per_carton) - sl.received_cartons
           FROM ordering.order_shipment_line sl JOIN ordering.order_line ol ON ol.id = sl.order_line_id
          WHERE sl.shipment_id = (SELECT shipment_id FROM fx) AND sl.order_line_id = (SELECT order_line_id FROM fx))
        = 2);

-- 1. the settled cartons on the shipment's lines -------------------------------------------------------------------------
SELECT pg_temp.expect_fail('cartons are reduced on a delivery with exceptions only',
    format($$UPDATE ordering.order_shipment_line SET reduced_cartons = 1 WHERE shipment_id = %L$$,
           (SELECT delivered_id FROM fx)));
SELECT pg_temp.expect_fail('received, reduced and made up never exceed what the shipment carried',
    format($$UPDATE ordering.order_shipment_line SET made_up_cartons = 3 WHERE shipment_id = %L AND order_line_id = %L$$,
           (SELECT shipment_id FROM fx), (SELECT order_line_id FROM fx)));
SELECT pg_temp.expect_fail('a count is never negative',
    format($$UPDATE ordering.order_shipment_line SET reduced_cartons = -1 WHERE shipment_id = %L$$,
           (SELECT shipment_id FROM fx)));
SELECT pg_temp.expect_fail('cartons reduced are what a reduction in force says (none here)',
    format($$UPDATE ordering.order_shipment_line SET reduced_cartons = 2 WHERE shipment_id = %L AND order_line_id = %L$$,
           (SELECT shipment_id FROM fx), (SELECT order_line_id FROM fx)));
SELECT pg_temp.expect_fail('an order is not DELIVERED while a delivery with exceptions misses cartons (BR-40)',
    format($$UPDATE ordering.customer_order SET status = 'DELIVERED', delivered_at = now() WHERE id = %L$$,
           (SELECT order_id FROM fx)));

-- 2. a make-up carried out ---------------------------------------------------------------------------------------------
SELECT pg_temp.expect_ok('a card above the threshold, its line, the customer chooses a separate make-up',
    format($$INSERT INTO ordering.delivery_shortfall_card (id, code, order_id, shipment_id, delivery_batch_id,
              delivered_on, shipment_cartons, missing_cartons, threshold_percent, threshold_cartons, above_threshold,
              legacy_contract, choose_due_on, status)
              VALUES (%L, 'QA-MU-1', %L, %L, %L, current_date, 5, 2, 0, 0, true, false, current_date + 7, 'SENT');
             INSERT INTO ordering.delivery_shortfall_card_line (card_id, order_line_id, sku, shipment_cartons,
              received_cartons, missing_cartons, reasons) VALUES (%L, %L, 'QA', 5, 3, 2, '{MISSING}');
             UPDATE ordering.delivery_shortfall_card SET status = 'ANSWERED', choice = 'MAKE_UP_SEPARATE',
              choice_source = 'CUSTOMER', chosen_at = now(), chosen_by = %L, choice_snapshot = '{}' WHERE id = %L$$,
           (SELECT card_id FROM fx), (SELECT order_id FROM fx), (SELECT shipment_id FROM fx),
           (SELECT delivery_batch_id FROM fx), (SELECT card_id FROM fx), (SELECT order_line_id FROM fx),
           (SELECT user_id FROM fx), (SELECT card_id FROM fx)));
SELECT pg_temp.expect_fail('a hold is taken for a make-up carried out only',
    format($$INSERT INTO ordering.delivery_shortfall_card_hold (reservation_id, card_id, order_line_id)
              VALUES ((SELECT id FROM inventory.stock_reservation LIMIT 1), %L, %L)$$,
           (SELECT card_id FROM fx), (SELECT order_line_id FROM fx)));
SELECT pg_temp.expect_fail('a make-up carried out names the warehouse it ships from',
    format($$UPDATE ordering.delivery_shortfall_card SET status = 'EXECUTED', executed_at = now(), executed_by = %L
              WHERE id = %L;
             UPDATE ordering.order_shipment_line SET made_up_cartons = 2 WHERE shipment_id = %L AND order_line_id = %L$$,
           (SELECT user_id FROM fx), (SELECT card_id FROM fx), (SELECT shipment_id FROM fx),
           (SELECT order_line_id FROM fx)));
SELECT pg_temp.expect_fail('a separate make-up rides with no batch',
    format($$UPDATE ordering.delivery_shortfall_card SET status = 'EXECUTED', executed_at = now(), executed_by = %L,
              make_up_warehouse_id = %L, make_up_travels_with_batch_id = %L WHERE id = %L;
             UPDATE ordering.order_shipment_line SET made_up_cartons = 2 WHERE shipment_id = %L AND order_line_id = %L$$,
           (SELECT user_id FROM fx), (SELECT warehouse_id FROM fx), (SELECT delivery_batch_id FROM fx),
           (SELECT card_id FROM fx), (SELECT shipment_id FROM fx), (SELECT order_line_id FROM fx)));
SELECT pg_temp.expect_fail('a make-up carried out leaves its cartons owed again on the shipment in the same step',
    format($$UPDATE ordering.delivery_shortfall_card SET status = 'EXECUTED', executed_at = now(), executed_by = %L,
              make_up_warehouse_id = %L WHERE id = %L$$,
           (SELECT user_id FROM fx), (SELECT warehouse_id FROM fx), (SELECT card_id FROM fx)));
SELECT pg_temp.expect_ok('the make-up carried out: the card EXECUTED, its cartons made up on the shipment',
    format($$UPDATE ordering.delivery_shortfall_card SET status = 'EXECUTED', executed_at = now(), executed_by = %L,
              make_up_warehouse_id = %L WHERE id = %L;
             UPDATE ordering.order_shipment_line SET made_up_cartons = 2 WHERE shipment_id = %L AND order_line_id = %L$$,
           (SELECT user_id FROM fx), (SELECT warehouse_id FROM fx), (SELECT card_id FROM fx),
           (SELECT shipment_id FROM fx), (SELECT order_line_id FROM fx)));
SELECT pg_temp.expect_fail('nothing is left to reduce once the cartons are made up',
    format($$UPDATE ordering.order_shipment_line SET reduced_cartons = 1 WHERE shipment_id = %L AND order_line_id = %L$$,
           (SELECT shipment_id FROM fx), (SELECT order_line_id FROM fx)));
SELECT pg_temp.expect_fail('where a make-up ships from does not change',
    format($$UPDATE ordering.delivery_shortfall_card SET make_up_warehouse_id = (SELECT id FROM warehouse.warehouse
              WHERE id <> %L LIMIT 1) WHERE id = %L$$, (SELECT warehouse_id FROM fx), (SELECT card_id FROM fx)));
SELECT pg_temp.expect_fail('a make-up shipment is named once it is released',
    format($$UPDATE ordering.delivery_shortfall_card SET make_up_shipment_id = %L WHERE id = %L$$,
           (SELECT delivered_id FROM fx), (SELECT card_id FROM fx)));
SELECT pg_temp.expect_fail('a pick of the make-up waits for its release',
    format($$INSERT INTO fulfillment.pick (id, order_id, order_number, warehouse_id, status, delivery_batch_id,
              make_up_card_id, destination, created_at, task_number)
              SELECT gen_random_uuid(), %L, o.order_number, %L, 'PENDING', %L, %L, 'DISPATCH', now(), 'QA-MU-T1'
                FROM ordering.customer_order o WHERE o.id = %L$$,
           (SELECT order_id FROM fx), (SELECT warehouse_id FROM fx), (SELECT delivery_batch_id FROM fx),
           (SELECT card_id FROM fx), (SELECT order_id FROM fx)));
SELECT pg_temp.expect_fail('a release records who released it',
    format($$UPDATE ordering.delivery_shortfall_card SET make_up_released_at = now() WHERE id = %L$$,
           (SELECT card_id FROM fx)));
SELECT pg_temp.expect_ok('the warehouse manager releases the make-up',
    format($$UPDATE ordering.delivery_shortfall_card SET make_up_released_at = now(), make_up_released_by = %L
              WHERE id = %L$$, (SELECT user_id FROM fx), (SELECT card_id FROM fx)));
SELECT pg_temp.expect_fail('a release is recorded once',
    format($$UPDATE ordering.delivery_shortfall_card SET make_up_released_at = now() + interval '1 hour'
              WHERE id = %L$$, (SELECT card_id FROM fx)));
-- The triggers off (they would refuse the case first): the CHECK itself.
SELECT pg_temp.expect_fail('a pick picks a redelivery or a make-up, never both',
    format($$SET LOCAL session_replication_role = replica;
             INSERT INTO fulfillment.pick (id, order_id, order_number, warehouse_id, status, delivery_batch_id,
              make_up_card_id, redelivery_case_id, destination, created_at, task_number)
              SELECT gen_random_uuid(), %L, o.order_number, %L, 'PENDING', %L, %L, %L, 'DISPATCH', now(), 'QA-MU-T2'
                FROM ordering.customer_order o WHERE o.id = %L$$,
           (SELECT order_id FROM fx), (SELECT warehouse_id FROM fx), (SELECT delivery_batch_id FROM fx),
           (SELECT card_id FROM fx), (SELECT card_id FROM fx), (SELECT order_id FROM fx)));
SET session_replication_role = origin;
SELECT pg_temp.expect_fail('a pick of a make-up is of the card''s batch',
    format($$INSERT INTO fulfillment.pick (id, order_id, order_number, warehouse_id, status, delivery_batch_id,
              make_up_card_id, destination, created_at, task_number)
              SELECT gen_random_uuid(), %L, o.order_number, %L, 'PENDING', NULL, %L, 'DISPATCH', now(), 'QA-MU-T3'
                FROM ordering.customer_order o WHERE o.id = %L$$,
           (SELECT order_id FROM fx), (SELECT warehouse_id FROM fx), (SELECT card_id FROM fx),
           (SELECT order_id FROM fx)));
SELECT pg_temp.expect_fail('an order is not DELIVERED before its make-up is (BR-40)',
    format($$UPDATE ordering.customer_order SET status = 'DELIVERED', delivered_at = now() WHERE id = %L$$,
           (SELECT order_id FROM fx)));
SELECT pg_temp.expect_fail('a delivery with a make-up carried out keeps its result',
    format($$UPDATE ordering.order_shipment SET status = 'DELIVERED', received_package_count = NULL WHERE id = %L;
             UPDATE ordering.order_shipment_line SET received_cartons = NULL WHERE shipment_id = %L$$,
           (SELECT shipment_id FROM fx), (SELECT shipment_id FROM fx)));
SELECT pg_temp.expect_fail('the cards are kept',
    format($$DELETE FROM ordering.delivery_shortfall_card WHERE id = %L$$, (SELECT card_id FROM fx)));

-- 3. owner decisions 12/12/2026 -----------------------------------------------------------------------------------------
SELECT pg_temp.expect_fail('a separate make-up is never "switched"',
    format($$UPDATE ordering.delivery_shortfall_card SET make_up_switched_to_separate = TRUE WHERE id = %L$$,
           (SELECT card_id FROM fx)));
-- A make-up production order: the order's received one cloned as a DRAFT of the kind MAKE_UP.
CREATE TEMP TABLE po AS SELECT * FROM ordering.production_order
 WHERE sales_order_id = (SELECT order_id FROM fx) AND delivery_batch_id = (SELECT delivery_batch_id FROM fx) LIMIT 1;
UPDATE po SET id = gen_random_uuid(), code = 'PRD-20261212-9901', status = 'DRAFT', kind = 'MAKE_UP',
              shortfall_card_id = (SELECT card_id FROM fx), sent_at = NULL, sent_by = NULL, workshop_name = NULL,
              production_started_at = NULL, expected_completion_date = NULL, acceptance_note = NULL, version = 0;
CREATE TEMP TABLE pol AS SELECT * FROM ordering.production_order_line
 WHERE production_order_id = (SELECT id FROM ordering.production_order WHERE code <> 'PRD-20261212-9901'
                                AND sales_order_id = (SELECT order_id FROM fx) LIMIT 1)
   AND order_line_id = (SELECT order_line_id FROM fx);
UPDATE pol SET id = gen_random_uuid(), production_order_id = (SELECT id FROM po), received_cartons = 0;
SELECT pg_temp.expect_true('the order has a production order of the batch to clone',
    (SELECT count(*) FROM po) = 1 AND (SELECT count(*) FROM pol) = 1);
SELECT pg_temp.expect_fail('a MAKE_UP names its card',
    $$UPDATE po SET shortfall_card_id = NULL; INSERT INTO ordering.production_order SELECT * FROM po$$);
SELECT pg_temp.expect_fail('a MAKE_UP makes no more cartons than its card misses',
    $$INSERT INTO ordering.production_order SELECT * FROM po;
      INSERT INTO ordering.production_order_line (id, production_order_id, order_line_id, sku, cartons, units_per_carton, design_snapshot_id, print_file_checksum, packing_requirements, received_cartons, plate_set_id)
      SELECT id, production_order_id, order_line_id, sku, 3, units_per_carton, design_snapshot_id, print_file_checksum, packing_requirements, received_cartons, plate_set_id FROM pol$$);
-- V20270422000400: several production orders - one per workshop - may share a card, never more in all than it misses.
SELECT pg_temp.expect_ok('a MAKE_UP of one of the card''s two missing cartons',
    $$INSERT INTO ordering.production_order SELECT * FROM po;
      INSERT INTO ordering.production_order_line (id, production_order_id, order_line_id, sku, cartons, units_per_carton, design_snapshot_id, print_file_checksum, packing_requirements, received_cartons, plate_set_id)
      SELECT gen_random_uuid(), (SELECT id FROM po), order_line_id, sku, 1, units_per_carton, design_snapshot_id, print_file_checksum, packing_requirements, received_cartons, plate_set_id FROM pol$$);
SELECT pg_temp.expect_fail('a second MAKE_UP over what the first leaves',
    $$UPDATE po SET id = gen_random_uuid(), code = 'PRD-20261212-9902';
      INSERT INTO ordering.production_order SELECT * FROM po;
      INSERT INTO ordering.production_order_line (id, production_order_id, order_line_id, sku, cartons, units_per_carton, design_snapshot_id, print_file_checksum, packing_requirements, received_cartons, plate_set_id)
      SELECT gen_random_uuid(), (SELECT id FROM po), order_line_id, sku, 2, units_per_carton, design_snapshot_id, print_file_checksum, packing_requirements, received_cartons, plate_set_id FROM pol$$);
SELECT pg_temp.expect_ok('a second MAKE_UP of the other carton',
    $$UPDATE po SET id = gen_random_uuid(), code = 'PRD-20261212-9902';
      INSERT INTO ordering.production_order SELECT * FROM po;
      INSERT INTO ordering.production_order_line (id, production_order_id, order_line_id, sku, cartons, units_per_carton, design_snapshot_id, print_file_checksum, packing_requirements, received_cartons, plate_set_id)
      SELECT gen_random_uuid(), (SELECT id FROM po), order_line_id, sku, 1, units_per_carton, design_snapshot_id, print_file_checksum, packing_requirements, received_cartons, plate_set_id FROM pol$$);
SELECT pg_temp.expect_fail('a third while both are open',
    $$UPDATE po SET id = gen_random_uuid(), code = 'PRD-20261212-9903';
      INSERT INTO ordering.production_order SELECT * FROM po;
      INSERT INTO ordering.production_order_line (id, production_order_id, order_line_id, sku, cartons, units_per_carton, design_snapshot_id, print_file_checksum, packing_requirements, received_cartons, plate_set_id)
      SELECT gen_random_uuid(), (SELECT id FROM po), order_line_id, sku, 1, units_per_carton, design_snapshot_id, print_file_checksum, packing_requirements, received_cartons, plate_set_id FROM pol$$);
SELECT pg_temp.expect_ok('... but not once one was cancelled',
    $$UPDATE ordering.production_order SET status = 'CANCELLED', cancelled_at = NOW(), cancelled_by = drawn_up_by,
             cancellation_reason = 'QA' WHERE code = 'PRD-20261212-9902';
      UPDATE po SET id = gen_random_uuid(), code = 'PRD-20261212-9903';
      INSERT INTO ordering.production_order SELECT * FROM po;
      INSERT INTO ordering.production_order_line (id, production_order_id, order_line_id, sku, cartons, units_per_carton, design_snapshot_id, print_file_checksum, packing_requirements, received_cartons, plate_set_id)
      SELECT gen_random_uuid(), (SELECT id FROM po), order_line_id, sku, 1, units_per_carton, design_snapshot_id, print_file_checksum, packing_requirements, received_cartons, plate_set_id FROM pol$$);
-- Owner 22/12/2026: a carton more for each of the SKU written off as damaged at the make-up's warehouse since it was
-- carried out. The write-offs are fixtures written with the triggers off: one that counts not (k) at a time, then one
-- that does.
CREATE FUNCTION pg_temp.damaged(k TEXT) RETURNS void LANGUAGE plpgsql AS $f$
BEGIN
    SET LOCAL session_replication_role = replica;
    DELETE FROM inventory.stock_adjustment WHERE adjustment_number LIKE 'ADJ-QAMU-%';
    INSERT INTO inventory.stock_adjustment (id, adjustment_number, location_code, sku, lot_number, direction, reason_code,
                                            note, status, requested_by, decided_by, decided_at, posted_at, stock_package_id)
    SELECT gen_random_uuid(), 'ADJ-QAMU-' || k,
           (SELECT l.location_code FROM warehouse.storage_location l
             WHERE (l.warehouse_id = fx.warehouse_id) = (k <> 'elsewhere') ORDER BY l.location_code LIMIT 1),
           CASE WHEN k = 'other-sku' THEN 'QA-OTHER' ELSE pol.sku END, 'QA-LOT',
           CASE WHEN k = 'restock' THEN 'RESTOCK' ELSE 'WRITE_OFF' END,
           CASE WHEN k = 'other-reason' THEN 'OTHER' ELSE 'DAMAGED' END, 'QA',
           CASE WHEN k = 'pending' THEN 'PENDING_APPROVAL' ELSE 'POSTED' END, fx.user_id,
           CASE WHEN k = 'pending' THEN NULL ELSE md5('demo:user:admin')::uuid END,
           CASE WHEN k = 'pending' THEN NULL ELSE NOW() END,
           CASE WHEN k = 'pending' THEN NULL WHEN k = 'before' THEN NOW() - INTERVAL '1 day' ELSE NOW() END,
           gen_random_uuid()
      FROM fx, pol;
    SET LOCAL session_replication_role = origin;
END $f$;
SELECT pg_temp.expect_fail('a third is still refused for a write-off that is ' || k, format(
    $$SELECT pg_temp.damaged(%L);
      UPDATE po SET id = gen_random_uuid(), code = 'PRD-20261212-9904';
      INSERT INTO ordering.production_order SELECT * FROM po;
      INSERT INTO ordering.production_order_line (id, production_order_id, order_line_id, sku, cartons, units_per_carton, design_snapshot_id, print_file_checksum, packing_requirements, received_cartons, plate_set_id)
      SELECT gen_random_uuid(), (SELECT id FROM po), order_line_id, sku, 1, units_per_carton, design_snapshot_id, print_file_checksum, packing_requirements, received_cartons, plate_set_id FROM pol$$, k))
  FROM unnest(ARRAY['pending', 'before', 'elsewhere', 'other-sku', 'other-reason', 'restock']) k;
SELECT pg_temp.damaged('posted');
SELECT pg_temp.expect_fail('one carton written off as damaged is not two to print again',
    $$UPDATE po SET id = gen_random_uuid(), code = 'PRD-20261212-9904';
      INSERT INTO ordering.production_order SELECT * FROM po;
      INSERT INTO ordering.production_order_line (id, production_order_id, order_line_id, sku, cartons, units_per_carton, design_snapshot_id, print_file_checksum, packing_requirements, received_cartons, plate_set_id)
      SELECT gen_random_uuid(), (SELECT id FROM po), order_line_id, sku, 2, units_per_carton, design_snapshot_id, print_file_checksum, packing_requirements, received_cartons, plate_set_id FROM pol$$);
SELECT pg_temp.expect_ok('a carton written off as damaged since is printed again',
    $$UPDATE po SET id = gen_random_uuid(), code = 'PRD-20261212-9904';
      INSERT INTO ordering.production_order SELECT * FROM po;
      INSERT INTO ordering.production_order_line (id, production_order_id, order_line_id, sku, cartons, units_per_carton, design_snapshot_id, print_file_checksum, packing_requirements, received_cartons, plate_set_id)
      SELECT gen_random_uuid(), (SELECT id FROM po), order_line_id, sku, 1, units_per_carton, design_snapshot_id, print_file_checksum, packing_requirements, received_cartons, plate_set_id FROM pol$$);
-- V20270422000600 (issue #689): the carton of a make-up's hold is removed once; nothing else of the hold changes.
SELECT pg_temp.expect_ok('a hold taken for the make-up',
    $$INSERT INTO ordering.delivery_shortfall_card_hold (reservation_id, card_id, order_line_id)
      SELECT (SELECT id FROM inventory.stock_reservation ORDER BY id LIMIT 1), card_id, order_line_id FROM fx$$);
SELECT pg_temp.expect_fail('a hold keeps its card and line, its carton removed or not',
    $$UPDATE ordering.delivery_shortfall_card_hold SET carton_removed_at = now(), created_at = now() + interval '1 day'
       WHERE card_id = (SELECT card_id FROM fx)$$);
SELECT pg_temp.expect_ok('the carton of a hold is removed',
    $$UPDATE ordering.delivery_shortfall_card_hold SET carton_removed_at = now()
       WHERE card_id = (SELECT card_id FROM fx)$$);
SELECT pg_temp.expect_fail('and stays removed',
    $$UPDATE ordering.delivery_shortfall_card_hold SET carton_removed_at = NULL
       WHERE card_id = (SELECT card_id FROM fx)$$);
SELECT pg_temp.expect_fail('a hold is not deleted',
    $$DELETE FROM ordering.delivery_shortfall_card_hold WHERE card_id = (SELECT card_id FROM fx)$$);

-- V20270422000600 (issue #690): a carton lost - written off for another reason - is made again only once a production
-- order of the card carries the coordinator's note on it.
DO $$ BEGIN
    SET LOCAL session_replication_role = replica;
    UPDATE inventory.stock_adjustment SET adjustment_number = 'ADJ-QAKEEP' WHERE adjustment_number = 'ADJ-QAMU-posted';
    SET LOCAL session_replication_role = origin;
END $$;
SELECT pg_temp.damaged('other-reason');
SELECT pg_temp.expect_fail('a lost carton is not made again without a note',
    $$UPDATE po SET id = gen_random_uuid(), code = 'PRD-20261212-9905', lost_cartons_note = NULL,
              lost_cartons_confirmed_at = CASE WHEN NULL IS NULL THEN NULL ELSE now() END;
      INSERT INTO ordering.production_order SELECT * FROM po;
      INSERT INTO ordering.production_order_line (id, production_order_id, order_line_id, sku, cartons, units_per_carton, design_snapshot_id, print_file_checksum, packing_requirements, received_cartons, plate_set_id)
      SELECT gen_random_uuid(), (SELECT id FROM po), order_line_id, sku, 1, units_per_carton, design_snapshot_id, print_file_checksum, packing_requirements, received_cartons, plate_set_id FROM pol$$);
SELECT pg_temp.expect_fail('a note says something',
    $$UPDATE po SET id = gen_random_uuid(), code = 'PRD-20261212-9905', lost_cartons_note = '  ',
              lost_cartons_confirmed_at = CASE WHEN '  ' IS NULL THEN NULL ELSE now() END;
      INSERT INTO ordering.production_order SELECT * FROM po;
      INSERT INTO ordering.production_order_line (id, production_order_id, order_line_id, sku, cartons, units_per_carton, design_snapshot_id, print_file_checksum, packing_requirements, received_cartons, plate_set_id)
      SELECT gen_random_uuid(), (SELECT id FROM po), order_line_id, sku, 1, units_per_carton, design_snapshot_id, print_file_checksum, packing_requirements, received_cartons, plate_set_id FROM pol$$);
SELECT pg_temp.expect_fail('a note without its moment',
    $$UPDATE ordering.production_order SET lost_cartons_note = 'QA' WHERE code = 'PRD-20261212-9901'$$);
SELECT pg_temp.expect_fail('a note is a make-up''s only',
    $$UPDATE ordering.production_order SET lost_cartons_note = 'QA', lost_cartons_confirmed_at = now()
       WHERE id = (SELECT id FROM ordering.production_order WHERE kind = 'STANDARD' ORDER BY id LIMIT 1)$$);
SELECT pg_temp.expect_fail('one lost carton is not two to make again, note or not',
    $$UPDATE po SET id = gen_random_uuid(), code = 'PRD-20261212-9905', lost_cartons_note = 'QA',
              lost_cartons_confirmed_at = CASE WHEN 'QA' IS NULL THEN NULL ELSE now() END;
      INSERT INTO ordering.production_order SELECT * FROM po;
      INSERT INTO ordering.production_order_line (id, production_order_id, order_line_id, sku, cartons, units_per_carton, design_snapshot_id, print_file_checksum, packing_requirements, received_cartons, plate_set_id)
      SELECT gen_random_uuid(), (SELECT id FROM po), order_line_id, sku, 2, units_per_carton, design_snapshot_id, print_file_checksum, packing_requirements, received_cartons, plate_set_id FROM pol$$);
SELECT pg_temp.expect_ok('a lost carton is made again with a note on it',
    $$UPDATE po SET id = gen_random_uuid(), code = 'PRD-20261212-9905', lost_cartons_note = 'QA',
              lost_cartons_confirmed_at = CASE WHEN 'QA' IS NULL THEN NULL ELSE now() END;
      INSERT INTO ordering.production_order SELECT * FROM po;
      INSERT INTO ordering.production_order_line (id, production_order_id, order_line_id, sku, cartons, units_per_carton, design_snapshot_id, print_file_checksum, packing_requirements, received_cartons, plate_set_id)
      SELECT gen_random_uuid(), (SELECT id FROM po), order_line_id, sku, 1, units_per_carton, design_snapshot_id, print_file_checksum, packing_requirements, received_cartons, plate_set_id FROM pol$$);
SELECT pg_temp.expect_ok('cancelled, its note still says the carton is gone: another makes it',
    $$UPDATE ordering.production_order SET status = 'CANCELLED', cancelled_at = now(), cancelled_by = (SELECT user_id FROM fx),
              cancellation_reason = 'QA' WHERE code = 'PRD-20261212-9905';
      UPDATE po SET id = gen_random_uuid(), code = 'PRD-20261212-9906', lost_cartons_note = NULL,
              lost_cartons_confirmed_at = NULL;
      INSERT INTO ordering.production_order SELECT * FROM po;
      INSERT INTO ordering.production_order_line (id, production_order_id, order_line_id, sku, cartons, units_per_carton, design_snapshot_id, print_file_checksum, packing_requirements, received_cartons, plate_set_id)
      SELECT gen_random_uuid(), (SELECT id FROM po), order_line_id, sku, 1, units_per_carton, design_snapshot_id, print_file_checksum, packing_requirements, received_cartons, plate_set_id FROM pol$$);
SELECT pg_temp.expect_fail('the card a MAKE_UP makes up is written once',
    format($$UPDATE ordering.production_order SET shortfall_card_id = NULL, kind = 'STANDARD' WHERE code = %L$$,
           'PRD-20261212-9901'));
-- The rest closed: the make-up (not handed over) cancelled, its cartons reduced.
SELECT pg_temp.expect_fail('a cancelled make-up moves its cartons to reduced in the same step',
    format($$UPDATE ordering.delivery_shortfall_card SET make_up_cancelled_at = now() WHERE id = %L$$,
           (SELECT card_id FROM fx)));
SELECT pg_temp.expect_ok('the make-up cancelled, its cartons reduced by a reduction of the card',
    format($$UPDATE ordering.delivery_shortfall_card SET make_up_cancelled_at = now() WHERE id = %L;
             UPDATE ordering.order_shipment_line SET made_up_cartons = 0, reduced_cartons = 2
              WHERE shipment_id = %L AND order_line_id = %L;
             INSERT INTO ordering.order_reduction (id, order_id, source, source_id, executed_by, executed_at)
              VALUES (%L, %L, 'SHORTFALL_CARD', %L, %L, now());
             INSERT INTO ordering.order_reduction_line (reduction_id, order_line_id, delivery_batch_id, cartons,
              unit_price_gross, amount) VALUES (%L, %L, %L, 2, 1000.0000, 2000)$$,
           (SELECT card_id FROM fx), (SELECT shipment_id FROM fx), (SELECT order_line_id FROM fx),
           (SELECT reduction_id FROM fx), (SELECT order_id FROM fx), (SELECT card_id FROM fx), (SELECT user_id FROM fx),
           (SELECT reduction_id FROM fx), (SELECT order_line_id FROM fx), (SELECT delivery_batch_id FROM fx)));
SELECT pg_temp.expect_fail('a cancellation is recorded once',
    format($$UPDATE ordering.delivery_shortfall_card SET make_up_cancelled_at = now() + interval '1 hour'
              WHERE id = %L$$, (SELECT card_id FROM fx)));
SELECT pg_temp.expect_fail('a cancelled make-up is never handed over',
    format($$UPDATE ordering.delivery_shortfall_card SET make_up_shipment_id = %L WHERE id = %L$$,
           (SELECT delivered_id FROM fx), (SELECT card_id FROM fx)));
SELECT pg_temp.expect_ok('settled, the order may be DELIVERED (shortfall settled, make-up cancelled)',
    format($$UPDATE ordering.order_shipment SET shortfall_settled_at = now() WHERE id = %L$$,
           (SELECT shipment_id FROM fx)));
SELECT pg_temp.expect_fail('only a delivery with exceptions has its shortfall settled',
    format($$UPDATE ordering.order_shipment SET shortfall_settled_at = now() WHERE id = %L$$,
           (SELECT delivered_id FROM fx)));

ROLLBACK;
