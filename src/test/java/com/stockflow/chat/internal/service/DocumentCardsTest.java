package com.stockflow.chat.internal.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.stockflow.chat.api.PostedCard;
import com.stockflow.chat.internal.domain.Actor;
import com.stockflow.chat.internal.domain.CardKind;
import com.stockflow.chat.internal.domain.CardState;
import com.stockflow.chat.internal.domain.ChatMessage;
import com.stockflow.chat.internal.domain.ChatMessageRepository;
import com.stockflow.chat.internal.domain.ContextKind;
import com.stockflow.chat.internal.domain.ContextRef;
import com.stockflow.chat.internal.domain.MessageKind;
import com.stockflow.chat.internal.domain.SenderType;
import com.stockflow.chat.internal.domain.Visibility;
import com.stockflow.contracts.EInvoiceIssued;
import com.stockflow.contracts.QuoteStatusChanged;
import com.stockflow.contracts.SalesContractStatusChanged;
import com.stockflow.design.api.QuoteRequests;
import com.stockflow.invoicing.api.IssuedEInvoices;
import com.stockflow.order.api.ContractCards;
import com.stockflow.order.api.QuoteCards;
import com.stockflow.order.api.SampleRoundCards;
import com.stockflow.payment.api.CompanyBankAccount;
import com.stockflow.payment.api.CustomerInstallments;
import com.stockflow.payment.api.PaymentService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The cards with no action of their own - the contract (16 §4.3 step 8) and the invoice (§4.6 step 15) - follow their
 * documents. The chat's own writing ({@link ChatCards}) and the documents' modules are stood in for. Routing, which
 * this class tested when it followed the document's Sales, is {@link SalesRouterTest}'s since the Sales owner
 * (2026-11-28).
 */
class DocumentCardsTest {

    private final ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule());
    private final ChatCards cards = mock(ChatCards.class);
    private final ChatMessageRepository messages = mock(ChatMessageRepository.class);
    private final ContextResolver contexts = mock(ContextResolver.class);
    private final ContractCards contracts = mock(ContractCards.class);
    private final IssuedEInvoices einvoices = mock(IssuedEInvoices.class);
    private final QuoteRequests quoteRequests = mock(QuoteRequests.class);
    private final CustomerInstallments installments = mock(CustomerInstallments.class);
    private final PaymentService payments = mock(PaymentService.class);
    private final QuoteCards quotes = mock(QuoteCards.class);
    private final com.stockflow.order.api.AfterSalesCards afterSales = mock(com.stockflow.order.api.AfterSalesCards.class);
    private final com.stockflow.order.api.ProductionProgressCards progress =
            mock(com.stockflow.order.api.ProductionProgressCards.class);
    private final com.stockflow.product.api.CustomerSkus customerSkus =
            mock(com.stockflow.product.api.CustomerSkus.class);
    private DocumentCards documents;

    private final UUID customer = UUID.randomUUID();
    private final UUID order = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        documents = new DocumentCards(cards, messages, contexts, quoteRequests, quotes,
                contracts, mock(SampleRoundCards.class), installments, payments, einvoices, afterSales, progress,
                customerSkus, json, mock(ConversationWriter.class),
                // A project request's card is refreshed in a transaction of its own: here it simply runs.
                mock(org.springframework.transaction.PlatformTransactionManager.class));
        when(contexts.find(any())).thenAnswer(call -> Optional.of(new ContextResolver.Resolved(call.getArgument(0),
                customer, "X", "ANY")));
        when(cards.post(any())).thenReturn(new PostedCard(UUID.randomUUID(), UUID.randomUUID(), 1));
        when(cards.readPayload(any())).thenAnswer(call -> json.readTree((String) call.getArgument(0)));
    }

    @Test
    @DisplayName("CONTRACT: sent - a card with its document and installments; signed - the card shows it, ACTED")
    void contractCard() {
        UUID contract = UUID.randomUUID();
        when(contracts.contract(order, contract)).thenReturn(Optional.of(new ContractCards.Card(contract,
                "HD-1", order, "SO-1", "SENT", new BigDecimal("1000"), "VND", 2,
                List.of(new ContractCards.Installment(1, "Dot 1", "ON_SIGNING", new BigDecimal("300"), null, 7, null)),
                Instant.now(), null, null, 1)));
        documents.contractChanged(new SalesContractStatusChanged(contract, "HD-1", order, "SO-1", customer, "SENT",
                UUID.randomUUID(), Instant.now()));
        ArgumentCaptor<ChatCards.NewCard> posted = ArgumentCaptor.forClass(ChatCards.NewCard.class);
        verify(cards).post(posted.capture());
        assertThat(posted.getValue().kind()).isEqualTo(CardKind.CONTRACT);
        assertThat(posted.getValue().about()).isEqualTo(new ContextRef(ContextKind.CONTRACT, contract));
        assertThat(posted.getValue().related()).containsExactly(new ContextRef(ContextKind.ORDER, order));
        assertThat(posted.getValue().payload().path("documentPath").asText())
                .isEqualTo("/api/v1/orders/me/" + order + "/contract/document");
        assertThat(posted.getValue().payload().path("paymentPlan").get(0).path("milestone").asText())
                .isEqualTo("ON_SIGNING");

        ChatMessage card = card(CardKind.CONTRACT, "{\"contractId\":\"" + contract + "\"}");
        when(messages.cardsAbout(new ContextRef(ContextKind.CONTRACT, contract), CardKind.CONTRACT))
                .thenReturn(List.of(card));
        documents.contractChanged(new SalesContractStatusChanged(contract, "HD-1", order, "SO-1", customer, "SIGNED",
                UUID.randomUUID(), Instant.now()));
        verify(cards).update(eq(card.id()), eq(CardState.ACTED), any(), eq(Actor.system()), isNull(), isNull());
    }

    @Test
    @DisplayName("INVOICE: issued - a card with number, symbol, totals and the customer's file links; once")
    void invoiceCard() {
        UUID invoice = UUID.randomUUID();
        when(einvoices.card(invoice)).thenReturn(Optional.of(new IssuedEInvoices.Card(invoice, customer, "INV-1",
                "ISSUED", order, "SO-1", "1", "C26TAA", 123, LocalDate.of(2026, 11, 13), "VND",
                new BigDecimal("1000"), new BigDecimal("80"), new BigDecimal("1080"), true, true)));
        EInvoiceIssued issued = new EInvoiceIssued(invoice, "INV-1", order, "SO-1", null, customer, Instant.now());
        documents.einvoiceIssued(issued);
        ArgumentCaptor<ChatCards.NewCard> posted = ArgumentCaptor.forClass(ChatCards.NewCard.class);
        verify(cards).post(posted.capture());
        assertThat(posted.getValue().kind()).isEqualTo(CardKind.INVOICE);
        assertThat(posted.getValue().payload().path("symbol").asText()).isEqualTo("C26TAA");
        assertThat(posted.getValue().payload().path("grandTotal").decimalValue()).isEqualByComparingTo("1080");
        assertThat(posted.getValue().payload().path("files").path("PDF").asText())
                .isEqualTo("/api/v1/einvoices/me/" + invoice + "/files/PDF");
        assertThat(posted.getValue().payload().has("customerId")).isFalse();
        assertThat(posted.getValue().sentBy()).as("the system's card").isNull();

        when(messages.cardsAbout(new ContextRef(ContextKind.EINVOICE, invoice), CardKind.INVOICE))
                .thenReturn(List.of(card(CardKind.INVOICE, "{}")));
        documents.einvoiceIssued(issued);
        verify(cards).post(any());
    }

    @Test
    @DisplayName("QUOTE_REQUEST of a project: a changed open request refreshes its card; closed by Sales, the card closes")
    void projectQuoteRequestCard() {
        UUID request = UUID.randomUUID();
        UUID project = UUID.randomUUID();
        QuoteRequests.ProjectLine line = new QuoteRequests.ProjectLine(UUID.randomUUID(), "Ly 12oz", "APPROVED",
                "SKU-1", 30);
        when(quoteRequests.projectRequest(request)).thenReturn(Optional.of(new QuoteRequests.ProjectRequest(request,
                project, "Du an A", customer, LocalDate.of(2026, 12, 1), Instant.now(), "OPEN", List.of(line))));
        ChatMessage card = card(CardKind.QUOTE_REQUEST, "{\"requestId\":\"" + request + "\"}");
        when(messages.cardsAbout(new ContextRef(ContextKind.DESIGN_PROJECT, project), CardKind.QUOTE_REQUEST))
                .thenReturn(List.of(card));

        documents.projectQuoteRequested(request);
        verify(cards, never()).post(any());
        verify(cards).update(eq(card.id()), isNull(), any(), eq(Actor.system()), isNull(), isNull());

        when(quoteRequests.projectRequest(request)).thenReturn(Optional.of(new QuoteRequests.ProjectRequest(request,
                project, "Du an A", customer, LocalDate.of(2026, 12, 1), Instant.now(), "CLOSED", List.of(line))));
        documents.projectQuoteRequestClosed(request);
        verify(cards).update(eq(card.id()), eq(CardState.CLOSED), any(), eq(Actor.system()), isNull(), isNull());
    }

    @Test
    @DisplayName("BR-02: a document that is not the customer's gets no card")
    void notTheCustomersDocument() {
        UUID invoice = UUID.randomUUID();
        when(einvoices.card(invoice)).thenReturn(Optional.of(new IssuedEInvoices.Card(invoice, customer, "INV-2",
                "ISSUED", order, "SO-1", "1", "C26TAA", 1, LocalDate.now(), "VND", BigDecimal.ONE, BigDecimal.ZERO,
                BigDecimal.ONE, false, false)));
        when(contexts.find(any())).thenAnswer(call -> Optional.of(new ContextResolver.Resolved(call.getArgument(0),
                UUID.randomUUID(), "X", "ANY")));
        documents.einvoiceIssued(new EInvoiceIssued(invoice, "INV-2", order, "SO-1", null, customer, Instant.now()));
        verify(cards, never()).post(any());
    }

    private CustomerInstallments.Transfer transfer(UUID installment, String status, String outstanding) {
        return new CustomerInstallments.Transfer(installment, customer, UUID.randomUUID(), "HD-1", order, "SO-1", 1,
                "Đặt cọc khi ký", new BigDecimal("22680000"), new BigDecimal(outstanding), "VND",
                LocalDate.of(2026, 11, 23), status, false, "HD-1 DOT1");
    }

    private ChatMessage cardIn(CardState state, UUID installment) {
        ChatMessage open = card(CardKind.PAYMENT_INFO, "{\"installmentId\":\"" + installment + "\",\"reminder\":false}");
        return new ChatMessage(open.id(), open.conversationId(), open.seq(), open.kind(), open.visibility(),
                open.senderType(), null, null, null, open.contextId(),
                new ChatMessage.Card(CardKind.PAYMENT_INFO, open.card().payloadJson(), state, null), open.sentAt(), null,
                null, null, null, null);
    }

    @Test
    @DisplayName("A2: a receipt voided after the card said paid opens the card again, owing, with its VietQR")
    void voidReopensAPaidCard() {
        UUID installment = UUID.randomUUID();
        ChatMessage paid = cardIn(CardState.ACTED, installment);
        when(messages.cardsOf(eq(customer), any(), any())).thenReturn(List.of(paid));
        when(installments.transfer(installment)).thenReturn(Optional.of(transfer(installment, "DUE", "22680000")));
        when(payments.companyBankAccount()).thenReturn(Optional.of(
                new CompanyBankAccount("DEMO BANK", "0000000000", "DEMO STOCKFLOW", "970000")));

        documents.paymentsChanged(customer);

        ArgumentCaptor<JsonNode> payload = ArgumentCaptor.forClass(JsonNode.class);
        verify(cards).update(eq(paid.id()), eq(CardState.OPEN), payload.capture(), any(), isNull(), isNull());
        assertThat(payload.getValue().path("amount").decimalValue()).isEqualByComparingTo("22680000");
        assertThat(payload.getValue().path("vietQr").isTextual()).isTrue();
        verify(messages).cardsOf(eq(customer), any(), eq(EnumSet.of(CardState.OPEN, CardState.ACTED)));
    }

    @Test
    @DisplayName("A1: an order cancelled - its card is CANCELLED and carries no VietQR, though money was left owing")
    void cancelledOrderCardHasNoCode() {
        UUID installment = UUID.randomUUID();
        ChatMessage open = cardIn(CardState.OPEN, installment);
        when(messages.cardsOf(eq(customer), any(), any())).thenReturn(List.of(open));
        when(installments.transfer(installment)).thenReturn(Optional.of(transfer(installment, "CANCELLED", "12680000")));
        when(payments.companyBankAccount()).thenReturn(Optional.of(
                new CompanyBankAccount("DEMO BANK", "0000000000", "DEMO STOCKFLOW", "970000")));

        documents.paymentsChanged(customer);

        ArgumentCaptor<JsonNode> payload = ArgumentCaptor.forClass(JsonNode.class);
        verify(cards).update(eq(open.id()), eq(CardState.CANCELLED), payload.capture(), any(), isNull(), isNull());
        assertThat(payload.getValue().path("vietQr").isNull()).isTrue();
    }

    @Test
    @DisplayName("a card already showing what is left is not touched: no update, so no conversation lock")
    void unchangedCardIsLeftAlone() throws Exception {
        UUID installment = UUID.randomUUID();
        CustomerInstallments.Transfer paid = transfer(installment, "PAID", "0");
        when(installments.transfer(installment)).thenReturn(Optional.of(paid));
        when(payments.companyBankAccount()).thenReturn(Optional.of(
                new CompanyBankAccount("DEMO BANK", "0000000000", "DEMO STOCKFLOW", "970000")));
        String stored = json.writeValueAsString(documents.transferPayload(paid, false));
        ChatMessage card = cardIn(CardState.ACTED, installment);
        ChatMessage same = new ChatMessage(card.id(), card.conversationId(), card.seq(), card.kind(), card.visibility(),
                card.senderType(), null, null, null, card.contextId(),
                new ChatMessage.Card(CardKind.PAYMENT_INFO, stored, CardState.ACTED, null), card.sentAt(), null, null,
                null, null, null);
        when(messages.cardsOf(eq(customer), any(), any())).thenReturn(List.of(same));

        documents.paymentsChanged(customer);

        verify(cards, never()).update(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("WF-05 BE-04: an installment falling due again with a moved date posts no second card; the one posted "
            + "shows the new date")
    void dueAgainRedrawsTheCard() {
        UUID installment = UUID.randomUUID();
        ChatMessage open = cardIn(CardState.OPEN, installment);
        CustomerInstallments.Transfer due = transfer(installment, "DUE", "22680000");
        CustomerInstallments.Transfer moved = new CustomerInstallments.Transfer(due.installmentId(), due.customerId(),
                due.contractId(), due.contractNumber(), due.orderId(), due.orderNumber(), due.seq(), due.name(),
                due.amount(), due.outstanding(), due.currency(), LocalDate.of(2026, 12, 3), due.status(), false,
                due.transferReference());
        when(installments.transfer(installment)).thenReturn(Optional.of(moved));
        when(messages.cardsAbout(new ContextRef(ContextKind.CONTRACT, moved.contractId()), CardKind.PAYMENT_INFO))
                .thenReturn(List.of(open));
        when(messages.cardsOf(eq(customer), any(), any())).thenReturn(List.of(open));

        documents.installmentDue(new com.stockflow.contracts.InstallmentDue(installment, moved.contractId(), "HD-1",
                order, customer, 1, LocalDate.of(2026, 12, 3), Instant.now()));

        verify(cards, never()).post(any());
        ArgumentCaptor<JsonNode> payload = ArgumentCaptor.forClass(JsonNode.class);
        verify(cards).update(eq(open.id()), eq(CardState.OPEN), payload.capture(), any(), isNull(), isNull());
        assertThat(payload.getValue().path("dueDate").asText()).isEqualTo("2026-12-03");
    }

    @Test
    @DisplayName("B13: an installment turned overdue - its card says so, still payable with its code")
    void overdueCard() {
        UUID installment = UUID.randomUUID();
        ChatMessage open = cardIn(CardState.OPEN, installment);
        when(messages.cardsOf(eq(customer), any(), any())).thenReturn(List.of(open));
        CustomerInstallments.Transfer due = transfer(installment, "DUE", "22680000");
        when(installments.transfer(installment)).thenReturn(Optional.of(new CustomerInstallments.Transfer(
                due.installmentId(), due.customerId(), due.contractId(), due.contractNumber(), due.orderId(),
                due.orderNumber(), due.seq(), due.name(), due.amount(), due.outstanding(), due.currency(), due.dueDate(),
                due.status(), true, due.transferReference())));
        when(payments.companyBankAccount()).thenReturn(Optional.of(
                new CompanyBankAccount("DEMO BANK", "0000000000", "DEMO STOCKFLOW", "970000")));

        documents.paymentsChanged(customer);

        ArgumentCaptor<JsonNode> payload = ArgumentCaptor.forClass(JsonNode.class);
        verify(cards).update(eq(open.id()), eq(CardState.OPEN), payload.capture(), any(), isNull(), isNull());
        assertThat(payload.getValue().path("overdue").asBoolean()).isTrue();
        assertThat(payload.getValue().path("vietQr").isTextual()).isTrue();
    }

    @Test
    @DisplayName("B1: a quote cancelled while revision 2 was a draft - revision 1's card ends too, on its own terms")
    void earlierRevisionCardEnds() throws Exception {
        UUID quote = UUID.randomUUID();
        ContextRef ref = new ContextRef(ContextKind.QUOTE, quote);
        when(quotes.quote(quote)).thenReturn(Optional.of(new QuoteCards.Card(quote, "QT-1", customer, "CANCELLED", 2,
                Instant.now(), null, List.of(), new BigDecimal("999"), null, null, null, null, null, 7)));
        ChatMessage first = card(CardKind.QUOTE,
                "{\"quoteId\":\"" + quote + "\",\"revision\":1,\"status\":\"CHANGES_REQUESTED\",\"proposedTotal\":100}");
        ChatMessage acted = new ChatMessage(first.id(), first.conversationId(), first.seq(), first.kind(),
                first.visibility(), first.senderType(), null, null, null, first.contextId(),
                new ChatMessage.Card(CardKind.QUOTE, first.card().payloadJson(), CardState.ACTED, null), first.sentAt(),
                null, null, null, null, null);
        when(messages.cardsAbout(ref, CardKind.QUOTE)).thenReturn(List.of(acted));

        documents.quoteChanged(new QuoteStatusChanged(quote, "QT-1", customer, 2, "DRAFT", "CANCELLED", null,
                Instant.now()));

        ArgumentCaptor<JsonNode> payload = ArgumentCaptor.forClass(JsonNode.class);
        verify(cards).update(eq(acted.id()), eq(CardState.CANCELLED), payload.capture(), any(), isNull(), any());
        assertThat(payload.getValue().path("status").asText()).isEqualTo("CANCELLED");
        assertThat(payload.getValue().path("proposedTotal").asInt()).as("its own terms, not the unsent draft's")
                .isEqualTo(100);
    }

    @Test
    @DisplayName("BE-17: the contract sent - the order now the customer's - redraws the converted quote's card with "
            + "the order; its state stays, and a signing does not redraw it")
    void contractSentRedrawsTheQuoteCardWithTheOrder() {
        UUID quote = UUID.randomUUID();
        UUID contract = UUID.randomUUID();
        ContextRef ref = new ContextRef(ContextKind.QUOTE, quote);
        ChatMessage converted = card(CardKind.QUOTE, "{\"quoteId\":\"" + quote + "\",\"revision\":2,"
                + "\"status\":\"CONVERTED\",\"convertedOrderId\":null}");
        ChatMessage older = card(CardKind.QUOTE, "{\"quoteId\":\"" + quote + "\",\"revision\":1}");
        when(messages.cardsAbout(ref, CardKind.QUOTE)).thenReturn(List.of(converted, older));
        when(quotes.quoteOfOrder(order)).thenReturn(Optional.of(new QuoteCards.Card(quote, "QT-1", customer,
                "CONVERTED", 2, Instant.now(), null, List.of(), new BigDecimal("999"), new BigDecimal("999"), order,
                "SO-1", null, null, 7)));

        documents.contractChanged(new SalesContractStatusChanged(contract, "HD-1", order, "SO-1", customer, "SENT",
                UUID.randomUUID(), Instant.now()));

        ArgumentCaptor<JsonNode> payload = ArgumentCaptor.forClass(JsonNode.class);
        verify(cards).update(eq(converted.id()), isNull(), payload.capture(), eq(Actor.system()), isNull(), isNull());
        assertThat(payload.getValue().path("convertedOrderId").asText()).isEqualTo(order.toString());
        assertThat(payload.getValue().path("convertedOrderNumber").asText()).isEqualTo("SO-1");
        verify(cards, never()).update(eq(older.id()), any(), any(), any(), any(), any());

        documents.contractChanged(new SalesContractStatusChanged(contract, "HD-1", order, "SO-1", customer, "SIGNED",
                UUID.randomUUID(), Instant.now()));
        verify(quotes).quoteOfOrder(order);   // the SENT step only: signing does not change what the customer opens
    }

    @Test
    @DisplayName("a card paid in full stays ACTED and draws no code")
    void paidStaysActed() {
        UUID installment = UUID.randomUUID();
        ChatMessage paid = cardIn(CardState.ACTED, installment);
        when(messages.cardsOf(eq(customer), any(), any())).thenReturn(List.of(paid));
        when(installments.transfer(installment)).thenReturn(Optional.of(transfer(installment, "PAID", "0")));
        when(payments.companyBankAccount()).thenReturn(Optional.of(
                new CompanyBankAccount("DEMO BANK", "0000000000", "DEMO STOCKFLOW", "970000")));

        documents.paymentsChanged(customer);

        ArgumentCaptor<JsonNode> payload = ArgumentCaptor.forClass(JsonNode.class);
        verify(cards).update(eq(paid.id()), eq(CardState.ACTED), payload.capture(), any(), isNull(), isNull());
        assertThat(payload.getValue().path("vietQr").isNull()).isTrue();
    }

    private ChatMessage card(CardKind kind, String payload) {
        return new ChatMessage(UUID.randomUUID(), UUID.randomUUID(), 1, MessageKind.CARD, Visibility.CUSTOMER,
                SenderType.SYSTEM, null, null, null, UUID.randomUUID(),
                new ChatMessage.Card(kind, payload, CardState.OPEN, null), Instant.now(), null, null, null, null,
                null);
    }

    // ---- CHAT-HOP-DONG D11: the after-sales and progress cards, one per document -----------------------------------

    @Test
    @DisplayName("D11.1 CANCELLATION_REQUEST: posted once about the order (no SLA clock), then updated in place; "
            + "a redelivered event changes nothing")
    void cancellationCard() throws Exception {
        UUID request = UUID.randomUUID();
        Instant asked = Instant.parse("2026-12-02T03:00:00Z");
        ContextRef ref = new ContextRef(ContextKind.ORDER, order);
        when(afterSales.cancellation(request)).thenReturn(Optional.of(new com.stockflow.order.api.AfterSalesCards
                .CancellationCard(request, order, "SO-1", customer, "PENDING", "CUSTOMER_REQUEST", asked, null,
                null, null, "VND")));
        documents.cancellationChanged(request);
        ArgumentCaptor<ChatCards.NewCard> posted = ArgumentCaptor.forClass(ChatCards.NewCard.class);
        verify(cards).post(posted.capture());
        assertThat(posted.getValue().kind()).isEqualTo(CardKind.CANCELLATION_REQUEST);
        assertThat(posted.getValue().about()).isEqualTo(ref);
        assertThat(posted.getValue().asksSales()).isFalse();
        assertThat(posted.getValue().payload().path("status").asText()).isEqualTo("PENDING");

        ChatMessage card = card(CardKind.CANCELLATION_REQUEST, json.writeValueAsString(posted.getValue().payload()));
        when(messages.cardsAbout(ref, CardKind.CANCELLATION_REQUEST)).thenReturn(List.of(card));
        documents.cancellationChanged(request);
        verify(cards, never()).update(any(), any(), any(), any(), any(), any());

        when(afterSales.cancellation(request)).thenReturn(Optional.of(new com.stockflow.order.api.AfterSalesCards
                .CancellationCard(request, order, "SO-1", customer, "REJECTED", "CUSTOMER_REQUEST", asked,
                asked.plusSeconds(60), "Da in", null, "VND")));
        documents.cancellationChanged(request);
        verify(cards).update(eq(card.id()), eq(CardState.CLOSED), any(), eq(Actor.system()), isNull(), isNull());
        verify(cards).post(any());
    }

    @Test
    @DisplayName("D11.1 extra: an order cancelled with no request card is told as an ORDER_STATUS card, once")
    void orderCancelledDirectly() throws Exception {
        ContextRef ref = new ContextRef(ContextKind.ORDER, order);
        com.stockflow.contracts.OrderCancelled cancelled = new com.stockflow.contracts.OrderCancelled(order, "SO-1",
                customer, "CONFIRMED", "SALES_DECISION", null, BigDecimal.ZERO, BigDecimal.ZERO, "VND",
                UUID.randomUUID(), Instant.now());
        documents.orderCancelledDirectly(cancelled);
        ArgumentCaptor<ChatCards.NewCard> posted = ArgumentCaptor.forClass(ChatCards.NewCard.class);
        verify(cards).post(posted.capture());
        assertThat(posted.getValue().kind()).isEqualTo(CardKind.ORDER_STATUS);
        assertThat(posted.getValue().payload().path("eventKey").asText()).isEqualTo(order + "@CANCELLED");

        when(messages.cardsAbout(ref, CardKind.ORDER_STATUS)).thenReturn(List.of(card(CardKind.ORDER_STATUS,
                json.writeValueAsString(posted.getValue().payload()))));
        documents.orderCancelledDirectly(cancelled);
        when(messages.cardsAbout(ref, CardKind.CANCELLATION_REQUEST))
                .thenReturn(List.of(card(CardKind.CANCELLATION_REQUEST, "{}")));
        documents.orderCancelledDirectly(cancelled);
        verify(cards).post(any());
    }

    @Test
    @DisplayName("D11.2 RETURN_REQUEST: posted with its lines (product names from the customer's SKUs); resolved, the "
            + "same card ACTED")
    void returnCard() throws Exception {
        UUID rma = UUID.randomUUID();
        ContextRef ref = new ContextRef(ContextKind.ORDER, order);
        when(customerSkus.findAll(java.util.Set.of("SKU-1"))).thenReturn(java.util.Map.of("SKU-1",
                new com.stockflow.product.api.CustomerSku(UUID.randomUUID(), UUID.randomUUID(), "SKU-1",
                        "Coc giay 12oz", customer, null, null, null, "ACTIVE")));
        when(afterSales.returnRequest(rma)).thenReturn(Optional.of(returnCard(rma, "REQUESTED")));
        documents.returnChanged(rma);
        ArgumentCaptor<ChatCards.NewCard> posted = ArgumentCaptor.forClass(ChatCards.NewCard.class);
        verify(cards).post(posted.capture());
        assertThat(posted.getValue().kind()).isEqualTo(CardKind.RETURN_REQUEST);
        assertThat(posted.getValue().payload().path("lines").get(0).path("productName").asText())
                .isEqualTo("Coc giay 12oz");

        ChatMessage card = card(CardKind.RETURN_REQUEST, json.writeValueAsString(posted.getValue().payload()));
        when(messages.cardsAbout(ref, CardKind.RETURN_REQUEST)).thenReturn(List.of(card));
        when(afterSales.returnRequest(rma)).thenReturn(Optional.of(returnCard(rma, "RESOLVED")));
        documents.returnChanged(rma);
        verify(cards).update(eq(card.id()), eq(CardState.ACTED), any(), eq(Actor.system()), isNull(), isNull());
        verify(cards).post(any());
    }

    @Test
    @DisplayName("D11.3 DELIVERY_FAILURE: one card per case; delivered again - ACTED; a copy a merge moved is skipped")
    void deliveryFailureCard() throws Exception {
        UUID failure = UUID.randomUUID();
        ContextRef ref = new ContextRef(ContextKind.ORDER, order);
        when(afterSales.deliveryFailure(failure)).thenReturn(Optional.of(failureCard(failure, "OPEN")));
        documents.deliveryFailureChanged(failure);
        ArgumentCaptor<ChatCards.NewCard> posted = ArgumentCaptor.forClass(ChatCards.NewCard.class);
        verify(cards).post(posted.capture());
        assertThat(posted.getValue().kind()).isEqualTo(CardKind.DELIVERY_FAILURE);
        assertThat(posted.getValue().payload().has("internalNote")).isFalse();

        ChatMessage movedAway = new ChatMessage(UUID.randomUUID(), UUID.randomUUID(), 1, MessageKind.CARD,
                Visibility.CUSTOMER, SenderType.SYSTEM, null, null, null, UUID.randomUUID(),
                new ChatMessage.Card(CardKind.DELIVERY_FAILURE, "{\"caseId\":\"" + failure + "\",\"movedTo\":\"x\"}",
                        CardState.SUPERSEDED, null), Instant.now(), null, null, null, null, null);
        ChatMessage live = card(CardKind.DELIVERY_FAILURE, json.writeValueAsString(posted.getValue().payload()));
        when(messages.cardsAbout(ref, CardKind.DELIVERY_FAILURE)).thenReturn(List.of(movedAway, live));
        when(afterSales.deliveryFailure(failure)).thenReturn(Optional.of(failureCard(failure, "REDELIVERED")));
        documents.deliveryFailureChanged(failure);
        verify(cards).update(eq(live.id()), eq(CardState.ACTED), any(), eq(Actor.system()), isNull(), isNull());
        verify(cards, never()).update(eq(movedAway.id()), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("D11.4 PRODUCTION_PROGRESS: about the production order, related to the order, no producer; arrived - "
            + "ACTED")
    void productionProgressCard() throws Exception {
        UUID production = UUID.randomUUID();
        ContextRef ref = new ContextRef(ContextKind.PRODUCTION_ORDER, production);
        when(progress.card(production)).thenReturn(Optional.of(progressCard(production, "PRINTING", 0)));
        documents.productionProgressChanged(production);
        ArgumentCaptor<ChatCards.NewCard> posted = ArgumentCaptor.forClass(ChatCards.NewCard.class);
        verify(cards).post(posted.capture());
        assertThat(posted.getValue().kind()).isEqualTo(CardKind.PRODUCTION_PROGRESS);
        assertThat(posted.getValue().about()).isEqualTo(ref);
        assertThat(posted.getValue().related()).containsExactly(new ContextRef(ContextKind.ORDER, order));
        assertThat(posted.getValue().payload().has("producerId")).isFalse();

        ChatMessage card = card(CardKind.PRODUCTION_PROGRESS, json.writeValueAsString(posted.getValue().payload()));
        when(messages.cardsAbout(ref, CardKind.PRODUCTION_PROGRESS)).thenReturn(List.of(card));
        when(progress.card(production)).thenReturn(Optional.of(progressCard(production, "ARRIVED", 10)));
        documents.productionProgressChanged(production);
        verify(cards).update(eq(card.id()), eq(CardState.ACTED), any(), eq(Actor.system()), isNull(), isNull());
        verify(cards).post(any());
    }

    @Test
    @DisplayName("review MINOR a: a contract or quote card a merge moved keeps its payload and link; the moved one is "
            + "kept in step")
    void aMovedCopyIsLeftAlone() {
        UUID contract = UUID.randomUUID();
        ContextRef ref = new ContextRef(ContextKind.CONTRACT, contract);
        when(contracts.contract(order, contract)).thenReturn(Optional.of(new ContractCards.Card(contract,
                "HD-1", order, "SO-1", "SENT", new BigDecimal("1000"), "VND", 2, List.of(), Instant.now(), null, null,
                1)));
        ChatMessage movedAway = new ChatMessage(UUID.randomUUID(), UUID.randomUUID(), 1, MessageKind.CARD,
                Visibility.CUSTOMER, SenderType.SYSTEM, null, null, null, UUID.randomUUID(),
                new ChatMessage.Card(CardKind.CONTRACT, "{\"contractId\":\"" + contract + "\",\"movedTo\":\"x\"}",
                        CardState.SUPERSEDED, null), Instant.now(), null, null, null, null, null);
        ChatMessage live = card(CardKind.CONTRACT, "{\"contractId\":\"" + contract + "\"}");
        when(messages.cardsAbout(ref, CardKind.CONTRACT)).thenReturn(List.of(movedAway, live));
        documents.contractChanged(new SalesContractStatusChanged(contract, "HD-1", order, "SO-1", customer, "SENT",
                UUID.randomUUID(), Instant.now()));
        verify(cards).update(eq(live.id()), isNull(), any(), eq(Actor.system()), isNull(), isNull());
        verify(cards, never()).update(eq(movedAway.id()), any(), any(), any(), any(), any());
        verify(cards, never()).post(any());
    }

    private com.stockflow.order.api.AfterSalesCards.ReturnCard returnCard(UUID rma, String status) {
        return new com.stockflow.order.api.AfterSalesCards.ReturnCard(rma, "RMA-1", order, "SO-1", customer, status,
                null, List.of(new com.stockflow.order.api.AfterSalesCards.ReturnLine("SKU-1", 2, null)), null, "VND",
                Instant.now());
    }

    private com.stockflow.order.api.AfterSalesCards.DeliveryFailureCard failureCard(UUID failure, String status) {
        return new com.stockflow.order.api.AfterSalesCards.DeliveryFailureCard(failure, order, "SO-1", customer,
                UUID.randomUUID(), status, "REFUSED", null, null, null, "VND", null, Instant.now());
    }

    private com.stockflow.order.api.ProductionProgressCards.Card progressCard(UUID production, String stage,
                                                                              int received) {
        return new com.stockflow.order.api.ProductionProgressCards.Card(production, "LSX-1", order, "SO-1", customer,
                1, stage, LocalDate.of(2026, 12, 20), 10, received, Instant.now());
    }
}
