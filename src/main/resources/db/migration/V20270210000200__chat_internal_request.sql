-- =============================================================================
-- Internal questions (CHAT-HOP-DONG 2026-12-02 D4, §2.3). Module: chat
--
--   chat.internal_request   "Chờ bộ phận khác" names the person asked: the agent in charge (or a supervisor) asks a
--                           colleague who holds chat-internal-requests:UPDATE a question about the conversation; the
--                           colleague answers on the question's own page, without reading the conversation (16 §2:
--                           accounting, the warehouse and production coordination do not read conversations).
--   WAITING_ON_INTERNAL     needs at least one OPEN question: stated in Conversation (the aggregate) and again here,
--                           by two deferred constraint triggers checked at commit - the question and the status move are
--                           written in one transaction, in either order.
-- =============================================================================

CREATE TABLE chat.internal_request
(
    id                  UUID          NOT NULL,
    conversation_id     UUID          NOT NULL,
    asked_by            UUID          NOT NULL,
    assignee_id         UUID          NOT NULL,
    context_id          UUID,
    question            VARCHAR(2000) NOT NULL,
    question_message_id UUID,
    status              VARCHAR(16)   NOT NULL,
    asked_at            TIMESTAMPTZ   NOT NULL,
    answer              VARCHAR(4000),
    answered_by         UUID,
    answered_at         TIMESTAMPTZ,
    answer_message_id   UUID,
    withdrawn_by        UUID,
    withdrawn_at        TIMESTAMPTZ,
    withdrawn_reason    VARCHAR(24),
    version             BIGINT        NOT NULL DEFAULT 0,
    created_at          TIMESTAMPTZ   NOT NULL,
    created_by          VARCHAR(100),
    last_modified_at    TIMESTAMPTZ,
    last_modified_by    VARCHAR(100),

    CONSTRAINT pk_internal_request PRIMARY KEY (id),
    CONSTRAINT fk_internal_request_conversation FOREIGN KEY (conversation_id) REFERENCES chat.conversation (id)
        ON DELETE RESTRICT,
    CONSTRAINT fk_internal_request_context FOREIGN KEY (context_id, conversation_id)
        REFERENCES chat.conversation_context (id, conversation_id) ON DELETE RESTRICT,
    CONSTRAINT fk_internal_request_asked_by FOREIGN KEY (asked_by) REFERENCES identity.app_user (id),
    CONSTRAINT fk_internal_request_assignee FOREIGN KEY (assignee_id) REFERENCES identity.app_user (id),
    CONSTRAINT fk_internal_request_answered_by FOREIGN KEY (answered_by) REFERENCES identity.app_user (id),
    CONSTRAINT fk_internal_request_withdrawn_by FOREIGN KEY (withdrawn_by) REFERENCES identity.app_user (id),
    CONSTRAINT fk_internal_request_question_message FOREIGN KEY (question_message_id) REFERENCES chat.message (id),
    CONSTRAINT fk_internal_request_answer_message FOREIGN KEY (answer_message_id) REFERENCES chat.message (id),
    CONSTRAINT ck_internal_request_status CHECK (status IN ('OPEN', 'ANSWERED', 'WITHDRAWN')),
    CONSTRAINT ck_internal_request_not_self CHECK (assignee_id <> asked_by),
    CONSTRAINT ck_internal_request_answered CHECK ((status = 'ANSWERED') = (answered_at IS NOT NULL)
        AND (answered_at IS NULL) = (answer IS NULL) AND (answered_at IS NULL) = (answered_by IS NULL)
        AND (answered_by IS NULL OR answered_by = assignee_id)),
    CONSTRAINT ck_internal_request_withdrawn CHECK ((status = 'WITHDRAWN') = (withdrawn_at IS NOT NULL)
        AND (withdrawn_at IS NULL) = (withdrawn_reason IS NULL)
        AND (withdrawn_reason IS NULL OR withdrawn_reason IN ('BY_STAFF', 'CONVERSATION_ENDED')))
);
-- One open question per person per conversation; several people may be asked at once.
CREATE UNIQUE INDEX uk_internal_request_open ON chat.internal_request (conversation_id, assignee_id)
    WHERE status = 'OPEN';
CREATE INDEX ix_internal_request_assignee ON chat.internal_request (assignee_id, status, asked_at DESC);
CREATE INDEX ix_internal_request_asked_by ON chat.internal_request (asked_by, status);

COMMENT ON TABLE chat.internal_request IS
    'CHAT-HOP-DONG D4: a question the agent in charge of a conversation (or a supervisor) asked a named colleague '
    'holding chat-internal-requests:UPDATE. The colleague answers on the question''s page and never reads the '
    'conversation. While one is OPEN the conversation may wait on it (WAITING_ON_INTERNAL); the last one closing moves '
    'the conversation back to ACTIVE.';
COMMENT ON COLUMN chat.internal_request.assignee_id IS
    'The person asked: the only one who answers (answered_by = assignee_id). Never the asker (ck_internal_request_not_self).';
COMMENT ON COLUMN chat.internal_request.context_id IS
    'The conversation''s context the question is about (which order, contract...), shown with a permission-gated link; '
    'remapped to the target''s context when the conversation is merged.';
COMMENT ON COLUMN chat.internal_request.question IS
    'What was asked, masked as a message is (SensitiveData). Also posted as an internal note (question_message_id).';
COMMENT ON COLUMN chat.internal_request.answer_message_id IS
    'The internal note the answer was posted as, written by the person who answered.';
COMMENT ON COLUMN chat.internal_request.withdrawn_reason IS
    'BY_STAFF: the asker, the agent in charge or a supervisor withdrew it; CONVERSATION_ENDED: the conversation was '
    'resolved with it still open. Either way the person asked is told.';

-- A closed question does not change; an open one changes conversation only by a merge, and only forward.
CREATE FUNCTION chat.check_internal_request() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.status <> 'OPEN' AND NEW IS DISTINCT FROM OLD THEN
        RAISE EXCEPTION 'internal request %: an answered or withdrawn question does not change', OLD.id
            USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.conversation_id <> OLD.conversation_id AND NOT EXISTS (SELECT 1 FROM chat.conversation s
            WHERE s.id = OLD.conversation_id AND s.merged_into_id = NEW.conversation_id) THEN
        RAISE EXCEPTION 'internal request %: moves only to the conversation its own was merged into', OLD.id
            USING ERRCODE = 'check_violation';
    END IF;
    IF (NEW.asked_by, NEW.assignee_id, NEW.question, NEW.asked_at) IS DISTINCT FROM
       (OLD.asked_by, OLD.assignee_id, OLD.question, OLD.asked_at) THEN
        RAISE EXCEPTION 'internal request %: who asked whom what, and when, does not change', OLD.id
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER tg_internal_request BEFORE UPDATE ON chat.internal_request
    FOR EACH ROW EXECUTE FUNCTION chat.check_internal_request();

-- D4, stated again: a conversation waiting on another team has an open question, checked at commit (the question and
-- the status move are written in one transaction, in either order).
CREATE FUNCTION chat.check_waiting_on_internal(conversation UUID) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM chat.conversation c WHERE c.id = conversation AND c.status = 'WAITING_ON_INTERNAL')
       AND NOT EXISTS (SELECT 1 FROM chat.internal_request r WHERE r.conversation_id = conversation
                         AND r.status = 'OPEN') THEN
        RAISE EXCEPTION 'conversation %: waiting on another team with no open internal question', conversation
            USING ERRCODE = 'check_violation';
    END IF;
END $$;
CREATE FUNCTION chat.tg_conversation_waiting_on_internal() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN PERFORM chat.check_waiting_on_internal(NEW.id); RETURN NULL; END $$;
CREATE FUNCTION chat.tg_internal_request_left() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN PERFORM chat.check_waiting_on_internal(OLD.conversation_id); RETURN NULL; END $$;
CREATE CONSTRAINT TRIGGER tg_conversation_waiting_on_internal AFTER INSERT OR UPDATE OF status ON chat.conversation
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.status = 'WAITING_ON_INTERNAL')
    EXECUTE FUNCTION chat.tg_conversation_waiting_on_internal();
CREATE CONSTRAINT TRIGGER tg_internal_request_left AFTER UPDATE OF status, conversation_id ON chat.internal_request
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (OLD.status = 'OPEN')
    EXECUTE FUNCTION chat.tg_internal_request_left();
