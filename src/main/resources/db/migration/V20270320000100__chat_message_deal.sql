-- Chat by deal, option A (owner decision of 2026-12-05; mockup flow-audit-2026-12-03/chat-deal-mockup.html, API
-- contract chat-deal-api.md): a message of a conversation may belong to one deal - the chain quote -> order ->
-- contract -> installments -> shipping -> invoice - or to the "design" topic, and may quote (reply to) another message
-- of the same conversation.
--
--   chat.message.reply_to_id    the message of the same conversation this one quotes ("Tra loi"); a person's text, file
--                               or note only, and one the customer sees never quotes an internal note (BR-07)
--   chat.message.deal_quote_id  the deal's key when it has a standard quote: that quote (a supplement's deal is its
--                               base quote's; an order's, the standard quote it was converted from)
--   chat.message.deal_order_id  the deal's key for an order no standard quote was converted to
--   chat.message.design_topic   the "Thiet ke" topic, which is no deal
--
-- At most one of the three. A tag is set once - a card when its deal is first known (a quote request answered with a
-- quote), a typed message when it is sent (replying to a tagged one, or the composer's chip) or later by Sales ("Gan
-- vao deal") - and never changed nor removed afterwards (tg_message_immutable). The key does not move over a deal's
-- life (order :: api SalesDeals): a quote that becomes an order keeps it. A deal is the conversation's customer's
-- (tg_message_deal).
--
--   chat.conversation_event.type  + MESSAGE_TAGGED (Sales tagged a message later; audited)
--
-- Existing cards are back-filled with the deal their payload names, by the rule ChatDeals.documentOf states in Java.

ALTER TABLE chat.message
    ADD COLUMN reply_to_id   uuid,
    ADD COLUMN deal_quote_id uuid,
    ADD COLUMN deal_order_id uuid,
    ADD COLUMN design_topic  boolean NOT NULL DEFAULT FALSE;

ALTER TABLE chat.message
    ADD CONSTRAINT fk_message_reply_to FOREIGN KEY (reply_to_id, conversation_id)
        REFERENCES chat.message (id, conversation_id) ON DELETE RESTRICT,
    ADD CONSTRAINT fk_message_deal_quote FOREIGN KEY (deal_quote_id) REFERENCES ordering.quote (id)
        ON DELETE RESTRICT,
    ADD CONSTRAINT fk_message_deal_order FOREIGN KEY (deal_order_id) REFERENCES ordering.customer_order (id)
        ON DELETE RESTRICT,
    ADD CONSTRAINT ck_message_reply_to CHECK (reply_to_id IS NULL
        OR (reply_to_id <> id AND kind IN ('TEXT', 'ATTACHMENT', 'INTERNAL_NOTE'))),
    ADD CONSTRAINT ck_message_deal CHECK (num_nonnulls(deal_quote_id, deal_order_id) + design_topic::int <= 1
        AND (kind <> 'SYSTEM' OR (deal_quote_id IS NULL AND deal_order_id IS NULL AND NOT design_topic)));

COMMENT ON COLUMN chat.message.reply_to_id IS
    'Chat by deal: the message of the same conversation this one quotes. A message the customer sees never quotes an '
    'internal note.';
COMMENT ON COLUMN chat.message.deal_quote_id IS
    'Chat by deal: the deal''s key, its standard quote (a supplement''s deal is its base quote''s). Set once, never '
    'changed.';
COMMENT ON COLUMN chat.message.deal_order_id IS
    'Chat by deal: the deal''s key for an order no standard quote was converted to. Set once, never changed.';
COMMENT ON COLUMN chat.message.design_topic IS
    'Chat by deal: the message is about the designs ("Thiet ke" filter), which is no deal. Set once, never removed.';

CREATE INDEX ix_message_reply_to ON chat.message (reply_to_id) WHERE reply_to_id IS NOT NULL;
CREATE INDEX ix_message_deal_quote ON chat.message (deal_quote_id, conversation_id, seq)
    WHERE deal_quote_id IS NOT NULL;
CREATE INDEX ix_message_deal_order ON chat.message (deal_order_id, conversation_id, seq)
    WHERE deal_order_id IS NOT NULL;
CREATE INDEX ix_message_design_topic ON chat.message (conversation_id, seq) WHERE design_topic;

-- A message is what was said (V20261124000300): who said what, where, when and to whom never changes, nor what it
-- quotes; its deal is set once and stays.
CREATE OR REPLACE FUNCTION chat.check_message_immutable() RETURNS trigger
    LANGUAGE plpgsql
AS $$
BEGIN
    IF (NEW.conversation_id, NEW.seq, NEW.sender_type, NEW.sender_id, NEW.kind, NEW.visibility, NEW.sent_at,
            NEW.client_message_id, NEW.context_id, NEW.card_kind, NEW.reply_to_id)
        IS DISTINCT FROM (OLD.conversation_id, OLD.seq, OLD.sender_type, OLD.sender_id, OLD.kind, OLD.visibility,
            OLD.sent_at, OLD.client_message_id, OLD.context_id, OLD.card_kind, OLD.reply_to_id) THEN
        RAISE EXCEPTION 'message %: who sent what, where, when and to whom does not change', OLD.id
            USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.body IS DISTINCT FROM OLD.body AND (NEW.edited_at IS NOT DISTINCT FROM OLD.edited_at
            OR OLD.kind NOT IN ('TEXT', 'INTERNAL_NOTE', 'ATTACHMENT')) THEN
        RAISE EXCEPTION 'message %: only an edit, which says when, changes what a text or a note says', OLD.id
            USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.deleted_at IS NOT NULL AND (NEW.deleted_at, NEW.deleted_by, NEW.body, NEW.card_payload, NEW.card_state)
        IS DISTINCT FROM (OLD.deleted_at, OLD.deleted_by, OLD.body, OLD.card_payload, OLD.card_state) THEN
        RAISE EXCEPTION 'message %: a deleted message stays as it was deleted', OLD.id USING ERRCODE = 'check_violation';
    END IF;
    IF (OLD.deal_quote_id IS NOT NULL OR OLD.deal_order_id IS NOT NULL OR OLD.design_topic)
        AND (NEW.deal_quote_id, NEW.deal_order_id, NEW.design_topic)
            IS DISTINCT FROM (OLD.deal_quote_id, OLD.deal_order_id, OLD.design_topic) THEN
        RAISE EXCEPTION 'message %: its deal is set once and stays', OLD.id USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;

-- The deal a message names is the conversation's customer's, and keyed as SalesDeals keys it: a STANDARD quote, or an
-- order no standard quote was converted to. A message the customer sees never quotes one they do not (BR-07).
CREATE FUNCTION chat.check_message_deal() RETURNS trigger
    LANGUAGE plpgsql
AS $$
DECLARE
    owner uuid;
BEGIN
    IF NEW.deal_quote_id IS NOT NULL OR NEW.deal_order_id IS NOT NULL THEN
        SELECT c.customer_id INTO owner FROM chat.conversation c WHERE c.id = NEW.conversation_id;
    END IF;
    IF NEW.deal_quote_id IS NOT NULL AND NOT EXISTS (
            SELECT 1 FROM ordering.quote q
             WHERE q.id = NEW.deal_quote_id AND q.kind = 'STANDARD' AND q.customer_id = owner) THEN
        RAISE EXCEPTION 'message %: a deal is a standard quote of the conversation''s customer', NEW.id
            USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.deal_order_id IS NOT NULL AND (NOT EXISTS (
            SELECT 1 FROM ordering.customer_order o WHERE o.id = NEW.deal_order_id AND o.customer_id = owner)
        OR EXISTS (SELECT 1 FROM ordering.quote s
                    WHERE s.converted_order_id = NEW.deal_order_id AND s.kind = 'STANDARD')) THEN
        RAISE EXCEPTION 'message %: an order is a deal of its own only when no standard quote became it', NEW.id
            USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.reply_to_id IS NOT NULL AND NEW.visibility = 'CUSTOMER' AND EXISTS (
            SELECT 1 FROM chat.message r WHERE r.id = NEW.reply_to_id AND r.visibility <> 'CUSTOMER') THEN
        RAISE EXCEPTION 'message %: what the customer sees does not quote an internal note', NEW.id
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER tg_message_deal BEFORE INSERT OR UPDATE OF deal_quote_id, deal_order_id, reply_to_id ON chat.message
    FOR EACH ROW EXECUTE FUNCTION chat.check_message_deal();

ALTER TABLE chat.conversation_event DROP CONSTRAINT ck_conversation_event_type,
    ADD CONSTRAINT ck_conversation_event_type CHECK (type IN ('OPENED', 'CONTINUED', 'CONTEXT_ATTACHED', 'QUEUED',
        'CLAIMED', 'ASSIGNED', 'TRANSFERRED', 'STATUS_CHANGED', 'FIRST_RESPONSE', 'INTERNAL_NOTE', 'MESSAGE_EDITED',
        'MESSAGE_DELETED', 'CARD_SENT', 'CARD_ACTION', 'CARD_STATE_CHANGED', 'CSAT_SUBMITTED', 'MERGED',
        'FIRST_RESPONSE_OVERDUE', 'RESOLUTION_OVERDUE', 'SNOOZED', 'UNSNOOZED', 'INTERNAL_REQUEST_OPENED',
        'INTERNAL_REQUEST_ANSWERED', 'INTERNAL_REQUEST_WITHDRAWN', 'MESSAGE_MOVED', 'MESSAGE_TAGGED'));

-- Back-fill: each card's deal, from the document its payload names (ChatDeals.documentOf): a quote first
-- (quoteId), then the quote a request was merged into (merge.quoteId, ABSORBED), then an order (orderId, a sample
-- round's salesOrderId). A survey names none. A document of another customer (none should be) is left untagged.
WITH named AS (
    SELECT m.id, c.customer_id,
           coalesce(
               nullif(m.card_payload ->> 'quoteId', ''),
               CASE WHEN m.card_payload -> 'merge' ->> 'state' = 'ABSORBED'
                    THEN nullif(m.card_payload -> 'merge' ->> 'quoteId', '') END,
               nullif(m.card_payload ->> 'orderId', ''),
               nullif(m.card_payload ->> 'salesOrderId', '')) AS document
      FROM chat.message m
      JOIN chat.conversation c ON c.id = m.conversation_id
     WHERE m.kind = 'CARD' AND m.card_kind <> 'CSAT_SURVEY'
), documents AS (
    SELECT n.id, n.customer_id, n.document::uuid AS document
      FROM named n
     WHERE n.document ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
), keyed AS (
    SELECT d.id,
           coalesce(q.base_quote_id, q.id, s.id) AS quote_key,
           CASE WHEN q.id IS NULL AND s.id IS NULL THEN o.id END AS order_key,
           coalesce(bq.customer_id, q.customer_id, o.customer_id) AS deal_customer,
           d.customer_id
      FROM documents d
      LEFT JOIN ordering.quote q ON q.id = d.document
      LEFT JOIN ordering.quote bq ON bq.id = q.base_quote_id
      LEFT JOIN ordering.customer_order o ON o.id = d.document
      LEFT JOIN ordering.quote s ON s.converted_order_id = o.id AND s.kind = 'STANDARD'
)
UPDATE chat.message m
   SET deal_quote_id = k.quote_key,
       deal_order_id = k.order_key
  FROM keyed k
 WHERE k.id = m.id
   AND (k.quote_key IS NOT NULL OR k.order_key IS NOT NULL)
   AND k.deal_customer = k.customer_id;
