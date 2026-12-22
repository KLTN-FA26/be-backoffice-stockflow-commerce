-- =============================================================================
-- Adversarial checks of print sample rounds approved per SKU (owner decision 2026-12-03, D137; migration
-- V20270305000100__ordering_sample_round_per_sku):
--   - a round shows lines (SKUs) of its own production order; round 1 every line of the order, a later round exactly
--     the lines sent back in the round before (deferred to the commit);
--   - a photo or video names a SKU of its round that is not answered yet;
--   - a SKU is answered once, by the customer who owns the production order, while it is SAMPLE_PENDING, and only once
--     the round shows a photo or video of it; a round's SKUs are never deleted;
--   - a round closes once every SKU in it is answered, its result theirs (APPROVED when all are);
--   - mass printing (IN_PRODUCTION) once every SKU of the order is approved.
-- Each rule is attacked by the statement that breaks only it (expect_fail_by names the rule). Takes a demo production
-- order and gives it a second line, with the production order's own status trigger switched off for the fixture (the
-- sample triggers stay on). Rolled back at the end.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;
CREATE FUNCTION pg_temp.expect_fail_by(label TEXT, rule TEXT, stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    BEGIN
        EXECUTE stmt;
        SET CONSTRAINTS ALL IMMEDIATE;
        SET CONSTRAINTS ALL DEFERRED;
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM NOT LIKE '%' || rule || '%' THEN
            RAISE EXCEPTION 'FAIL  %: refused, but not by %: %', label, rule, SQLERRM;
        END IF;
        RAISE NOTICE 'ok    %  [%]', label, rule;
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

-- ---- fixture: a demo production order, ACCEPTED, wanting a sample, with two lines and a customer who answers -----

CREATE TEMP TABLE qa_po ON COMMIT DROP AS
SELECT p.id, p.customer_id, l.id AS line1
  FROM ordering.production_order p
  JOIN ordering.production_order_line l ON l.production_order_id = p.id
  JOIN customer.customer c ON c.id = p.customer_id
 WHERE NOT EXISTS (SELECT 1 FROM ordering.production_order_sample_round r WHERE r.production_order_id = p.id)
   AND p.sent_at IS NOT NULL AND p.status NOT IN ('CANCELLED', 'CLOSED')
 ORDER BY c.user_id IS NULL, p.id, l.id LIMIT 1;

SELECT pg_temp.expect_true('S0 the demo seed has a production order to work on', EXISTS (SELECT 1 FROM qa_po));

-- Another production order's line: a SKU this order does not print (and the order line the second line copies).
CREATE TEMP TABLE qa_other ON COMMIT DROP AS
SELECT l.* FROM ordering.production_order_line l
 WHERE l.production_order_id <> (SELECT id FROM qa_po)
   AND l.order_line_id NOT IN (SELECT order_line_id FROM ordering.production_order_line
                                WHERE production_order_id = (SELECT id FROM qa_po))
 ORDER BY l.id LIMIT 1;

SELECT pg_temp.expect_true('S1 the demo seed has a second production order line', EXISTS (SELECT 1 FROM qa_other));

CREATE TEMP TABLE qa_ids ON COMMIT DROP AS
SELECT (SELECT line1 FROM qa_po) AS line1, gen_random_uuid() AS line2, (SELECT id FROM qa_other) AS foreign_line,
       gen_random_uuid() AS round1, gen_random_uuid() AS round2,
       (SELECT id FROM identity.app_user ORDER BY id LIMIT 1) AS staff,
       (SELECT id FROM identity.app_user u
         WHERE NOT EXISTS (SELECT 1 FROM customer.customer c WHERE c.user_id = u.id)
         ORDER BY id DESC LIMIT 1) AS stranger;

SET CONSTRAINTS ALL IMMEDIATE;
SET CONSTRAINTS ALL DEFERRED;
ALTER TABLE ordering.production_order DISABLE TRIGGER tg_production_order;
ALTER TABLE ordering.production_order_line DISABLE TRIGGER tg_production_order_line;
INSERT INTO ordering.production_order_line (id, production_order_id, order_line_id, sku, cartons, units_per_carton,
                                            design_snapshot_id, print_file_checksum, plate_set_id)
SELECT i.line2, p.id, o.order_line_id, o.sku, o.cartons, o.units_per_carton, o.design_snapshot_id,
       o.print_file_checksum, o.plate_set_id
  FROM qa_po p, qa_other o, qa_ids i;
SET CONSTRAINTS ALL IMMEDIATE;
SET CONSTRAINTS ALL DEFERRED;
ALTER TABLE ordering.production_order_line ENABLE TRIGGER tg_production_order_line;
UPDATE ordering.production_order SET status = 'ACCEPTED', sample_approval_required = true,
       production_started_at = NULL, expected_completion_date = coalesce(expected_completion_date, CURRENT_DATE + 10)
 WHERE id = (SELECT id FROM qa_po);
-- Not in production any more, its lines print with a live set of their SKU (the set an old line names may have been
-- replaced since: V20270420002890), as the coordinator would choose before starting it again.
UPDATE ordering.production_order_line l
   SET plate_set_id = (SELECT s.id FROM ordering.plate_set_sku k JOIN ordering.plate_set s ON s.id = k.plate_set_id
                        WHERE k.sku = l.sku AND s.status <> 'RETIRED'
                        ORDER BY (s.holder_warehouse_id IS NOT DISTINCT FROM p.receiving_warehouse_id) DESC, s.id LIMIT 1)
  FROM ordering.production_order p, ordering.plate_set r
 WHERE p.id = l.production_order_id AND l.production_order_id = (SELECT id FROM qa_po)
   AND r.id = l.plate_set_id AND r.status = 'RETIRED';
UPDATE customer.customer SET user_id = (SELECT stranger FROM qa_ids)
 WHERE id = (SELECT customer_id FROM qa_po) AND user_id IS NULL;

CREATE TEMP TABLE qa_owner ON COMMIT DROP AS
SELECT c.user_id AS owner FROM customer.customer c WHERE c.id = (SELECT customer_id FROM qa_po);
-- Someone else: a user who is not the customer's portal account.
CREATE TEMP TABLE qa_not_owner ON COMMIT DROP AS
SELECT u.id FROM identity.app_user u WHERE u.id <> (SELECT owner FROM qa_owner) ORDER BY u.id LIMIT 1;

SELECT pg_temp.expect_true('S2 the customer answers through a portal account', (SELECT owner FROM qa_owner) IS NOT NULL);

-- ---- round 1: every line of the order, its own lines only ----------------------------------------------------------

CREATE FUNCTION pg_temp.round(round_id UUID, no INT, reason TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format('INSERT INTO ordering.production_order_sample_round (id, production_order_id, round_no, '
                  'reprint_reason, opened_by, opened_at) VALUES (%L, %L, %s, %L, %L, now() - interval ''1 hour'')',
                  round_id, (SELECT id FROM qa_po), no, reason, (SELECT staff FROM qa_ids))
$$;

CREATE FUNCTION pg_temp.line(round_id UUID, line_id UUID) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format('INSERT INTO ordering.production_order_sample_round_line (sample_round_id, production_order_line_id) '
                  'VALUES (%L, %L)', round_id, line_id)
$$;

CREATE FUNCTION pg_temp.media(round_id UUID, line_id UUID) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format('INSERT INTO ordering.production_order_sample_media (id, sample_round_id, production_order_line_id, '
                  'storage_key, file_name, content_type, size_bytes, uploaded_by, uploaded_at) VALUES (%L, %L, %L, '
                  '''print-samples/qa/'' || gen_random_uuid() || ''.jpg'', ''qa.jpg'', ''image/jpeg'', 1000, %L, now())',
                  gen_random_uuid(), round_id, line_id, (SELECT staff FROM qa_ids))
$$;

CREATE FUNCTION pg_temp.answer(round_id UUID, line_id UUID, result TEXT, note TEXT, who UUID) RETURNS TEXT
    LANGUAGE sql AS $$
    SELECT format('UPDATE ordering.production_order_sample_round_line SET result = %L, customer_note = %L, '
                  'answered_by = %L, answered_at = now() WHERE sample_round_id = %L AND production_order_line_id = %L',
                  result, note, who, round_id, line_id)
$$;

CREATE FUNCTION pg_temp.close(round_id UUID, result TEXT, note TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format('UPDATE ordering.production_order_sample_round SET result = %L, customer_note = %L, '
                  'answered_by = %L, answered_at = now() WHERE id = %L', result, note, (SELECT owner FROM qa_owner),
                  round_id)
$$;

SELECT pg_temp.expect_fail_by('R1 round 1 that leaves a SKU of the order out',
    'round 1 shows every SKU of its order, a later one exactly those sent back',
    pg_temp.round(i.round1, 1, NULL) || '; ' || pg_temp.line(i.round1, i.line1) || '; '
        || pg_temp.media(i.round1, i.line1)) FROM qa_ids i;
SELECT pg_temp.expect_fail_by('R2 a round showing a line of another production order',
    'shows lines of its own production order',
    pg_temp.round(i.round1, 1, NULL) || '; ' || pg_temp.line(i.round1, i.line1) || '; '
        || pg_temp.line(i.round1, i.line2) || '; ' || pg_temp.line(i.round1, i.foreign_line)) FROM qa_ids i;
SELECT pg_temp.expect_ok('R3 round 1 with both SKUs and a photo, the order then SAMPLE_PENDING',
    pg_temp.round(i.round1, 1, NULL) || '; ' || pg_temp.line(i.round1, i.line1) || '; '
        || pg_temp.line(i.round1, i.line2) || '; ' || pg_temp.media(i.round1, i.line1)
        || '; UPDATE ordering.production_order SET status = ''SAMPLE_PENDING'' '
        || format('WHERE id = %L', (SELECT id FROM qa_po))) FROM qa_ids i;

-- ---- photos name a SKU of the round still waiting -----------------------------------------------------------------

SELECT pg_temp.expect_fail_by('M1 a photo naming no SKU', 'a photo or video names the SKU it shows',
    pg_temp.media(i.round1, NULL)) FROM qa_ids i;
SELECT pg_temp.expect_fail_by('M2 a photo of a SKU the round does not show', 'a photo or video shows a SKU of the round',
    pg_temp.media(i.round1, i.foreign_line)) FROM qa_ids i;
SELECT pg_temp.expect_ok('M3 another photo of the first SKU', pg_temp.media(i.round1, i.line1)) FROM qa_ids i;

-- ---- each SKU answered once, by its customer, on its own photos ---------------------------------------------------

SELECT pg_temp.expect_fail_by('A1 a SKU answered with no photo of it',
    'once the round shows a photo or video of it',
    pg_temp.answer(i.round1, i.line2, 'APPROVED', NULL, (SELECT owner FROM qa_owner))) FROM qa_ids i;
SELECT pg_temp.expect_fail_by('A2 a SKU answered by someone who is not the customer',
    'answered by the customer who owns it',
    pg_temp.answer(i.round1, i.line1, 'APPROVED', NULL, (SELECT id FROM qa_not_owner))) FROM qa_ids i;
SELECT pg_temp.expect_fail_by('A3 a reprint request with no note', 'ck_production_order_sample_round_line_note',
    pg_temp.answer(i.round1, i.line1, 'REPRINT_REQUESTED', NULL, (SELECT owner FROM qa_owner))) FROM qa_ids i;
SELECT pg_temp.expect_ok('A4 the first SKU approved by its customer',
    pg_temp.answer(i.round1, i.line1, 'APPROVED', NULL, (SELECT owner FROM qa_owner))) FROM qa_ids i;
SELECT pg_temp.expect_fail_by('A5 an answered SKU answered again', 'a SKU of a sample round is answered once',
    pg_temp.answer(i.round1, i.line1, 'REPRINT_REQUESTED', 'again', (SELECT owner FROM qa_owner))) FROM qa_ids i;
SELECT pg_temp.expect_fail_by('A6 a photo added to an answered SKU', 'the SKU is answered, its photos',
    pg_temp.media(i.round1, i.line1)) FROM qa_ids i;
SELECT pg_temp.expect_fail_by('A7 a round''s SKU deleted', 'its SKUs are kept',
    format('DELETE FROM ordering.production_order_sample_round_line WHERE sample_round_id = %L', i.round1))
  FROM qa_ids i;

-- ---- the round closes on its SKUs' answers ------------------------------------------------------------------------

SELECT pg_temp.expect_fail_by('C1 a round closed while a SKU waits', 'closes once every SKU in it is answered',
    pg_temp.close(i.round1, 'APPROVED', NULL)) FROM qa_ids i;
SELECT pg_temp.expect_ok('C2 a photo of the second SKU, sent back with a note',
    pg_temp.media(i.round1, i.line2) || '; '
        || pg_temp.answer(i.round1, i.line2, 'REPRINT_REQUESTED', 'darker blue', (SELECT owner FROM qa_owner)))
  FROM qa_ids i;
SELECT pg_temp.expect_fail_by('C3 a round closed APPROVED with a SKU sent back',
    'is approved when every SKU in it is', pg_temp.close(i.round1, 'APPROVED', NULL)) FROM qa_ids i;
SELECT pg_temp.expect_fail_by('C4 mass printing with no round approved', 'no round of its print sample is approved',
    format('UPDATE ordering.production_order SET status = ''IN_PRODUCTION'' WHERE id = %L', (SELECT id FROM qa_po)));
SELECT pg_temp.expect_ok('C5 the round closed as its SKUs say: printed again',
    pg_temp.close(i.round1, 'REPRINT_REQUESTED', 'darker blue')) FROM qa_ids i;

-- ---- round 2: exactly the SKUs sent back ---------------------------------------------------------------------------

SELECT pg_temp.expect_fail_by('N1 round 2 showing a SKU that was approved',
    'shows only the SKUs sent back',
    pg_temp.round(i.round2, 2, 'CUSTOMER_CHANGE') || '; ' || pg_temp.line(i.round2, i.line2) || '; '
        || pg_temp.line(i.round2, i.line1)) FROM qa_ids i;
SELECT pg_temp.expect_ok('N3 round 2 with the SKU sent back, approved; mass printing starts',
    pg_temp.round(i.round2, 2, 'CUSTOMER_CHANGE') || '; ' || pg_temp.line(i.round2, i.line2) || '; '
        || pg_temp.media(i.round2, i.line2) || '; '
        || pg_temp.answer(i.round2, i.line2, 'APPROVED', NULL, (SELECT owner FROM qa_owner)) || '; '
        || pg_temp.close(i.round2, 'APPROVED', NULL) || '; '
        || format('UPDATE ordering.production_order SET status = ''IN_PRODUCTION'', production_started_at = now() '
                  'WHERE id = %L',
                  (SELECT id FROM qa_po))) FROM qa_ids i;

SELECT pg_temp.expect_true('P1 mass printing waits for every SKU of the order approved',
    (SELECT pg_get_functiondef('ordering.check_production_order_sample()'::regprocedure)
            LIKE '%mass printing starts once every SKU of its sample is approved%'));

-- ---- audit P4 (V20270309000100): how many reminders the customer had of a round -----------------------------------

SELECT pg_temp.expect_fail_by('RC1 a negative reminder count', 'ck_production_order_sample_round_reminder_count',
    format('UPDATE ordering.production_order_sample_round SET reminder_count = -1, last_reminded_on = CURRENT_DATE '
           'WHERE id = %L', (SELECT round1 FROM qa_ids)));
SELECT pg_temp.expect_fail_by('RC2 reminders counted with no reminder day', 'ck_production_order_sample_round_reminder_count',
    format('UPDATE ordering.production_order_sample_round SET reminder_count = 2, last_reminded_on = NULL '
           'WHERE id = %L', (SELECT round1 FROM qa_ids)));
SELECT pg_temp.expect_fail_by('RC3 a reminder day with no reminder counted', 'ck_production_order_sample_round_reminder_count',
    format('UPDATE ordering.production_order_sample_round SET reminder_count = 0, last_reminded_on = CURRENT_DATE '
           'WHERE id = %L', (SELECT round1 FROM qa_ids)));
SELECT pg_temp.expect_ok('RC4 the third reminder of a day, counted',
    format('UPDATE ordering.production_order_sample_round SET reminder_count = 3, last_reminded_on = CURRENT_DATE '
           'WHERE id = %L', (SELECT round1 FROM qa_ids)));

ROLLBACK;
