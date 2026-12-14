-- =============================================================================
-- Adversarial checks: P8 money of deliveries with exceptions, reductions, customer credits and offset receipts
-- (V20270402000100 ... 000900; kltn-docs 15 §4.1 step 2a, §4.2 step 6c, §4.4 step 13a, §4.5, §5.6, BR-34 ... BR-39;
-- TT-1, TT-10, TT-14, TT-20, TT-22; GT-43, GT-44). An installment is split once, original and remainder adding up to the
-- plan row; a reduction's rows take off its own order's installments and are final (GT-43); a payable is its source's,
-- chosen once as a credit; refunded + credited never exceed what is payable; an offset receipt pays one installment or
-- fee item (TT-22) of another order of the credit's customer, its credit's "used" what its live offsets paid; a
-- cancelled fee's payable is what was paid on a redelivery fee cancelled with its decision (GT-44). Needs the demo seed
-- (SO-20261129-950003, delivered with exceptions; SO-20261129-950004 of the same customer). Rolled back at the end.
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

-- The delivery with exceptions of the demo, its batch's installment after delivery (NOT_DUE), and an installment of
-- another order of the same customer.
CREATE TEMP TABLE fx AS
SELECT s.id AS shipment_id, s.order_id, s.delivery_batch_id, l.order_line_id, i.id AS original_id,
       i.amount AS planned, i.seq AS original_seq, i.contract_id, i.customer_id,
       (SELECT o.id FROM payment.installment o
         WHERE o.customer_id = i.customer_id AND o.order_id <> i.order_id AND o.milestone = 'AFTER_DELIVERY'
           AND o.status IN ('DUE', 'NOT_DUE') ORDER BY o.order_number LIMIT 1) AS other_id,
       (SELECT id FROM identity.app_user ORDER BY id LIMIT 1) AS user_id,
       gen_random_uuid() AS remainder_id, gen_random_uuid() AS card_id, gen_random_uuid() AS reduction_id,
       gen_random_uuid() AS payable_id, gen_random_uuid() AS credit_id, gen_random_uuid() AS offset_id
  FROM ordering.order_shipment s
  JOIN ordering.order_shipment_line l ON l.shipment_id = s.id
  JOIN payment.installment i ON i.order_id = s.order_id AND i.milestone = 'AFTER_DELIVERY'
                            AND i.delivery_batch_id = s.delivery_batch_id
 WHERE s.status = 'DELIVERED_WITH_EXCEPTIONS' AND i.status = 'NOT_DUE'
 ORDER BY s.id, l.order_line_id LIMIT 1;
SELECT pg_temp.expect_true('the demo has a delivery with exceptions whose batch has an installment not due',
    (SELECT count(*) FROM fx) = 1 AND (SELECT other_id FROM fx) IS NOT NULL);

-- ---- the split (15 BR-38) ------------------------------------------------------------------------------------------
SELECT pg_temp.expect_fail('the amount is the signed plan''s; only a split moves it',
    format($$UPDATE payment.installment SET amount = amount - 1 WHERE id = %L$$, (SELECT original_id FROM fx)));
SELECT pg_temp.expect_fail('an original has its remainder (at commit)',
    format($$UPDATE payment.installment SET amount = 3000000, split_role = 'ORIGINAL' WHERE id = %L$$,
           (SELECT original_id FROM fx)));

CREATE FUNCTION pg_temp.split(remainder NUMERIC, seq INTEGER) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$UPDATE payment.installment SET amount = 3000000, split_role = 'ORIGINAL', reached_at = now(),
                      due_date = current_date + due_days, status = 'DUE' WHERE id = %L;
                     INSERT INTO payment.installment (id, contract_id, order_id, customer_id, contract_number,
                      order_number, seq, name, milestone, delivery_batch_id, delivery_batch_seq, amount, currency,
                      due_days, status, split_role, parent_installment_id)
                     SELECT %L, contract_id, order_id, customer_id, contract_number, order_number, %s,
                            name || ' - phần còn lại', milestone, delivery_batch_id, delivery_batch_seq, %s, currency,
                            due_days, 'NOT_DUE', 'REMAINDER', id
                       FROM payment.installment WHERE id = %L$f$,
           (SELECT original_id FROM fx), (SELECT remainder_id FROM fx), seq, remainder, (SELECT original_id FROM fx))
$$;

SELECT pg_temp.expect_fail('the original and its remainder add up to the plan row',
    pg_temp.split((SELECT planned - 3000000 - 1 FROM fx), (SELECT original_seq + 40 FROM fx)));
SELECT pg_temp.expect_fail('a remainder is numbered 40 after its original',
    pg_temp.split((SELECT planned - 3000000 FROM fx), (SELECT original_seq + 41 FROM fx)));
SELECT pg_temp.expect_ok('split: the original keeps its share, due; the remainder the rest, not due',
    pg_temp.split((SELECT planned - 3000000 FROM fx), (SELECT original_seq + 40 FROM fx)));
SELECT pg_temp.expect_fail('one remainder per original',
    format($$INSERT INTO payment.installment (id, contract_id, order_id, customer_id, contract_number, order_number,
              seq, name, milestone, delivery_batch_id, delivery_batch_seq, amount, currency, due_days, status,
              split_role, parent_installment_id)
              SELECT gen_random_uuid(), contract_id, order_id, customer_id, contract_number, order_number, 59, 'x',
                     milestone, delivery_batch_id, delivery_batch_seq, 1, currency, due_days, 'NOT_DUE', 'REMAINDER', id
                FROM payment.installment WHERE id = %L$$, (SELECT original_id FROM fx)));
SELECT pg_temp.expect_fail('an installment is split once',
    format($$UPDATE payment.installment SET split_role = NULL WHERE id = %L$$, (SELECT original_id FROM fx)));
SELECT pg_temp.expect_fail('a remainder names its original for good',
    format($$UPDATE payment.installment SET parent_installment_id = NULL WHERE id = %L$$,
           (SELECT remainder_id FROM fx)));
SELECT pg_temp.expect_fail('a remainder names no plan row',
    format($$UPDATE payment.installment SET contract_installment_id = (SELECT contract_installment_id
              FROM payment.installment WHERE id = %L) WHERE id = %L$$, (SELECT original_id FROM fx),
           (SELECT remainder_id FROM fx)));
SELECT pg_temp.expect_fail('the pair moves money between them only, never out of the plan row (TT-20)',
    format($$UPDATE payment.installment SET amount = amount - 100000 WHERE id = %L$$, (SELECT remainder_id FROM fx)));
SELECT pg_temp.expect_ok('the share moves within the pair (TT-20)',
    format($$UPDATE payment.installment SET amount = amount - 100000 WHERE id = %L;
             UPDATE payment.installment SET amount = amount + 100000 WHERE id = %L$$,
           (SELECT remainder_id FROM fx), (SELECT original_id FROM fx)));
SELECT pg_temp.expect_fail('due from the decision to keep the goods is for an installment after delivery',
    format($$UPDATE payment.installment SET due_basis = 'HOLD_FOR_CUSTOMER'
              WHERE order_id = %L AND milestone = 'ON_SIGNING'$$, (SELECT order_id FROM fx)));

-- ---- a reduction (15 BR-37, TT-9) ----------------------------------------------------------------------------------
-- The card and the reduction as P7b/P7c write them (99_shortfall_card_reduction.sql).
SELECT pg_temp.expect_ok('a REDUCE card of the delivery, carried out by a reduction',
    format($$INSERT INTO ordering.delivery_shortfall_card (id, code, order_id, shipment_id, delivery_batch_id,
              delivered_on, shipment_cartons, missing_cartons, threshold_percent, threshold_cartons, above_threshold,
              legacy_contract, choose_due_on, status, choice, choice_source, chosen_at, chosen_by, choice_snapshot)
              VALUES (%1$L, 'QA-P8-' || left(%1$L::text, 8), %2$L, %3$L, %4$L, current_date, 100, 3, 2, 2, true,
                      false, current_date + 7, 'ANSWERED', 'REDUCE', 'CUSTOMER', now(), %5$L, '{"choice":"REDUCE"}');
             INSERT INTO ordering.delivery_shortfall_card_line (card_id, order_line_id, sku, shipment_cartons,
              received_cartons, missing_cartons, reasons) VALUES (%1$L, %6$L, 'QA', 10, 7, 3, '{MISSING}');
             INSERT INTO ordering.order_reduction (id, order_id, source, source_id, executed_by, executed_at)
              VALUES (%7$L, %2$L, 'SHORTFALL_CARD', %1$L, %5$L, now());
             INSERT INTO ordering.order_reduction_line (reduction_id, order_line_id, delivery_batch_id, cartons,
              unit_price_gross, amount) VALUES (%7$L, %6$L, %4$L, 2, 120000.5000, 240001);
             UPDATE ordering.delivery_shortfall_card SET status = 'EXECUTED', executed_at = now(), executed_by = %5$L,
              reduction_id = %7$L WHERE id = %1$L;
             UPDATE ordering.order_shipment_line SET reduced_cartons = 2 WHERE shipment_id = %3$L AND order_line_id = %6$L$$,
           (SELECT card_id FROM fx), (SELECT order_id FROM fx), (SELECT shipment_id FROM fx),
           (SELECT delivery_batch_id FROM fx), (SELECT user_id FROM fx), (SELECT order_line_id FROM fx),
           (SELECT reduction_id FROM fx)));
SELECT pg_temp.expect_fail('a reduction row names its reduction or its settlement, one of them',
    format($$INSERT INTO payment.installment_reduction (id, installment_id, amount)
              VALUES (gen_random_uuid(), %L, 1)$$, (SELECT remainder_id FROM fx)));
SELECT pg_temp.expect_fail('a reduction takes off its own order''s installments',
    format($$INSERT INTO payment.installment_reduction (id, reduction_id, installment_id, amount)
              VALUES (gen_random_uuid(), %L, %L, 1)$$, (SELECT reduction_id FROM fx), (SELECT other_id FROM fx)));
SELECT pg_temp.expect_fail('what is taken off is what its rows take (at commit)',
    format($$UPDATE payment.installment SET reduced_amount = 240001 WHERE id = %L$$, (SELECT remainder_id FROM fx)));
SELECT pg_temp.expect_ok('the remainder first: 240001 taken off it',
    format($$INSERT INTO payment.installment_reduction (id, reduction_id, installment_id, amount)
              VALUES (gen_random_uuid(), %1$L, %2$L, 240001);
             UPDATE payment.installment SET reduced_amount = 240001 WHERE id = %2$L$$,
           (SELECT reduction_id FROM fx), (SELECT remainder_id FROM fx)));
SELECT pg_temp.expect_fail('a reduction row in force is not reverted',
    format($$UPDATE payment.installment_reduction SET reverted_at = now() WHERE reduction_id = %L$$,
           (SELECT reduction_id FROM fx)));
SELECT pg_temp.expect_fail('what a reduction in force took off is not given back',
    format($$UPDATE payment.installment SET reduced_amount = 0 WHERE id = %L$$, (SELECT remainder_id FROM fx)));

-- ---- payables and credits (15 §4.5, §5.6, BR-36) -------------------------------------------------------------------
SELECT pg_temp.expect_fail('a payable is written with no choice yet',
    format($$INSERT INTO payment.customer_payable (id, order_id, customer_id, order_number, currency, source_kind,
              reduction_id, amount, choice, choice_source, chosen_at)
              SELECT gen_random_uuid(), o.id, o.customer_id, o.order_number, o.currency, 'REDUCTION', %L, 50000,
                     'REFUND', 'SALES', now() FROM ordering.customer_order o WHERE o.id = %L$$,
           (SELECT reduction_id FROM fx), (SELECT order_id FROM fx)));
SELECT pg_temp.expect_fail('a payable names one source',
    format($$INSERT INTO payment.customer_payable (id, order_id, customer_id, order_number, currency, source_kind,
              amount) SELECT gen_random_uuid(), o.id, o.customer_id, o.order_number, o.currency, 'REDUCTION', 50000
                FROM ordering.customer_order o WHERE o.id = %L$$, (SELECT order_id FROM fx)));
-- GT-44 (V20270402000800): what was paid on a redelivery fee cancelled with its decision. The demo has no GT decision,
-- so only what is refused is checked here; the path itself is FailedTripFeeIntegrationTest's.
SELECT pg_temp.expect_fail('a cancelled fee''s payable names the fee item and the failure case',
    format($$INSERT INTO payment.customer_payable (id, order_id, customer_id, order_number, currency, source_kind,
              fee_installment_id, amount)
              SELECT gen_random_uuid(), o.id, o.customer_id, o.order_number, o.currency, 'FEE_CANCELLED', %L, 1
                FROM ordering.customer_order o WHERE o.id = %L$$,
           (SELECT original_id FROM fx), (SELECT order_id FROM fx)));
SELECT pg_temp.expect_fail('a cancelled fee''s payable is of a cancelled redelivery fee item that a withdrawn decision '
                           'of the case charged',
    format($$INSERT INTO payment.customer_payable (id, order_id, customer_id, order_number, currency, source_kind,
              fee_installment_id, failure_case_id, amount)
              SELECT gen_random_uuid(), o.id, o.customer_id, o.order_number, o.currency, 'FEE_CANCELLED', %L,
                     (SELECT id FROM ordering.delivery_failure_case LIMIT 1), 1
                FROM ordering.customer_order o WHERE o.id = %L$$,
           (SELECT original_id FROM fx), (SELECT order_id FROM fx)));
SELECT pg_temp.expect_fail('only a cancelled fee''s payable names a fee item',
    format($$INSERT INTO payment.customer_payable (id, order_id, customer_id, order_number, currency, source_kind,
              reduction_id, fee_installment_id, amount)
              SELECT gen_random_uuid(), o.id, o.customer_id, o.order_number, o.currency, 'REDUCTION', %L, %L, 1
                FROM ordering.customer_order o WHERE o.id = %L$$,
           (SELECT reduction_id FROM fx), (SELECT original_id FROM fx), (SELECT order_id FROM fx)));
SELECT pg_temp.expect_ok('the reduction''s excess, payable to the customer',
    format($$INSERT INTO payment.customer_payable (id, order_id, customer_id, order_number, currency, source_kind,
              reduction_id, amount)
              SELECT %L, o.id, o.customer_id, o.order_number, o.currency, 'REDUCTION', %L, 50000
                FROM ordering.customer_order o WHERE o.id = %L$$,
           (SELECT payable_id FROM fx), (SELECT reduction_id FROM fx), (SELECT order_id FROM fx)));
SELECT pg_temp.expect_fail('what a payable is owed for does not change',
    format($$UPDATE payment.customer_payable SET amount = 60000 WHERE id = %L$$, (SELECT payable_id FROM fx)));
SELECT pg_temp.expect_fail('a refund recorded never exceeds what is payable',
    format($$INSERT INTO payment.refund_record (id, order_id, customer_id, order_number, amount, currency, refunded_on,
              reference, status, recorded_by, recorded_at)
              SELECT gen_random_uuid(), o.id, o.customer_id, o.order_number, 50001, o.currency, current_date,
                     'QA-P8-REFUND', 'RECORDED', %L, now() FROM ordering.customer_order o WHERE o.id = %L$$,
           (SELECT user_id FROM fx), (SELECT order_id FROM fx)));
SELECT pg_temp.expect_fail('CREDIT names the credit it was kept as',
    format($$UPDATE payment.customer_payable SET choice = 'CREDIT', choice_source = 'SALES', chosen_at = now()
              WHERE id = %L$$, (SELECT payable_id FROM fx)));
SELECT pg_temp.expect_fail('a credit is at most its payable',
    format($$INSERT INTO payment.customer_credit (id, code, customer_id, source_order_id, source_order_number,
              payable_id, currency, amount, status)
              SELECT %L, 'KT-QA0001', p.customer_id, p.order_id, p.order_number, p.id, p.currency, 50001, 'OPEN'
                FROM payment.customer_payable p WHERE p.id = %L;
             UPDATE payment.customer_payable SET choice = 'CREDIT', choice_source = 'SALES', chosen_at = now(),
              credit_id = %L WHERE id = %L$$, (SELECT credit_id FROM fx), (SELECT payable_id FROM fx),
           (SELECT credit_id FROM fx), (SELECT payable_id FROM fx)));
SELECT pg_temp.expect_ok('the payable kept as a credit (TT-1)',
    format($$INSERT INTO payment.customer_credit (id, code, customer_id, source_order_id, source_order_number,
              payable_id, currency, amount, status)
              SELECT %L, 'KT-QA0001', p.customer_id, p.order_id, p.order_number, p.id, p.currency, 50000, 'OPEN'
                FROM payment.customer_payable p WHERE p.id = %L;
             UPDATE payment.customer_payable SET choice = 'CREDIT', choice_source = 'SALES', chosen_at = now(),
              credit_id = %L WHERE id = %L$$, (SELECT credit_id FROM fx), (SELECT payable_id FROM fx),
           (SELECT credit_id FROM fx), (SELECT payable_id FROM fx)));
SELECT pg_temp.expect_true('nothing left to refund on the source order once it is credited',
    payment.order_refund_remaining((SELECT order_id FROM fx)) = 0);
SELECT pg_temp.expect_fail('a refund on top of the credit exceeds what is payable',
    format($$INSERT INTO payment.refund_record (id, order_id, customer_id, order_number, amount, currency, refunded_on,
              reference, status, recorded_by, recorded_at)
              SELECT gen_random_uuid(), o.id, o.customer_id, o.order_number, 1, o.currency, current_date,
                     'QA-P8-REFUND', 'RECORDED', %L, now() FROM ordering.customer_order o WHERE o.id = %L$$,
           (SELECT user_id FROM fx), (SELECT order_id FROM fx)));
SELECT pg_temp.expect_fail('CREDIT is final on the payable',
    format($$UPDATE payment.customer_payable SET choice = 'REFUND' WHERE id = %L$$, (SELECT payable_id FROM fx)));
SELECT pg_temp.expect_fail('a payable kept as a credit is not cancelled with its reduction',
    format($$UPDATE payment.customer_payable SET cancelled_at = now() WHERE id = %L$$, (SELECT payable_id FROM fx)));
SELECT pg_temp.expect_fail('a credit''s status says its figures',
    format($$UPDATE payment.customer_credit SET status = 'USED' WHERE id = %L$$, (SELECT credit_id FROM fx)));
SELECT pg_temp.expect_fail('used is what its offset receipts paid (at commit)',
    format($$UPDATE payment.customer_credit SET used_amount = 10000 WHERE id = %L$$, (SELECT credit_id FROM fx)));

-- ---- offset receipts (15 §4.2 step 6c, §4.4 step 13a) --------------------------------------------------------------
CREATE FUNCTION pg_temp.offset_receipt(id UUID, reference TEXT, installment UUID, amount NUMERIC) RETURNS TEXT
    LANGUAGE sql AS $$
    SELECT format($f$INSERT INTO payment.payment_receipt (id, customer_id, reference, received_on, amount, currency,
                      status, recorded_by, recorded_at, kind, customer_credit_id)
                      VALUES (%L, %L, %s, current_date, %s, 'VND', 'RECORDED', %L, now(), 'OFFSET', %L);
                     INSERT INTO payment.payment_receipt_line (id, receipt_id, installment_id, amount)
                      VALUES (gen_random_uuid(), %L, %L, %s);
                     UPDATE payment.installment SET paid_amount = paid_amount + %s,
                      status = CASE WHEN paid_amount + %s + reduced_amount = amount THEN 'PAID' ELSE 'PARTIALLY_PAID' END,
                      paid_at = CASE WHEN paid_amount + %s + reduced_amount = amount THEN now() END
                      WHERE id = %L;
                     UPDATE payment.customer_credit SET used_amount = used_amount + %s,
                      status = CASE WHEN amount - used_amount - %s - refunded_amount > 0 THEN 'OPEN' ELSE 'USED' END
                      WHERE id = %L$f$,
           id, (SELECT customer_id FROM fx), coalesce(quote_literal(reference), 'NULL'), amount,
           (SELECT user_id FROM fx), (SELECT credit_id FROM fx), id, installment, amount, amount, amount, amount,
           installment, amount, amount, (SELECT credit_id FROM fx))
$$;

SELECT pg_temp.expect_fail('an offset receipt has no statement reference',
    pg_temp.offset_receipt(gen_random_uuid(), 'FT-QA-OFFSET', (SELECT other_id FROM fx), 20000));
SELECT pg_temp.expect_fail('a bank receipt has its statement reference',
    format($$INSERT INTO payment.payment_receipt (id, customer_id, received_on, amount, currency, status, recorded_by,
              recorded_at) VALUES (gen_random_uuid(), %L, current_date, 1, 'VND', 'RECORDED', %L, now())$$,
           (SELECT customer_id FROM fx), (SELECT user_id FROM fx)));
SELECT pg_temp.expect_fail('no offset against the credit''s own order (BR-36)',
    pg_temp.offset_receipt(gen_random_uuid(), NULL, (SELECT original_id FROM fx), 20000));
SELECT pg_temp.expect_ok('an offset receipt pays an installment of another order out of the credit',
    pg_temp.offset_receipt((SELECT offset_id FROM fx), NULL, (SELECT other_id FROM fx), 20000));
SELECT pg_temp.expect_fail('an offset receipt pays one installment',
    format($$INSERT INTO payment.payment_receipt_line (id, receipt_id, installment_id, amount)
              VALUES (gen_random_uuid(), %L, %L, 1)$$, (SELECT offset_id FROM fx), (SELECT original_id FROM fx)));
SELECT pg_temp.expect_fail('a receipt''s kind and credit are not edited',
    format($$UPDATE payment.payment_receipt SET customer_credit_id = NULL, kind = 'BANK', reference = 'X'
              WHERE id = %L$$, (SELECT offset_id FROM fx)));
SELECT pg_temp.expect_ok('the offset voided: the installment and the credit get the money back (13a)',
    format($$UPDATE payment.payment_receipt SET status = 'VOIDED', voided_at = now(), voided_by = %L,
              void_reason = 'QA' WHERE id = %L;
             UPDATE payment.installment SET paid_amount = paid_amount - 20000,
              status = CASE WHEN paid_amount - 20000 > 0 THEN 'PARTIALLY_PAID'
                            WHEN reached_at IS NOT NULL THEN 'DUE' ELSE 'NOT_DUE' END, paid_at = NULL WHERE id = %L;
             UPDATE payment.customer_credit SET used_amount = used_amount - 20000, status = 'OPEN' WHERE id = %L$$,
           (SELECT user_id FROM fx), (SELECT offset_id FROM fx), (SELECT other_id FROM fx),
           (SELECT credit_id FROM fx)));

-- TT-22 (V20270402000900): an offset receipt may pay a fee item of another order too. The demo has no fee item, so the
-- rule is stated: the check names no fee milestone any more.
SELECT pg_temp.expect_true('TT-22: an offset receipt is no longer refused for paying a fee item',
    position('FAILED_TRIP_FEE' IN pg_get_functiondef('payment.assert_offset_receipt(uuid)'::regprocedure)) = 0
    AND position('CANCELLATION_FEE' IN pg_get_functiondef('payment.assert_offset_receipt(uuid)'::regprocedure)) = 0);

-- ---- the change of mind; the reduction final (16b, GT-43) ----------------------------------------------------------
SELECT pg_temp.expect_ok('the customer changes their mind: the credit''s rest is refundable again (16b)',
    format($$UPDATE payment.customer_credit SET refunded_amount = 50000, refunded_at = now(), refunded_by = %L,
              refund_reason = 'QA', status = 'REFUNDED' WHERE id = %L$$,
           (SELECT user_id FROM fx), (SELECT credit_id FROM fx)));
SELECT pg_temp.expect_true('the source order has it to refund again',
    payment.order_refund_remaining((SELECT order_id FROM fx)) = 50000);
SELECT pg_temp.expect_fail('what was turned back into a refund stays so',
    format($$UPDATE payment.customer_credit SET refunded_amount = 0, refunded_at = NULL, refund_reason = NULL,
              status = 'OPEN' WHERE id = %L$$, (SELECT credit_id FROM fx)));
SELECT pg_temp.expect_fail('the reduction is final: not reversed, its rows not reverted (GT-43)',
    format($$UPDATE ordering.order_reduction SET reverted_at = now(), reverted_by = %1$L,
              revert_reason = 'cartons found' WHERE id = %2$L;
             UPDATE ordering.order_shipment_line SET reduced_cartons = 0 WHERE shipment_id = %3$L AND order_line_id = %4$L;
             UPDATE payment.installment_reduction SET reverted_at = now() WHERE reduction_id = %2$L;
             UPDATE payment.installment SET reduced_amount = 0 WHERE id = %5$L$$,
           (SELECT user_id FROM fx), (SELECT reduction_id FROM fx), (SELECT shipment_id FROM fx),
           (SELECT order_line_id FROM fx), (SELECT remainder_id FROM fx)));

-- ---- data before P8, and the refund branch (P9) --------------------------------------------------------------------
SELECT pg_temp.expect_true('every settlement that made money refundable has its payable (backfill)',
    (SELECT count(*) FROM payment.order_settlement WHERE refundable_amount > 0)
        = (SELECT count(*) FROM payment.customer_payable WHERE settlement_id IS NOT NULL));
SELECT pg_temp.expect_fail('a payable is kept',
    format($$DELETE FROM payment.customer_payable WHERE id = %L$$, (SELECT payable_id FROM fx)));
SELECT pg_temp.expect_fail('a credit is kept',
    format($$DELETE FROM payment.customer_credit WHERE id = %L$$, (SELECT credit_id FROM fx)));
-- The demo has no e-invoice and no GT decision: the rule is stated, the trigger's paths are the integration tests'.
SELECT pg_temp.expect_true('an e-invoice line names a decision only as a redelivery fee line',
    EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'ck_einvoice_line_decision')
    AND EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'fk_einvoice_line_delivery_failure_decision'));
SELECT pg_temp.expect_true('nothing of a demo order is left to refund (P9 closes it from RETURNED)',
    NOT EXISTS (SELECT 1 FROM ordering.customer_order o WHERE payment.order_refund_remaining(o.id) > 0
                   AND o.order_number NOT LIKE 'SO-20261129-950003'));

ROLLBACK;
