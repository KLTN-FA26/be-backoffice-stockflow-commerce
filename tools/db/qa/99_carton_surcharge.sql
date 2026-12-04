-- =============================================================================
-- Adversarial checks of the carton surcharge (pricing plan 2026-12-03 section 4; migration
-- ordering_carton_surcharge):
--   - a line's surcharge per carton comes with its reason and the reason with it, only on a line in cartons, whole VND
--     1..10 000 000, the reason trimmed and not blank (quote_line and order_line alike);
--   - CARTON_SURCHARGE is a fee kind naming its SKU, above 0, one per SKU (quote_fee_line and order_fee_line);
--   - deferred to the commit: a quote's and an order's CARTON_SURCHARGE fee lines are exactly their lines' surcharges -
--     one per surcharged SKU, surcharge x cartons, at the line's VAT (on a quote its class too);
--   - an e-invoice FEE line of kind CARTON_SURCHARGE names its SKU.
-- Each rule is attacked by the statement that breaks only it (expect_fail_by names the rule). Needs the demo seed's
-- WF-02 customer and one of its SKUs with an active carton unit. Rolled back at the end.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;
ALTER TABLE ordering.quote ALTER COLUMN legacy_no_project SET DEFAULT true;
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

CREATE TEMP TABLE qa_sku ON COMMIT DROP AS
SELECT c.sku, u.id AS uom_id, u.factor
  FROM product.customer_skus c JOIN inventory.uom_conversions u ON u.variant_id = c.variant_id
 WHERE c.customer_id = 'c0000000-0000-4000-8000-000000000001' AND u.active AND u.factor > 1
 ORDER BY c.sku, u.id LIMIT 1;

SELECT pg_temp.expect_true('C0 the demo seed has the WF-02 customer with an active carton of one of its SKUs',
    EXISTS (SELECT 1 FROM qa_sku));

-- A draft quote with one carton line of 20 cartons at 10 % VAT, and a draft order like it.
INSERT INTO ordering.quote (id, quote_number, request_id, customer_id, status, valid_until)
VALUES (md5('qa:cs:quote')::uuid, 'QT-QA-CS', gen_random_uuid(), 'c0000000-0000-4000-8000-000000000001', 'DRAFT',
        NOW() + INTERVAL '7 days');
INSERT INTO ordering.quote_line (id, quote_id, line_no, sku, uom_conversion_id, cartons, units_per_carton, tax_class,
                                 tax_rate)
SELECT md5('qa:cs:line')::uuid, md5('qa:cs:quote')::uuid, 1, sku, uom_id, 20, factor, 'STANDARD', 10 FROM qa_sku;
INSERT INTO ordering.customer_order (id, order_number, customer_id, request_id, status, total_amount, currency,
                                     placed_at, created_at)
VALUES (md5('qa:cs:order')::uuid, 'SO-QA-CS', 'c0000000-0000-4000-8000-000000000001', gen_random_uuid(), 'DRAFT',
        10000000, 'VND', NOW(), NOW());
INSERT INTO ordering.order_line (id, order_id, sku, quantity, unit_price, currency, uom_conversion_id, cartons,
                                 units_per_carton, tax_rate, tax_amount)
SELECT md5('qa:cs:oline')::uuid, md5('qa:cs:order')::uuid, sku, 20 * factor, 1000, 'VND', uom_id, 20, factor, 10,
       round(20 * factor * 1000 * 0.10)
  FROM qa_sku;

CREATE FUNCTION pg_temp.qline(cols TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format('UPDATE ordering.quote_line SET %s WHERE id = %L', cols, md5('qa:cs:line')::uuid)
$$;
CREATE FUNCTION pg_temp.qfee(amount TEXT, rate TEXT DEFAULT '10', klass TEXT DEFAULT 'STANDARD',
                             id UUID DEFAULT gen_random_uuid()) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format('INSERT INTO ordering.quote_fee_line (id, quote_id, kind, sku, amount, tax_class, tax_rate) '
        || 'SELECT %L, %L, ''CARTON_SURCHARGE'', sku, %s, %L, %s FROM qa_sku', id, md5('qa:cs:quote')::uuid, amount,
        klass, rate)
$$;
CREATE FUNCTION pg_temp.oline(cols TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format('UPDATE ordering.order_line SET %s WHERE id = %L', cols, md5('qa:cs:oline')::uuid)
$$;
CREATE FUNCTION pg_temp.ofee(amount TEXT, rate TEXT DEFAULT '10', id UUID DEFAULT gen_random_uuid())
    RETURNS TEXT LANGUAGE sql AS $$
    SELECT format('INSERT INTO ordering.order_fee_line (id, order_id, kind, sku, amount, tax_rate, tax_amount, '
        || 'currency) SELECT %L, %L, ''CARTON_SURCHARGE'', sku, %s, %s, round(%s * %s / 100.0), ''VND'' FROM qa_sku',
        id, md5('qa:cs:order')::uuid, amount, rate, amount, rate)
$$;

\echo '--- a quote line''s surcharge'
SELECT pg_temp.expect_fail_by('L1 a surcharge without its reason', 'ck_quote_line_carton_surcharge',
    pg_temp.qline($c$carton_surcharge_per_carton = 5000$c$));
SELECT pg_temp.expect_fail_by('L2 a reason without a surcharge', 'ck_quote_line_carton_surcharge',
    pg_temp.qline($c$carton_surcharge_reason = 'Small run'$c$));
SELECT pg_temp.expect_fail_by('L3 a surcharge of 0', 'ck_quote_line_carton_surcharge',
    pg_temp.qline($c$carton_surcharge_per_carton = 0, carton_surcharge_reason = 'Small run'$c$));
SELECT pg_temp.expect_fail_by('L4 part of a dong', 'ck_quote_line_carton_surcharge',
    pg_temp.qline($c$carton_surcharge_per_carton = 5000.5, carton_surcharge_reason = 'Small run'$c$));
SELECT pg_temp.expect_fail_by('L5 above 10 000 000', 'ck_quote_line_carton_surcharge',
    pg_temp.qline($c$carton_surcharge_per_carton = 10000001, carton_surcharge_reason = 'Small run'$c$));
SELECT pg_temp.expect_fail_by('L6 a blank reason', 'ck_quote_line_carton_surcharge',
    pg_temp.qline($c$carton_surcharge_per_carton = 5000, carton_surcharge_reason = '   '$c$));
SELECT pg_temp.expect_fail_by('L7 a reason not trimmed', 'ck_quote_line_carton_surcharge',
    pg_temp.qline($c$carton_surcharge_per_carton = 5000, carton_surcharge_reason = ' Small run'$c$));

\echo '--- the quote''s fee is its lines'' surcharge (deferred)'
SELECT pg_temp.expect_fail_by('Q1 a surcharged line with no fee line', 'ck_quote_carton_surcharges',
    pg_temp.qline($c$carton_surcharge_per_carton = 5000, carton_surcharge_reason = 'Small run'$c$));
SELECT pg_temp.expect_fail_by('Q2 a fee line with no surcharged line', 'ck_quote_carton_surcharges',
    pg_temp.qfee('100000'));
SELECT pg_temp.expect_fail_by('Q3 a fee other than surcharge x cartons', 'ck_quote_carton_surcharges',
    pg_temp.qline($c$carton_surcharge_per_carton = 5000, carton_surcharge_reason = 'Small run'$c$) || '; '
    || pg_temp.qfee('99000'));
SELECT pg_temp.expect_fail_by('Q4 a fee at another VAT rate than the line', 'ck_quote_carton_surcharges',
    pg_temp.qline($c$carton_surcharge_per_carton = 5000, carton_surcharge_reason = 'Small run'$c$) || '; '
    || pg_temp.qfee('100000', rate => '8', klass => 'REDUCED'));
SELECT pg_temp.expect_fail_by('Q5 a CARTON_SURCHARGE naming no SKU', 'ck_quote_fee_line_sku', $q$
    INSERT INTO ordering.quote_fee_line (id, quote_id, kind, sku, amount, tax_class, tax_rate)
    VALUES (gen_random_uuid(), md5('qa:cs:quote')::uuid, 'CARTON_SURCHARGE', NULL, 100000, 'STANDARD', 10) $q$);
SELECT pg_temp.expect_fail_by('Q6 a CARTON_SURCHARGE without an amount', 'ck_quote_fee_line_amount', $q$
    INSERT INTO ordering.quote_fee_line (id, quote_id, kind, sku, amount, tax_class, tax_rate)
    SELECT gen_random_uuid(), md5('qa:cs:quote')::uuid, 'CARTON_SURCHARGE', sku, NULL, 'STANDARD', 10 FROM qa_sku $q$);
SELECT pg_temp.expect_ok('Q7 the line''s surcharge and its fee: 5 000 x 20 = 100 000 at 10 %',
    pg_temp.qline($c$carton_surcharge_per_carton = 5000, carton_surcharge_reason = 'Small run'$c$) || '; '
    || pg_temp.qfee('100000', id => md5('qa:cs:qfee')::uuid));
SELECT pg_temp.expect_fail_by('Q8 a second fee line of the SKU', 'uk_quote_fee_line_carton_surcharge',
    pg_temp.qfee('100000'));
SELECT pg_temp.expect_fail_by('Q9 the cartons change and the fee does not', 'ck_quote_carton_surcharges',
    pg_temp.qline($c$cartons = 21$c$));

\echo '--- an order line''s surcharge and its fee'
SELECT pg_temp.expect_fail_by('O1 a surcharge without its reason', 'ck_order_line_carton_surcharge',
    pg_temp.oline($c$carton_surcharge_per_carton = 5000$c$));
SELECT pg_temp.expect_fail_by('O2 a surcharge on a line not in cartons', 'ck_order_line_carton_surcharge',
    pg_temp.oline($c$uom_conversion_id = NULL, cartons = NULL, units_per_carton = NULL,
        carton_surcharge_per_carton = 5000, carton_surcharge_reason = 'Small run'$c$));
SELECT pg_temp.expect_fail_by('O3 a surcharged line with no fee line', 'ck_order_carton_surcharges',
    pg_temp.oline($c$carton_surcharge_per_carton = 5000, carton_surcharge_reason = 'Small run'$c$));
SELECT pg_temp.expect_fail_by('O4 a fee at another rate than the line', 'ck_order_carton_surcharges',
    pg_temp.oline($c$carton_surcharge_per_carton = 5000, carton_surcharge_reason = 'Small run'$c$) || '; '
    || pg_temp.ofee('100000', rate => '8'));
SELECT pg_temp.expect_fail_by('O5 a CARTON_SURCHARGE naming no SKU', 'ck_order_fee_line_sku', $q$
    INSERT INTO ordering.order_fee_line (id, order_id, kind, sku, amount, tax_rate, tax_amount, currency)
    VALUES (gen_random_uuid(), md5('qa:cs:order')::uuid, 'CARTON_SURCHARGE', NULL, 100000, 10, 10000, 'VND') $q$);
SELECT pg_temp.expect_ok('O6 the line''s surcharge and its fee',
    pg_temp.oline($c$carton_surcharge_per_carton = 5000, carton_surcharge_reason = 'Small run'$c$) || '; '
    || pg_temp.ofee('100000'));
SELECT pg_temp.expect_fail_by('O7 a second fee line of the SKU', 'uk_order_fee_line_carton_surcharge',
    pg_temp.ofee('100000'));

\echo '--- an e-invoice line'
SELECT pg_temp.expect_true('I1 a CARTON_SURCHARGE e-invoice line must name its SKU',
    (SELECT pg_get_constraintdef(oid) LIKE '%CARTON_SURCHARGE%sku IS NOT NULL%' FROM pg_constraint
      WHERE conname = 'ck_einvoice_line_subject'));

ROLLBACK;
