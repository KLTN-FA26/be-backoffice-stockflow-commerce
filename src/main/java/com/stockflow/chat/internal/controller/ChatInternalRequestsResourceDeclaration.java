package com.stockflow.chat.internal.controller;

import com.stockflow.chat.internal.service.InternalRequests;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.PermissionResource;

/**
 * Catalog declaration of {@code chat-internal-requests} (V20270210000300, CHAT-HOP-DONG D4): reading and answering the
 * internal questions asked of oneself, on their own page ({@link ChatInternalRequestController}), without reading any
 * conversation. UPDATE is also what makes someone askable. Held by Sales Staff, the Sales Manager, the administrator,
 * the accountant, the warehouse manager and production coordination; never by a customer or warehouse staff.
 */
@PermissionResource(code = ChatInternalRequestsResourceDeclaration.CODE, group = "Sales chat",
        label = "Internal questions", route = "/chat/requests", apiPath = "/api/v1/chat/internal-requests",
        actions = {Action.VIEW_PAGE, Action.READ, Action.UPDATE})
final class ChatInternalRequestsResourceDeclaration {

    static final String CODE = InternalRequests.RESOURCE;

    private ChatInternalRequestsResourceDeclaration() { }
}
