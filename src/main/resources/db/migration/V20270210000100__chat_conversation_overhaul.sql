-- =============================================================================
-- The chat overhaul (CHAT-HOP-DONG 2026-12-02 §2.2; decisions D2, D3, D5, D6, D7, D8, D11, D12.1). Module: chat
--
--   chat.conversation.general              opened about no document (D3): set once at open, never changed - a card
--                                          or Sales attaching a document later leaves it alone (F2), so "Chat với
--                                          Sale" keeps finding the customer's general thread.
--   chat.conversation.awaiting_reply_since the first customer message nobody answered yet (D12.1): "Khách đang chờ
--                                          trả lời" means unanswered, no longer unread (F9).
--   chat.conversation.escalated_at         when it was escalated to escalated_to_id (D6); the escalation names its
--                                          supervisor from now on (ck_conversation_escalated_to).
--   chat.conversation.snoozed_until / _by  the assigned agent's own reminder (D8): an open conversation with an
--                                          agent, by that agent only (ck_conversation_snooze).
--   chat.conversation.merged_at / _by      a merge (D7): the source closes into an open, unmerged conversation of the
--                                          same customer, for good (check_conversation_lifecycle).
--   chat.message.card_kind                 + CANCELLATION_REQUEST, RETURN_REQUEST, DELIVERY_FAILURE (D11).
--   chat.conversation_event.type           + SNOOZED, UNSNOOZED, INTERNAL_REQUEST_OPENED / _ANSWERED / _WITHDRAWN.
--
-- The flag-only "Chờ nội bộ" left on a conversation names nobody (F4): such rows go back to ACTIVE, logged. Demo
-- data only (QD-1); V20270210000200 then makes WAITING_ON_INTERNAL need an open internal question.
-- =============================================================================

ALTER TABLE chat.conversation
    ADD COLUMN general              BOOLEAN     NOT NULL DEFAULT FALSE,
    ADD COLUMN awaiting_reply_since TIMESTAMPTZ,
    ADD COLUMN escalated_at         TIMESTAMPTZ,
    ADD COLUMN snoozed_until        TIMESTAMPTZ,
    ADD COLUMN snoozed_by           UUID,
    ADD COLUMN merged_at            TIMESTAMPTZ,
    ADD COLUMN merged_by            UUID;

-- general: opened about no document. A context attached within a second of the opening was attached by the opening
-- (ConversationWriter.open stamps both with the same instant); one attached later came with a card or from Sales.
UPDATE chat.conversation c
   SET general = NOT EXISTS (SELECT 1 FROM chat.conversation_context x
                              WHERE x.conversation_id = c.id AND x.attached_at <= c.created_at + interval '1 second');

-- awaiting_reply_since: the first customer message after the last customer-visible staff message, open ones only.
UPDATE chat.conversation c SET awaiting_reply_since = w.since
  FROM (SELECT m.conversation_id, min(m.sent_at) AS since FROM chat.message m
         WHERE m.sender_type = 'CUSTOMER' AND m.deleted_at IS NULL
           AND m.seq > coalesce((SELECT max(a.seq) FROM chat.message a WHERE a.conversation_id = m.conversation_id
                                   AND a.sender_type = 'AGENT' AND a.visibility = 'CUSTOMER'), 0)
         GROUP BY m.conversation_id) w
 WHERE w.conversation_id = c.id AND c.status NOT IN ('RESOLVED', 'AUTO_CLOSED', 'CLOSED');

-- Leftovers of the flag-only "Chờ nội bộ" (no question was recorded): back to ACTIVE, logged (QD-1: demo data only).
INSERT INTO chat.conversation_event (id, conversation_id, type, actor_type, occurred_at, from_status, to_status, note,
                                     version, created_at, created_by)
SELECT gen_random_uuid(), id, 'STATUS_CHANGED', 'SYSTEM', NOW(), 'WAITING_ON_INTERNAL', 'ACTIVE',
       'No internal question was recorded (V20270210000100): back to active', 0, NOW(), 'flyway'
  FROM chat.conversation WHERE status = 'WAITING_ON_INTERNAL';
UPDATE chat.conversation SET status = 'ACTIVE', status_changed_at = NOW() WHERE status = 'WAITING_ON_INTERNAL';

ALTER TABLE chat.conversation
    ADD CONSTRAINT fk_conversation_snoozed_by FOREIGN KEY (snoozed_by) REFERENCES identity.app_user (id),
    ADD CONSTRAINT fk_conversation_merged_by  FOREIGN KEY (merged_by)  REFERENCES identity.app_user (id),
    -- Nobody is "waiting for an answer" in an ended conversation.
    ADD CONSTRAINT ck_conversation_awaiting CHECK (awaiting_reply_since IS NULL
        OR status NOT IN ('RESOLVED', 'AUTO_CLOSED', 'CLOSED')),
    -- A snooze is the assigned agent's own reminder on an open conversation with an agent.
    ADD CONSTRAINT ck_conversation_snooze CHECK ((snoozed_until IS NULL) = (snoozed_by IS NULL)
        AND (snoozed_by IS NULL OR (snoozed_by = assigned_agent_id AND status IN ('ASSIGNED', 'ACTIVE',
             'WAITING_ON_CUSTOMER', 'WAITING_ON_INTERNAL', 'ESCALATED', 'REOPENED')))),
    -- A merged conversation is closed, says when and by whom.
    ADD CONSTRAINT ck_conversation_merge CHECK ((merged_into_id IS NULL) = (merged_at IS NULL)
        AND (merged_at IS NULL) = (merged_by IS NULL) AND (merged_into_id IS NULL OR status = 'CLOSED')),
    -- An escalation made since this migration names its supervisor (legacy rows have no escalated_at).
    ADD CONSTRAINT ck_conversation_escalated_to CHECK (status <> 'ESCALATED' OR escalated_at IS NULL
        OR escalated_to_id IS NOT NULL);

CREATE INDEX ix_conversation_awaiting ON chat.conversation (awaiting_reply_since)
    WHERE awaiting_reply_since IS NOT NULL;
CREATE INDEX ix_conversation_snoozed ON chat.conversation (snoozed_until) WHERE snoozed_until IS NOT NULL;
CREATE INDEX ix_conversation_general_open ON chat.conversation (customer_id, created_at DESC)
    WHERE general AND status NOT IN ('RESOLVED', 'AUTO_CLOSED', 'CLOSED');

COMMENT ON COLUMN chat.conversation.general IS
    'CHAT-HOP-DONG D3: opened about no document. Set at open, never changed: a document attached later (a card, Sales) '
    'does not make it a document''s conversation, so the customer''s "Chat với Sale" keeps reusing it.';
COMMENT ON COLUMN chat.conversation.awaiting_reply_since IS
    'D12.1: the first customer message no customer-visible staff message has answered yet; null when nobody waits. '
    'Cleared when staff write to the customer (text, file, a card they send), when it ends, and by a merge (the '
    'earlier of the two). "Khách đang chờ trả lời" and the longest-wait order read it.';
COMMENT ON COLUMN chat.conversation.escalated_at IS
    'D6: when the conversation was escalated to escalated_to_id, the supervisor named (and told). Null on escalations '
    'made before V20270210000100, which named nobody.';
COMMENT ON COLUMN chat.conversation.snoozed_until IS
    'D8: the assigned agent (snoozed_by) asked to be reminded at this time. Personal: the status and the SLA clocks run '
    'on. Woken at the time, or at once when the customer writes, the conversation changes hands, ends or is merged.';
COMMENT ON COLUMN chat.conversation.merged_into_id IS
    'D7: the open conversation of the same customer this one was merged into, closing it for good (merged_at, '
    'merged_by). Its messages stay here (a message never changes conversation); the target lists it as merged from.';

ALTER TABLE chat.message DROP CONSTRAINT ck_message_card_kind,
    ADD CONSTRAINT ck_message_card_kind CHECK (card_kind IS NULL OR card_kind IN ('QUOTE_REQUEST', 'QUOTE',
        'CONTRACT', 'PAYMENT_INFO', 'PAYMENT_REMINDER', 'SAMPLE_APPROVAL', 'INVOICE', 'ORDER_STATUS',
        'PRODUCTION_PROGRESS', 'CSAT_SURVEY', 'CANCELLATION_REQUEST', 'RETURN_REQUEST', 'DELIVERY_FAILURE'));

ALTER TABLE chat.conversation_event DROP CONSTRAINT ck_conversation_event_type,
    ADD CONSTRAINT ck_conversation_event_type CHECK (type IN ('OPENED', 'CONTINUED', 'CONTEXT_ATTACHED', 'QUEUED',
        'CLAIMED', 'ASSIGNED', 'TRANSFERRED', 'STATUS_CHANGED', 'FIRST_RESPONSE', 'INTERNAL_NOTE', 'MESSAGE_EDITED',
        'MESSAGE_DELETED', 'CARD_SENT', 'CARD_ACTION', 'CARD_STATE_CHANGED', 'CSAT_SUBMITTED', 'MERGED',
        'FIRST_RESPONSE_OVERDUE', 'RESOLUTION_OVERDUE', 'SNOOZED', 'UNSNOOZED', 'INTERNAL_REQUEST_OPENED',
        'INTERNAL_REQUEST_ANSWERED', 'INTERNAL_REQUEST_WITHDRAWN'));

-- 16 §5 as V20270128000200 wrote it, plus the merge (D7): an open conversation closes into an open, unmerged
-- conversation of the same customer, and a merged one stays merged. The other messages are unchanged, so the sweeps
-- of tools/db/qa/97_chat.sql (18 moves) and 99_chat_sales_owner.sql (6 flagged) still count what they counted;
-- tools/db/qa/99_chat_overhaul.sql sweeps the merge.
CREATE OR REPLACE FUNCTION chat.check_conversation_lifecycle() RETURNS trigger
    LANGUAGE plpgsql
AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.status NOT IN ('NEW', 'QUEUED', 'ASSIGNED') THEN
            RAISE EXCEPTION 'conversation %: a conversation starts NEW, QUEUED or ASSIGNED, not % (16 §5)', NEW.id,
                NEW.status USING ERRCODE = 'check_violation';
        END IF;
        RETURN NEW;
    END IF;
    IF NEW.customer_id IS DISTINCT FROM OLD.customer_id OR NEW.continued_from_id IS DISTINCT FROM OLD.continued_from_id
        OR NEW.opened_by IS DISTINCT FROM OLD.opened_by THEN
        RAISE EXCEPTION 'conversation %: a conversation keeps its customer, who opened it and what it continues', OLD.id
            USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.last_message_seq < OLD.last_message_seq THEN
        RAISE EXCEPTION 'conversation %: the message sequence does not go back (% -> %)', OLD.id, OLD.last_message_seq,
            NEW.last_message_seq USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.merged_into_id IS NOT NULL AND NEW.merged_into_id IS DISTINCT FROM OLD.merged_into_id THEN
        RAISE EXCEPTION 'conversation %: a merged conversation stays merged', OLD.id USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.merged_into_id IS NOT NULL AND OLD.merged_into_id IS NULL THEN
        -- The merge (16 edge case "nhiều hội thoại cho cùng một việc"): an open conversation closes into another
        -- open, unmerged conversation of the same customer.
        IF OLD.status IN ('RESOLVED', 'AUTO_CLOSED', 'CLOSED') OR NEW.status <> 'CLOSED'
           OR NEW.merged_into_id = NEW.id
           OR NOT EXISTS (SELECT 1 FROM chat.conversation t WHERE t.id = NEW.merged_into_id
                            AND t.customer_id = NEW.customer_id AND t.merged_into_id IS NULL
                            AND t.status NOT IN ('RESOLVED', 'AUTO_CLOSED', 'CLOSED')) THEN
            RAISE EXCEPTION 'conversation %: not a merge (open, same customer, into an open unmerged one)', OLD.id
                USING ERRCODE = 'check_violation';
        END IF;
        RETURN NEW;
    END IF;
    IF NEW.status = OLD.status THEN
        IF OLD.status = 'CLOSED' AND NEW.assigned_agent_id IS DISTINCT FROM OLD.assigned_agent_id THEN
            RAISE EXCEPTION 'conversation %: a closed conversation is not handed to anyone', OLD.id
                USING ERRCODE = 'check_violation';
        END IF;
        RETURN NEW;
    END IF;
    IF NOT ((OLD.status = 'NEW' AND NEW.status IN ('QUEUED', 'ASSIGNED'))
         OR (OLD.status = 'QUEUED' AND NEW.status = 'ASSIGNED')
         OR (OLD.status = 'ASSIGNED' AND NEW.status = 'ACTIVE')
         OR (OLD.status = 'ACTIVE' AND NEW.status IN ('WAITING_ON_CUSTOMER', 'WAITING_ON_INTERNAL', 'ESCALATED',
                                                      'RESOLVED'))
         OR (OLD.status = 'WAITING_ON_CUSTOMER' AND NEW.status IN ('ACTIVE', 'AUTO_CLOSED'))
         OR (OLD.status = 'WAITING_ON_INTERNAL' AND NEW.status = 'ACTIVE')
         OR (OLD.status = 'ESCALATED' AND NEW.status IN ('ACTIVE', 'RESOLVED'))
         OR (OLD.status = 'RESOLVED' AND NEW.status IN ('REOPENED', 'CLOSED'))
         OR (OLD.status = 'REOPENED' AND NEW.status = 'ACTIVE')
         OR (OLD.status = 'AUTO_CLOSED' AND NEW.status IN ('REOPENED', 'CLOSED'))
         -- BR-S08: the agent's account stopped working; back to the queue, flagged.
         OR (OLD.status IN ('ASSIGNED', 'ACTIVE', 'WAITING_ON_CUSTOMER', 'WAITING_ON_INTERNAL', 'ESCALATED',
                            'REOPENED')
             AND NEW.status = 'QUEUED' AND OLD.assigned_agent_id IS NOT NULL AND NEW.requeued_at IS NOT NULL)) THEN
        RAISE EXCEPTION 'conversation %: % -> % is not a transition (16 §5)', OLD.id, OLD.status, NEW.status
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;
