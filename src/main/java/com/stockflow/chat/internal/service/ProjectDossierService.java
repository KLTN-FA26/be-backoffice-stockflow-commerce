package com.stockflow.chat.internal.service;

import com.stockflow.chat.internal.domain.CardKind;
import com.stockflow.chat.internal.domain.ChatMessageRepository;
import com.stockflow.chat.internal.domain.ChatMessageRepository.CardLocation;
import com.stockflow.chat.internal.domain.ContextKind;
import com.stockflow.chat.internal.domain.ContextRef;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.design.api.QuoteRequests;
import com.stockflow.order.api.ProjectDossiers;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * A design project's dossier beside its conversation (design §7.4): its quote requests, its quotes - supplements too -
 * and the orders placed from them with their contracts and amendments, each with where its card is in the chat, so a
 * click leads to the card. Read only; each fact from the module that owns it ({@code design :: api} the requests,
 * {@code order :: api} the documents), the card locations in one statement per card kind.
 *
 * <p>Who reads it: the customer their own project's (the portal's rules: an unsent quote, a draft order or an unsent
 * contract is not there, {@link ProjectDossiers}); the staff a project of a customer they may read the conversations
 * of (16 BR-16, {@link ChatAccess#requireCustomerReadable}) - another salesperson's customer's project answers 404 as
 * one that does not exist.</p>
 */
@Service
@Transactional(readOnly = true)
public class ProjectDossierService {

    private final ChatCallers callers;
    private final ChatAccess access;
    private final ContextResolver contexts;
    private final QuoteRequests requests;
    private final ProjectDossiers dossiers;
    private final ChatMessageRepository messages;

    public ProjectDossierService(ChatCallers callers, ChatAccess access, ContextResolver contexts,
                                 QuoteRequests requests, ProjectDossiers dossiers, ChatMessageRepository messages) {
        this.callers = callers;
        this.access = access;
        this.contexts = contexts;
        this.requests = requests;
        this.dossiers = dossiers;
        this.messages = messages;
    }

    /** The project, as the dossier heads it. */
    public record Project(UUID id, String name, String status) {
    }

    /** A merge ask's state on a request; quote numbers only those the customer was sent. */
    public record Merge(String state, String quoteNumber, String intoQuoteNumber, String declineReason) {
    }

    /**
     * One quote request of the project.
     *
     * @param outcome     MERGED, CLOSED_BY_STAFF, QUOTED (a quote was drawn from it) or CLOSED once closed; null
     *                    while open - as its card says it (design §7.6, audit round 2 C4)
     * @param quoteId     the quote drawn from it, when the reader may see that quote (the customer: once it was sent);
     *                    else null
     * @param quoteNumber with {@code quoteId}
     */
    public record Request(UUID id, String status, String outcome, Merge merge, String deliveryAddressLabel,
                          int lineCount, int approvedCount, CardLocation card, UUID quoteId, String quoteNumber) {
    }

    /** One quote of the project, with its card. */
    public record Quote(ProjectDossiers.Quote quote, CardLocation card) {
    }

    /** One contract, with its card. */
    public record Contract(ProjectDossiers.Contract contract, CardLocation card) {
    }

    /** One order, its contract and the supplements that amended it. */
    public record Order(UUID id, String number, String status, java.math.BigDecimal total, String currency,
                        String quoteNumber, Contract contract, List<ProjectDossiers.Amendment> amendments) {
    }

    public record Dossier(Project project, List<Request> requests, List<Quote> quotes, List<Order> orders) {
    }

    /**
     * The staff's dossier of a project.
     *
     * @throws BusinessException {@code CHAT_CONTEXT_NOT_FOUND} for a project that does not exist, or of a customer the
     *                           caller may not read (BR-16)
     */
    public Dossier forStaff(CurrentUser user, UUID projectId) {
        callers.staff(user);
        ContextResolver.Resolved project = contexts.find(new ContextRef(ContextKind.DESIGN_PROJECT, projectId))
                .orElseThrow(() -> new BusinessException(ErrorCode.CHAT_CONTEXT_NOT_FOUND));
        try {
            access.requireCustomerReadable(user, project.customerId());
        } catch (BusinessException notTheirs) {
            throw new BusinessException(ErrorCode.CHAT_CONTEXT_NOT_FOUND);
        }
        return dossier(project, false);
    }

    /**
     * The customer's dossier of their own project.
     *
     * @throws BusinessException {@code CHAT_CONTEXT_NOT_FOUND} for a project that is not theirs (BR-02)
     */
    public Dossier forCustomer(CurrentUser user, UUID projectId) {
        UUID customerId = callers.customer(user).customerId();
        return dossier(contexts.requireOwnedBy(new ContextRef(ContextKind.DESIGN_PROJECT, projectId), customerId,
                true), true);
    }

    private Dossier dossier(ContextResolver.Resolved project, boolean forCustomer) {
        UUID customerId = project.customerId();
        List<QuoteRequests.ProjectRequest> asked = requests.ofProject(project.ref().id());
        ProjectDossiers.Dossier documents = dossiers.ofProject(project.ref().id(), forCustomer);
        Map<UUID, CardLocation> requestCards = messages.cardsNaming(customerId, CardKind.QUOTE_REQUEST, "requestId",
                asked.stream().map(QuoteRequests.ProjectRequest::id).toList());
        Map<UUID, CardLocation> quoteCards = messages.cardsNaming(customerId, CardKind.QUOTE, "quoteId",
                documents.quotes().stream().map(ProjectDossiers.Quote::id).toList());
        Map<UUID, CardLocation> contractCards = messages.cardsNaming(customerId, CardKind.CONTRACT, "contractId",
                documents.orders().stream().map(ProjectDossiers.Order::contract).filter(Objects::nonNull)
                        .map(ProjectDossiers.Contract::id).toList());
        Map<UUID, ProjectDossiers.Quote> visible = byRequestKey(documents.quotes());
        // A quote drawn from a request but not sent yet is not the customer's to see; the request still reads QUOTED,
        // as its card does, so the staff's list (one more read, only then) says whether one was drawn.
        boolean unseenDrawn = forCustomer && asked.stream().anyMatch(r -> "CLOSED".equals(r.status())
                && drawnFor(visible, r) == null);
        Map<UUID, ProjectDossiers.Quote> all = unseenDrawn
                ? byRequestKey(dossiers.ofProject(project.ref().id(), false).quotes()) : visible;
        List<Request> requestRows = asked.stream().map(r -> {
            ProjectDossiers.Quote drawn = drawnFor(visible, r);
            return new Request(r.id(), r.status(), outcome(r, drawnFor(all, r) != null), merge(r),
                    r.deliveryAddressLabel(), r.lines().size(), r.approvedCount(), requestCards.get(r.id()),
                    drawn == null ? null : drawn.id(), drawn == null ? null : drawn.number());
        }).toList();
        List<Quote> quoteRows = documents.quotes().stream().map(q -> new Quote(q, quoteCards.get(q.id()))).toList();
        List<Order> orderRows = documents.orders().stream().map(o -> new Order(o.id(), o.number(), o.status(),
                o.total(), o.currency(), o.quoteNumber(), o.contract() == null ? null
                : new Contract(o.contract(), contractCards.get(o.contract().id())), o.amendments())).toList();
        return new Dossier(new Project(project.ref().id(), project.label(), project.status()), requestRows, quoteRows,
                orderRows);
    }

    /** The standard quotes by their request key: the one drawn from a request is found by that request's key. */
    private static Map<UUID, ProjectDossiers.Quote> byRequestKey(List<ProjectDossiers.Quote> quotes) {
        Map<UUID, ProjectDossiers.Quote> found = new java.util.HashMap<>();
        quotes.stream().filter(q -> q.requestKey() != null && "STANDARD".equals(q.kind()))
                .forEach(q -> found.putIfAbsent(q.requestKey(), q));
        return found;
    }

    /**
     * The quote answering {@code request}: one drawn from a pricing request names the design request it was confirmed
     * from (quote rework 18/12); one drawn before carries the key the old direct path derived from the request.
     */
    private static ProjectDossiers.Quote drawnFor(Map<UUID, ProjectDossiers.Quote> byKey,
                                                  QuoteRequests.ProjectRequest request) {
        ProjectDossiers.Quote quote = byKey.get(request.id());
        return quote != null ? quote : byKey.get(legacyKeyOf(request.id()));
    }

    /** The request key a quote drawn straight from a design request was given before 18/12. */
    static UUID legacyKeyOf(UUID quoteRequestId) {
        return UUID.nameUUIDFromBytes(("quote-from-request:PROJECT:" + quoteRequestId)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static Merge merge(QuoteRequests.ProjectRequest request) {
        QuoteRequests.Merge m = request.merge();
        return m == null ? null : new Merge(m.state(), m.quoteSent() ? m.quoteNumber() : null,
                m.mergedIntoSent() ? m.mergedIntoQuoteNumber() : null, m.declineReason());
    }

    /**
     * As the request card says it (design §7.6): a request closed by drawing a quote from it ({@code quoted}, found by
     * the quote's request key) is QUOTED.
     */
    static String outcome(QuoteRequests.ProjectRequest request, boolean quoted) {
        if (request.merge() != null && "ABSORBED".equals(request.merge().state())) {
            return "MERGED";
        }
        if (!"CLOSED".equals(request.status())) {
            return null;
        }
        if (request.closeReason() != null) {
            return "CLOSED_BY_STAFF";
        }
        return quoted ? "QUOTED" : "CLOSED";
    }
}
