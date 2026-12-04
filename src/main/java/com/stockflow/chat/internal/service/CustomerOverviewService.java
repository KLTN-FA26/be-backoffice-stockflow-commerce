package com.stockflow.chat.internal.service;

import com.stockflow.chat.internal.domain.Actor;
import com.stockflow.chat.internal.domain.ConversationRepository;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.CustomerSummary;
import com.stockflow.design.api.CustomerDesigns;
import com.stockflow.order.api.CustomerDocument;
import com.stockflow.order.api.CustomerDocuments;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.payment.api.CustomerInstallments;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/**
 * The customer panel beside a conversation (kltn-docs 16 §4.1 step 3, §7 "18 Customer Information"): the profile and
 * the recent orders, quotes, contracts, production orders, open instalments, designs and conversations - each through
 * the {@code api} of the module that owns it, a handful of statements in all. Staff only.
 *
 * <p>The panel is shown only for a customer the caller may act for today, or to a chat supervisor
 * ({@link ChatAccess#requireCustomerReadable}); the conversations in it only when the caller may read them ({@link ChatAccess#scopeOf}, role screens §C-C) - the panel is no side door into
 * another salesperson's conversations.</p>
 */
@Service
@Transactional(readOnly = true)
public class CustomerOverviewService {

    /** How many of each kind of document the panel shows; the full lists are each module's own pages. */
    private static final int RECENT = 10;

    private final ChatCallers callers;
    private final ChatAccess access;
    private final CustomerService customers;
    private final CustomerDocuments documents;
    private final CustomerInstallments installments;
    private final CustomerDesigns designs;
    private final ConversationRepository conversations;
    private final ChatViews views;
    private final com.stockflow.customer.api.CustomerLegalProfiles legalProfiles;

    public CustomerOverviewService(ChatCallers callers, ChatAccess access, CustomerService customers,
                                   CustomerDocuments documents, CustomerInstallments installments,
                                   CustomerDesigns designs, ConversationRepository conversations, ChatViews views,
                                   com.stockflow.customer.api.CustomerLegalProfiles legalProfiles) {
        this.legalProfiles = legalProfiles;
        this.callers = callers;
        this.access = access;
        this.customers = customers;
        this.documents = documents;
        this.installments = installments;
        this.designs = designs;
        this.conversations = conversations;
        this.views = views;
    }

    public ChatCustomerOverview overview(CurrentUser user, UUID customerId) {
        Actor staff = callers.staff(user);
        // The review of 2026-12-03: another salesperson's customer answers as an unknown one.
        access.requireCustomerReadable(user, customerId);
        CustomerSummary customer = customers.findById(customerId)
                .orElseThrow(() -> new BusinessException(ErrorCode.CUSTOMER_NOT_FOUND));
        return new ChatCustomerOverview(customer.customerId(), customer.code(), customer.fullName(), customer.email(),
                customer.phone(), customer.status(), documents.recentOrders(customerId, RECENT),
                documents.recentQuotes(customerId, RECENT), documents.recentContracts(customerId, RECENT),
                documents.recentProductionOrders(customerId, RECENT), installments.openOf(customerId, RECENT),
                designs.recentDesigns(customerId, RECENT),
                views.rows(conversations.ofCustomer(customerId, null, access.scopeOf(user), 0, 5).items(),
                        user.userId(), staff), customer.taxCode(),
                legalProfiles.legalProfile(customerId).map(p -> p.representativeName()).orElse(null),
                installments.standing(customerId), openOrders(customerId));
    }

    /** How many orders the panel reads to find the open ones among (D13). */
    private static final int OPEN_SCAN = 50;

    /** The customer's orders that have not ended (D13): neither terminal nor completed. */
    private List<CustomerDocument> openOrders(UUID customerId) {
        return documents.recentOrders(customerId, OPEN_SCAN).stream().filter(order -> {
            try {
                OrderStatus status = OrderStatus.valueOf(order.status());
                return !status.isTerminal() && status != OrderStatus.COMPLETED;
            } catch (IllegalArgumentException | NullPointerException unknown) {
                return false;
            }
        }).toList();
    }
}
