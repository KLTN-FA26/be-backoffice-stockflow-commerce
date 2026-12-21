package com.stockflow.chat.internal.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stockflow.chat.internal.domain.Actor;
import com.stockflow.chat.internal.domain.CardKind;
import com.stockflow.chat.internal.domain.CardState;
import com.stockflow.chat.internal.domain.ChatMessage;
import com.stockflow.chat.internal.domain.ChatMessageRepository;
import com.stockflow.chat.internal.domain.ContextKind;
import com.stockflow.chat.internal.domain.ContextRef;
import com.stockflow.payment.api.VietQr;
import com.stockflow.contracts.EInvoiceIssued;
import com.stockflow.contracts.InstallmentDue;
import com.stockflow.contracts.OrderCancelled;
import com.stockflow.contracts.ProductionOrderStopped;
import com.stockflow.contracts.QuoteStatusChanged;
import com.stockflow.contracts.SalesContractStatusChanged;
import com.stockflow.contracts.SampleRoundChanged;
import com.stockflow.contracts.ShipmentStatusChanged;
import com.stockflow.design.api.QuoteRequests;
import com.stockflow.invoicing.api.IssuedEInvoices;
import com.stockflow.order.api.AfterSalesCards;
import com.stockflow.order.api.ContractCards;
import com.stockflow.order.api.ProductionProgressCards;
import com.stockflow.product.api.CustomerSkus;
import com.stockflow.order.api.QuoteCards;
import com.stockflow.order.api.SampleRoundCards;
import com.stockflow.payment.api.CompanyBankAccount;
import com.stockflow.payment.api.CustomerInstallments;
import com.stockflow.payment.api.PaymentService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The cards drawn from other modules' documents (kltn-docs 16 §3 Output): what each card shows, when it is posted, and
 * how it follows its document afterwards - "the card shows the result wherever the customer acted" (16 §4.5 step 12,
 * BR-03). Every fact on a card is read from the module that owns the document, through its {@code api}, when the card is
 * drawn; the events only say that something moved.
 *
 * <p><b>Redelivery.</b> Each method is called from an event listener that Spring Modulith redelivers until it completes,
 * so each is idempotent: a card for a document step already carded is refreshed, never posted twice (a quote's
 * revision, a sample round, an installment, an invoice, a shipment event each name their card).</p>
 *
 * <p><b>After-sales and progress cards</b> (CHAT-HOP-DONG D11): a cancellation request, a return request, a delivery
 * failure and a production order's progress each have <i>one card per document</i>, posted the first time it is heard
 * of and updated in place as it moves - never one card per event. They show, they never act (16 BR-03): the decision is
 * the order module's. A conversation opened for one starts no SLA clock ({@code asksSales = false}).</p>
 *
 * <p><b>Merged conversations</b> (D7): a card re-posted into the conversation its own was merged into leaves its old
 * copy SUPERSEDED with {@code payload.movedTo}; the lookups here skip such a copy, so the moved card is the one kept
 * in step.</p>
 *
 * <p><b>BR-06, BR-10, BR-11.</b> The quote request, sample approval and transfer cards are posted here by the system,
 * never typed: there is no endpoint that posts them from a person's text. The transfer details come from configuration
 * (the company's account) and the installment (amount, content), with a VietQR code drawn from them.</p>
 *
 * <p><b>Several listeners, one card.</b> A project's quote request card is drawn again by several events delivered at
 * the same moment, each on its own thread: a design approved publishes {@code DesignReviewed} and
 * {@code DesignProjectQuoteRequestReady} together, a quote drawn from the request publishes
 * {@code DesignProjectQuoteRequestClosed} beside {@code QuoteDrawnFromRequest} ({@link QuoteRequestAnswers}). That card
 * is therefore read and written under its conversation's row lock, in a transaction of its own
 * ({@link #refreshProjectCard}).</p>
 */
@Service
@Transactional
public class DocumentCards {

    private static final Logger log = LoggerFactory.getLogger(DocumentCards.class);
    private static final String VND = "VND";

    private final ChatCards cards;
    private final ChatMessageRepository messages;
    private final ContextResolver contexts;
    private final QuoteRequests quoteRequests;
    private final QuoteCards quotes;
    private final ContractCards contracts;
    private final SampleRoundCards samples;
    private final CustomerInstallments installments;
    private final PaymentService payments;
    private final IssuedEInvoices einvoices;
    private final AfterSalesCards afterSales;
    private final ProductionProgressCards progress;
    private final CustomerSkus customerSkus;
    private final ObjectMapper json;
    private final ConversationWriter writer;
    /** A transaction of its own, so what {@link #refreshProjectCard} reads under the lock was not read before it. */
    private final TransactionTemplate ownTransaction;

    public DocumentCards(ChatCards cards, ChatMessageRepository messages, ContextResolver contexts,
                         QuoteRequests quoteRequests, QuoteCards quotes, ContractCards contracts,
                         SampleRoundCards samples, CustomerInstallments installments, PaymentService payments,
                         IssuedEInvoices einvoices, AfterSalesCards afterSales, ProductionProgressCards progress,
                         CustomerSkus customerSkus, ObjectMapper json, ConversationWriter writer,
                         PlatformTransactionManager transactions) {
        this.writer = writer;
        this.ownTransaction = new TransactionTemplate(transactions);
        this.ownTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.afterSales = afterSales;
        this.progress = progress;
        this.customerSkus = customerSkus;
        this.cards = cards;
        this.messages = messages;
        this.contexts = contexts;
        this.quoteRequests = quoteRequests;
        this.quotes = quotes;
        this.contracts = contracts;
        this.samples = samples;
        this.installments = installments;
        this.payments = payments;
        this.einvoices = einvoices;
        this.json = json;
    }

    // ---- quote requests (16 §4.2 step 5, BR-11) ---------------------------------------------------------------------

    /**
     * A customer asked one quote over several designs of a project - approved, waiting for review or returned (12
     * BR-25): one card of several lines, "approved x/y". A quote is only ever asked per project: there is no card for
     * a single design's request (the owner's decision of 2026-12-01).
     */
    public void projectQuoteRequested(UUID requestId) {
        quoteRequests.projectRequest(requestId).ifPresent(request -> {
            ContextRef project = new ContextRef(ContextKind.DESIGN_PROJECT, request.projectId());
            Optional<ChatMessage> existing = card(project, CardKind.QUOTE_REQUEST, "requestId", requestId);
            if (existing.isPresent()) {
                // The customer changed the open request (other designs, cartons, day): the same card shows it.
                refreshProjectCard(requestId, existing.get().conversationId());
                return;
            }
            if (!owned(project, request.customerId())) {
                return;
            }
            cards.post(new ChatCards.NewCard(request.customerId(), project, List.of(), CardKind.QUOTE_REQUEST,
                    projectRequestPayload(request), "Yêu cầu báo giá cả dự án: " + request.projectName(), null, true));
        });
    }

    /** Sales closed a project's quote request: its card closes and says why, so the customer is not left waiting. */
    public void projectQuoteRequestClosed(UUID requestId) {
        projectQuoteRequestChanged(requestId);
    }

    /**
     * A project's quote request moved without being asked again - a design on it decided or submitted again, every
     * design on it approved, the request closed: its card shows it as it is now.
     */
    public void projectQuoteRequestChanged(UUID requestId) {
        quoteRequests.projectRequest(requestId).flatMap(request -> card(
                new ContextRef(ContextKind.DESIGN_PROJECT, request.projectId()), CardKind.QUOTE_REQUEST, "requestId",
                requestId)).ifPresent(card -> refreshProjectCard(requestId, card.conversationId()));
    }

    /**
     * The request's card, found in {@code conversationId}, drawn again from the request as it is now.
     *
     * <p>Several listeners do this to one card at the same moment (see the class). The card is a row with a version:
     * read before the conversation's lock and written after it, it was written back as it stood before the other
     * listener's commit and refused ({@code ObjectOptimisticLockingFailureException}), the event left incomplete until
     * a restart. Reading it again after the lock in the same transaction does not help - the persistence context hands
     * back the copy it already holds, of the card and of the request alike. So the caller only finds where the card
     * is, and the refresh runs in a transaction of its own that starts by locking that conversation
     * ({@link QuoteRequestAnswers#answerCard} does the same): the request and the card are read under the lock, the
     * later listener draws what the earlier one left and the request as it then is, and neither's write is lost or
     * refused. Nothing but that conversation is locked, and one conversation at a time.</p>
     *
     * <p>The caller's transaction must therefore hold no lock on that conversation and have written nothing the
     * refresh reads: it runs outside it, would wait for the caller's own lock for ever and would not see its writes.
     * The listeners only read before they come here.</p>
     *
     * <p>A merge may move the card to another conversation between the two steps (D7): it is then drawn there, once -
     * what {@code InternalRequests} does for a question a merge moved.</p>
     */
    private void refreshProjectCard(UUID requestId, UUID conversationId) {
        UUID movedTo = ownTransaction.execute(status -> refreshUnderLock(requestId, conversationId));
        if (movedTo != null) {
            ownTransaction.execute(status -> refreshUnderLock(requestId, movedTo));
        }
    }

    /**
     * {@link #refreshProjectCard} in its transaction.
     *
     * @return null once done; the conversation the card is in now when that is not {@code conversationId}
     */
    private UUID refreshUnderLock(UUID requestId, UUID conversationId) {
        writer.lock(conversationId);
        Optional<QuoteRequests.ProjectRequest> found = quoteRequests.projectRequest(requestId);
        if (found.isEmpty()) {
            return null;
        }
        QuoteRequests.ProjectRequest request = found.get();
        Optional<ChatMessage> located = card(new ContextRef(ContextKind.DESIGN_PROJECT, request.projectId()),
                CardKind.QUOTE_REQUEST, "requestId", requestId);
        if (located.isEmpty()) {
            return null;
        }
        ChatMessage card = located.get();
        if (!card.conversationId().equals(conversationId)) {
            return card.conversationId();
        }
        if (card.card().state() == CardState.SUPERSEDED) {
            return null;
        }
        JsonNode payload = keepQuote(card, projectRequestPayload(request));
        CardState state = card.card().state() == CardState.OPEN && "CLOSED".equals(request.status())
                ? CardState.CLOSED : null;
        cards.update(card.id(), state, payload, Actor.system(), null, null);
        return null;
    }

    private ObjectNode projectRequestPayload(QuoteRequests.ProjectRequest request) {
        ObjectNode payload = json.createObjectNode();
        payload.put("scope", "PROJECT");
        payload.put("requestId", request.id().toString());
        payload.put("projectId", request.projectId().toString());
        payload.put("projectName", request.projectName());
        payload.put("status", request.status());
        payload.putPOJO("desiredDeliveryDate", request.desiredDeliveryDate());
        if (!request.desiredDeliveryDates().isEmpty()) {
            // Plan 2 of 2026-12-04, section C: "the customer wants N deliveries: ..." - left out when they did not.
            payload.putPOJO("desiredDeliveryDates", request.desiredDeliveryDates());
        }
        payload.putPOJO("requestedAt", request.requestedAt());
        payload.set("lines", json.valueToTree(request.lines()));
        // "Approved x/y": Sales quote it once every line is approved (12 BR-25.2).
        payload.put("approvedCount", request.approvedCount());
        payload.put("lineCount", request.lines().size());
        if (request.closeReason() != null) {
            payload.put("closeReason", request.closeReason());
        }
        payload.put("deliveryAddressLabel", request.deliveryAddressLabel());
        QuoteRequests.Merge merge = request.merge();
        if (merge != null) {
            // Design §7.6: "merged into QT-..." / declined with Sales' reason, read from the request's own row. A quote
            // number the customer never saw (never sent) is not shown: the card is the customer's too.
            ObjectNode node = payload.putObject("merge");
            node.put("state", merge.state());
            // Audit B3: the quote the ask names - where Sales absorb or decline it (/admin/quotes/{quoteId}). An id only:
            // its number stays hidden until the customer was sent the quote.
            node.put("quoteId", merge.quoteId() == null ? null : merge.quoteId().toString());
            node.put("quoteNumber", merge.quoteSent() ? merge.quoteNumber() : null);
            node.put("intoQuoteNumber", merge.mergedIntoSent() ? merge.mergedIntoQuoteNumber() : null);
            node.put("declineReason", merge.declineReason());
            node.putPOJO("decidedAt", merge.decidedAt());
        } else {
            payload.putNull("merge");
        }
        payload.put("outcome", outcomeOf(request));
        return payload;
    }

    /**
     * How a closed request ended, for the card's last line (design §7.6): MERGED into a quote, CLOSED_BY_STAFF with a
     * reason, otherwise CLOSED - QUOTED once the card names the quote drawn from it ({@link #keepQuote}); null while
     * open.
     */
    private static String outcomeOf(QuoteRequests.ProjectRequest request) {
        if (request.merge() != null && "ABSORBED".equals(request.merge().state())) {
            return "MERGED";
        }
        if (!"CLOSED".equals(request.status())) {
            return null;
        }
        return request.closeReason() != null ? "CLOSED_BY_STAFF" : "CLOSED";
    }

    /**
     * A design moved (decided, submitted again): the card of each open quote request naming it - one per delivery
     * address of its project (flow audit 2026-12-03 §3) - shows its line as it is now - approved with its SKU, or back
     * to draft with the reason - and "approved x/y" with it (12 BR-25, B40: the card follows the design).
     */
    public void designChanged(UUID designId) {
        quoteRequests.openProjectRequestsOf(designId).forEach(this::projectQuoteRequestChanged);
    }

    // ---- quotes (16 §4.3 step 7) ------------------------------------------------------------------------------------

    /**
     * A quote moved. Sent: a new card for this revision, the earlier ones superseded. Otherwise every card of the quote
     * shows where it stands - accepted, sent back, converted, expired, cancelled - wherever the customer acted.
     */
    public void quoteChanged(QuoteStatusChanged event) {
        Optional<QuoteCards.Card> found = quotes.quote(event.quoteId());
        if (found.isEmpty()) {
            return;
        }
        QuoteCards.Card quote = found.get();
        ContextRef ref = new ContextRef(ContextKind.QUOTE, quote.id());
        JsonNode payload = quotePayload(quote);
        if ("SENT".equals(event.toStatus())) {
            Optional<ChatMessage> sameRevision = messages.cardsAbout(ref, CardKind.QUOTE).stream()
                    .filter(c -> !moved(c))
                    .filter(c -> cards.readPayload(c.card().payloadJson()).path("revision").asInt()
                            == event.revision()).findFirst();
            if (sameRevision.isPresent()) {
                cards.update(sameRevision.get().id(), null, payload, Actor.system(), null, null);
                return;
            }
            if (!owned(ref, quote.customerId())) {
                return;
            }
            UUID posted = cards.post(new ChatCards.NewCard(quote.customerId(), ref, List.of(), CardKind.QUOTE,
                    payload, "Báo giá " + quote.number(), event.changedBy(), false)).messageId();
            cards.supersede(ref, CardKind.QUOTE, posted);
            return;
        }
        CardState state = switch (event.toStatus()) {
            case "ACCEPTED", "CHANGES_REQUESTED", "CONVERTED" -> CardState.ACTED;
            case "EXPIRED" -> CardState.EXPIRED;
            case "CANCELLED" -> CardState.CANCELLED;
            default -> null;
        };
        Actor actor = cards.actorOf(event.changedBy());
        // The quote ended (cancelled, expired): an earlier revision's card ends with it. The customer who asked for
        // changes holds revision N's card while Sales write N+1; cancelling N+1 before sending it left that card
        // "changes requested" for good. It takes the end state on its own payload - never the unsent draft's terms.
        boolean ended = state == CardState.CANCELLED || state == CardState.EXPIRED;
        // Flow audit 2026-12-03 §5.3: Sales took the sent quote back. The card of the revision sent keeps its offer and
        // says Sales are revising it, with their reason, so the customer does not answer it (QUOTE_BEING_REVISED).
        boolean withdrawn = "SENT".equals(event.fromStatus()) && "DRAFT".equals(event.toStatus());
        for (ChatMessage card : messages.cardsAbout(ref, CardKind.QUOTE)) {
            if (card.card().state() == CardState.SUPERSEDED) {
                continue;
            }
            JsonNode old = cards.readPayload(card.card().payloadJson());
            boolean latest = old.path("revision").asInt() == quote.revision();
            String detail = "{\"quoteStatus\":\"" + event.toStatus() + "\"}";
            if (latest) {
                cards.update(card.id(), state, payload, actor, null, detail);
            } else if (ended && old instanceof ObjectNode kept) {
                ObjectNode endedPayload = kept.deepCopy();
                endedPayload.put("status", event.toStatus());
                cards.update(card.id(), state, endedPayload, actor, null, detail);
            } else if (withdrawn && old instanceof ObjectNode kept) {
                ObjectNode revising = kept.deepCopy();
                revising.put("status", event.toStatus());
                revising.put("revising", true);
                revising.put("revisionCause", quote.revisionCause());
                revising.put("revisionNote", quote.revisionNote());
                cards.update(card.id(), null, revising, actor, null, detail);
            } else {
                cards.update(card.id(), null, null, actor, null, detail);
            }
        }
    }

    // ---- contracts (16 §4.3 step 8) ---------------------------------------------------------------------------------

    /**
     * Sent: the contract's card with its document and installments; signed or cancelled: the card shows it. Sent or
     * cancelled, the card of the quote the order came from is redrawn too: sending the contract is when the customer
     * may open the order (17 §5.2), cancelling it puts the order back to a draft they may not, and the quote card links
     * to the order only while they can - the quote itself did not move, so {@link #quoteChanged} is not called.
     */
    public void contractChanged(SalesContractStatusChanged event) {
        // DRAFT: the customer asked for changes and the order went back to a draft they may not open.
        if ("SENT".equals(event.status()) || "CANCELLED".equals(event.status()) || "DRAFT".equals(event.status())) {
            quoteOfOrderChanged(event.orderId());
        }
        Optional<ContractCards.Card> found = contracts.contract(event.orderId(), event.contractId());
        if (found.isEmpty()) {
            return;
        }
        ContractCards.Card contract = found.get();
        ContextRef ref = new ContextRef(ContextKind.CONTRACT, contract.id());
        JsonNode payload = contractPayload(contract);
        // A copy a merge moved keeps its payload and its link to the moved card; the moved card is the one kept in step.
        List<ChatMessage> existing = messages.cardsAbout(ref, CardKind.CONTRACT).stream().filter(c -> !moved(c))
                .toList();
        if ("SENT".equals(event.status())) {
            if (existing.stream().anyMatch(c -> c.card().state() == CardState.OPEN)) {
                existing.forEach(c -> cards.update(c.id(), null, payload, Actor.system(), null, null));
                return;
            }
            if (owned(ref, event.customerId())) {
                cards.post(new ChatCards.NewCard(event.customerId(), ref,
                        List.of(new ContextRef(ContextKind.ORDER, contract.orderId())), CardKind.CONTRACT, payload,
                        "Hợp đồng " + contract.number(), event.changedBy(), false));
            }
            return;
        }
        CardState state = switch (event.status()) {
            case "SIGNED" -> CardState.ACTED;
            case "CANCELLED" -> CardState.CANCELLED;
            // WF-05 Q-6: a contract liquidated - its order delivered nothing - is closed like a completed one.
            case "COMPLETED", "LIQUIDATED" -> CardState.CLOSED;
            default -> null;
        };
        existing.stream().filter(c -> c.card().state() != CardState.SUPERSEDED).forEach(c -> cards.update(c.id(),
                state, payload, Actor.system(), null, null));
    }

    /**
     * A supplementary quote amended the order (flow audit 2026-12-03 §6.4): the cards of its contract show it was
     * revised by that supplement ({@code amendedBy}, design §7.6) and the figures as they are now; their state follows
     * the contract's own events ({@link #contractChanged}).
     */
    public void orderAmended(com.stockflow.contracts.OrderAmended event) {
        if (event.contractId() == null) {
            return;
        }
        contracts.contract(event.orderId(), event.contractId()).ifPresent(contract -> {
            JsonNode payload = contractPayload(contract);
            messages.cardsAbout(new ContextRef(ContextKind.CONTRACT, contract.id()), CardKind.CONTRACT).stream()
                    .filter(c -> c.card().state() != CardState.SUPERSEDED)
                    .forEach(c -> cards.update(c.id(), null, payload, Actor.system(), null, null));
        });
    }

    /** The latest revision's quote card shows the converted order as the customer may now see it; its state stays. */
    private void quoteOfOrderChanged(UUID orderId) {
        quotes.quoteOfOrder(orderId).ifPresent(quote -> {
            JsonNode payload = quotePayload(quote);
            for (ChatMessage card : messages.cardsAbout(new ContextRef(ContextKind.QUOTE, quote.id()), CardKind.QUOTE)) {
                if (card.card().state() != CardState.SUPERSEDED && cards.readPayload(card.card().payloadJson())
                        .path("revision").asInt() == quote.revision()) {
                    cards.update(card.id(), null, payload, Actor.system(), null, null);
                }
            }
        });
    }

    // ---- transfer details (16 §4.4, BR-06) --------------------------------------------------------------------------

    /**
     * An installment fell due: its transfer details, by the system, once per installment. Falling due again - WF-05
     * BE-04: a carrier's return or a later delivery moved the date an installment after delivery counts from, and
     * payment re-dated it ({@code Installment.redate}) - posts no second card: the one posted shows the new due date
     * and amount, as after a receipt ({@link #paymentsChanged}). Before, it kept the first date.
     */
    public void installmentDue(InstallmentDue event) {
        Optional<CustomerInstallments.Transfer> found = installments.transfer(event.installmentId());
        if (found.isEmpty() || found.get().outstanding().signum() <= 0) {
            return;
        }
        CustomerInstallments.Transfer transfer = found.get();
        ContextRef ref = new ContextRef(ContextKind.CONTRACT, transfer.contractId());
        if (!owned(ref, transfer.customerId())) {
            return;
        }
        if (card(ref, CardKind.PAYMENT_INFO, "installmentId", transfer.installmentId()).isPresent()) {
            paymentsChanged(transfer.customerId());
            return;
        }
        cards.post(new ChatCards.NewCard(transfer.customerId(), ref,
                List.of(new ContextRef(ContextKind.ORDER, transfer.orderId())), CardKind.PAYMENT_INFO,
                transferPayload(transfer, false), "Thông tin chuyển khoản " + transfer.transferReference(), null,
                false));
    }

    /**
     * The customer paid, a receipt was voided, or the order was cancelled: their transfer cards show what is left -
     * paid in full, the card is done; cancelled with its order, the card is too, its VietQR gone. A card done because
     * the installment was paid opens again when a void leaves it owing (15 BR-13): the customer was told it was paid,
     * and is told it is not any more, with the transfer details and the code. Superseded, cancelled or closed cards
     * stay as they are.
     */
    public void paymentsChanged(UUID customerId) {
        for (ChatMessage card : messages.cardsOf(customerId,
                EnumSet.of(CardKind.PAYMENT_INFO, CardKind.PAYMENT_REMINDER),
                EnumSet.of(CardState.OPEN, CardState.ACTED))) {
            JsonNode old = cards.readPayload(card.card().payloadJson());
            installments.transfer(uuid(old, "installmentId")).ifPresent(transfer -> {
                CardState state = switch (transfer.status()) {
                    case "PAID" -> CardState.ACTED;
                    case "CANCELLED" -> CardState.CANCELLED;
                    default -> CardState.OPEN;
                };
                ObjectNode payload = transferPayload(transfer, old.path("reminder").asBoolean());
                // Nothing changed: no update, so no conversation lock - a customer's paid cards are walked on every
                // receipt, and most of them stay as they were.
                if (state == card.card().state() && sameAsStored(payload, old)) {
                    return;
                }
                cards.update(card.id(), state, payload, Actor.system(), null, null);
            });
        }
    }

    /** Whether {@code payload}, once stored, reads as {@code stored}: compared as text, the way the card keeps it. */
    private boolean sameAsStored(ObjectNode payload, JsonNode stored) {
        try {
            // The project the card was posted with is the chat's own addition (ChatCards#post), kept on every update.
            JsonNode mine = stored;
            if (!payload.has("projectId") && stored instanceof ObjectNode object && object.has("projectId")) {
                ObjectNode without = object.deepCopy();
                without.remove(List.of("projectId", "projectName"));
                mine = without;
            }
            return cards.readPayload(json.writeValueAsString(payload)).equals(mine);
        } catch (com.fasterxml.jackson.core.JsonProcessingException unwritable) {
            return false;
        }
    }

    /**
     * The transfer card's data: the company's account from configuration, never typed (BR-06), what the installment
     * still owes, the content accounting matches it by, and the VietQR payload - when the bank's BIN is configured.
     */
    public ObjectNode transferPayload(CustomerInstallments.Transfer transfer, boolean reminder) {
        ObjectNode payload = json.createObjectNode();
        payload.put("installmentId", transfer.installmentId().toString());
        payload.put("contractId", transfer.contractId().toString());
        payload.put("contractNumber", transfer.contractNumber());
        payload.put("orderId", transfer.orderId().toString());
        payload.put("orderNumber", transfer.orderNumber());
        payload.put("seq", transfer.seq());
        payload.put("name", transfer.name());
        payload.put("amount", transfer.outstanding());
        payload.put("installmentAmount", transfer.amount());
        payload.put("currency", transfer.currency());
        payload.putPOJO("dueDate", transfer.dueDate());
        payload.put("overdue", transfer.overdue());
        payload.put("status", transfer.status());
        payload.put("transferContent", transfer.transferReference());
        payload.put("reminder", reminder);
        Optional<CompanyBankAccount> account = payments.companyBankAccount();
        if (account.isPresent()) {
            CompanyBankAccount bank = account.get();
            ObjectNode node = payload.putObject("bank");
            node.put("bankName", bank.bankName());
            node.put("bankBin", bank.bankBin());
            node.put("accountNumber", bank.accountNumber());
            node.put("accountName", bank.accountName());
            // The order page's transfer instructions draw the same code (R5-9); nothing to scan for an installment
            // paid or cancelled.
            payload.put("vietQr", VietQr.forInstallment(bank, transfer.outstanding(), transfer.currency(),
                    transfer.status(), transfer.transferReference()));
        } else {
            payload.putNull("bank");
            payload.putNull("vietQr");
        }
        return payload;
    }

    // ---- print samples (16 §4.5, BR-10) -----------------------------------------------------------------------------

    /**
     * A round waits for the customer: its approval card, posted by the system (never by Sales), the earlier ones
     * superseded. Photos added or some SKUs answered: the card shows them and stays open. Every SKU answered: the card
     * shows the result and is acted on.
     */
    public void sampleRoundChanged(SampleRoundChanged event) {
        Optional<SampleRoundCards.Card> found = samples.round(event.roundId());
        if (found.isEmpty()) {
            return;
        }
        SampleRoundCards.Card round = found.get();
        ContextRef ref = new ContextRef(ContextKind.PRODUCTION_ORDER, round.productionOrderId());
        JsonNode payload = samplePayload(round);
        Optional<ChatMessage> existing = card(ref, CardKind.SAMPLE_APPROVAL, "roundId", round.roundId());
        if (existing.isPresent()) {
            CardState state = "WAITING".equals(round.status()) ? null : CardState.ACTED;
            cards.update(existing.get().id(), existing.get().card().state() == CardState.OPEN ? state : null, payload,
                    cards.actorOf(null), null, "{\"round\":\"" + round.status() + "\"}");
            return;
        }
        if (!"WAITING".equals(round.status()) || !owned(ref, round.customerId())) {
            return;
        }
        UUID posted = cards.post(new ChatCards.NewCard(round.customerId(), ref,
                List.of(new ContextRef(ContextKind.ORDER, round.salesOrderId())), CardKind.SAMPLE_APPROVAL, payload,
                "Duyệt mẫu in vòng " + round.roundNo() + " - " + round.productionOrderCode(), null, false)).messageId();
        cards.supersede(ref, CardKind.SAMPLE_APPROVAL, posted);
    }

    /** A production order stopped: its open approval cards are closed - nothing is left to approve. */
    public void productionOrderStopped(ProductionOrderStopped event) {
        ContextRef ref = new ContextRef(ContextKind.PRODUCTION_ORDER, event.productionOrderId());
        CardState state = "CANCELLED".equals(event.outcome()) ? CardState.CANCELLED : CardState.CLOSED;
        messages.cardsAbout(ref, CardKind.SAMPLE_APPROVAL).stream().filter(c -> c.card().state() == CardState.OPEN)
                .forEach(c -> cards.update(c.id(), state, null, Actor.system(), null, null));
    }

    // ---- invoices and order status (16 §4.6 step 15) ----------------------------------------------------------------

    /** An e-invoice was issued: its card, to view and download - the chat issues and changes no invoice. */
    public void einvoiceIssued(EInvoiceIssued event) {
        Optional<IssuedEInvoices.Card> found = einvoices.card(event.einvoiceId());
        if (found.isEmpty()) {
            return;
        }
        IssuedEInvoices.Card invoice = found.get();
        ContextRef ref = new ContextRef(ContextKind.EINVOICE, invoice.id());
        if (!messages.cardsAbout(ref, CardKind.INVOICE).isEmpty() || !owned(ref, invoice.customerId())) {
            return;
        }
        ObjectNode payload = json.valueToTree(invoice);
        payload.remove("customerId");
        ObjectNode files = payload.putObject("files");
        String base = "/api/v1/einvoices/me/" + invoice.id() + "/files/";
        files.put("XML", invoice.hasXml() ? base + "XML" : null);
        files.put("PDF", invoice.hasPdf() ? base + "PDF" : null);
        cards.post(new ChatCards.NewCard(invoice.customerId(), ref,
                List.of(new ContextRef(ContextKind.ORDER, invoice.orderId())), CardKind.INVOICE, payload,
                "Hoá đơn " + (invoice.symbol() == null ? "" : invoice.symbol() + " ") + Optional.ofNullable(
                        invoice.invoiceNumber()).map(String::valueOf).orElse(invoice.code()), null, false));
    }

    /**
     * A shipment was handed over, delivered or not delivered: a short card, the order's earlier one superseded. A
     * delivery with exceptions (P5) posts none here: the customer's card for it is "Giao thiếu N thùng" (P7, from
     * {@code ShipmentDeliveredWithExceptions}), and a status card the chat does not know would read raw.
     */
    public void shipmentChanged(ShipmentStatusChanged event) {
        if (event.customerId() == null || event.orderId() == null
                || !List.of("HANDED_OVER", "DELIVERED", "DELIVERY_FAILED").contains(event.status())) {
            return;
        }
        ContextRef ref = new ContextRef(ContextKind.ORDER, event.orderId());
        String eventKey = event.eventId() != null ? event.eventId().toString()
                : event.shipmentId() + "@" + event.status();
        boolean told = messages.cardsAbout(ref, CardKind.ORDER_STATUS).stream()
                .anyMatch(c -> eventKey.equals(cards.readPayload(c.card().payloadJson()).path("eventKey").asText()));
        if (told || !owned(ref, event.customerId())) {
            return;
        }
        ObjectNode payload = json.createObjectNode();
        payload.put("eventKey", eventKey);
        payload.put("orderId", event.orderId().toString());
        payload.put("orderNumber", event.orderNumber());
        payload.put("shipmentId", event.shipmentId() == null ? null : event.shipmentId().toString());
        payload.put("shipmentCode", event.shipmentCode());
        payload.put("status", event.status());
        payload.put("failureReasonCode", event.failureReasonCode());
        payload.put("packageCount", event.packageCount());
        payload.putPOJO("occurredAt", event.occurredAt());
        UUID posted = cards.post(new ChatCards.NewCard(event.customerId(), ref, List.of(), CardKind.ORDER_STATUS,
                payload, "Đơn " + event.orderNumber() + ": " + event.status(), null, false)).messageId();
        cards.supersede(ref, CardKind.ORDER_STATUS, posted);
    }

    // ---- after-sales and progress (CHAT-HOP-DONG D11) ----------------------------------------------------------------

    /**
     * D11.1: a cancellation request was asked or decided - its card, posted the first time, then kept in step: PENDING
     * open, APPROVED acted, REJECTED closed, EXPIRED expired.
     */
    public void cancellationChanged(UUID requestId) {
        afterSales.cancellation(requestId).ifPresent(request -> {
            ObjectNode payload = json.createObjectNode();
            payload.put("requestId", request.requestId().toString());
            payload.put("orderId", request.orderId().toString());
            payload.put("orderNumber", request.orderNumber());
            payload.put("status", request.status());
            payload.put("reasonCode", request.reasonCode());
            payload.putPOJO("requestedAt", request.requestedAt());
            payload.putPOJO("decidedAt", request.decidedAt());
            payload.put("decisionNote", request.decisionNote());
            payload.put("retainedAmount", request.retainedAmount());
            payload.put("currency", request.currency());
            CardState state = switch (request.status()) {
                case "APPROVED" -> CardState.ACTED;
                case "REJECTED" -> CardState.CLOSED;
                case "EXPIRED" -> CardState.EXPIRED;
                default -> CardState.OPEN;
            };
            documentCard(new ContextRef(ContextKind.ORDER, request.orderId()), List.of(),
                    CardKind.CANCELLATION_REQUEST, "requestId", request.requestId(), request.customerId(), payload,
                    state, "Yêu cầu huỷ đơn " + request.orderNumber());
        });
    }

    /**
     * D11.1 extra: an order cancelled with no cancellation-request card (Sales cancelled it directly) is told in chat as
     * an ORDER_STATUS card, once ({@code eventKey} {@code {orderId}@CANCELLED}).
     */
    public void orderCancelledDirectly(OrderCancelled event) {
        if (event.customerId() == null || event.orderId() == null) {
            return;
        }
        ContextRef ref = new ContextRef(ContextKind.ORDER, event.orderId());
        messages.lockCard(CardKind.ORDER_STATUS, event.orderId());
        if (!messages.cardsAbout(ref, CardKind.CANCELLATION_REQUEST).isEmpty()) {
            return;
        }
        String eventKey = event.orderId() + "@CANCELLED";
        boolean told = messages.cardsAbout(ref, CardKind.ORDER_STATUS).stream()
                .anyMatch(c -> eventKey.equals(cards.readPayload(c.card().payloadJson()).path("eventKey").asText()));
        if (told || !owned(ref, event.customerId())) {
            return;
        }
        ObjectNode payload = json.createObjectNode();
        payload.put("eventKey", eventKey);
        payload.put("orderId", event.orderId().toString());
        payload.put("orderNumber", event.orderNumber());
        payload.put("status", "CANCELLED");
        payload.put("reasonCode", event.reasonCode());
        payload.putPOJO("occurredAt", event.cancelledAt());
        UUID posted = cards.post(new ChatCards.NewCard(event.customerId(), ref, List.of(), CardKind.ORDER_STATUS,
                payload, "Đơn " + event.orderNumber() + ": CANCELLED", null, false)).messageId();
        cards.supersede(ref, CardKind.ORDER_STATUS, posted);
    }

    /**
     * D11.2: a return request moved (asked, approved, rejected, received, awaiting its refund, resolved, closed) - its
     * card: open until resolved (acted), rejected (closed), cancelled or expired (cancelled).
     */
    public void returnChanged(UUID returnRequestId) {
        afterSales.returnRequest(returnRequestId).ifPresent(request -> {
            ObjectNode payload = json.createObjectNode();
            payload.put("returnRequestId", request.returnRequestId().toString());
            payload.put("rmaNumber", request.rmaNumber());
            payload.put("orderId", request.orderId().toString());
            payload.put("orderNumber", request.orderNumber());
            payload.put("status", request.status());
            payload.putPOJO("returnDeadline", request.returnDeadline());
            var lines = payload.putArray("lines");
            // The lines' product names in one read, not one per line.
            var named = customerSkus.findAll(request.lines().stream().map(AfterSalesCards.ReturnLine::sku)
                    .collect(java.util.stream.Collectors.toSet()));
            for (AfterSalesCards.ReturnLine line : request.lines()) {
                ObjectNode row = lines.addObject();
                row.put("sku", line.sku());
                row.put("productName", named.containsKey(line.sku()) ? named.get(line.sku()).name() : null);
                row.put("requestedQuantity", line.requestedQuantity());
                if (line.approvedQuantity() == null) {
                    row.putNull("approvedQuantity");
                } else {
                    row.put("approvedQuantity", line.approvedQuantity());
                }
            }
            payload.put("refundedAmount", request.refundedAmount());
            payload.put("currency", request.currency());
            payload.putPOJO("updatedAt", request.updatedAt());
            CardState state = switch (request.status()) {
                case "RESOLVED" -> CardState.ACTED;
                case "REJECTED" -> CardState.CLOSED;
                case "CANCELLED", "EXPIRED" -> CardState.CANCELLED;
                default -> CardState.OPEN;
            };
            documentCard(new ContextRef(ContextKind.ORDER, request.orderId()), List.of(), CardKind.RETURN_REQUEST,
                    "returnRequestId", request.returnRequestId(), request.customerId(), payload, state,
                    "Yêu cầu trả hàng " + request.rmaNumber());
        });
    }

    /**
     * P7b (17 §4.16): a "Giao thiếu N thùng" card drawn up or moved - its card in the customer's conversation, the
     * customer's view of it (no LPN, incident, internal note or staff), information only - Sales choose and carry it out
     * (GT-43): open while it waits for Sales, acted once carried out, cancelled when superseded or expired.
     */
    public void shortfallChanged(UUID cardId) {
        afterSales.shortfall(cardId).ifPresent(card -> {
            ObjectNode payload = json.valueToTree(card);
            payload.remove("chosenBy");
            payload.remove("executedBy");
            CardState state = switch (card.status()) {
                case "EXECUTED" -> CardState.ACTED;
                case "SUPERSEDED", "EXPIRED" -> CardState.CANCELLED;
                default -> CardState.OPEN;
            };
            documentCard(new ContextRef(ContextKind.ORDER, card.orderId()), List.of(), CardKind.DELIVERY_SHORTFALL,
                    "cardId", card.cardId(), card.customerId(), payload, state,
                    "Giao thiếu " + card.missingCartons() + " thùng: đơn " + card.orderNumber());
        });
    }

    /**
     * D11.3: a delivery failure case opened or moved - its card: open while waiting or being delivered again, acted once
     * delivered again, cancelled when what was not delivered was cancelled. No internal note, no carton list.
     */
    public void deliveryFailureChanged(UUID caseId) {
        afterSales.deliveryFailure(caseId).ifPresent(failure -> {
            ObjectNode payload = json.createObjectNode();
            payload.put("caseId", failure.caseId().toString());
            payload.put("orderId", failure.orderId().toString());
            payload.put("orderNumber", failure.orderNumber());
            payload.put("shipmentId", failure.shipmentId() == null ? null : failure.shipmentId().toString());
            payload.put("shipmentCode", failure.shipmentCode());
            // P7a: the batch, the direction decided and the last day to answer - never the fault or the basis.
            if (failure.deliveryBatchSeq() == null) {
                payload.putNull("deliveryBatchSeq");
            } else {
                payload.put("deliveryBatchSeq", failure.deliveryBatchSeq());
            }
            payload.put("decision", failure.decision());
            payload.put("replyDueOn", failure.replyDueOn() == null ? null : failure.replyDueOn().toString());
            payload.put("status", failure.status());
            payload.put("reasonCode", failure.reasonCode());
            payload.put("redeliveryMode", failure.redeliveryMode());
            if (failure.travelsWithBatchSeq() == null) {
                payload.putNull("travelsWithBatchSeq");
            } else {
                payload.put("travelsWithBatchSeq", failure.travelsWithBatchSeq());
            }
            payload.put("feeGross", failure.feeGross());
            payload.put("currency", failure.currency());
            payload.put("redeliveredShipmentId", failure.redeliveredShipmentId() == null ? null
                    : failure.redeliveredShipmentId().toString());
            payload.putNull("redeliveredShipmentCode");
            payload.putPOJO("updatedAt", failure.updatedAt());
            // Audit D3: goods still on their way back (a redelivery waits for them), and when Sales decide by.
            payload.put("awaitingReceipt", failure.awaitingReceipt());
            payload.putPOJO("dueAt", failure.dueAt());
            CardState state = switch (failure.status()) {
                case "REDELIVERED" -> CardState.ACTED;
                case "AWAITING_CUSTOMER" -> CardState.OPEN;
                case "CANCELLED" -> CardState.CANCELLED;
                default -> CardState.OPEN;
            };
            documentCard(new ContextRef(ContextKind.ORDER, failure.orderId()), List.of(), CardKind.DELIVERY_FAILURE,
                    "caseId", failure.caseId(), failure.customerId(), payload, state,
                    "Giao không thành công: đơn " + failure.orderNumber());
        });
    }

    /**
     * D11.4 [OWNER] O9: a production order's progress - sent, sample rounds, approved, delayed, goods received,
     * stopped - on one card about the production order: acted once everything arrived, closed when stopped. Customer-safe
     * milestones only: no producer, no cost (17 BR-36).
     */
    public void productionProgressChanged(UUID productionOrderId) {
        if (productionOrderId == null) {
            return;
        }
        progress.card(productionOrderId).ifPresent(production -> {
            ObjectNode payload = json.createObjectNode();
            payload.put("productionOrderId", production.productionOrderId().toString());
            payload.put("productionOrderCode", production.productionOrderCode());
            payload.put("orderId", production.orderId().toString());
            payload.put("orderNumber", production.orderNumber());
            if (production.batchSeq() == null) {
                payload.putNull("batchSeq");
            } else {
                payload.put("batchSeq", production.batchSeq());
            }
            payload.put("stage", production.stage());
            payload.putPOJO("expectedCompletionDate", production.expectedCompletionDate());
            payload.put("cartonsOrdered", production.cartonsOrdered());
            payload.put("cartonsReceived", production.cartonsReceived());
            payload.putPOJO("updatedAt", production.updatedAt());
            CardState state = switch (production.stage()) {
                case "ARRIVED" -> CardState.ACTED;
                case "STOPPED" -> CardState.CLOSED;
                default -> CardState.OPEN;
            };
            documentCard(new ContextRef(ContextKind.PRODUCTION_ORDER, production.productionOrderId()),
                    List.of(new ContextRef(ContextKind.ORDER, production.orderId())), CardKind.PRODUCTION_PROGRESS,
                    "productionOrderId", production.productionOrderId(), production.customerId(), payload, state,
                    "Tiến độ in đợt " + (production.batchSeq() == null ? "" : production.batchSeq()) + " đơn "
                            + production.orderNumber());
        });
    }

    /**
     * One card per document (D11): the card of {@code kind} about {@code about} naming {@code id} in {@code field} is
     * updated in place - its state only while it is still OPEN, a decided card keeps its end - or posted the first time,
     * already in its state. A redelivered event finds the same card and the same payload: nothing changes.
     */
    private void documentCard(ContextRef about, List<ContextRef> related, CardKind kind, String field, UUID id,
                              UUID customerId, ObjectNode payload, CardState state, String fallbackText) {
        // Two events about one document at once (two listeners) would both find no card and post two.
        messages.lockCard(kind, id);
        Optional<ChatMessage> existing = card(about, kind, field, id);
        if (existing.isPresent()) {
            ChatMessage card = existing.get();
            CardState next = card.card().state() == CardState.OPEN && state != CardState.OPEN ? state : null;
            if (next == null && card.card().state() == CardState.OPEN && sameAsStored(payload,
                    cards.readPayload(card.card().payloadJson()))) {
                return;
            }
            cards.update(card.id(), next, payload, Actor.system(), null, null);
            return;
        }
        if (!owned(about, customerId)) {
            return;
        }
        UUID posted = cards.post(new ChatCards.NewCard(customerId, about, related, kind, payload, fallbackText, null,
                false)).messageId();
        if (state != CardState.OPEN) {
            cards.update(posted, state, null, Actor.system(), null, null);
        }
    }

    // ---- payloads ---------------------------------------------------------------------------------------------------

    public ObjectNode quotePayload(QuoteCards.Card quote) {
        ObjectNode payload = json.valueToTree(quote);
        payload.remove("customerId");
        payload.remove("sentBy");
        payload.put("quoteId", quote.id().toString());
        payload.put("currency", VND);
        return payload;
    }

    private ObjectNode contractPayload(ContractCards.Card contract) {
        ObjectNode payload = json.valueToTree(contract);
        payload.put("contractId", contract.id().toString());
        payload.put("documentPath", "/api/v1/orders/me/" + contract.orderId() + "/contract/document");
        return payload;
    }

    /**
     * The sample approval card's payload: the round with its SKUs grouped - each with its photos and videos, answer and
     * note (D137) - and the path the customer's page asks a photo's link at.
     */
    ObjectNode samplePayload(SampleRoundCards.Card round) {
        ObjectNode payload = json.valueToTree(round);
        payload.remove("customerId");
        payload.put("mediaPath", "/api/v1/customer/production-samples/" + round.roundId() + "/media/{mediaId}/view-url");
        return payload;
    }

    /**
     * A refreshed request payload keeps the pricing request confirmed from it and the quote drawn up from it, which the
     * design module's request does not carry.
     */
    private JsonNode keepQuote(ChatMessage card, ObjectNode fresh) {
        JsonNode old = cards.readPayload(card.card().payloadJson());
        if (old.hasNonNull("pricingRequestId")) {
            fresh.set("pricingRequestId", old.get("pricingRequestId"));
            fresh.set("pricingRequestNumber", old.get("pricingRequestNumber"));
            if ("CLOSED".equals(fresh.path("outcome").asText(null))) {
                fresh.put("outcome", "QUOTED");
            }
        }
        if (old.hasNonNull("quoteId")) {
            fresh.set("quoteId", old.get("quoteId"));
            fresh.set("quoteNumber", old.get("quoteNumber"));
            if ("CLOSED".equals(fresh.path("outcome").asText(null))) {
                fresh.put("outcome", "QUOTED");
            }
        }
        return fresh;
    }

    /**
     * The card of {@code kind} about {@code ref} whose payload names {@code value} in {@code field} - not a copy a merge
     * moved elsewhere (SUPERSEDED with {@code movedTo}, D7): the moved card is the one kept in step.
     */
    private Optional<ChatMessage> card(ContextRef ref, CardKind kind, String field, UUID value) {
        return messages.cardsAbout(ref, kind).stream()
                .filter(c -> !moved(c))
                .filter(c -> value.toString().equals(cards.readPayload(c.card().payloadJson()).path(field).asText()))
                .findFirst();
    }

    /** A copy a merge re-posted elsewhere (D7): SUPERSEDED, its payload naming the card it went to ({@code movedTo}). */
    private boolean moved(ChatMessage card) {
        return card.card().state() == CardState.SUPERSEDED
                && cards.readPayload(card.card().payloadJson()).hasNonNull("movedTo");
    }

    /**
     * Whether the document is the customer's (BR-02), checked before posting: an event about a document that is not -
     * which would be a bug upstream - is logged and dropped rather than retried for ever.
     */
    private boolean owned(ContextRef ref, UUID customerId) {
        boolean owned = customerId != null && contexts.find(ref)
                .filter(found -> found.customerId() == null || found.customerId().equals(customerId)).isPresent();
        if (!owned) {
            log.warn("No card for {} {}: not a document of customer {}", ref.kind(), ref.id(), customerId);
        }
        return owned;
    }

    private static UUID uuid(JsonNode payload, String field) {
        String value = payload.path(field).asText(null);
        return value == null || value.isBlank() ? null : UUID.fromString(value);
    }
}
