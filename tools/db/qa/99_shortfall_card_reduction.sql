-- =============================================================================
-- Adversarial checks: P7b shortfall cards and reductions (V20270401000400, V20270401000500; kltn-docs 17 §4.16, §5.8;
-- GT-18 ... GT-28; TT-9). A card is about a delivery with exceptions, one live per shipment; the threshold is the
-- contract's tolerance rounded down; the choice is made once; a reduction carries out a REDUCE card and is reverted
-- once. Needs the demo seed (its trip H, delivered with exceptions). Rolled back at the end.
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
SELECT s.id AS shipment_id, s.order_id, s.delivery_batch_id, l.order_line_id,
       (SELECT id FROM identity.app_user ORDER BY id LIMIT 1) AS user_id,
       gen_random_uuid() AS card_id, gen_random_uuid() AS card2_id, gen_random_uuid() AS reduction_id
  FROM ordering.order_shipment s
  JOIN ordering.order_shipment_line l ON l.shipment_id = s.id
 WHERE s.status = 'DELIVERED_WITH_EXCEPTIONS' ORDER BY s.id, l.order_line_id LIMIT 1;
SELECT pg_temp.expect_true('the demo has a delivery with exceptions', (SELECT count(*) FROM fx) = 1);

CREATE FUNCTION pg_temp.card(id UUID, status TEXT, pct TEXT, threshold TEXT, above BOOLEAN, legacy BOOLEAN,
                             choice TEXT, source TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$INSERT INTO ordering.delivery_shortfall_card (id, code, order_id, shipment_id, delivery_batch_id,
              delivered_on, shipment_cartons, missing_cartons, threshold_percent, threshold_cartons, above_threshold,
              legacy_contract, choose_due_on, status, choice, choice_source, chosen_at)
              VALUES (%L, %L, %L, %L, %L, current_date, 100, 3, %s, %s, %L, %L, current_date + 7, %L, %s, %s, %s)$f$,
           id, 'QA-GT-' || left(id::text, 8), (SELECT order_id FROM fx), (SELECT shipment_id FROM fx),
           (SELECT delivery_batch_id FROM fx), pct, threshold, above, legacy, status,
           coalesce(quote_literal(choice), 'NULL'), coalesce(quote_literal(source), 'NULL'),
           CASE WHEN choice IS NULL THEN 'NULL' ELSE 'now()' END)
$$;

SELECT pg_temp.expect_fail('a card is about a delivery with exceptions only',
    replace(pg_temp.card(gen_random_uuid(), 'SENT', '2', '2', true, false, NULL, NULL),
            (SELECT shipment_id FROM fx)::text,
            (SELECT id::text FROM ordering.order_shipment WHERE status = 'DELIVERED' LIMIT 1)));
SELECT pg_temp.expect_fail('the threshold is the tolerance rounded down',
    pg_temp.card(gen_random_uuid(), 'SENT', '2', '1', true, false, NULL, NULL));
SELECT pg_temp.expect_fail('a contract from before the rule has no threshold',
    pg_temp.card(gen_random_uuid(), 'SENT', '2', '2', true, true, NULL, NULL));
SELECT pg_temp.expect_fail('under the threshold is ANSWERED with REDUCE, not SENT with another choice',
    pg_temp.card(gen_random_uuid(), 'ANSWERED', '5', '5', false, false, 'MAKE_UP_SEPARATE', 'UNDER_THRESHOLD'));
SELECT pg_temp.expect_fail('a card is not drawn up EXECUTED',
    pg_temp.card(gen_random_uuid(), 'EXECUTED', '2', '2', true, false, 'REDUCE', 'SALES'));
SELECT pg_temp.expect_ok('a card above the threshold is SENT',
    pg_temp.card((SELECT card_id FROM fx), 'SENT', '2', '2', true, false, NULL, NULL));
SELECT pg_temp.expect_ok('its line',
    format($$INSERT INTO ordering.delivery_shortfall_card_line (card_id, order_line_id, sku, shipment_cartons,
              received_cartons, missing_cartons, reasons) VALUES (%L, %L, 'QA', 10, 7, 3, '{WET,MISSING}')$$,
           (SELECT card_id FROM fx), (SELECT order_line_id FROM fx)));
SELECT pg_temp.expect_fail('a line counts what was carried',
    format($$INSERT INTO ordering.delivery_shortfall_card_line (card_id, order_line_id, sku, shipment_cartons,
              received_cartons, missing_cartons) VALUES (%L, %L, 'QA', 10, 8, 3)$$,
           (SELECT card2_id FROM fx), (SELECT order_line_id FROM fx)));
SELECT pg_temp.expect_fail('a reason is one of the five',
    format($$UPDATE ordering.delivery_shortfall_card_line SET reasons = '{CUSTOMER_OTHER}' WHERE card_id = %L$$,
           (SELECT card_id FROM fx)));
SELECT pg_temp.expect_fail('one live card per shipment',
    pg_temp.card(gen_random_uuid(), 'SENT', '2', '2', true, false, NULL, NULL));
SELECT pg_temp.expect_fail('what a card is about does not change',
    format($$UPDATE ordering.delivery_shortfall_card SET choose_due_on = choose_due_on + 1 WHERE id = %L$$,
           (SELECT card_id FROM fx)));
SELECT pg_temp.expect_fail('a customer''s choice keeps who chose and what they saw',
    format($$UPDATE ordering.delivery_shortfall_card SET status = 'ANSWERED', choice = 'REDUCE',
              choice_source = 'CUSTOMER', chosen_at = now() WHERE id = %L$$, (SELECT card_id FROM fx)));
SELECT pg_temp.expect_ok('the customer chooses REDUCE',
    format($$UPDATE ordering.delivery_shortfall_card SET status = 'ANSWERED', choice = 'REDUCE',
              choice_source = 'CUSTOMER', chosen_at = now(), chosen_by = %L, choice_snapshot = '{"choice":"REDUCE"}'
              WHERE id = %L$$, (SELECT user_id FROM fx), (SELECT card_id FROM fx)));
SELECT pg_temp.expect_fail('the choice is made once',
    format($$UPDATE ordering.delivery_shortfall_card SET choice = 'MAKE_UP_SEPARATE' WHERE id = %L$$,
           (SELECT card_id FROM fx)));
SELECT pg_temp.expect_fail('a REDUCE card is carried out by a reduction',
    format($$UPDATE ordering.delivery_shortfall_card SET status = 'EXECUTED', executed_at = now(), executed_by = %L
              WHERE id = %L$$, (SELECT user_id FROM fx), (SELECT card_id FROM fx)));
SELECT pg_temp.expect_fail('a reduction carries out a REDUCE card of its own order',
    format($$INSERT INTO ordering.order_reduction (id, order_id, source, source_id, executed_by, executed_at)
              VALUES (gen_random_uuid(), (SELECT id FROM ordering.customer_order WHERE id <> %L LIMIT 1),
              'SHORTFALL_CARD', %L, %L, now())$$,
           (SELECT order_id FROM fx), (SELECT card_id FROM fx), (SELECT user_id FROM fx)));
-- P7c (V20270401000800): the cartons reduced are settled on the shipment's line in the same transaction.
SELECT pg_temp.expect_ok('the reduction, its line, the card EXECUTED, the cartons settled on the shipment',
    format($$INSERT INTO ordering.order_reduction (id, order_id, source, source_id, executed_by, executed_at)
              VALUES (%L, %L, 'SHORTFALL_CARD', %L, %L, now());
             INSERT INTO ordering.order_reduction_line (reduction_id, order_line_id, delivery_batch_id, cartons,
              unit_price_gross, amount) VALUES (%L, %L, %L, 2, 120000.5000, 240001);
             UPDATE ordering.delivery_shortfall_card SET status = 'EXECUTED', executed_at = now(), executed_by = %L,
              reduction_id = %L WHERE id = %L;
             UPDATE ordering.order_shipment_line SET reduced_cartons = 2 WHERE shipment_id = %L AND order_line_id = %L$$,
           (SELECT reduction_id FROM fx), (SELECT order_id FROM fx), (SELECT card_id FROM fx), (SELECT user_id FROM fx),
           (SELECT reduction_id FROM fx), (SELECT order_line_id FROM fx), (SELECT delivery_batch_id FROM fx),
           (SELECT user_id FROM fx), (SELECT reduction_id FROM fx), (SELECT card_id FROM fx),
           (SELECT shipment_id FROM fx), (SELECT order_line_id FROM fx)));
SELECT pg_temp.expect_fail('an amount is cartons times the price, to the dong',
    format($$INSERT INTO ordering.order_reduction_line (reduction_id, order_line_id, cartons, unit_price_gross, amount)
              VALUES (%L, (SELECT id FROM ordering.order_line WHERE id <> %L LIMIT 1), 2, 100, 201)$$,
           (SELECT reduction_id FROM fx), (SELECT order_line_id FROM fx)));
SELECT pg_temp.expect_fail('an executed card does not change',
    format($$UPDATE ordering.delivery_shortfall_card SET status = 'EXPIRED', closed_at = now() WHERE id = %L$$,
           (SELECT card_id FROM fx)));
SELECT pg_temp.expect_fail('a reversal says why',
    format($$UPDATE ordering.order_reduction SET reverted_at = now(), reverted_by = %L WHERE id = %L$$,
           (SELECT user_id FROM fx), (SELECT reduction_id FROM fx)));
SELECT pg_temp.expect_fail('a reversal gives the cartons back on the shipment too (P7c)',
    format($$UPDATE ordering.order_reduction SET reverted_at = now(), reverted_by = %L,
              revert_reason = 'cartons found' WHERE id = %L$$, (SELECT user_id FROM fx), (SELECT reduction_id FROM fx)));
SELECT pg_temp.expect_ok('the reduction is reverted (TT-9)',
    format($$UPDATE ordering.order_reduction SET reverted_at = now(), reverted_by = %L,
              revert_reason = 'cartons found' WHERE id = %L;
             UPDATE ordering.order_shipment_line SET reduced_cartons = 0 WHERE shipment_id = %L AND order_line_id = %L$$,
           (SELECT user_id FROM fx), (SELECT reduction_id FROM fx), (SELECT shipment_id FROM fx),
           (SELECT order_line_id FROM fx)));
SELECT pg_temp.expect_fail('a reversal is made once',
    format($$UPDATE ordering.order_reduction SET revert_reason = 'other' WHERE id = %L$$,
           (SELECT reduction_id FROM fx)));
SELECT pg_temp.expect_fail('a reduction is kept',
    format($$DELETE FROM ordering.order_reduction WHERE id = %L$$, (SELECT reduction_id FROM fx)));

ROLLBACK;
