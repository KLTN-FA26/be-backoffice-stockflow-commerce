package com.stockflow.chat.internal.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.chat.internal.domain.Audience;
import com.stockflow.chat.internal.domain.CardKind;
import com.stockflow.chat.internal.domain.ChatMessage;
import com.stockflow.chat.internal.domain.ChatMessageRepository;
import com.stockflow.chat.internal.domain.ChatMessageRepository.TagCount;
import com.stockflow.chat.internal.domain.Conversation;
import com.stockflow.chat.internal.domain.ConversationRepository;
import com.stockflow.chat.internal.domain.DealTag;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.invoicing.api.IssuedEInvoices;
import com.stockflow.order.api.SalesDeals;
import com.stockflow.payment.api.InstallmentProgress;
import com.stockflow.payment.api.InstallmentStanding;
import com.stockflow.payment.api.PaymentService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * A conversation's deals beside its thread (chat by deal, option A of 2026-12-05): the thread filter's chips with their
 * counts, and the dossier grouped per deal - its quote, order, contract, installments paid of all, shipments and
 * invoices, with the ids the screens link to. Read only; each fact from the module that owns it, all deals at once:
 * the order module's deals and their progress ({@code order :: api} {@link SalesDeals}), the installments
 * ({@code payment :: api}), the issued invoices ({@code invoicing :: api}) - one read per kind, never one per deal, and
 * no statement joins another module's schema.
 *
 * <p><b>Which deals.</b> Every deal with a message in the conversation, and - in a design project's conversation -
 * every deal of the project, so Sales can tag one no message names yet. The ones with messages first, the latest
 * first; then the others, the newest first.</p>
 *
 * <p><b>Who reads what.</b> The staff who may read the conversation, everything. The customer their own conversation,
 * with their portal's rules ({@link SalesDeals}): a deal they may not see is left out, and its messages count as
 * untagged for them, as the thread shows them; a quote never sent, a draft order or an unsent contract are left out of
 * the deals they see.</p>
 */
@Service
@Transactional(readOnly = true)
public class DealDossierService {

    /** The conversation's deals and counts. {@code total}: every message the reader sees ("all"). */
    public record ChatDealsView(UUID conversationId, long total, long untagged, Design design, List<Deal> deals) {
    }

    /** The design topic's chip: how many messages, the newest of them; null {@code lastSeq} for none. */
    public record Design(String key, long messageCount, Long lastSeq) {
    }

    /**
     * One deal and its dossier.
     *
     * @param lastSeq      its newest message here; null for none
     * @param order        null while there is none (or the customer may not see it yet)
     * @param installments null while the order has none (no signed contract)
     * @param shipping     null without an order
     * @param requests     the quote-request cards of the deal in this conversation, to jump to
     */
    public record Deal(String key, String label, long messageCount, Long lastSeq, Quote quote, Order order,
                       Contract contract, Installments installments, Shipping shipping, List<Invoice> invoices,
                       List<Request> requests) {
    }

    public record Quote(UUID id, String number, String status) {
    }

    public record Order(UUID id, String number, String status, BigDecimal total, String currency) {
    }

    public record Contract(UUID id, String number, String status) {
    }

    /**
     * The order's installments: how many are paid of how many (cancelled ones left out), the money, and the next one
     * due.
     */
    public record Installments(int paid, int total, BigDecimal paidAmount, BigDecimal totalAmount,
                               BigDecimal outstanding, LocalDate nextDueDate, BigDecimal nextDueAmount) {
    }

    /** The contract's delivery batches and the order's shipments, the first handed over first. */
    public record Shipping(int deliveryBatches, List<Shipment> shipments) {
    }

    public record Shipment(UUID id, String code, String status, Integer deliveryBatchSeq, Instant handedOverAt,
                           Instant outcomeAt) {
    }

    /** An issued invoice of the order. */
    public record Invoice(UUID id, String code, String symbol, Integer invoiceNumber, LocalDate issueDate,
                          BigDecimal grandTotal, String currency, String status) {
    }

    /** A quote-request card of the deal: the request and where its card is. */
    public record Request(UUID requestId, UUID messageId, long seq) {
    }

    private final ChatCallers callers;
    private final ChatAccess access;
    private final ConversationRepository conversations;
    private final ChatMessageRepository messages;
    private final SalesDeals salesDeals;
    private final PaymentService payments;
    private final IssuedEInvoices einvoices;
    private final ObjectMapper json;

    public DealDossierService(ChatCallers callers, ChatAccess access, ConversationRepository conversations,
                              ChatMessageRepository messages, SalesDeals salesDeals, PaymentService payments,
                              IssuedEInvoices einvoices, ObjectMapper json) {
        this.callers = callers;
        this.access = access;
        this.conversations = conversations;
        this.messages = messages;
        this.salesDeals = salesDeals;
        this.payments = payments;
        this.einvoices = einvoices;
        this.json = json;
    }

    /**
     * The deals of a conversation the staff caller may read.
     *
     * @throws BusinessException {@code CHAT_CONVERSATION_NOT_FOUND} for one they may not (role screens §C-C)
     */
    public ChatDealsView forStaff(CurrentUser user, UUID conversationId) {
        callers.staff(user);
        return deals(access.requireReadable(user, conversationId), false);
    }

    /**
     * The deals of the customer's own conversation.
     *
     * @throws BusinessException {@code CHAT_CONVERSATION_NOT_FOUND} for another customer's, as for none
     */
    public ChatDealsView forCustomer(CurrentUser user, UUID conversationId) {
        UUID customerId = callers.customer(user).customerId();
        Conversation c = conversations.findById(conversationId).filter(found -> found.customerId().equals(customerId))
                .orElseThrow(() -> new BusinessException(ErrorCode.CHAT_CONVERSATION_NOT_FOUND));
        return deals(c, true);
    }

    private ChatDealsView deals(Conversation c, boolean forCustomer) {
        List<TagCount> counts = messages.tagCounts(c.id(), forCustomer ? Audience.CUSTOMER : Audience.STAFF);
        List<SalesDeals.Deal> ofProject = c.projectId() == null ? List.of()
                : salesDeals.ofProject(c.customerId(), c.projectId());
        Set<UUID> keys = new LinkedHashSet<>();
        counts.stream().map(TagCount::tag).filter(t -> t != null && !t.design()).map(DealTag::dealKey)
                .forEach(keys::add);
        Map<UUID, SalesDeals.Deal> found = new HashMap<>();
        ofProject.forEach(d -> found.put(d.key(), d));
        Set<UUID> toRead = new LinkedHashSet<>(keys);
        toRead.removeAll(found.keySet());
        if (!toRead.isEmpty()) {
            salesDeals.ofDocuments(toRead).forEach(found::put);
        }
        Map<UUID, SalesDeals.Deal> shown = new LinkedHashMap<>();
        found.forEach((key, deal) -> {
            if (key.equals(deal.key()) && c.customerId().equals(deal.customerId())
                    && (!forCustomer || deal.seenByCustomer())) {
                shown.put(key, deal);
            }
        });

        long total = 0;
        long untagged = 0;
        long designCount = 0;
        Long designLast = null;
        Map<UUID, TagCount> perDeal = new HashMap<>();
        for (TagCount count : counts) {
            total += count.messages();
            DealTag tag = count.tag();
            if (tag != null && tag.design()) {
                designCount += count.messages();
                designLast = count.lastSeq();
            } else if (tag != null && shown.containsKey(tag.dealKey())) {
                perDeal.put(tag.dealKey(), count);
            } else {
                untagged += count.messages();
            }
        }

        List<UUID> orders = shown.values().stream()
                .filter(d -> d.orderId() != null && (!forCustomer || d.orderSeenByCustomer()))
                .map(SalesDeals.Deal::orderId).toList();
        Map<UUID, SalesDeals.Progress> progress = orders.isEmpty() ? Map.of()
                : salesDeals.progress(orders, forCustomer);
        Map<UUID, InstallmentProgress> paidOf = orders.isEmpty() ? Map.of() : payments.installmentProgress(orders);
        Map<UUID, InstallmentStanding> standings = orders.isEmpty() ? Map.of()
                : payments.installmentStandings(orders);
        Map<UUID, List<IssuedEInvoices.Card>> invoices = orders.isEmpty() ? Map.of()
                : einvoices.cardsOfOrders(orders);
        Map<UUID, List<Request>> requests = requestCards(c);

        List<Deal> rows = new ArrayList<>();
        for (SalesDeals.Deal deal : shown.values()) {
            TagCount count = perDeal.get(deal.key());
            boolean orderShown = deal.orderId() != null && (!forCustomer || deal.orderSeenByCustomer());
            ChatMessageView.Deal named = ChatDeals.view(deal, forCustomer);
            rows.add(new Deal(deal.key().toString(), named == null ? null : named.label(),
                    count == null ? 0 : count.messages(), count == null ? null : count.lastSeq(),
                    quote(deal, forCustomer), orderShown ? new Order(deal.orderId(), deal.orderNumber(),
                    deal.orderStatus(), deal.orderTotal(), deal.currency()) : null,
                    orderShown ? contract(progress.get(deal.orderId())) : null,
                    orderShown ? installments(paidOf.get(deal.orderId()), standings.get(deal.orderId())) : null,
                    orderShown ? shipping(progress.get(deal.orderId())) : null,
                    orderShown ? invoices.getOrDefault(deal.orderId(), List.of()).stream()
                            .map(DealDossierService::invoice).toList() : List.of(),
                    requests.getOrDefault(deal.key(), List.of())));
        }
        rows.sort(Comparator.comparing((Deal d) -> d.lastSeq() == null)
                .thenComparing(Comparator.comparing(Deal::lastSeq, Comparator.nullsLast(Comparator.reverseOrder())))
                .thenComparing(d -> createdAt(shown, d), Comparator.nullsLast(Comparator.reverseOrder())));
        return new ChatDealsView(c.id(), total, untagged, new Design(DealTag.DESIGN_KEY, designCount,
                designCount == 0 ? null : designLast), rows);
    }

    private static Instant createdAt(Map<UUID, SalesDeals.Deal> shown, Deal row) {
        SalesDeals.Deal deal = shown.get(UUID.fromString(row.key()));
        return deal == null ? null : deal.createdAt();
    }

    private static Quote quote(SalesDeals.Deal deal, boolean forCustomer) {
        if (deal.quoteId() == null || (forCustomer && !deal.quoteSeenByCustomer())) {
            return null;
        }
        // A quote being revised reads as the customer last saw it, as their portal names it (ProjectDossiers).
        String status = forCustomer && deal.quoteRevising() ? "CHANGES_REQUESTED" : deal.quoteStatus();
        return new Quote(deal.quoteId(), deal.quoteNumber(), status);
    }

    private static Contract contract(SalesDeals.Progress progress) {
        return progress == null || progress.contract() == null ? null : new Contract(progress.contract().id(),
                progress.contract().number(), progress.contract().status());
    }

    private static Installments installments(InstallmentProgress count, InstallmentStanding money) {
        if ((count == null || count.installmentsTotal() == 0) && (money == null || !money.opened())) {
            return null;
        }
        InstallmentProgress paid = count == null ? InstallmentProgress.EMPTY : count;
        return new Installments(paid.installmentsPaid(), paid.installmentsTotal(),
                money == null ? null : money.paid(), money == null ? null : money.total(),
                money == null ? null : money.outstanding(), paid.nextDueDate(), paid.nextDueAmount());
    }

    private static Shipping shipping(SalesDeals.Progress progress) {
        if (progress == null) {
            return new Shipping(0, List.of());
        }
        return new Shipping(progress.deliveryBatches(), progress.shipments().stream()
                .map(s -> new Shipment(s.id(), s.code(), s.status(), s.deliveryBatchSeq(), s.handedOverAt(),
                        s.outcomeAt())).toList());
    }

    private static Invoice invoice(IssuedEInvoices.Card card) {
        return new Invoice(card.id(), card.code(), card.symbol(), card.invoiceNumber(), card.issueDate(),
                card.grandTotal(), card.currency(), card.status());
    }

    /**
     * The quote-request cards of the conversation, by their deal's key: the request a deal began with, the card to
     * jump to. Only the deals the reader sees are looked up in it.
     */
    private Map<UUID, List<Request>> requestCards(Conversation c) {
        Map<UUID, List<Request>> found = new HashMap<>();
        for (ChatMessage card : messages.cardsIn(c.id(), CardKind.QUOTE_REQUEST)) {
            if (card.deal() == null || card.deal().design()) {
                continue;
            }
            UUID requestId = requestId(card);
            if (requestId != null) {
                found.computeIfAbsent(card.deal().dealKey(), k -> new ArrayList<>())
                        .add(new Request(requestId, card.id(), card.seq()));
            }
        }
        return found;
    }

    private UUID requestId(ChatMessage card) {
        try {
            String id = json.readTree(card.card().payloadJson()).path("requestId").asText(null);
            return id == null || id.isBlank() ? null : UUID.fromString(id);
        } catch (JsonProcessingException | IllegalArgumentException unreadable) {
            return null;
        }
    }
}
