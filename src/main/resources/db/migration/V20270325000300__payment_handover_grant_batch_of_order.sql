-- A handover grant names an order and one of its delivery batches (review of PR #646). ordering.delivery_batch carries
-- no order_id - a batch belongs to its contract, the contract to its order - so no composite foreign key can tie the
-- two columns; this trigger states it instead, as payment.check_installment_matches_plan does for installments.
-- The order and the batch of a grant never change after it is written, so it is checked on insert and on any update of
-- either column.
CREATE FUNCTION payment.check_handover_grant_batch_of_order() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF NOT EXISTS (SELECT 1
                     FROM ordering.delivery_batch b
                     JOIN ordering.sales_contract c ON c.id = b.contract_id
                    WHERE b.id = NEW.batch_id AND c.order_id = NEW.order_id) THEN
        RAISE EXCEPTION 'handover grant %: delivery batch % is not a batch of order %', NEW.id, NEW.batch_id,
            NEW.order_id USING ERRCODE = 'check_violation', CONSTRAINT = 'ck_handover_grant_batch_of_order';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER tg_handover_grant_batch_of_order
    BEFORE INSERT OR UPDATE OF order_id, batch_id ON payment.handover_grant
    FOR EACH ROW EXECUTE FUNCTION payment.check_handover_grant_batch_of_order();
