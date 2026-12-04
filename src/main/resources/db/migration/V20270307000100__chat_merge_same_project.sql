-- =============================================================================
-- Audit round 2 (2026-12-03), chat C1 and C6.
--
-- C1. A merge stays inside one project. One conversation per project plus one general (owner decision Q8,
--     V20270301000800): merging a project's conversation into another project's - or into the general one - would put
--     one project's quote and contract cards in another's thread. Conversation.mergeRefusal refuses it
--     (refusal.chat.mergeOtherProject); tg_conversation_merge_project says it again: a conversation merged into another
--     has the target's project (both NULL for two general ones).
--
-- C6. V20270301000800 closed every open general conversation of a customer but the most recently active one, without
--     doing what a merge does (ConversationMerger steps 4 and 8): their read markers kept counting the messages nobody
--     will open again, and their open cards (a quote to answer, transfer details) stayed where nobody looks. For each
--     conversation it closed (its STATUS_CHANGED line names the migration):
--       * every read marker moves to its last message (step 8);
--       * each OPEN card is posted again into the customer's open general conversation - the one that migration kept,
--         unless it ended since - with its document attached there, and the old copy is SUPERSEDED naming where it
--         went (movedTo, movedToConversation), as the merge re-posts them (step 4). With no open general conversation
--         now, the cards stay: the next card or message of the customer opens one, and the documents' own listeners
--         post their cards there.
--     Demo data only (QD-1); every statement is a no-op on a database that never had duplicates.
-- =============================================================================

CREATE FUNCTION chat.check_conversation_merge_project() RETURNS trigger
    LANGUAGE plpgsql
AS $$
BEGIN
    IF NEW.merged_into_id IS NOT NULL AND OLD.merged_into_id IS NULL
       AND NOT EXISTS (SELECT 1 FROM chat.conversation t
                        WHERE t.id = NEW.merged_into_id AND t.project_id IS NOT DISTINCT FROM NEW.project_id) THEN
        RAISE EXCEPTION 'conversation %: merged only into a conversation of the same project', OLD.id
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER tg_conversation_merge_project BEFORE UPDATE OF merged_into_id ON chat.conversation
    FOR EACH ROW EXECUTE FUNCTION chat.check_conversation_merge_project();

-- ---- C6 ----------------------------------------------------------------------------------------------------------

CREATE TEMPORARY TABLE closed_duplicate ON COMMIT DROP AS
SELECT c.id, c.customer_id, c.last_message_seq,
       (SELECT k.id FROM chat.conversation k
         WHERE k.customer_id = c.customer_id AND k.project_id IS NULL AND k.merged_into_id IS NULL
           AND k.status NOT IN ('RESOLVED', 'AUTO_CLOSED', 'CLOSED')) AS kept_id
  FROM chat.conversation c
 WHERE c.status = 'CLOSED' AND c.merged_into_id IS NULL
   AND EXISTS (SELECT 1 FROM chat.conversation_event e
                WHERE e.conversation_id = c.id AND e.type = 'STATUS_CHANGED' AND e.to_status = 'CLOSED'
                  AND e.note LIKE 'One general conversation per customer (V20270301000800)%');

-- Step 8: nobody's badge keeps counting a conversation that was closed for them.
UPDATE chat.participant_read r
   SET last_read_seq = d.last_message_seq, last_read_message_id = m.id,
       last_read_at = coalesce(r.last_read_at, NOW()), version = r.version + 1, last_modified_at = NOW(),
       last_modified_by = 'flyway'
  FROM closed_duplicate d
  JOIN chat.message m ON m.conversation_id = d.id AND m.seq = d.last_message_seq
 WHERE r.conversation_id = d.id AND r.last_read_seq < d.last_message_seq;

-- Step 4: the open cards, in their order, each with a new place at the end of the kept conversation.
CREATE TEMPORARY TABLE moved_card ON COMMIT DROP AS
SELECT m.id AS old_id, gen_random_uuid() AS new_id, d.kept_id, m.card_kind, m.card_payload, m.body, m.context_id,
       k.last_message_seq + row_number() OVER (PARTITION BY d.kept_id ORDER BY d.id, m.seq) AS new_seq
  FROM closed_duplicate d
  JOIN chat.conversation k ON k.id = d.kept_id
  JOIN chat.message m ON m.conversation_id = d.id AND m.kind = 'CARD' AND m.card_state = 'OPEN'
 WHERE d.kept_id IS NOT NULL;

-- The cards' documents attached to the kept conversation (not primary: it has its own), unless they are already.
INSERT INTO chat.conversation_context (id, conversation_id, kind, product_id, customer_sku_id, design_id,
                                       design_project_id, quote_id, order_id, contract_id, production_order_id,
                                       einvoice_id, variant_id, is_primary, attached_by, attached_at, version,
                                       created_at, created_by)
SELECT gen_random_uuid(), x.kept_id, s.kind, s.product_id, s.customer_sku_id, s.design_id, s.design_project_id,
       s.quote_id, s.order_id, s.contract_id, s.production_order_id, s.einvoice_id, s.variant_id, FALSE, NULL, NOW(),
       0, NOW(), 'flyway'
  FROM (SELECT DISTINCT kept_id, context_id FROM moved_card WHERE context_id IS NOT NULL) x
  JOIN chat.conversation_context s ON s.id = x.context_id
ON CONFLICT DO NOTHING;

INSERT INTO chat.message (id, conversation_id, seq, sender_type, sender_id, kind, visibility, body, sent_at,
                          context_id, card_kind, card_payload, card_state, version, created_at, created_by)
SELECT mc.new_id, mc.kept_id, mc.new_seq, 'SYSTEM', NULL, 'CARD', 'CUSTOMER', mc.body, NOW(),
       (SELECT t.id FROM chat.conversation_context s
          JOIN chat.conversation_context t ON t.conversation_id = mc.kept_id AND t.kind = s.kind
               AND coalesce(t.product_id, t.variant_id, t.design_id, t.design_project_id, t.quote_id, t.order_id,
                            t.contract_id, t.production_order_id, t.einvoice_id)
                   IS NOT DISTINCT FROM coalesce(s.product_id, s.variant_id, s.design_id, s.design_project_id,
                            s.quote_id, s.order_id, s.contract_id, s.production_order_id, s.einvoice_id)
         WHERE s.id = mc.context_id LIMIT 1),
       mc.card_kind, mc.card_payload, 'OPEN', 0, NOW(), 'flyway'
  FROM moved_card mc;

INSERT INTO chat.conversation_event (id, conversation_id, type, actor_type, occurred_at, message_id, detail, version,
                                     created_at, created_by)
SELECT gen_random_uuid(), mc.kept_id, 'CARD_SENT', 'SYSTEM', NOW(), mc.new_id,
       jsonb_build_object('card', mc.card_kind, 'movedFrom', mc.old_id), 0, NOW(), 'flyway'
  FROM moved_card mc;

UPDATE chat.conversation k
   SET last_message_seq = n.seq, last_message_at = NOW()
  FROM (SELECT kept_id, max(new_seq) AS seq FROM moved_card GROUP BY kept_id) n
 WHERE k.id = n.kept_id;

UPDATE chat.message m
   SET card_state = 'SUPERSEDED', card_updated_at = NOW(), version = m.version + 1, last_modified_at = NOW(),
       last_modified_by = 'flyway',
       card_payload = m.card_payload || jsonb_build_object('movedTo', mc.new_id::text,
                                                           'movedToConversation', mc.kept_id::text)
  FROM moved_card mc
 WHERE m.id = mc.old_id;
