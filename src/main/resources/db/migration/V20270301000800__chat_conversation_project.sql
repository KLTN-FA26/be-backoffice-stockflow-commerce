-- =============================================================================
-- One conversation per design project, plus one general conversation per customer (owner decision Q8 of 2026-12-03;
-- BE design "bao gia du an" §7.0, replacing the per-message project label of §7.1-7.3).
--
--   chat.conversation.project_id   the design project the conversation is about; NULL is the customer's general
--                                  conversation. Set when it opens, never changed; the project is the customer's own
--                                  (tg_conversation_project, and the composite foreign key below).
--   chat.conversation.general      now means exactly "of no project" (ck_conversation_general_project); every row
--                                  so far is general, and so is a row inserted without a project.
--   uk_conversation_open_project   at most one conversation not ended per (customer, project) ...
--   uk_conversation_open_general   ... and one general one per customer: a card or a message of the project always
--                                  finds the same thread (ChatCards, CustomerChatService under chat-open:<customer>).
--   chat.conversation_event.type   + MESSAGE_MOVED (Sales move a message from one conversation into a project's).
--
-- Existing rows: every conversation becomes general. A customer with several open ones keeps the most recently active
-- (by its last message, else its opening) and the others are CLOSED, logged, their open internal questions withdrawn
-- as CONVERSATION_ENDED - demo data only (QD-1). check_conversation_lifecycle refuses ACTIVE -> CLOSED (an ended
-- conversation closes only from RESOLVED / AUTO_CLOSED, or by a merge, which needs a person), so it is disabled for
-- that one statement, as V20261121000100 did for its own backfill.
-- =============================================================================

ALTER TABLE chat.conversation
    ADD COLUMN project_id UUID,
    ADD CONSTRAINT fk_conversation_project FOREIGN KEY (project_id, customer_id)
        REFERENCES design.design_project (id, customer_id);

ALTER TABLE chat.conversation ALTER COLUMN general SET DEFAULT TRUE;
UPDATE chat.conversation SET general = TRUE WHERE NOT general;

ALTER TABLE chat.conversation
    ADD CONSTRAINT ck_conversation_general_project CHECK (general = (project_id IS NULL));

-- The duplicates: every open conversation of a customer but the most recently active one.
CREATE TEMPORARY TABLE conversation_duplicate ON COMMIT DROP AS
SELECT id, status FROM (
    SELECT c.id, c.status, row_number() OVER (PARTITION BY c.customer_id
                                              ORDER BY coalesce(c.last_message_at, c.created_at) DESC, c.id DESC) AS n
      FROM chat.conversation c
     WHERE c.status NOT IN ('RESOLVED', 'AUTO_CLOSED', 'CLOSED')) ranked
 WHERE n > 1;

INSERT INTO chat.conversation_event (id, conversation_id, type, actor_type, occurred_at, from_status, to_status, note,
                                     version, created_at, created_by)
SELECT gen_random_uuid(), d.id, 'STATUS_CHANGED', 'SYSTEM', NOW(), d.status, 'CLOSED',
       'One general conversation per customer (V20270301000800): the newer one stays open', 0, NOW(), 'flyway'
  FROM conversation_duplicate d;

UPDATE chat.internal_request r
   SET status = 'WITHDRAWN', withdrawn_at = NOW(), withdrawn_reason = 'CONVERSATION_ENDED'
 WHERE r.status = 'OPEN' AND r.conversation_id IN (SELECT id FROM conversation_duplicate);

ALTER TABLE chat.conversation DISABLE TRIGGER tg_conversation_lifecycle;
UPDATE chat.conversation c
   SET status = 'CLOSED', closed_at = NOW(), status_changed_at = NOW(), awaiting_reply_since = NULL,
       snoozed_until = NULL, snoozed_by = NULL, requeued_at = NULL
 WHERE c.id IN (SELECT id FROM conversation_duplicate);
-- The deferred checks of the rows just written run now, so the table has no pending trigger events left.
SET CONSTRAINTS ALL IMMEDIATE;
ALTER TABLE chat.conversation ENABLE TRIGGER tg_conversation_lifecycle;

DROP INDEX chat.ix_conversation_general_open;
CREATE UNIQUE INDEX uk_conversation_open_project ON chat.conversation (customer_id, project_id)
    WHERE project_id IS NOT NULL AND status NOT IN ('RESOLVED', 'AUTO_CLOSED', 'CLOSED');
CREATE UNIQUE INDEX uk_conversation_open_general ON chat.conversation (customer_id)
    WHERE project_id IS NULL AND status NOT IN ('RESOLVED', 'AUTO_CLOSED', 'CLOSED');
CREATE INDEX ix_conversation_project ON chat.conversation (project_id) WHERE project_id IS NOT NULL;

-- The project is the conversation's customer's (the foreign key says so too) and is fixed when it opens: a card of
-- another project goes to that project's own conversation, it never moves one.
CREATE FUNCTION chat.check_conversation_project() RETURNS trigger
    LANGUAGE plpgsql
AS $$
BEGIN
    IF TG_OP = 'UPDATE' AND NEW.project_id IS DISTINCT FROM OLD.project_id THEN
        RAISE EXCEPTION 'conversation %: a conversation keeps its project', OLD.id USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.project_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM design.design_project p
                                                   WHERE p.id = NEW.project_id AND p.customer_id = NEW.customer_id) THEN
        RAISE EXCEPTION 'conversation %: project % is not customer %''s', NEW.id, NEW.project_id, NEW.customer_id
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER tg_conversation_project BEFORE INSERT OR UPDATE OF project_id, customer_id ON chat.conversation
    FOR EACH ROW EXECUTE FUNCTION chat.check_conversation_project();

ALTER TABLE chat.conversation_event DROP CONSTRAINT ck_conversation_event_type,
    ADD CONSTRAINT ck_conversation_event_type CHECK (type IN ('OPENED', 'CONTINUED', 'CONTEXT_ATTACHED', 'QUEUED',
        'CLAIMED', 'ASSIGNED', 'TRANSFERRED', 'STATUS_CHANGED', 'FIRST_RESPONSE', 'INTERNAL_NOTE', 'MESSAGE_EDITED',
        'MESSAGE_DELETED', 'CARD_SENT', 'CARD_ACTION', 'CARD_STATE_CHANGED', 'CSAT_SUBMITTED', 'MERGED',
        'FIRST_RESPONSE_OVERDUE', 'RESOLUTION_OVERDUE', 'SNOOZED', 'UNSNOOZED', 'INTERNAL_REQUEST_OPENED',
        'INTERNAL_REQUEST_ANSWERED', 'INTERNAL_REQUEST_WITHDRAWN', 'MESSAGE_MOVED'));
