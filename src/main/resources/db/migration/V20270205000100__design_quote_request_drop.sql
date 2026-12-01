-- =============================================================================
-- design: the quote request of a single design is gone; a customer asks a quote only over a design project (owner
-- decision 2026-12-01, Q1; kltn-docs 12 BR-25).
--
-- Every design is in a project since V20270203000100, and since 682fdd5de a design is submitted only through its
-- project. The per-design request (design.design_quote_request, POST /designs/{id}/quote-requests, its Sales inbox
-- and its "draw a quote" endpoint) was the last path beside the project's, so it goes: a design is asked about by
-- adding it to its project's open request (design.design_project_quote_request, one open per project, B40), which
-- stays as it is. The feature is removed, not archived (owner decision QD-1): what it leaves is cleaned here, then the
-- table is dropped.
--
-- 1. The chat cards of the per-design requests still open (card_kind QUOTE_REQUEST, payload scope DESIGN, as
--    DocumentCards.designRequestPayload wrote them) close, as the application closed one whose request closed: state
--    CLOSED, requestStatus CLOSED in the payload, card_updated_at now. ck_message_card holds (kind, payload object and
--    state all still there); tg_message_immutable lets a card's payload and state change, except on a deleted
--    message - a card is never deleted (ChatMessage.delete), and the guard below keeps it so. A card already acted
--    on (a quote drawn from it), superseded or closed keeps what it says.
-- 2. Spring Modulith republishes every incomplete publication on restart (republish-outstanding-events-on-restart,
--    on in application.yml), reading the stored text (public.event_publication, completion_date NULL) back into the
--    event's class. The two events of the
--    per-design request (contracts.DesignQuoteRequested, DesignQuoteRequestClosed) have no class any more, so their
--    incomplete publications are deleted; completed ones are kept, as every completed publication is
--    (completion-mode UPDATE), and nothing reads them back.
--    contracts.DesignReviewed lost its last component, openQuoteRequestId (the open per-design request). Jackson,
--    configured by Boot, ignores an unknown property, so a stored publication still reads - but the JPA registry marks
--    one complete by finding its exact serialized text (contracts/package-info), and the text written again from
--    the new record no longer carries the key: the publication would be delivered again on every restart, for ever.
--    So the key is cut out of the text of the incomplete ones, as V20261108000400 did for
--    ShipmentStatusChanged.deliveryMode - by text, not through jsonb, which would reorder the keys and add spaces.
--    The key is absent when it was null (spring.jackson.default-property-inclusion non_null). The listener that read
--    it, DesignQuoteRequestNotificationListener.on(DesignReviewed), is gone; its incomplete publications are deleted,
--    as nothing would ever deliver them.
-- 3. The table goes. No foreign key, view, trigger or SQL function names design.design_quote_request (its own keys
--    point out of it, to design_draft and app_user); design_project_quote_request is another table and stays.
--    QuoteRequestStatus, the QUOTE_REQUESTED design decision and the design-quote-requests permission stay: the
--    project's request uses them.
-- =============================================================================

-- 1. The open cards of the per-design requests close.
UPDATE chat.message
   SET card_state = 'CLOSED',
       card_payload = card_payload || '{"requestStatus":"CLOSED"}'::jsonb,
       card_updated_at = now()
 WHERE card_kind = 'QUOTE_REQUEST'
   AND card_payload ->> 'scope' = 'DESIGN'
   AND card_state = 'OPEN'
   AND deleted_at IS NULL;

-- 2. The publications nothing can read or deliver any more.
DELETE FROM event_publication
 WHERE completion_date IS NULL
   AND (event_type IN ('com.stockflow.contracts.DesignQuoteRequested',
                       'com.stockflow.contracts.DesignQuoteRequestClosed')
        OR (event_type = 'com.stockflow.contracts.DesignReviewed'
            AND listener_id LIKE 'com.stockflow.notification.internal.service.DesignQuoteRequestNotificationListener.%'));

UPDATE event_publication
   SET serialized_event = regexp_replace(serialized_event,
                                         ',"openQuoteRequestId":(null|"[^"]*")|"openQuoteRequestId":(null|"[^"]*"),',
                                         '', 'g')
 WHERE event_type = 'com.stockflow.contracts.DesignReviewed'
   AND completion_date IS NULL
   AND serialized_event LIKE '%"openQuoteRequestId":%';

-- 3. The table.
DROP TABLE design.design_quote_request;
