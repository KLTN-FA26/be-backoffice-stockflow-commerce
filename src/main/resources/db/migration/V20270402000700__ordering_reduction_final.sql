-- GT-43 (owner decision 14/12/2026; kltn-docs 17 §4.16 steps 72-74, §5.8): only Sales choose how a shortfall is put
-- right, they carry the choice out in the same step, and the choice is final - a reduction is no longer reversed (the
-- TT-9 reversal and its endpoint are gone). Stated again here: a reduction in force stays in force. A reduction
-- reversed before this migration keeps its reversal (reverted_at, reverted_by, revert_reason are read, never written).
--
-- Nothing else changes: no column is dropped, no row is touched (choice_source CUSTOMER stays for the cards the
-- customers chose before; the application writes SALES from now on).

CREATE OR REPLACE FUNCTION ordering.check_order_reduction() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'order reduction %: reductions are kept', OLD.id USING ERRCODE = 'check_violation';
    END IF;
    IF TG_OP = 'INSERT' THEN
        IF NEW.reverted_at IS NOT NULL THEN
            RAISE EXCEPTION 'order reduction %: it is made in force', NEW.id USING ERRCODE = 'check_violation';
        END IF;
        IF NEW.source = 'SHORTFALL_CARD' AND NOT EXISTS (
                SELECT 1 FROM ordering.delivery_shortfall_card c
                 WHERE c.id = NEW.source_id AND c.order_id = NEW.order_id
                   AND ((c.status = 'ANSWERED' AND c.choice = 'REDUCE')
                        -- P7c: a make-up cancelled by a closure of the rest is reduced instead.
                        OR (c.status = 'EXECUTED' AND c.make_up_cancelled_at IS NOT NULL))) THEN
            RAISE EXCEPTION 'order reduction %: it carries out a shortfall card of its order that chose REDUCE, or '
                'reduces a make-up cancelled', NEW.id USING ERRCODE = 'check_violation';
        END IF;
        RETURN NEW;
    END IF;
    IF NEW.order_id <> OLD.order_id OR NEW.source <> OLD.source OR NEW.source_id <> OLD.source_id
        OR NEW.executed_by <> OLD.executed_by OR NEW.executed_at <> OLD.executed_at
        OR NEW.reverted_at IS DISTINCT FROM OLD.reverted_at OR NEW.reverted_by IS DISTINCT FROM OLD.reverted_by
        OR NEW.revert_reason IS DISTINCT FROM OLD.revert_reason
    THEN
        -- GT-43: written once and final; a reversal recorded before 14/12/2026 stays as it was.
        RAISE EXCEPTION 'order reduction %: written once, and final (GT-43)', OLD.id USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;
