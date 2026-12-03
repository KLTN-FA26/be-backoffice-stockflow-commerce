package com.stockflow.chat.internal.controller;

import com.stockflow.chat.internal.controller.dto.ChatRequests;
import com.stockflow.chat.internal.domain.InternalRequestStatus;
import com.stockflow.chat.internal.service.InternalRequestView;
import com.stockflow.chat.internal.service.InternalRequests;
import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.AuthenticatedUser;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.RequiresPermission;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * The question's side of an internal question (CHAT-HOP-DONG D4): the person asked - an accountant, the warehouse
 * manager, production coordination, a colleague - reads and answers it here, without reading the conversation (16 §2,
 * BR-16). A question is shown to the person asked, the asker and a chat supervisor; anyone else gets
 * {@code 404 CHAT_INTERNAL_REQUEST_NOT_FOUND}, the answer for one that does not exist.
 */
@RestController
@RequestMapping("/api/v1/chat/internal-requests")
@Tag(name = "Sales chat (internal questions)")
class ChatInternalRequestController {

    private final InternalRequests requests;

    ChatInternalRequestController(InternalRequests requests) {
        this.requests = requests;
    }

    /** Which side of a question the caller lists. */
    enum Side {
        ASSIGNED,
        ASKED
    }

    @GetMapping
    @Operation(summary = "My internal questions: asked of me (side=ASSIGNED, the default) or asked by me (ASKED), of a "
            + "status or any, the newest first. The question only, never the conversation")
    @RequiresPermission(resource = ChatInternalRequestsResourceDeclaration.CODE, action = Action.READ)
    public ApiResponse<PageResponse<InternalRequestView>> mine(@AuthenticatedUser CurrentUser user,
            @RequestParam(defaultValue = "ASSIGNED") Side side,
            @RequestParam(required = false) InternalRequestStatus status,
            @RequestParam(defaultValue = "0") int page, @RequestParam(required = false) Integer size) {
        return ApiResponse.ok(requests.mine(user, side == Side.ASSIGNED, status, page, size));
    }

    @GetMapping("/{requestId}")
    @Operation(summary = "One internal question: for the person asked, the asker or a chat supervisor; else 404 "
            + "CHAT_INTERNAL_REQUEST_NOT_FOUND. canOpenConversation says whether the caller reads the conversation")
    @RequiresPermission(resource = ChatInternalRequestsResourceDeclaration.CODE, action = Action.READ)
    public ApiResponse<InternalRequestView> get(@PathVariable UUID requestId, @AuthenticatedUser CurrentUser user) {
        return ApiResponse.ok(requests.get(user, requestId));
    }

    @PostMapping("/{requestId}/answer")
    @Operation(summary = "Answer a question asked of me (1-4000 characters): posted into the conversation as my "
            + "internal note, the asker told, the conversation back to ACTIVE when no other question is open. 404; 409 "
            + "CHAT_INTERNAL_REQUEST_CLOSED; 409 CHAT_NOT_ASSIGNEE when it was not asked of me")
    @RequiresPermission(resource = ChatInternalRequestsResourceDeclaration.CODE, action = Action.UPDATE)
    public ApiResponse<InternalRequestView> answer(@PathVariable UUID requestId, @AuthenticatedUser CurrentUser user,
                                                   @RequestBody ChatRequests.AnswerInternal request) {
        return ApiResponse.ok(requests.answer(user, requestId, request.text()));
    }
}
