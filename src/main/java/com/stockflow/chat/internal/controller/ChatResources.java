package com.stockflow.chat.internal.controller;

import com.stockflow.chat.internal.service.ChatCallers;

/** Permission resource codes owned by the chat module (V20261124000300). */
final class ChatResources {

    /**
     * Conversations: the customer (their own, on the portal: scope OWN), Sales, the Sales Manager and the administrator.
     * VIEW_PAGE and READ to see, CREATE to open one, UPDATE to write, read, claim, hand on and move it - each time only a
     * conversation the caller may read ({@code ChatAccess}: the customers they act for today, the open ones assigned
     * to them; every one with {@link #SUPERVISION} READ).
     */
    static final String CONVERSATIONS = ChatCallers.CONVERSATIONS;
    /**
     * Chat supervision (16 §2): READ reads every conversation (role screens §C-C) and the agents' report; UPDATE assigns
     * from the queue and takes escalations. Asked for by the service.
     */
    static final String SUPERVISION = ChatCallers.SUPERVISION;
    /** Saved replies (package 3). */
    static final String CANNED_RESPONSES = ChatCallers.CANNED_RESPONSES;
    /**
     * The managers' assignment board (sales-owner plan §10.4): declared by {@code customer}, which owns the board
     * (V20270128000140); the chat serves its conversation counts under the same permission.
     */
    static final String SALES_WORKLOAD = "sales-workload";

    private ChatResources() {
    }
}
