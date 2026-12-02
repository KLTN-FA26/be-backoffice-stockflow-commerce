package com.stockflow.chat.internal.controller;

import com.stockflow.chat.internal.controller.dto.ChatRequests;
import com.stockflow.chat.internal.domain.ContextKind;
import com.stockflow.chat.internal.service.ChatConversationView;
import com.stockflow.chat.internal.service.ChatDocuments;
import com.stockflow.chat.internal.service.ChatStaffView;
import com.stockflow.chat.internal.service.InternalRequestView;
import com.stockflow.chat.internal.service.InternalRequests;
import com.stockflow.chat.internal.service.StaffChatService;
import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.RequiresPermission;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * The staff chat's handling of a conversation added by the chat overhaul (CHAT-HOP-DONG §3.3): internal questions on
 * the conversation's side (D4), merging (D7), snoozing (D8), Sales reopening (D9), the escalation and question pickers
 * (D4, D6), the scope tabs' counts and the documents to attach (D12). Every handler goes through the service, which
 * refuses a portal account first and then answers a conversation the caller may not read with
 * {@code 404 CHAT_CONVERSATION_NOT_FOUND}, before any rule of the write (as {@link StaffChatController}).
 */
@RestController
@RequestMapping("/api/v1/chat")
@Tag(name = "Sales chat (staff)")
class StaffChatWorkflowController {

    private final StaffChatService chat;
    private final InternalRequests requests;
    private final ChatDocuments documents;

    StaffChatWorkflowController(StaffChatService chat, InternalRequests requests, ChatDocuments documents) {
        this.chat = chat;
        this.requests = requests;
        this.documents = documents;
    }

    @GetMapping("/inbox/counts")
    @Operation(summary = "The scope tabs' counts (D12.7): mine, mine waiting on Sales, the queue, overdue, mentions, "
            + "snoozed, escalated to me, and internal questions asked of me still open")
    @RequiresPermission(resource = ChatResources.CONVERSATIONS, action = Action.READ)
    public ApiResponse<StaffChatService.InboxCounts> counts(@AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(chat.inboxCounts(user));
    }

    @GetMapping("/supervisors")
    @Operation(summary = "The active chat supervisors an escalation may name (D6.1), online first")
    @RequiresPermission(resource = ChatResources.CONVERSATIONS, action = Action.READ)
    public ApiResponse<List<StaffChatService.Supervisor>> supervisors(@AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(chat.supervisors(user));
    }

    @GetMapping("/consultees")
    @Operation(summary = "The colleagues an internal question may be asked of (D4): active holders of "
            + "chat-internal-requests:UPDATE whose name contains q, the caller left out; at most limit (default 20)")
    @RequiresPermission(resource = ChatResources.CONVERSATIONS, action = Action.READ)
    public ApiResponse<List<ChatStaffView>> consultees(@AuthenticatedUser CurrentUser user,
                                                       @RequestParam(required = false) String q,
                                                       @RequestParam(required = false) Integer limit) {
        return ApiResponse.ok(chat.consultees(user, q, limit));
    }

    @PostMapping("/conversations/{conversationId}/internal-requests")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Ask a colleague (D4): stored, posted as an internal note, the person asked told on the bell, "
            + "and - unless wait=false - the conversation waits on it (WAITING_ON_INTERNAL). 409 CHAT_NOT_ASSIGNEE, "
            + "CHAT_CONSULTEE_NOT_AVAILABLE, CHAT_CONVERSATION_ENDED; 400 VALIDATION_FAILED for an empty question, "
            + "asking oneself, or a second open question to the same person")
    @RequiresPermission(resource = ChatResources.CONVERSATIONS, action = Action.UPDATE)
    public ApiResponse<InternalRequestView> ask(@PathVariable UUID conversationId,
                                                @AuthenticatedUser CurrentUser user,
                                                @RequestBody ChatRequests.AskInternal request) {
        return ApiResponse.ok(requests.ask(user, conversationId, new InternalRequests.Ask(request.assigneeId(),
                request.question(), request.contextId(), !Boolean.FALSE.equals(request.waitOnIt()))));
    }

    @GetMapping("/conversations/{conversationId}/internal-requests")
    @Operation(summary = "The conversation's internal questions, the newest first")
    @RequiresPermission(resource = ChatResources.CONVERSATIONS, action = Action.READ)
    public ApiResponse<List<InternalRequestView>> internalRequests(@PathVariable UUID conversationId,
                                                                   @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(requests.ofConversation(user, conversationId));
    }

    @PostMapping("/conversations/{conversationId}/internal-requests/{requestId}/withdrawal")
    @Operation(summary = "Withdraw an open internal question (the asker, the agent or a supervisor); the person asked "
            + "is told, and the conversation leaves WAITING_ON_INTERNAL when none is left open. 409 "
            + "CHAT_INTERNAL_REQUEST_CLOSED")
    @RequiresPermission(resource = ChatResources.CONVERSATIONS, action = Action.UPDATE)
    public ApiResponse<InternalRequestView> withdraw(@PathVariable UUID conversationId, @PathVariable UUID requestId,
                                                     @AuthenticatedUser CurrentUser user,
                                                     @RequestBody(required = false) ChatRequests.WithdrawInternal body) {
        return ApiResponse.ok(requests.withdraw(user, conversationId, requestId));
    }

    @GetMapping("/conversations/{conversationId}/merge-candidates")
    @Operation(summary = "The customer's other open conversations the caller may merge this one into (D7), the oldest "
            + "first")
    @RequiresPermission(resource = ChatResources.CONVERSATIONS, action = Action.READ)
    public ApiResponse<List<ChatConversationView>> mergeCandidates(@PathVariable UUID conversationId,
                                                                   @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(chat.mergeCandidates(user, conversationId));
    }

    @PostMapping("/conversations/{conversationId}/merge")
    @Operation(summary = "Merge this conversation into targetId (D7): the target's detail comes back. Irreversible. "
            + "409 CHAT_MERGE_NOT_ALLOWED (self, another customer's, ended, already merged, not in charge of both)")
    @RequiresPermission(resource = ChatResources.CONVERSATIONS, action = Action.UPDATE)
    public ApiResponse<ChatConversationView> merge(@PathVariable UUID conversationId,
                                                   @AuthenticatedUser CurrentUser user,
                                                   @RequestBody ChatRequests.Merge request) {
        return ApiResponse.ok(chat.merge(user, conversationId, request.targetId()));
    }

    @PostMapping("/conversations/{conversationId}/snooze")
    @Operation(summary = "Remind me at `until` (D8): only the assigned agent, 5 minutes to 30 days from now (400 "
            + "VALIDATION_FAILED); hidden from their lists until then. 409 CHAT_SNOOZE_NOT_ALLOWED")
    @RequiresPermission(resource = ChatResources.CONVERSATIONS, action = Action.UPDATE)
    public ApiResponse<ChatConversationView> snooze(@PathVariable UUID conversationId,
                                                    @AuthenticatedUser CurrentUser user,
                                                    @RequestBody ChatRequests.Snooze request) {
        return ApiResponse.ok(chat.snooze(user, conversationId, request.until()));
    }

    @DeleteMapping("/conversations/{conversationId}/snooze")
    @Operation(summary = "Cancel my reminder (D8). 409 CHAT_SNOOZE_NOT_ALLOWED when there is none of mine")
    @RequiresPermission(resource = ChatResources.CONVERSATIONS, action = Action.UPDATE)
    public ApiResponse<ChatConversationView> unsnooze(@PathVariable UUID conversationId,
                                                      @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(chat.unsnooze(user, conversationId));
    }

    @PostMapping("/conversations/{conversationId}/reopen")
    @Operation(summary = "Sales reopen an ended conversation (D9): inside its reopen window 200 with the same one, "
            + "ACTIVE again; past it, or closed, 201 with a new conversation continuing it; a merged one answers its "
            + "target. 409 CHAT_NOT_ASSIGNEE, CHAT_TRANSITION_NOT_ALLOWED")
    @RequiresPermission(resource = ChatResources.CONVERSATIONS, action = Action.UPDATE)
    public ResponseEntity<ApiResponse<ChatConversationView>> reopen(@PathVariable UUID conversationId,
                                                                    @AuthenticatedUser CurrentUser user) {
        StaffChatService.Reopened reopened = chat.reopen(user, conversationId);
        return ResponseEntity.status(reopened.continued() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(ApiResponse.ok(reopened.conversation()));
    }

    @GetMapping("/customers/{customerId}/documents")
    @Operation(summary = "Documents of the customer that may be attached to a conversation (D12.6): all nine kinds, or "
            + "one (kind), whose number or name contains q; at most limit of each kind (default 20, at most 50). 404 "
            + "CUSTOMER_NOT_FOUND")
    @RequiresPermission(resource = ChatResources.CONVERSATIONS, action = Action.READ)
    public ApiResponse<List<ChatDocuments.Candidate>> documents(@PathVariable UUID customerId,
                                                                @AuthenticatedUser CurrentUser user,
                                                                @RequestParam(required = false) ContextKind kind,
                                                                @RequestParam(required = false) String q,
                                                                @RequestParam(required = false) Integer limit) {
        return ApiResponse.ok(documents.documents(user, customerId, kind, q, limit));
    }
}
