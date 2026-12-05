package com.stockflow.chat.internal.service;

import com.stockflow.chat.internal.domain.Actor;
import com.stockflow.chat.internal.domain.Audience;
import com.stockflow.chat.internal.domain.ChatMessage;
import com.stockflow.chat.internal.domain.ChatMessageRepository;
import com.stockflow.chat.internal.domain.ContextKind;
import com.stockflow.chat.internal.domain.ContextRef;
import com.stockflow.chat.internal.domain.Conversation;
import com.stockflow.chat.internal.domain.ConversationEventType;
import com.stockflow.chat.internal.domain.ConversationRepository;
import com.stockflow.chat.internal.domain.ConversationStatus;
import com.stockflow.chat.internal.domain.LogEntry;
import com.stockflow.chat.internal.domain.MessageKind;
import com.stockflow.chat.internal.domain.Visibility;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.storage.FileCategory;
import com.stockflow.common.storage.FileTransfers;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Sales move a message the customer (or they) wrote in the wrong conversation into a design project's conversation
 * (owner decision Q8 of 2026-12-03, design §7.0: one conversation per project and one general, so "about project A"
 * written in the general conversation belongs in A's).
 *
 * <p><b>A copy, not a move.</b> A message never changes conversation ({@code check_message_immutable}): its sequence,
 * its read markers and its log belong where it was written. The text - and a file, copied to a key of its own, since a
 * stored file is one message's ({@code uk_message_attachment_file}) - is copied into the project's conversation, opened
 * if none is open; the original stays, and a system line under it tells both sides where it went. Only a person's text
 * or file is moved: a card is its document's and goes where its project's cards go; a note or a system line is not the
 * customer's word.</p>
 *
 * <p>Logged as {@code MESSAGE_MOVED} on both conversations, and audited. Moving the same message to the same project
 * again answers with the copy made the first time.</p>
 *
 * <p><b>Lock order</b>: {@code chat-open:<customer>} → the source conversation {@code FOR UPDATE} → the project's
 * conversation {@code FOR UPDATE} (found or opened): the opening order of {@code chat/package-info.java}, so a card
 * opening the project's conversation meanwhile waits for the move or the move waits for it.</p>
 */
@Service
@Transactional
public class ChatMessageMoves {

    private final ChatCallers callers;
    private final ChatAccess access;
    private final ConversationRepository conversations;
    private final ChatMessageRepository messages;
    private final ConversationWriter writer;
    private final ContextResolver contexts;
    private final ChatViews views;
    private final FileTransfers files;
    private final com.fasterxml.jackson.databind.ObjectMapper json;
    private final ChatDeals deals;
    private final Clock clock;

    public ChatMessageMoves(ChatCallers callers, ChatAccess access, ConversationRepository conversations,
                            ChatMessageRepository messages, ConversationWriter writer, ContextResolver contexts,
                            ChatViews views, FileTransfers files, com.fasterxml.jackson.databind.ObjectMapper json,
                            ChatDeals deals, Clock clock) {
        this.deals = deals;
        this.json = json;
        this.callers = callers;
        this.access = access;
        this.conversations = conversations;
        this.messages = messages;
        this.writer = writer;
        this.contexts = contexts;
        this.views = views;
        this.files = files;
        this.clock = clock;
    }

    /**
     * What a move left: the copy in the project's conversation, and that conversation.
     *
     * @param replayed whether this message had been moved to this project already, and the first copy is returned
     */
    public record Moved(UUID conversationId, ChatMessageView copy, boolean replayed) {
    }

    /**
     * Copies {@code messageId} of {@code conversationId} into the conversation of {@code projectId}, as described on
     * the class. Whoever steers the source conversation may (its agent, a supervisor): it is a write to it.
     *
     * @throws BusinessException {@code CHAT_CONVERSATION_NOT_FOUND} for a conversation the caller may not read;
     *                           {@code CHAT_MESSAGE_NOT_FOUND} for a message not in it; {@code CHAT_CONTEXT_NOT_FOUND}
     *                           for a project that is not the conversation's customer's (16 BR-02);
     *                           {@code CHAT_NOT_ASSIGNEE}; {@code CHAT_CONVERSATION_ENDED} for a closed source;
     *                           {@code VALIDATION_FAILED} with {@code refusal.chat.moveTextOnly} (a card, a note, a
     *                           system line, a deleted message), {@code refusal.chat.moveSameProject} (it is already
     *                           that project's conversation), {@code refusal.chat.moveProjectRequired}
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "chat-message", resourceId = "#messageId")
    public Moved move(CurrentUser user, UUID conversationId, UUID messageId, UUID projectId) {
        Actor staff = callers.staff(user);
        if (projectId == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Name the project to move the message to")
                    .localized("refusal.chat.moveProjectRequired");
        }
        Conversation peek = access.requireReadable(user, conversationId);
        conversations.lockOpening(peek.customerId());
        Conversation source = writer.lock(conversationId);
        access.requireReadable(user, source);
        ChatMessage original = messages.findById(messageId, Audience.STAFF)
                .filter(m -> m.conversationId().equals(source.id()))
                .orElseThrow(() -> new BusinessException(ErrorCode.CHAT_MESSAGE_NOT_FOUND));
        ContextResolver.Resolved project = contexts.requireOwnedBy(new ContextRef(ContextKind.DESIGN_PROJECT,
                projectId), source.customerId(), false);
        Optional<Moved> earlier = earlierMove(source, original.id(), projectId);
        if (earlier.isPresent()) {
            return earlier.get();
        }
        if (!source.steers(staff)) {
            throw new BusinessException(ErrorCode.CHAT_NOT_ASSIGNEE);
        }
        if (source.status() == ConversationStatus.CLOSED) {
            throw new BusinessException(ErrorCode.CHAT_CONVERSATION_ENDED);
        }
        if ((original.kind() != MessageKind.TEXT && original.kind() != MessageKind.ATTACHMENT)
                || original.deletedAt() != null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Only a person's text or file is moved")
                    .localized("refusal.chat.moveTextOnly");
        }
        if (projectId.equals(source.projectId())) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "The message is in that project's conversation")
                    .localized("refusal.chat.moveSameProject");
        }
        Conversation target = writer.openOfProject(source.customerId(), projectId, null, staff, List.of(project),
                null, null, false).conversation();
        Instant now = clock.instant();
        List<ChatMessage.Attachment> copies = original.attachments().stream().map(this::copyOf).toList();
        // Chat by deal: the copy keeps the original's deal when that deal is the project's (or the design topic); what
        // it quoted stays behind - it is not in this conversation.
        com.stockflow.chat.internal.domain.DealTag deal = deals.belongsTo(target, original.deal()) ? original.deal()
                : null;
        ChatMessage copy = writer.storeCopy(target, seq -> new ChatMessage(Identifiers.newId(), target.id(), seq,
                original.kind(), Visibility.CUSTOMER, original.senderType(), original.senderId(), original.body(),
                null, null, null, now, null, null, null, java.util.Set.of(), copies, null, deal));
        String line = "Tin nhắn đã được chuyển sang cuộc trò chuyện của dự án «" + project.label() + "»";
        writer.post(source, Actor.system(), null, line, c -> c.acceptSystemMessage(now),
                seq -> ChatMessage.system(Identifiers.newId(), source.id(), seq, line, Visibility.CUSTOMER, null,
                        now));
        source.logMessageAction(ConversationEventType.MESSAGE_MOVED, staff, original.id(), null, null,
                "{\"projectId\":\"" + projectId + "\",\"toConversation\":\"" + target.id() + "\",\"copy\":\""
                        + copy.id() + "\"}", now);
        conversations.append(source.pullLog());
        target.logMessageAction(ConversationEventType.MESSAGE_MOVED, staff, copy.id(), null, null,
                "{\"fromConversation\":\"" + source.id() + "\",\"original\":\"" + original.id() + "\"}", now);
        conversations.append(target.pullLog());
        return new Moved(target.id(), views.message(copy), false);
    }

    /** The copy a move of the same message to the same project made before, read off the source's log. */
    private Optional<Moved> earlierMove(Conversation source, UUID originalId, UUID projectId) {
        for (LogEntry entry : conversations.logOf(source.id())) {
            if (entry.type() != ConversationEventType.MESSAGE_MOVED || !originalId.equals(entry.messageId())
                    || entry.detailJson() == null
                    || !projectId.toString().equals(readDetail(entry.detailJson()).path("projectId").asText())) {
                continue;
            }
            String copyId = readDetail(entry.detailJson()).path("copy").asText(null);
            if (copyId == null) {
                continue;
            }
            Optional<ChatMessage> copy = messages.findById(UUID.fromString(copyId), Audience.STAFF);
            if (copy.isPresent()) {
                return Optional.of(new Moved(copy.get().conversationId(), views.message(copy.get()), true));
            }
        }
        return Optional.empty();
    }

    private com.fasterxml.jackson.databind.JsonNode readDetail(String detailJson) {
        try {
            return json.readTree(detailJson);
        } catch (com.fasterxml.jackson.core.JsonProcessingException malformed) {
            return json.createObjectNode();
        }
    }

    /**
     * A file of the original under a key of its own: one stored file belongs to one message. Copied through
     * {@link FileTransfers#copy}, which deletes the copy again when this transaction rolls back (audit round 2 C9: a
     * plain storage copy left an orphan file behind every move that failed after it).
     */
    private ChatMessage.Attachment copyOf(ChatMessage.Attachment file) {
        String copied = files.copy(file.fileKey(), FileCategory.CHAT_ATTACHMENT, file.contentType());
        return new ChatMessage.Attachment(Identifiers.newId(), copied, file.originalName(), file.contentType(),
                file.sizeBytes(), file.sha256(), file.width(), file.height(), file.uploadedBy());
    }
}
