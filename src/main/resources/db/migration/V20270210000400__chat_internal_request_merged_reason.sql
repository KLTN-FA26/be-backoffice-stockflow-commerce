-- =============================================================================
-- An internal question withdrawn by a merge (CHAT-HOP-DONG D7 step 5, review of 2026-12-03). Module: chat
--
--   chat.internal_request.withdrawn_reason  + MERGED: the merged conversation's open question to someone who already
--                                           has an open one in the conversation it went into. One open question per
--                                           person per conversation (uk_internal_request_open), so it cannot follow:
--                                           it is withdrawn, the person told, and the target's question stays.
-- =============================================================================

ALTER TABLE chat.internal_request DROP CONSTRAINT ck_internal_request_withdrawn,
    ADD CONSTRAINT ck_internal_request_withdrawn CHECK ((status = 'WITHDRAWN') = (withdrawn_at IS NOT NULL)
        AND (withdrawn_at IS NULL) = (withdrawn_reason IS NULL)
        AND (withdrawn_reason IS NULL OR withdrawn_reason IN ('BY_STAFF', 'CONVERSATION_ENDED', 'MERGED')));

COMMENT ON COLUMN chat.internal_request.withdrawn_reason IS
    'BY_STAFF: the asker, the agent in charge or a supervisor withdrew it; CONVERSATION_ENDED: the conversation was '
    'resolved, auto-closed or closed with it still open; MERGED: its conversation was merged into one where the same '
    'person already had an open question. Either way the person asked is told.';
