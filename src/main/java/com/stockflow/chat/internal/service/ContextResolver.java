package com.stockflow.chat.internal.service;

import com.stockflow.chat.internal.domain.ContextKind;
import com.stockflow.chat.internal.domain.ContextRef;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.design.api.CustomerDesigns;
import com.stockflow.invoicing.api.IssuedEInvoices;
import com.stockflow.order.api.CustomerDocument;
import com.stockflow.order.api.CustomerDocuments;
import com.stockflow.product.api.CustomerSkus;
import com.stockflow.product.api.ProductService;
import com.stockflow.product.api.ProductStatus;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * What a conversation may be about, kltn-docs 16 BR-02: a document is talked about only in its own customer's
 * conversations, and a customer names only what their portal shows them. Each document is read through the
 * {@code api} of the module that owns it; the chat stores the reference and nothing of the document.
 *
 * <p>One answer, {@code CHAT_CONTEXT_NOT_FOUND} (404), for a document that does not exist, one of another customer and
 * one the customer is not shown yet (a draft quote or contract): the chat must not be a way to learn which documents
 * exist. {@code tg_conversation_context_owner} refuses another customer's document again in the database.</p>
 */
@Component
public class ContextResolver {

    /** Drafts are the staff's working paper; the customer meets a quote or a contract once it is sent. */
    private static final Set<String> HIDDEN_FROM_CUSTOMER = Set.of("DRAFT", "PENDING_APPROVAL");

    /**
     * A document found.
     *
     * @param customerId        whose it is; null for a catalogue product, which is anyone's to ask about
     * @param label             its number or name, for the conversation page
     * @param status            its own status, as its module names it
     * @param projectId         the design project it belongs to, whose conversation its cards and the customer's
     *                          messages about it go to (design §7.0); null when it names none (a legacy quote, a
     *                          catalogue product, an invoice, whose order the caller asks about instead)
     * @param productId         the product of a PRODUCT or VARIANT context; null for any other document
     * @param sku               a VARIANT's SKU; null for any other document
     * @param slug              a VARIANT's storefront slug, for the customer's link to its page; null otherwise
     */
    public record Resolved(ContextRef ref, UUID customerId, String label, String status, UUID projectId,
                           UUID productId, String sku, String slug) {

        /** A document that names no project and is not a product or a variant. */
        public Resolved(ContextRef ref, UUID customerId, String label, String status) {
            this(ref, customerId, label, status, null, null, null, null);
        }

        /** A document of a design project (or of none, when {@code projectId} is null); not a product or a variant. */
        public Resolved(ContextRef ref, UUID customerId, String label, String status, UUID projectId) {
            this(ref, customerId, label, status, projectId, null, null, null);
        }

        /** A catalogue product or variant: anyone's to ask about, of no design project. */
        public Resolved(ContextRef ref, UUID customerId, String label, String status, UUID productId, String sku,
                        String slug) {
            this(ref, customerId, label, status, null, productId, sku, slug);
        }
    }

    private final ProductService products;
    private final CustomerSkus customerSkus;
    private final CustomerDesigns designs;
    private final CustomerDocuments documents;
    private final IssuedEInvoices einvoices;
    private final com.stockflow.product.api.ProductPublication variants;
    /** A variant's status as a chat chip shows it when it is not on the storefront. */
    private static final String UNLISTED = "UNLISTED";

    public ContextResolver(ProductService products, CustomerSkus customerSkus, CustomerDesigns designs,
                           CustomerDocuments documents, IssuedEInvoices einvoices,
                           com.stockflow.product.api.ProductPublication variants) {
        this.variants = variants;
        this.products = products;
        this.customerSkus = customerSkus;
        this.designs = designs;
        this.documents = documents;
        this.einvoices = einvoices;
    }

    /**
     * The document, when it is {@code customerId}'s to talk about (a catalogue product always is).
     *
     * @param byCustomer whether the customer names it (only what the portal shows them), rather than Sales
     * @throws BusinessException {@code CHAT_CONTEXT_NOT_FOUND} otherwise
     */
    public Resolved requireOwnedBy(ContextRef ref, UUID customerId, boolean byCustomer) {
        return find(ref, byCustomer)
                .filter(found -> found.customerId() == null || found.customerId().equals(customerId))
                .filter(found -> !byCustomer || visibleToCustomer(found))
                .orElseThrow(() -> new BusinessException(ErrorCode.CHAT_CONTEXT_NOT_FOUND));
    }

    /** The document whoever it belongs to, its status as the staff name it; empty when it does not exist. */
    public Optional<Resolved> find(ContextRef ref) {
        return find(ref, false);
    }

    /**
     * The document whoever it belongs to; empty when it does not exist.
     *
     * @param forCustomer its status as the customer's portal names it: a quote Sales are revising after the customer
     *                    asked for changes is {@code CHANGES_REQUESTED} to them, the quote they still have - not a
     *                    draft hidden from them, which would refuse their conversation about it and drop the link from
     *                    its chip
     */
    public Optional<Resolved> find(ContextRef ref, boolean forCustomer) {
        UUID id = ref.id();
        return switch (ref.kind()) {
            case PRODUCT -> products.findById(id).map(p -> new Resolved(ref, null, p.name(),
                    p.status() == null ? null : p.status().name(), id, null, null));
            case CUSTOMER_SKU -> customerSkus.findById(id).map(s -> new Resolved(ref, s.ownerCustomerId(),
                    s.sku(), s.status()));
            case DESIGN -> designs.design(id).map(d -> new Resolved(ref, d.customerId(), d.name(), d.status(),
                    d.projectId()));
            case DESIGN_PROJECT -> designs.project(id).map(d -> new Resolved(ref, d.customerId(), d.name(),
                    d.status(), d.id()));
            case QUOTE -> (forCustomer ? documents.quoteAsCustomerSees(id) : documents.quote(id))
                    .map(d -> resolved(ref, d));
            case ORDER -> documents.order(id).map(d -> resolved(ref, d));
            case CONTRACT -> documents.contract(id).map(d -> resolved(ref, d));
            case PRODUCTION_ORDER -> documents.productionOrder(id).map(d -> resolved(ref, d));
            case EINVOICE -> einvoices.find(id).map(e -> new Resolved(ref, e.customerId(), e.code(), e.status()));
            // Labelled by the variant's own name (it already starts with its product's); PUBLISHED while on the
            // storefront (13 BR-19), else UNLISTED. The product id and SKU let the back-office open the variant's page
            // (/products/{productId}/variants/{id}); the slug the customer's (/catalog/variants/{slug}).
            case VARIANT -> variants.variantCommerceOf(id).map(v -> new Resolved(ref, null,
                    variantLabel(products.findById(v.productId()).map(p -> p.name()).orElse(null), v.name()),
                    v.publishedAt() != null && "ACTIVE".equals(v.status())
                            && v.productStatus() == ProductStatus.PUBLISHED ? ProductStatus.PUBLISHED.name() : UNLISTED,
                    v.productId(), v.sku(), v.slug()));
        };
    }

    /**
     * The design project whose conversation {@code found} belongs in (design §7.0): its own, or - for an invoice, which
     * names none - its order's. Empty for a document of no project (a quote made before quotes named projects, a
     * catalogue product): the general conversation.
     */
    public Optional<UUID> projectOf(Resolved found) {
        if (found.projectId() != null) {
            return Optional.of(found.projectId());
        }
        if (found.ref().kind() == ContextKind.EINVOICE) {
            return einvoices.card(found.ref().id()).map(IssuedEInvoices.Card::orderId)
                    .flatMap(documents::order).map(CustomerDocument::projectId);
        }
        return Optional.empty();
    }

    /**
     * A variant's chip: its name, which the product module makes "product - variant"; "product · name" only when the
     * name does not start with the product's, so the product is never said twice.
     */
    static String variantLabel(String productName, String variantName) {
        if (productName == null || productName.isBlank()) {
            return variantName;
        }
        if (variantName == null || variantName.isBlank()) {
            return productName;
        }
        return variantName.strip().toLowerCase(java.util.Locale.ROOT)
                .startsWith(productName.strip().toLowerCase(java.util.Locale.ROOT))
                ? variantName : productName + " · " + variantName;
    }

    private static boolean visibleToCustomer(Resolved found) {
        if (found.ref().kind() == ContextKind.PRODUCT || found.ref().kind() == ContextKind.VARIANT) {
            return Objects.equals(found.status(), ProductStatus.PUBLISHED.name());
        }
        boolean staffPaper = found.ref().kind() == ContextKind.QUOTE || found.ref().kind() == ContextKind.CONTRACT
                || found.ref().kind() == ContextKind.PRODUCTION_ORDER;
        return !staffPaper || found.status() == null || !HIDDEN_FROM_CUSTOMER.contains(found.status());
    }

    private static Resolved resolved(ContextRef ref, CustomerDocument document) {
        return new Resolved(ref, document.customerId(), document.number(), document.status(), document.projectId());
    }
}
