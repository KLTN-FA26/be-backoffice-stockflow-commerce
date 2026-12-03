package com.stockflow.chat.internal.service;

import com.stockflow.chat.internal.domain.ContextKind;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.design.api.CustomerDesigns;
import com.stockflow.invoicing.api.IssuedEInvoices;
import com.stockflow.order.api.CustomerDocument;
import com.stockflow.order.api.CustomerDocuments;
import com.stockflow.product.api.CustomerSkus;
import com.stockflow.product.api.ProductService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Function;

/**
 * The documents Sales may attach to a conversation of a customer (CHAT-HOP-DONG D12.6, F17): candidates of all nine
 * context kinds - a catalogue product by name or code, and the customer's own SKUs, designs, design projects, quotes,
 * orders, contracts, production orders and issued e-invoices - each read through its own module's {@code api}. The
 * back office offered five kinds of the nine the backend accepts, with nothing to pick them from. Staff only; the
 * attaching itself still checks the document is the customer's (16 BR-02).
 */
@Service
@Transactional(readOnly = true)
public class ChatDocuments {

    /** How many candidates of each kind, when the caller does not say; never more than {@link #MAX}. */
    static final int DEFAULT = 20;
    static final int MAX = 50;

    /** A document that may be attached: its kind and id, its number or name, its own status and when it was made. */
    public record Candidate(ContextKind kind, UUID refId, String label, String status, Instant createdAt) {
    }

    private final ChatCallers callers;
    private final ChatAccess access;
    private final CustomerService customers;
    private final ProductService products;
    private final CustomerSkus customerSkus;
    private final CustomerDesigns designs;
    private final CustomerDocuments documents;
    private final IssuedEInvoices einvoices;

    public ChatDocuments(ChatCallers callers, ChatAccess access, CustomerService customers, ProductService products,
                         CustomerSkus customerSkus, CustomerDesigns designs, CustomerDocuments documents,
                         IssuedEInvoices einvoices) {
        this.callers = callers;
        this.access = access;
        this.customers = customers;
        this.products = products;
        this.customerSkus = customerSkus;
        this.designs = designs;
        this.documents = documents;
        this.einvoices = einvoices;
    }

    /**
     * Candidates of {@code kind} (every kind when null) whose number or name contains {@code q}, at most {@code limit}
     * of each kind. Only of a customer the caller may act for ({@link ChatAccess#requireCustomerReadable}).
     *
     * @throws BusinessException {@code CUSTOMER_NOT_FOUND}, for an unknown customer and for another salesperson's
     */
    public List<Candidate> documents(CurrentUser user, UUID customerId, ContextKind kind, String q, Integer limit) {
        callers.staff(user);
        access.requireCustomerReadable(user, customerId);
        if (customerId == null || customers.findById(customerId).isEmpty()) {
            throw new BusinessException(ErrorCode.CUSTOMER_NOT_FOUND);
        }
        int wanted = Math.max(1, Math.min(limit == null ? DEFAULT : limit, MAX));
        String needle = q == null || q.isBlank() ? null : q.strip();
        List<Candidate> found = new ArrayList<>();
        for (ContextKind each : kind == null ? List.of(ContextKind.values()) : List.of(kind)) {
            found.addAll(of(each, customerId, needle, wanted));
        }
        return found;
    }

    private List<Candidate> of(ContextKind kind, UUID customer, String q, int limit) {
        return switch (kind) {
            case PRODUCT -> products.searchProducts(q, limit).stream().map(p -> new Candidate(kind, p.productId(),
                    p.code() + " - " + p.name(), p.status() == null ? null : p.status().name(), p.createdAt()))
                    .toList();
            // A variant's context comes from its storefront page (kltn-docs 16, 13 chốt lại 2026-12-02); staff attach the
            // product, not one of its variants.
            case VARIANT -> List.of();
            case CUSTOMER_SKU -> customerSkus.customerSkus(customer, q, limit).stream().map(s -> new Candidate(kind,
                    s.id(), s.sku() + " - " + s.name(), s.status(), null)).toList();
            case DESIGN -> designs.recentDesigns(customer, MAX).stream().filter(d -> matches(d.name(), q))
                    .limit(limit).map(d -> new Candidate(kind, d.id(), d.name(), d.status(), d.changedAt())).toList();
            case DESIGN_PROJECT -> designs.recentProjects(customer, q, limit).stream().map(d -> new Candidate(kind,
                    d.id(), d.name(), d.status(), d.changedAt())).toList();
            case QUOTE -> numbered(kind, documents.recentQuotes(customer, MAX), q, limit);
            case ORDER -> numbered(kind, documents.recentOrders(customer, MAX), q, limit);
            case CONTRACT -> numbered(kind, documents.recentContracts(customer, MAX), q, limit);
            case PRODUCTION_ORDER -> numbered(kind, documents.recentProductionOrders(customer, MAX), q, limit);
            case EINVOICE -> einvoices.recentEInvoices(customer, q, limit).stream().map(e -> new Candidate(kind,
                    e.id(), e.code(), e.status(), null)).toList();
        };
    }

    private static List<Candidate> numbered(ContextKind kind, List<CustomerDocument> found, String q, int limit) {
        Function<CustomerDocument, Candidate> candidate = d -> new Candidate(kind, d.id(), d.number(), d.status(),
                d.createdAt());
        return found.stream().filter(d -> matches(d.number(), q)).limit(limit).map(candidate).toList();
    }

    private static boolean matches(String text, String q) {
        return q == null || (text != null && text.toLowerCase(Locale.ROOT).contains(q.toLowerCase(Locale.ROOT)));
    }
}
