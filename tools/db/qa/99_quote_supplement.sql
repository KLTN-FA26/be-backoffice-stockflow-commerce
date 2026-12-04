-- =============================================================================
-- Adversarial checks + happy paths: supplementary quotes and the amendments they make (flow audit 2026-12-03 §6,
-- V20270301000600, V20270301000700) - ck_quote_supplement_shape, ck_quote_supplement_converted, tg_quote_supplement,
-- uk_quote_supplement_live, uk_quote_supplement_no, ck_quote_line_role_shape, ck_quote_line_keep, tg_quote_line_role,
-- tg_order_amendment (and the mark it sets for tg_order_line_frozen), tg_order_amendment_kept,
-- ck_sales_contract_content_stale, the stale DRAFT in check_sales_contract_terms, ck_sales_contract_revision_cause.
-- Needs the demo seed: QT-20261120-9001 (converted, its order PENDING_CONTRACT with a SENT contract),
-- QT-20261202-9002 (converted, its order and contract DRAFT; also the standard quote the checks write roles on), QT-<date>-9111 (converted, its order past its contract; demo_history dates its numbers from the day the
-- migration ran, so it is found by its sequence, not its date).
-- Rolled back at the end.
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

CREATE FUNCTION pg_temp.expect_true(label TEXT, ok BOOLEAN) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF ok IS DISTINCT FROM true THEN
        RAISE EXCEPTION 'FAIL  %', label;
    END IF;
    RAISE NOTICE 'ok    %', label;
END $$;

-- A supplement drawn on a converted quote, as the application writes one: the base's offer, a DRAFT, the next number.
CREATE FUNCTION pg_temp.supplement(the_id uuid, base_number text, n integer, amends uuid) RETURNS void
    LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO ordering.quote
    SELECT (jsonb_populate_record(NULL::ordering.quote, to_jsonb(q) || jsonb_build_object(
        'id', the_id, 'quote_number', q.quote_number || '-BS' || n, 'request_id', gen_random_uuid(),
        'status', 'DRAFT', 'revision', 1, 'sent_at', NULL, 'sent_by', NULL, 'responded_at', NULL,
        'responded_by', NULL, 'customer_feedback', NULL, 'cancellation_reason', NULL, 'converted_order_id', NULL,
        'converted_at', NULL, 'version', 0, 'created_at', now(), 'valid_until', now() + interval '14 days',
        'price_review', 'NONE', 'revision_cause', NULL, 'revision_note', NULL, 'kind', 'SUPPLEMENT',
        'base_quote_id', q.id, 'amends_order_id', amends, 'supplement_no', n))).*
      FROM ordering.quote q WHERE q.quote_number = base_number;
END $$;

CREATE TEMP TABLE qs ON COMMIT DROP AS
SELECT b.id AS base, b.converted_order_id AS ord, md5('qs:supplement')::uuid AS supp,
       (SELECT converted_order_id FROM ordering.quote WHERE quote_number LIKE 'QT-%-9111') AS signed_ord,
       (SELECT id FROM ordering.quote WHERE quote_number = 'QT-20261202-9002') AS draft_quote,
       (SELECT l.id FROM ordering.order_line l WHERE l.order_id = b.converted_order_id ORDER BY l.id LIMIT 1) AS ord_line,
       (SELECT c.id FROM ordering.sales_contract c WHERE c.order_id = b.converted_order_id
         ORDER BY c.revision DESC LIMIT 1) AS contract,
       (SELECT c.id FROM ordering.sales_contract c
          JOIN ordering.quote q ON q.converted_order_id = c.order_id
         WHERE q.quote_number = 'QT-20261202-9002' ORDER BY c.revision DESC LIMIT 1) AS draft_contract,
       (SELECT id FROM identity.app_user ORDER BY id LIMIT 1) AS someone,
       (SELECT c.sku FROM product.customer_skus c
         WHERE c.sku NOT IN (SELECT l.sku FROM ordering.order_line l WHERE l.order_id = b.converted_order_id)
         ORDER BY c.sku LIMIT 1) AS other_sku
  FROM ordering.quote b WHERE b.quote_number = 'QT-20261120-9001';
DO $$ BEGIN
    IF (SELECT base IS NULL OR signed_ord IS NULL OR draft_quote IS NULL OR ord_line IS NULL
               OR contract IS NULL OR draft_contract IS NULL OR other_sku IS NULL FROM qs) THEN
        RAISE EXCEPTION 'FAIL  the demo seed lacks the converted quotes, orders or contracts this script needs';
    END IF;
END $$;

\echo '--- a supplement is shaped as one and continues a converted standard quote, for the order it became'
SELECT pg_temp.expect_fail_by('QS1 a standard quote naming a base quote', 'ck_quote_supplement_shape', $q$
    UPDATE ordering.quote SET base_quote_id = (SELECT base FROM qs) WHERE id = (SELECT draft_quote FROM qs) $q$);
SELECT pg_temp.expect_fail_by('QS2 a kind of quote that does not exist', 'ck_quote_kind', $q$
    UPDATE ordering.quote SET kind = 'ADDENDUM' WHERE id = (SELECT draft_quote FROM qs) $q$);
SELECT pg_temp.expect_fail_by('QS3 a converted quote turned into a supplement of another', 'tg_quote_supplement', $q$
    UPDATE ordering.quote SET kind = 'SUPPLEMENT', base_quote_id = (SELECT draft_quote FROM qs),
           amends_order_id = (SELECT ord FROM qs), supplement_no = 1, converted_order_id = (SELECT ord FROM qs)
     WHERE id = (SELECT base FROM qs) $q$);
SELECT pg_temp.expect_fail_by('QS4 a supplement for an order its base did not become', 'tg_quote_supplement', $q$
    SELECT pg_temp.supplement(gen_random_uuid(), 'QT-20261120-9001', 1, (SELECT signed_ord FROM qs)) $q$);
SELECT pg_temp.expect_fail_by('QS5 a supplement numbered 0', 'ck_quote_supplement_shape', $q$
    SELECT pg_temp.supplement(gen_random_uuid(), 'QT-20261120-9001', 0, (SELECT ord FROM qs)) $q$);
SELECT pg_temp.expect_ok('QS6 the supplement of a converted quote, for its order, every line KEEP', $q$
    SELECT pg_temp.supplement((SELECT supp FROM qs), 'QT-20261120-9001', 1, (SELECT ord FROM qs));
    INSERT INTO ordering.quote_line (id, quote_id, line_no, sku, uom_conversion_id, cartons, units_per_carton,
                                     tax_class, tax_rate, line_role, amends_order_line_id, cartons_before,
                                     unit_price_before)
    SELECT md5('qs:line:' || l.id)::uuid, (SELECT supp FROM qs), row_number() OVER (ORDER BY l.id), l.sku,
           u.id, l.cartons, u.factor, 'STANDARD', l.tax_rate, 'KEEP', l.id, l.cartons, l.unit_price
      FROM ordering.order_line l
      JOIN product.customer_skus c ON c.sku = l.sku
      -- the carton of the SKU today, which a quote line may always take; since V20270301000900 the application
      -- writes a kept line in its order line's own carton instead (99_keep_line_unit.sql)
      JOIN LATERAL (SELECT u.id, u.factor FROM inventory.uom_conversions u
                     WHERE u.variant_id = c.variant_id AND u.active ORDER BY u.id LIMIT 1) u ON true
     WHERE l.order_id = (SELECT ord FROM qs) $q$);
SELECT pg_temp.expect_fail_by('QS6b a supplement continuing a supplement', 'tg_quote_supplement', $q$
    UPDATE ordering.quote SET status = 'CANCELLED', cancellation_reason = 'QA' WHERE id = (SELECT supp FROM qs);
    INSERT INTO ordering.quote
    SELECT (jsonb_populate_record(NULL::ordering.quote, to_jsonb(q) || jsonb_build_object('id', gen_random_uuid(),
        'quote_number', q.quote_number || '-X', 'request_id', gen_random_uuid(), 'base_quote_id', q.id,
        'status', 'DRAFT', 'cancellation_reason', NULL, 'supplement_no', 2))).*
      FROM ordering.quote q WHERE q.id = (SELECT supp FROM qs) $q$);
SELECT pg_temp.expect_fail_by('QS7 a second live supplement of the same order', 'uk_quote_supplement_live', $q$
    SELECT pg_temp.supplement(gen_random_uuid(), 'QT-20261120-9001', 2, (SELECT ord FROM qs)) $q$);
SELECT pg_temp.expect_ok('QS8 the next number once the first is cancelled', $q$
    UPDATE ordering.quote SET status = 'CANCELLED', cancellation_reason = 'QA' WHERE id = (SELECT supp FROM qs);
    SELECT pg_temp.supplement(md5('qs:second')::uuid, 'QT-20261120-9001', 2, (SELECT ord FROM qs)) $q$);
SELECT pg_temp.expect_fail_by('QS9 a supplement number used again', 'uk_quote_supplement_no', $q$
    UPDATE ordering.quote SET supplement_no = 1 WHERE id = md5('qs:second')::uuid $q$);
SELECT pg_temp.expect_fail_by('QS10 a supplement converted into another order', 'ck_quote_supplement_converted', $q$
    UPDATE ordering.quote SET status = 'CONVERTED', converted_order_id = (SELECT signed_ord FROM qs),
           converted_at = now(), sent_at = now(), sent_by = (SELECT someone FROM qs), responded_at = now(),
           responded_by = (SELECT someone FROM qs), cancellation_reason = NULL WHERE id = (SELECT supp FROM qs) $q$);
SELECT pg_temp.expect_ok('QS11 a supplement converted into the order it amends, beside its base', $q$
    UPDATE ordering.quote SET status = 'CONVERTED', converted_order_id = (SELECT ord FROM qs),
           converted_at = now(), sent_at = now(), sent_by = (SELECT someone FROM qs), responded_at = now(),
           responded_by = (SELECT someone FROM qs), cancellation_reason = NULL WHERE id = (SELECT supp FROM qs) $q$);

\echo '--- its lines have roles, a standard quote has none; a SKU is a line or a removal, not both'
SELECT pg_temp.expect_fail_by('QR0 a removal of a SKU that does not exist', 'fk_quote_line_removal_sku', $q$
    INSERT INTO ordering.quote_line_removal (id, quote_id, sku, cartons_before, unit_price_before)
    VALUES (gen_random_uuid(), (SELECT supp FROM qs), 'NO-SUCH-SKU', 1, 0) $q$);
SELECT pg_temp.expect_fail_by('QR1 a KEEP line with other cartons', 'ck_quote_line_keep', $q$
    UPDATE ordering.quote_line SET cartons = cartons + 1 WHERE quote_id = (SELECT supp FROM qs) $q$);
SELECT pg_temp.expect_fail_by('QR2 a CHANGE line without what it was', 'ck_quote_line_role_shape', $q$
    UPDATE ordering.quote_line SET line_role = 'CHANGE', cartons_before = NULL WHERE quote_id = (SELECT supp FROM qs) $q$);
SELECT pg_temp.expect_fail_by('QR3 an ADD line naming an order line', 'ck_quote_line_role_shape', $q$
    UPDATE ordering.quote_line SET line_role = 'ADD' WHERE quote_id = (SELECT supp FROM qs) $q$);
SELECT pg_temp.expect_fail_by('QR4 a role that does not exist', 'ck_quote_line_role', $q$
    UPDATE ordering.quote_line SET line_role = 'DROP' WHERE quote_id = (SELECT supp FROM qs) $q$);
SELECT pg_temp.expect_fail_by('QR5 a supplement line without a role', 'tg_quote_line_role', $q$
    UPDATE ordering.quote_line SET line_role = NULL, amends_order_line_id = NULL, cartons_before = NULL,
           unit_price_before = NULL WHERE quote_id = (SELECT supp FROM qs) $q$);
SELECT pg_temp.expect_fail_by('QR6 a line of a standard quote with a role', 'tg_quote_line_role', $q$
    UPDATE ordering.quote_line SET line_role = 'ADD' WHERE quote_id = (SELECT draft_quote FROM qs) $q$);
SELECT pg_temp.expect_fail_by('QR7 a standard quote removing a line', 'tg_quote_line_role', $q$
    INSERT INTO ordering.quote_line_removal (id, quote_id, sku, cartons_before, unit_price_before)
    VALUES (gen_random_uuid(), (SELECT draft_quote FROM qs), (SELECT other_sku FROM qs), 1, 0) $q$);
SELECT pg_temp.expect_fail_by('QR8 a SKU both kept and removed', 'tg_quote_line_role', $q$
    INSERT INTO ordering.quote_line_removal (id, quote_id, order_line_id, sku, cartons_before, unit_price_before)
    SELECT gen_random_uuid(), quote_id, amends_order_line_id, sku, cartons_before, unit_price_before
      FROM ordering.quote_line WHERE quote_id = (SELECT supp FROM qs) LIMIT 1 $q$);
SELECT pg_temp.expect_fail_by('QR9 a removal of no cartons', 'ck_quote_line_removal_values', $q$
    INSERT INTO ordering.quote_line_removal (id, quote_id, sku, cartons_before, unit_price_before)
    VALUES (gen_random_uuid(), (SELECT supp FROM qs), (SELECT other_sku FROM qs), 0, 0) $q$);
SELECT pg_temp.expect_fail_by('QR10 the same SKU removed twice', 'uk_quote_line_removal', $q$
    INSERT INTO ordering.quote_line_removal (id, quote_id, sku, cartons_before, unit_price_before)
    VALUES (gen_random_uuid(), (SELECT supp FROM qs), (SELECT other_sku FROM qs), 1, 0),
           (gen_random_uuid(), (SELECT supp FROM qs), (SELECT other_sku FROM qs), 1, 0) $q$);
SELECT pg_temp.expect_ok('QR11 a supplement changing a line and removing another SKU', $q$
    UPDATE ordering.quote_line SET line_role = 'CHANGE', cartons = cartons + 1 WHERE quote_id = (SELECT supp FROM qs);
    INSERT INTO ordering.quote_line_removal (id, quote_id, sku, cartons_before, unit_price_before)
    VALUES (gen_random_uuid(), (SELECT supp FROM qs), (SELECT other_sku FROM qs), 1, 0) $q$);

\echo '--- an amendment names a supplement of its order, opens the lines of that order while its contract waits, and stays'
SELECT pg_temp.expect_fail_by('QA1 an amendment naming a standard quote', 'tg_order_amendment', $q$
    INSERT INTO ordering.order_amendment (id, order_id, supplement_quote_id, total_before, total_after, summary,
                                          applied_at, applied_by)
    VALUES (gen_random_uuid(), (SELECT ord FROM qs), (SELECT base FROM qs), 0, 0, '{}', now(), (SELECT someone FROM qs)) $q$);
SELECT pg_temp.expect_fail_by('QA2 an amendment naming the contract of another order', 'tg_order_amendment', $q$
    INSERT INTO ordering.order_amendment (id, order_id, supplement_quote_id, contract_id, contract_revision,
                                          total_before, total_after, summary, applied_at, applied_by)
    VALUES (gen_random_uuid(), (SELECT ord FROM qs), (SELECT supp FROM qs), (SELECT draft_contract FROM qs), 1, 0, 0,
            '{}', now(), (SELECT someone FROM qs)) $q$);
SELECT pg_temp.expect_fail_by('QA3 a contract without its revision', 'ck_order_amendment_contract', $q$
    INSERT INTO ordering.order_amendment (id, order_id, supplement_quote_id, contract_id, total_before, total_after,
                                          summary, applied_at, applied_by)
    VALUES (gen_random_uuid(), (SELECT ord FROM qs), (SELECT supp FROM qs), (SELECT contract FROM qs), 0, 0, '{}',
            now(), (SELECT someone FROM qs)) $q$);
SELECT pg_temp.expect_fail_by('QA4 a summary that is not an object', 'ck_order_amendment_summary', $q$
    INSERT INTO ordering.order_amendment (id, order_id, supplement_quote_id, total_before, total_after, summary,
                                          applied_at, applied_by)
    VALUES (gen_random_uuid(), (SELECT ord FROM qs), (SELECT supp FROM qs), 0, 0, '[]', now(), (SELECT someone FROM qs)) $q$);
SELECT pg_temp.expect_fail_by('QA5 a line of a waiting order changed without an amendment', 'tg_order_line_frozen', $q$
    UPDATE ordering.order_line SET quantity = quantity + 1 WHERE id = (SELECT ord_line FROM qs) $q$);
SELECT pg_temp.expect_fail_by('QA6 the mark of amending another order opens nothing here', 'tg_order_line_frozen', $q$
    SELECT set_config(ordering.order_amending_key(gen_random_uuid()), 'on', true);
    UPDATE ordering.order_line SET quantity = quantity + 1 WHERE id = (SELECT ord_line FROM qs) $q$);
SELECT pg_temp.expect_ok('QA7 the transaction recording the amendment writes the lines of the waiting order', $q$
    INSERT INTO ordering.order_amendment (id, order_id, supplement_quote_id, contract_id, contract_revision,
                                          total_before, total_after, summary, applied_at, applied_by)
    VALUES (md5('qs:amendment')::uuid, (SELECT ord FROM qs), (SELECT supp FROM qs), (SELECT contract FROM qs), 2, 0, 0,
            '{"added":[]}', now(), (SELECT someone FROM qs));
    UPDATE ordering.order_line SET requested_delivery_date = COALESCE(requested_delivery_date, CURRENT_DATE) + 1
     WHERE id = (SELECT ord_line FROM qs) $q$);
SELECT pg_temp.expect_fail_by('QA8 the same supplement applied twice', 'uk_order_amendment_quote', $q$
    INSERT INTO ordering.order_amendment (id, order_id, supplement_quote_id, total_before, total_after, summary,
                                          applied_at, applied_by)
    VALUES (gen_random_uuid(), (SELECT ord FROM qs), (SELECT supp FROM qs), 0, 0, '{}', now(), (SELECT someone FROM qs)) $q$);
SELECT pg_temp.expect_fail_by('QA9 an amendment rewritten', 'tg_order_amendment_kept', $q$
    UPDATE ordering.order_amendment SET total_after = 1 WHERE id = md5('qs:amendment')::uuid $q$);
SELECT pg_temp.expect_fail_by('QA10 an amendment deleted', 'tg_order_amendment_kept', $q$
    DELETE FROM ordering.order_amendment WHERE id = md5('qs:amendment')::uuid $q$);
SELECT pg_temp.expect_fail_by('QA11 an order past its contract stays frozen, amendment or not', 'tg_order_line_frozen', $q$
    SELECT pg_temp.supplement(md5('qs:signed')::uuid, (SELECT quote_number FROM ordering.quote WHERE quote_number LIKE 'QT-%-9111'), 1, (SELECT signed_ord FROM qs));
    INSERT INTO ordering.order_amendment (id, order_id, supplement_quote_id, total_before, total_after, summary,
                                          applied_at, applied_by)
    VALUES (gen_random_uuid(), (SELECT signed_ord FROM qs), md5('qs:signed')::uuid, 0, 0, '{}', now(),
            (SELECT someone FROM qs));
    UPDATE ordering.order_line SET quantity = quantity + 1
     WHERE id = (SELECT id FROM ordering.order_line WHERE order_id = (SELECT signed_ord FROM qs) LIMIT 1) $q$);

\echo '--- a contract an amendment left stale is a DRAFT, may be off its order until saved again'
SELECT pg_temp.expect_fail_by('QC1 a sent contract marked stale', 'ck_sales_contract_content_stale', $q$
    UPDATE ordering.sales_contract SET content_stale_since = now() WHERE id = (SELECT contract FROM qs) $q$);
SELECT pg_temp.expect_fail_by('QC2 a DRAFT not stale keeps its plan on the total of the order', '14 BR-13', $q$
    UPDATE ordering.contract_payment_installment SET amount = amount + 1
     WHERE contract_id = (SELECT draft_contract FROM qs) AND seq = 1 $q$);
SELECT pg_temp.expect_ok('QC3 a stale DRAFT may add up to the total before the amendment', $q$
    UPDATE ordering.sales_contract SET content_stale_since = now() WHERE id = (SELECT draft_contract FROM qs);
    UPDATE ordering.contract_payment_installment SET amount = amount + 1
     WHERE contract_id = (SELECT draft_contract FROM qs) AND seq = 1 $q$);
SELECT pg_temp.expect_fail_by('QC4 the stale mark cleared with the plan still off', '14 BR-13', $q$
    UPDATE ordering.sales_contract SET content_stale_since = NULL WHERE id = (SELECT draft_contract FROM qs) $q$);

\echo '--- why a sent revision ended'
SELECT pg_temp.expect_fail_by('QV1 a cause that does not exist', 'ck_sales_contract_revision_cause', $q$
    UPDATE ordering.sales_contract_revision SET change_request_reason = 'QA reason, long enough', change_cause = 'WHIM',
           change_requested_at = now(), change_requested_by = (SELECT someone FROM qs)
     WHERE contract_id = (SELECT contract FROM qs) AND revision = 1 $q$);
SELECT pg_temp.expect_fail_by('QV2 a cause without a reason', 'ck_sales_contract_revision_cause', $q$
    UPDATE ordering.sales_contract_revision SET change_cause = 'SUPPLEMENT'
     WHERE contract_id = (SELECT contract FROM qs) AND revision = 1 $q$);
SELECT pg_temp.expect_ok('QV3 a reason alone is the request of the customer', $q$
    UPDATE ordering.sales_contract_revision SET change_request_reason = 'QA reason, long enough', change_requested_at = now(),
           change_requested_by = (SELECT someone FROM qs)
     WHERE contract_id = (SELECT contract FROM qs) AND revision = 1 $q$);
SELECT pg_temp.expect_true('QV4 ... recorded as CUSTOMER_REQUEST',
    (SELECT change_cause = 'CUSTOMER_REQUEST' FROM ordering.sales_contract_revision
      WHERE contract_id = (SELECT contract FROM qs) AND revision = 1));
SELECT pg_temp.expect_fail_by('QV5 the cause rewritten afterwards', 'immutable', $q$
    UPDATE ordering.sales_contract_revision SET change_cause = 'SUPPLEMENT'
     WHERE contract_id = (SELECT contract FROM qs) AND revision = 1 $q$);

ROLLBACK;
\echo 'PASS 99_quote_supplement'
