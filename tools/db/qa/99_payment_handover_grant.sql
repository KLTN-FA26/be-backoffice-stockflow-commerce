-- Adversarial constraints for V20270318005100 and V20270318005300. Uses real demo references and rolls everything back.
\set ON_ERROR_STOP on
BEGIN;
DO $$
DECLARE
    g uuid := gen_random_uuid();
    o uuid;
    b uuid;
    u uuid;
    violated text;
BEGIN
    SELECT c.order_id, d.id INTO STRICT o, b FROM ordering.delivery_batch d
      JOIN ordering.sales_contract c ON c.id = d.contract_id ORDER BY d.id LIMIT 1;
    SELECT id INTO STRICT u FROM identity.app_user ORDER BY id LIMIT 1;
    INSERT INTO payment.handover_grant(id, order_id, batch_id, reason, granted_by, granted_at)
    VALUES (g, o, b, 'QA: customer commitment', u, now());

    BEGIN
        UPDATE payment.handover_grant SET reason = '   ' WHERE id = g;
        RAISE EXCEPTION 'accepted a blank reason';
    EXCEPTION WHEN check_violation THEN
        GET STACKED DIAGNOSTICS violated = CONSTRAINT_NAME;
        ASSERT violated = 'ck_handover_grant_reason';
    END;
    BEGIN
        UPDATE payment.handover_grant SET reason = E'\t\n' WHERE id = g;
        RAISE EXCEPTION 'accepted whitespace as a reason';
    EXCEPTION WHEN check_violation THEN
        GET STACKED DIAGNOSTICS violated = CONSTRAINT_NAME;
        ASSERT violated = 'ck_handover_grant_reason';
    END;
    BEGIN
        UPDATE payment.handover_grant SET revoked_by = u WHERE id = g;
        RAISE EXCEPTION 'accepted a revocation without time';
    EXCEPTION WHEN check_violation THEN
        GET STACKED DIAGNOSTICS violated = CONSTRAINT_NAME;
        ASSERT violated = 'ck_handover_grant_revocation';
    END;
    BEGIN
        UPDATE payment.handover_grant SET revoked_at = now() WHERE id = g;
        RAISE EXCEPTION 'accepted a revocation without actor';
    EXCEPTION WHEN check_violation THEN
        GET STACKED DIAGNOSTICS violated = CONSTRAINT_NAME;
        ASSERT violated = 'ck_handover_grant_revocation';
    END;
    BEGIN
        UPDATE payment.handover_grant SET revoked_by = u, revoked_at = granted_at - interval '1 second' WHERE id = g;
        RAISE EXCEPTION 'accepted a revocation before the grant';
    EXCEPTION WHEN check_violation THEN
        GET STACKED DIAGNOSTICS violated = CONSTRAINT_NAME;
        ASSERT violated = 'ck_handover_grant_revocation';
    END;
    BEGIN
        INSERT INTO payment.handover_grant(id, order_id, batch_id, reason, granted_by, granted_at)
        VALUES (gen_random_uuid(), o, b, 'second live grant', u, now());
        RAISE EXCEPTION 'accepted two live grants for one batch';
    EXCEPTION WHEN unique_violation THEN
        GET STACKED DIAGNOSTICS violated = CONSTRAINT_NAME;
        ASSERT violated = 'uk_handover_grant_live_batch';
    END;
    -- V20270318005300: the batch must be one of the order's own.
    BEGIN
        INSERT INTO payment.handover_grant(id, order_id, batch_id, reason, granted_by, granted_at)
        SELECT gen_random_uuid(), o2.id, b, 'batch of another order', u, now()
          FROM ordering.customer_order o2 WHERE o2.id <> o ORDER BY o2.id LIMIT 1;
        RAISE EXCEPTION 'accepted a batch of another order';
    EXCEPTION WHEN check_violation THEN
        GET STACKED DIAGNOSTICS violated = CONSTRAINT_NAME;
        ASSERT violated = 'ck_handover_grant_batch_of_order';
    END;
    BEGIN
        UPDATE payment.handover_grant SET order_id = (SELECT id FROM ordering.customer_order WHERE id <> o
                                                         ORDER BY id LIMIT 1) WHERE id = g;
        RAISE EXCEPTION 'moved a grant to another order than its batch''s';
    EXCEPTION WHEN check_violation THEN
        GET STACKED DIAGNOSTICS violated = CONSTRAINT_NAME;
        ASSERT violated = 'ck_handover_grant_batch_of_order';
    END;
    UPDATE payment.handover_grant SET revoked_by = u, revoked_at = granted_at WHERE id = g;
    INSERT INTO payment.handover_grant(id, order_id, batch_id, reason, granted_by, granted_at)
    VALUES (gen_random_uuid(), o, b, 'new grant after revocation', u, now());
END $$;
ROLLBACK;
