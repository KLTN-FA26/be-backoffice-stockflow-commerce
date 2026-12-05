package com.stockflow.chat.internal.controller;

import com.stockflow.chat.internal.controller.dto.ChatRequests;
import com.stockflow.chat.internal.domain.ContextKind;
import com.stockflow.chat.internal.domain.Conversation;
import com.stockflow.chat.internal.domain.ConversationStatus;
import com.stockflow.chat.internal.domain.InboxFilter;
import com.stockflow.chat.internal.service.ChatAgentLoadView;
import com.stockflow.chat.internal.service.ChatAgentView;
import com.stockflow.chat.internal.service.ChatAttachmentService;
import com.stockflow.chat.internal.service.ChatConversationView;
import com.stockflow.chat.internal.service.ChatCustomerOverview;
import com.stockflow.chat.internal.service.ChatLogEntryView;
import com.stockflow.chat.internal.service.ChatMessageMoves;
import com.stockflow.chat.internal.service.ChatMessagePage;
import com.stockflow.chat.internal.service.ChatMessageView;
import com.stockflow.chat.internal.service.ChatReadMarkerView;
import com.stockflow.chat.internal.service.ChatStaffView;
import com.stockflow.chat.internal.service.CustomerChatService;
import com.stockflow.chat.internal.service.CustomerOverviewService;
import com.stockflow.chat.internal.service.DealDossierService;
import com.stockflow.chat.internal.service.InternalRequests;
import com.stockflow.chat.internal.service.MessageDealTagging;
import com.stockflow.chat.internal.service.StaffChatService;
import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.ratelimit.RateLimit;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.common.storage.DownloadLink;
import com.stockflow.common.storage.FileUpload;
import com.stockflow.common.storage.StorageException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * The staff's chat in the back office (kltn-docs 16 §4), feature F-13: the queue, a conversation, answering, internal
 * notes, claiming and handing on, the moves of 16 §5, and the customer beside it.
 *
 * <p>The CUSTOMER role holds {@code chat-conversations} too, for its own side ({@link CustomerChatController}); every
 * handler here refuses a portal account (403) through the service before it reads or validates anything. A staff
 * member reads only the conversations of the customers they act for today and the open ones assigned to them (a chat
 * supervisor reads all, role screens §C-C): the lists leave the others out, and a single one they may not read is
 * {@code 404 CHAT_CONVERSATION_NOT_FOUND}, the answer for one that does not exist. Who may answer and move a
 * conversation - the agent in charge, or a holder of {@code chat-supervision:UPDATE} - is the aggregate's rule,
 * answered with {@code CHAT_NOT_ASSIGNEE}.</p>
 *
 * <p>Realtime over STOMP at {@code /ws}: {@code /topic/chat.inbox} says only that a conversation changed (no content:
 * fetch what you may read), {@code /user/queue/chat} carries the full rows of the conversations one answers for, and
 * {@code /topic/chat.conversations.{id}} and {@code /topic/chat.conversations.{id}.staff} (internal notes) are
 * subscribed by those who read the conversation.</p>
 */
@RestController
@RequestMapping("/api/v1/chat")
@Tag(name = "Sales chat (staff)")
@PermissionResource(code = ChatResources.CONVERSATIONS, group = "Sales chat", label = "Chat conversations",
        route = "/chat", apiPath = "/api/v1/chat/conversations",
        actions = {Action.VIEW_PAGE, Action.READ, Action.CREATE, Action.UPDATE})
class StaffChatController {

    private final StaffChatService chat;
    private final ChatAttachmentService attachments;
    private final CustomerOverviewService overviews;
    private final ChatMessageMoves moves;
    private final MessageDealTagging tagging;
    private final DealDossierService dossiers;

    StaffChatController(StaffChatService chat, ChatAttachmentService attachments, CustomerOverviewService overviews,
                        ChatMessageMoves moves, MessageDealTagging tagging, DealDossierService dossiers) {
        this.moves = moves;
        this.tagging = tagging;
        this.dossiers = dossiers;
        this.chat = chat;
        this.attachments = attachments;
        this.overviews = overviews;
    }

    @GetMapping("/conversations")
    @Operation(summary = "The queue of the conversations the caller may read: by status (default: every status but "
            + "the ended ones), mine, unassigned, overdue (a late first response or resolution), unread (only those "
            + "with a message the caller has not read, counted as /unread-count counts them; every status unless "
            + "status is given), awaitingReply (\"Khách đang chờ trả lời\": the open ones the caller answers for - "
            + "assigned to them, or of a customer they own or cover today - whose customer's last message no staff "
            + "message to the customer answered yet: unanswered, not unread, CHAT-HOP-DONG D12.1), customer or "
            + "document; the default order is InboxFilter.DEFAULT_SORT (UPDATED: modifiedOrCreatedAt desc). D8/D12: sort UPDATED | PRIORITY (requeued, overdue first, then the most recent) | WAITING_LONGEST | RECENT (last message); "
            + "snoozed EXCLUDE (default: the caller's snoozed ones hidden) | ONLY | INCLUDE; mentioned (a note names "
            + "the caller after their read marker); waitingOn (several, the values of the view's waitingOn); "
            + "escalatedToMe; projectId (the one conversation of that design project, design §7.0). Each row carries "
            + "project {id, name} (null: the general conversation) and latestStatus (the newest card still waiting)")
    @RequiresPermission(resource = ChatResources.CONVERSATIONS, action = Action.READ)
    public ApiResponse<PageResponse<ChatConversationView>> inbox(@AuthenticatedUser CurrentUser user,
            @RequestParam(required = false) Set<ConversationStatus> status,
            @RequestParam(defaultValue = "false") boolean mine,
            @RequestParam(defaultValue = "false") boolean unassigned,
            @RequestParam(defaultValue = "false") boolean overdue,
            @RequestParam(required = false) UUID customerId,
            @RequestParam(required = false) ContextKind contextKind, @RequestParam(required = false) UUID contextId,
            @RequestParam(defaultValue = "false") boolean unread,
            @RequestParam(defaultValue = "false") boolean awaitingReply,
            @RequestParam(defaultValue = "0") int page, @RequestParam(required = false) Integer size,
            @RequestParam(required = false) InboxFilter.Sort sort,
            @RequestParam(required = false) InboxFilter.Snoozed snoozed,
            @RequestParam(defaultValue = "false") boolean mentioned,
            @RequestParam(required = false) Set<Conversation.WaitingOn> waitingOn,
            @RequestParam(defaultValue = "false") boolean escalatedToMe,
            @RequestParam(required = false) UUID projectId) {
        return ApiResponse.ok(chat.inbox(user, new StaffChatService.InboxQuery(status, mine, unassigned, overdue,
                customerId, CustomerChatService.ref(contextKind, contextId), unread, awaitingReply, page, size, sort,
                snoozed, mentioned, waitingOn == null ? Set.of() : waitingOn, escalatedToMe, projectId)));
    }

    @PostMapping("/conversations")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Open a conversation with a customer (optionally about a document of theirs); optionally with "
            + "a first message. The customer's owner, cover, a manager or a chat supervisor (anyone for a customer "
            + "with no active owner): else 409 CUSTOMER_OWNED_BY_OTHER_SALES, details.salesOwnerName (16 BR-12). "
            + "It goes to the owner or cover acting today, else the caller")
    @RequiresPermission(resource = ChatResources.CONVERSATIONS, action = Action.CREATE)
    public ApiResponse<ChatConversationView> open(@AuthenticatedUser CurrentUser user,
                                                  @RequestBody ChatRequests.StaffOpenConversation request) {
        return ApiResponse.ok(chat.open(user, request.customerId(), request.subject(),
                CustomerChatService.ref(request.contextKind(), request.contextId()), request.text(),
                request.clientMessageId()));
    }

    @GetMapping("/conversations/{conversationId}")
    @Operation(summary = "A conversation: its contexts with their numbers and statuses, the agent, the clocks, the read "
            + "markers, and the moves open to the caller. 404 CHAT_CONVERSATION_NOT_FOUND for one the caller may not "
            + "read, as for none")
    @RequiresPermission(resource = ChatResources.CONVERSATIONS, action = Action.READ)
    public ApiResponse<ChatConversationView> get(@PathVariable UUID conversationId,
                                                 @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(chat.get(user, conversationId));
    }

    @GetMapping("/conversations/{conversationId}/messages")
    @Operation(summary = "Messages, internal notes included: the newest first before `before`, or the oldest first "
            + "after `since`. Chat by deal: with `deal` (a deal's key, or DESIGN) only the messages of that deal; 404 "
            + "CHAT_DEAL_NOT_FOUND for a deal that is not the conversation's customer's. Each message carries replyTo "
            + "(the message it quotes) and deal {key, design, label, quoteId, quoteNumber, orderId, orderNumber}")
    @RequiresPermission(resource = ChatResources.CONVERSATIONS, action = Action.READ)
    public ApiResponse<ChatMessagePage> messages(@PathVariable UUID conversationId,
            @RequestParam(required = false) Long before, @RequestParam(required = false) Long since,
            @RequestParam(required = false) Integer limit, @RequestParam(required = false) String deal,
            @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(chat.messages(user, conversationId, before, since, limit, deal));
    }

    @PostMapping("/conversations/{conversationId}/messages")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Answer the customer (the agent in charge or a supervisor: else 409 CHAT_NOT_ASSIGNEE); the "
            + "first answer stops the first-response clock. With cannedResponseId, that saved reply is sent, its "
            + "variables filled in by the server (needs chat-canned-responses:READ). Chat by deal: replyToId quotes a "
            + "message of the conversation (not an internal note: 400) and takes its deal; else deal (key or DESIGN) "
            + "tags it - a deal of the conversation's project, else 404 CHAT_DEAL_NOT_FOUND")
    @RequiresPermission(resource = ChatResources.CONVERSATIONS, action = Action.UPDATE)
    @RateLimit(limit = 120, perSeconds = 60, key = RateLimit.Key.USER, bucket = "chat-messages")
    public ApiResponse<ChatMessageView> reply(@PathVariable UUID conversationId, @AuthenticatedUser CurrentUser user,
                                              @RequestBody ChatRequests.SendMessage request) {
        return ApiResponse.ok(chat.reply(user, conversationId, request.text(), request.clientMessageId(),
                request.contextId(), request.cannedResponseId(), request.replyToId(), request.deal()));
    }

    @PostMapping("/conversations/{conversationId}/notes")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "An internal note, never shown to the customer (16 BR-07), with @mentions of staff who read "
            + "the conversation: anyone else is 409 CHAT_MENTION_NOT_READER, details.userIds, and nothing is stored")
    @RequiresPermission(resource = ChatResources.CONVERSATIONS, action = Action.UPDATE)
    @RateLimit(limit = 120, perSeconds = 60, key = RateLimit.Key.USER, bucket = "chat-messages")
    public ApiResponse<ChatMessageView> note(@PathVariable UUID conversationId, @AuthenticatedUser CurrentUser user,
                                             @RequestBody ChatRequests.InternalNote request) {
        return ApiResponse.ok(chat.note(user, conversationId, request.text(), request.mentions(),
                request.clientMessageId(), request.contextId(), request.replyToId(), request.deal()));
    }

    @PostMapping(path = "/conversations/{conversationId}/attachments", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Send the customer a file (multipart part 'file'; JPEG, PNG, WebP or PDF, 20 MB); chat by "
            + "deal: optional replyToId and deal, as for a text")
    @RequiresPermission(resource = ChatResources.CONVERSATIONS, action = Action.UPDATE)
    @RateLimit(limit = 120, perSeconds = 3600, key = RateLimit.Key.USER, bucket = "chat-uploads")
    public ApiResponse<ChatMessageView> attach(@PathVariable UUID conversationId, @AuthenticatedUser CurrentUser user,
            @RequestPart("file") MultipartFile file, @RequestParam(required = false) String caption,
            @RequestParam(required = false) String clientMessageId, @RequestParam(required = false) UUID replyToId,
            @RequestParam(required = false) String deal) {
        try (var content = file.getInputStream()) {
            var upload = new FileUpload(file.getOriginalFilename(), file.getContentType(), file.getSize(), content);
            return ApiResponse.ok(attachments.sendAsStaff(user, conversationId, upload, caption, clientMessageId,
                    replyToId, deal));
        } catch (IOException ex) {
            throw new StorageException("Could not read the multipart upload", ex);
        }
    }

    @GetMapping("/conversations/{conversationId}/attachments/{attachmentId}/link")
    @Operation(summary = "A short-lived link to download a file of the conversation (404 unless the caller reads the "
            + "conversation and the file is in it)")
    @RequiresPermission(resource = ChatResources.CONVERSATIONS, action = Action.READ)
    public ResponseEntity<ApiResponse<DownloadLink>> link(@PathVariable UUID conversationId,
                                                          @PathVariable UUID attachmentId,
                                                          @AuthenticatedUser CurrentUser user) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(attachments.linkForStaff(user, conversationId, attachmentId)));
    }

    @PostMapping("/conversations/{conversationId}/read")
    @Operation(summary = "Mark read up to seq (the newest when omitted)")
    @RequiresPermission(resource = ChatResources.CONVERSATIONS, action = Action.UPDATE)
    public ApiResponse<ChatReadMarkerView> read(@PathVariable UUID conversationId, @AuthenticatedUser CurrentUser user,
                                                @RequestBody(required = false) ChatRequests.MarkRead request) {
        return ApiResponse.ok(chat.markRead(user, conversationId, request == null ? null : request.seq()));
    }

    @PostMapping("/conversations/{conversationId}/claim")
    @Operation(summary = "Take a conversation nobody has; 409 CHAT_ALREADY_ASSIGNED when someone else does. A "
            + "salesperson who takes one of a customer with no active Sales owner becomes the owner (16 BR-13); of a "
            + "customer another salesperson owns: 409 CUSTOMER_UNASSIGNED_CLAIM_ONLY, details.salesOwnerName")
    @RequiresPermission(resource = ChatResources.CONVERSATIONS, action = Action.UPDATE)
    public ApiResponse<ChatConversationView> claim(@PathVariable UUID conversationId,
                                                   @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(chat.claim(user, conversationId));
    }

    @PostMapping("/conversations/{conversationId}/assignment")
    @Operation(summary = "Give the conversation to an agent: a supervisor assigns one nobody has; the agent in charge or "
            + "a supervisor transfers it. 409 CHAT_AGENT_NOT_AVAILABLE for someone who does not answer customers")
    @RequiresPermission(resource = ChatResources.CONVERSATIONS, action = Action.UPDATE)
    public ApiResponse<ChatConversationView> assign(@PathVariable UUID conversationId,
                                                    @AuthenticatedUser CurrentUser user,
                                                    @RequestBody ChatRequests.Assign request) {
        return ApiResponse.ok(chat.assign(user, conversationId, request.agentId(), request.note()));
    }

    @PostMapping("/conversations/{conversationId}/status")
    @Operation(summary = "Move the conversation (16 §5): WAITING_ON_CUSTOMER, WAITING_ON_INTERNAL (an internal "
            + "question inline - internalRequest {assigneeId, question, contextId} - or one already open, else 409 "
            + "CHAT_INTERNAL_REQUEST_REQUIRED; from ASSIGNED, REOPENED or WAITING_ON_CUSTOMER through ACTIVE), ESCALATED "
            + "(reason and targetUserId, an active chat supervisor, required: 409 CHAT_ESCALATION_TARGET_INVALID), "
            + "RESOLVED (open internal questions withdrawn), ACTIVE. 409 CHAT_TRANSITION_NOT_ALLOWED for a move 16 §5 "
            + "does not have from here; 409 CHAT_CONSULTEE_NOT_AVAILABLE for an inline question to someone who does not "
            + "answer them")
    @RequiresPermission(resource = ChatResources.CONVERSATIONS, action = Action.UPDATE)
    public ApiResponse<ChatConversationView> status(@PathVariable UUID conversationId,
                                                    @AuthenticatedUser CurrentUser user,
                                                    @RequestBody ChatRequests.ChangeStatus request) {
        ChatRequests.InternalQuestion asked = request.internalRequest();
        return ApiResponse.ok(chat.changeStatus(user, conversationId, request.status(), request.reason(),
                request.targetUserId(), asked == null ? null : new InternalRequests.Ask(asked.assigneeId(),
                        asked.question(), asked.contextId(), true)));
    }

    @PostMapping("/conversations/{conversationId}/contexts")
    @Operation(summary = "Attach a document of the conversation's customer (16 BR-02: 404 CHAT_CONTEXT_NOT_FOUND for "
            + "another customer's)")
    @RequiresPermission(resource = ChatResources.CONVERSATIONS, action = Action.UPDATE)
    public ApiResponse<ChatConversationView> attachContext(@PathVariable UUID conversationId,
                                                           @AuthenticatedUser CurrentUser user,
                                                           @RequestBody ChatRequests.AttachContext request) {
        return ApiResponse.ok(chat.attachContext(user, conversationId,
                request.kind() == null || request.id() == null ? null
                        : CustomerChatService.ref(request.kind(), request.id())));
    }

    @PostMapping("/conversations/{conversationId}/messages/{messageId}/move")
    @Operation(summary = "Move a text or file message into the conversation of one of the customer's design projects "
            + "(design 7.0): copied there (the conversation opened if none is open), a system line left under the "
            + "original; logged MESSAGE_MOVED on both and audited; the same move again returns the first copy "
            + "(replayed). 404 CHAT_CONTEXT_NOT_FOUND for another customer's project, CHAT_MESSAGE_NOT_FOUND; 409 "
            + "CHAT_NOT_ASSIGNEE, CHAT_CONVERSATION_ENDED (closed); 400 VALIDATION_FAILED for a card, note or "
            + "system line, or a message already in that project's conversation")
    @RequiresPermission(resource = ChatResources.CONVERSATIONS, action = Action.UPDATE)
    public ApiResponse<ChatMessageMoves.Moved> move(@PathVariable UUID conversationId, @PathVariable UUID messageId,
                                                    @AuthenticatedUser CurrentUser user,
                                                    @RequestBody ChatRequests.MoveMessage request) {
        return ApiResponse.ok(moves.move(user, conversationId, messageId, request.projectId()));
    }

    @PostMapping("/conversations/{conversationId}/messages/{messageId}/deal")
    @Operation(summary = "Chat by deal: tag a message of no deal with a deal of the conversation's project (its key, "
            + "or DESIGN) - only the label; the text, sender and time never change. A person's text, file or note "
            + "(400 VALIDATION_FAILED otherwise, or for no deal named); 409 CHAT_MESSAGE_ALREADY_TAGGED for one with "
            + "a deal (the same deal again answers it unchanged); 404 CHAT_DEAL_NOT_FOUND, CHAT_MESSAGE_NOT_FOUND; 409 "
            + "CHAT_NOT_ASSIGNEE unless the caller steers the conversation. Logged MESSAGE_TAGGED and audited; no "
            + "untagging")
    @RequiresPermission(resource = ChatResources.CONVERSATIONS, action = Action.UPDATE)
    public ApiResponse<ChatMessageView> tagDeal(@PathVariable UUID conversationId, @PathVariable UUID messageId,
                                                @AuthenticatedUser CurrentUser user,
                                                @RequestBody ChatRequests.TagDeal request) {
        return ApiResponse.ok(tagging.tag(user, conversationId, messageId, request.deal()));
    }

    @GetMapping("/conversations/{conversationId}/deals")
    @Operation(summary = "Chat by deal: the conversation's deals for the thread filter and the dossier - every deal "
            + "with a message here, and every deal of its design project - each with its message count and its "
            + "quote, order, contract, installments (paid/total), shipping and invoices; total, untagged and the "
            + "design topic's count")
    @RequiresPermission(resource = ChatResources.CONVERSATIONS, action = Action.READ)
    public ApiResponse<DealDossierService.ChatDealsView> deals(@PathVariable UUID conversationId,
                                                               @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(dossiers.forStaff(user, conversationId));
    }

    @GetMapping("/conversations/{conversationId}/events")
    @Operation(summary = "The conversation's log (16 BR-01): who did what, on which context, the oldest first")
    @RequiresPermission(resource = ChatResources.CONVERSATIONS, action = Action.READ)
    public ApiResponse<List<ChatLogEntryView>> events(@PathVariable UUID conversationId,
                                                      @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(chat.log(user, conversationId));
    }

    @GetMapping("/agents")
    @Operation(summary = "The staff who answer customers, online first: the assign / transfer dialog")
    @RequiresPermission(resource = ChatResources.CONVERSATIONS, action = Action.READ)
    public ApiResponse<List<ChatAgentView>> agents(@AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(chat.agents(user));
    }

    @GetMapping("/agents/workload")
    @Operation(summary = "The managers' assignment board (sales-owner plan §10.4): per active salesperson, and anyone "
            + "else with an open conversation, how many open conversations and how many of them overdue (16 BR-09); "
            + "the busiest first")
    @RequiresPermission(resource = ChatResources.SALES_WORKLOAD, action = Action.READ)
    public ApiResponse<List<ChatAgentLoadView>> workload(@AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(chat.workload(user));
    }

    @GetMapping("/staff")
    @Operation(summary = "Colleagues an internal note may mention, by name: active staff (any role, never a customer) "
            + "whose name contains q, case and accents ignored; with conversationId, only those who read that "
            + "conversation (404 CHAT_CONVERSATION_NOT_FOUND when the caller does not); at most limit (default 20, at "
            + "most 50)")
    @RequiresPermission(resource = ChatResources.CONVERSATIONS, action = Action.READ)
    public ApiResponse<List<ChatStaffView>> staff(@AuthenticatedUser CurrentUser user,
                                                  @RequestParam(required = false) String q,
                                                  @RequestParam(required = false) Integer limit,
                                                  @RequestParam(required = false) UUID conversationId) {
        return ApiResponse.ok(chat.staff(user, q, limit, conversationId));
    }

    @GetMapping("/customers/{customerId}/overview")
    @Operation(summary = "The customer beside the conversation: profile, recent orders, quotes, contracts, production "
            + "orders, open instalments, designs and the conversations the caller may read, each from its own module; "
            + "taxCode, contactName, receivable {outstanding, overdue, currency, openCount} over every open installment, "
            + "and the orders not yet ended (CHAT-HOP-DONG D13)")
    @RequiresPermission(resource = ChatResources.CONVERSATIONS, action = Action.READ)
    public ApiResponse<ChatCustomerOverview> overview(@PathVariable UUID customerId,
                                                      @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(overviews.overview(user, customerId));
    }
}
