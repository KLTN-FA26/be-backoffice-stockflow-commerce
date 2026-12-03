-- =============================================================================
-- A signer named on a draft contract has a title too (V20270210000500, flow audit L14 / F7): the CHECK refuses a name
-- without a title on a DRAFT row, on either side, and every draft the migration found was backfilled. Needs the demo
-- seed (it has drafts); rolled back.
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

SELECT pg_temp.expect_true('ST0 no draft has a signer named without a title',
    NOT EXISTS (SELECT 1 FROM ordering.sales_contract
                 WHERE status = 'DRAFT'
                   AND ((seller_signer_name IS NOT NULL AND seller_signer_title IS NULL)
                        OR (buyer_signer_name IS NOT NULL AND buyer_signer_title IS NULL))));

CREATE TEMP TABLE qa_draft AS
SELECT id FROM ordering.sales_contract WHERE status = 'DRAFT' ORDER BY id LIMIT 1;

SELECT pg_temp.expect_true('ST1 the demo seed has a draft contract', (SELECT count(*) FROM qa_draft) = 1);

SELECT pg_temp.expect_fail('ST2 a seller signer named without a title', $q$
    UPDATE ordering.sales_contract SET seller_signer_name = 'Nguyễn Văn A', seller_signer_title = NULL,
                                       seller_signer_authorization_ref = NULL
     WHERE id = (SELECT id FROM qa_draft) $q$);
SELECT pg_temp.expect_fail('ST3 a buyer signer named without a title', $q$
    UPDATE ordering.sales_contract SET buyer_signer_name = 'Trần Thị B', buyer_signer_title = NULL
     WHERE id = (SELECT id FROM qa_draft) $q$);
SELECT pg_temp.expect_ok('ST4 both signers with a name and a title', $q$
    UPDATE ordering.sales_contract SET seller_signer_name = 'Nguyễn Văn A', seller_signer_title = 'Giám đốc',
                                       buyer_signer_name = 'Trần Thị B', buyer_signer_title = 'Giám đốc'
     WHERE id = (SELECT id FROM qa_draft) $q$);
SELECT pg_temp.expect_ok('ST5 no signer named: the representatives sign', $q$
    UPDATE ordering.sales_contract SET seller_signer_name = NULL, seller_signer_title = NULL,
                                       seller_signer_authorization_ref = NULL, buyer_signer_name = NULL,
                                       buyer_signer_title = NULL
     WHERE id = (SELECT id FROM qa_draft) $q$);

ROLLBACK;
