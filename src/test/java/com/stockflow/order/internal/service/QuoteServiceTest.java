package com.stockflow.order.internal.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stockflow.common.domain.Money;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.Role;
import com.stockflow.customer.api.CreditTerms;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.CustomerSummary;
import com.stockflow.inventory.api.UomConversion;
import com.stockflow.inventory.api.UomConversionService;
import com.stockflow.order.api.OrderService;
import com.stockflow.order.api.OrderStatus;
import com.stockflow.order.api.OrderSummary;
import com.stockflow.order.api.PlaceOrderCommand;
import com.stockflow.order.internal.domain.PriceTier;
import com.stockflow.order.internal.domain.Quote;
import com.stockflow.order.internal.domain.QuoteLine;
import com.stockflow.order.internal.domain.QuotePriceReviews;
import com.stockflow.order.internal.domain.QuoteRepository;
import com.stockflow.order.internal.domain.QuoteStatus;
import com.stockflow.order.internal.repository.QuoteSearch;
import com.stockflow.product.api.CustomerSkus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The quote use cases' decisions with collaborators mocked (4B-2: cartons of the customer's own SKUs): what drafting
 * checks and fills in, acceptance without any sample rule, what conversion hands the order core, that a converted quote
 * is answered without placing again, and that a legacy quote is never placed. The flows themselves run against the
 * database in {@code QuoteIntegrationTest}.
 */
class QuoteServiceTest {

    private static final Instant NOW = Instant.parse("2026-10-14T03:00:00Z");
    private static final String SKU = "LY12-ACME-01";
    private static final UUID CARTON = UUID.randomUUID();

    private final QuoteRepository quotes = mock(QuoteRepository.class);
    private final QuoteSearch search = mock(QuoteSearch.class);
    private final CustomerService customers = mock(CustomerService.class);
    private final UomConversionService units = mock(UomConversionService.class);
    private final QuotedOrders quotedOrders = mock(QuotedOrders.class);
    private final OrderService orders = mock(OrderService.class);
    private final MarginPolicyReader marginPolicies = mock(MarginPolicyReader.class);
    private final org.springframework.context.ApplicationEventPublisher events =
            mock(org.springframework.context.ApplicationEventPublisher.class);
    private final CustomerSkus customerSkus = mock(CustomerSkus.class);
    private final com.stockflow.product.api.ProductService products = mock(com.stockflow.product.api.ProductService.class);
    private final com.stockflow.order.internal.domain.TaxRates taxRates =
            mock(com.stockflow.order.internal.domain.TaxRates.class);
    private final PlateFees production = mock(PlateFees.class);
    private final com.stockflow.identity.api.IdentityService identities =
            mock(com.stockflow.identity.api.IdentityService.class);
    private final com.stockflow.order.internal.domain.QuotePriceReviews priceReviews =
            mock(com.stockflow.order.internal.domain.QuotePriceReviews.class);
    /** 14 BR-25, BR-26: who may work on the customer's quotes, and its owner when one is drawn up. */
    private final CustomerOwnership ownership = mock(CustomerOwnership.class);
    private final QuoteShippingSnapshots shippingSnapshots = mock(QuoteShippingSnapshots.class);
    /** Flow audit 2026-12-03 §2: every quote here is drawn up for this project of the customer, holding every SKU. */
    private final UUID project = UUID.randomUUID();
    private final com.stockflow.design.api.SkuDesigns skuDesigns = mock(com.stockflow.design.api.SkuDesigns.class);
    private final com.stockflow.design.api.CustomerDesigns customerDesigns =
            mock(com.stockflow.design.api.CustomerDesigns.class);
    private final QuoteService service = new QuoteService(quotes, search, customers, units, quotedOrders,
            orders, new ObjectMapper(), Clock.fixed(NOW, ZoneOffset.UTC), events, products, customerSkus,
            taxRates, production, skuDesigns, identities,
            new LineNames(products, customerSkus), priceReviews, marginPolicies, ownership, shippingSnapshots,
            QuoteFreightFixtures.activeWarehouses(), customerDesigns);

    private final UUID customer = UUID.randomUUID();
    private final UUID portalUser = UUID.randomUUID();
    private final CurrentUser sales = new CurrentUser(UUID.randomUUID(), "sales", Set.of(Role.SALES_STAFF), Set.of(),
            DataScope.ALL, Set.of(), Set.of());
    private final CurrentUser portal = new CurrentUser(portalUser, "buyer", Set.of(Role.CUSTOMER), Set.of(),
            DataScope.ALL, Set.of(), Set.of());

    @BeforeEach
    void stubs() {
        when(customerDesigns.project(project)).thenReturn(Optional.of(new com.stockflow.design.api.CustomerDesign(
                project, customer, "Project", "ACTIVE", NOW)));
        when(skuDesigns.ofSkus(any())).thenAnswer(call -> {
            java.util.Map<String, com.stockflow.design.api.SkuDesign> found = new java.util.HashMap<>();
            for (Object sku : (java.util.Collection<?>) call.getArgument(0)) {
                found.put((String) sku, new com.stockflow.design.api.SkuDesign((String) sku, UUID.randomUUID(),
                        "Design", null, null, project, "Project"));
            }
            return found;
        });
        when(customers.findById(customer)).thenReturn(Optional.of(new CustomerSummary(customer, portalUser, "A", "a@x.vn",
                null, null, null, "ACTIVE", 0, NOW)));
        when(customers.findByUserId(portalUser)).thenReturn(Optional.of(new CustomerSummary(customer, portalUser, "A",
                "a@x.vn", null, null, null, "ACTIVE", 0, NOW)));
        when(customers.creditTerms(customer)).thenReturn(new CreditTerms(customer, true, null, null, "VND", null, null, null, 1));
        when(search.findRow(any())).thenAnswer(call -> Optional.of(new QuoteSearch.Row(call.getArgument(0), "QT-1",
                customer, QuoteStatus.SENT, 1, NOW.plusSeconds(3600), NOW, null, NOW, "sales", 7)));
        when(search.history(any())).thenReturn(List.of());
        ownedByTheCustomer(SKU);
        costOfOne(marginPolicies);
        // 4B-3: the products are STANDARD (10%) unless a test says otherwise; every SKU was produced before. HĐ-7: the
        // rates of the quote's own day, whatever day that is here.
        when(taxRates.onDay(any())).thenReturn(Map.of("STANDARD", new BigDecimal("10.00"), "REDUCED", new BigDecimal("5.00"),
                "EXEMPT", new BigDecimal("0.00")));
        when(products.taxClassesOf(anyCollection())).thenAnswer(call -> {
            Map<String, com.stockflow.product.api.TaxClass> classes = new java.util.HashMap<>();
            for (Object code : (java.util.Collection<?>) call.getArgument(0)) {
                classes.put((String) code, com.stockflow.product.api.TaxClass.STANDARD);
            }
            return classes;
        });
        plateSets(production, null);
        when(units.conversionsOf(anyCollection())).thenAnswer(call -> {
            Map<String, List<UomConversion>> declared = new java.util.HashMap<>();
            for (Object sku : (java.util.Collection<?>) call.getArgument(0)) {
                String code = ((Sku) sku).code();
                declared.put(code, List.of(
                        unit(code, code.equals(SKU) ? CARTON : UUID.nameUUIDFromBytes(code.getBytes()), "CARTON", 50)));
            }
            return declared;
        });
    }

    private static UomConversion unit(String sku, UUID id, String code, int factor) {
        return new UomConversion(id, sku, code, factor, null, null, null, null, true, 0);
    }

    /** The customer's own SKUs, as {@code CustomerSkus.ownersOf} answers them. */
    private final Map<String, UUID> owned = new java.util.HashMap<>();

    /**
     * B2.3: every SKU here costs 1 VND a piece from 1 carton under the company pair 10 % / 30 % (floor and suggested
     * price 2 VND), so a quote priced as these tests price it is sent rather than held for the Sales Manager.
     */
    static void costOfOne(MarginPolicyReader marginPolicies) {
        com.stockflow.order.internal.domain.PricingPolicy company = new com.stockflow.order.internal.domain.PricingPolicy(
                com.stockflow.order.internal.domain.MarginPair.of("10", "30"), 1, 30, 7, java.time.LocalTime.of(8, 0),
                16, 8);
        org.mockito.Mockito.lenient().when(marginPolicies.company()).thenReturn(company);
        org.mockito.Mockito.lenient().when(marginPolicies.bandsOf(org.mockito.ArgumentMatchers.anyCollection(), any()))
                .thenAnswer(call -> {
                    java.time.LocalDate day = call.getArgument(1);
                    Map<String, com.stockflow.order.internal.domain.CostSheet> sheets = new java.util.HashMap<>();
                    for (Object code : (java.util.Collection<?>) call.getArgument(0)) {
                        sheets.put((String) code, com.stockflow.order.internal.domain.CostSheet.enter(
                                UUID.nameUUIDFromBytes(("sheet:" + code).getBytes()),
                                new com.stockflow.order.internal.domain.CostSheet.Entry(UUID.randomUUID(), (String) code,
                                        UUID.randomUUID(), day.minusDays(1), day.plusDays(90), List.of(
                                        new com.stockflow.order.internal.domain.CostBreak(1, BigDecimal.ONE)), null,
                                        null, UUID.randomUUID(), NOW.minusSeconds(86_400))));
                    }
                    return new com.stockflow.order.internal.domain.CostBands(
                            new com.stockflow.order.internal.domain.MarginPolicy(company, Map.of(), Map.of()), sheets,
                            Map.of(), day);
                });
    }

    private void ownedByTheCustomer(String sku) {
        owned.put(sku, customer);
        when(customerSkus.ownerOf(sku)).thenReturn(Optional.of(customer));
        when(customerSkus.ownersOf(anyCollection())).thenAnswer(call -> {
            Map<String, UUID> found = new java.util.HashMap<>();
            for (Object code : (java.util.Collection<?>) call.getArgument(0)) {
                if (owned.containsKey(code)) {
                    found.put((String) code, owned.get(code));
                }
            }
            return found;
        });
    }

    private static QuoteLine line(int lineNo, String sku, int cartons, Integer accepted, Money price) {
        return QuoteLine.carton(UUID.randomUUID(), lineNo, new Sku(sku), sku.equals(SKU) ? CARTON
                        : UUID.nameUUIDFromBytes(sku.getBytes()), 50, cartons,
                List.of(PriceTier.of(10, new BigDecimal("2000")), PriceTier.of(50, new BigDecimal("1800"))), accepted,
                price, "STANDARD", new BigDecimal("10"));
    }

    private Quote stored(QuoteStatus status) {
        boolean accepted = status == QuoteStatus.ACCEPTED || status == QuoteStatus.CONVERTED;
        QuoteLine line = line(1, SKU, 20, accepted ? 60 : null, accepted ? Money.vnd(1800) : null);
        return stored(status, new Quote.Offer(NOW.plusSeconds(3600), null,
                List.of(line)));
    }

    /**
     * A quote as stored, delivered as the shipping fee plan wants it to be sent and converted (an address, a warehouse,
     * batches and surcharges, {@link QuoteFreightFixtures#deliverable}); {@link #storedAsGiven} keeps the offer as is.
     */
    private Quote stored(QuoteStatus status, Quote.Offer offer) {
        return storedAsGiven(status, offer.legacy() ? offer : QuoteFreightFixtures.deliverable(offer));
    }

    private Quote storedAsGiven(QuoteStatus status, Quote.Offer offer) {
        Quote quote = Quote.restore(UUID.randomUUID(), "QT-1", UUID.randomUUID(), customer, status, 1, offer,
                NOW, sales.userId(), status == QuoteStatus.SENT ? null : NOW, status == QuoteStatus.SENT ? null : portalUser,
                null, null, status == QuoteStatus.CONVERTED ? UUID.randomUUID() : null,
                status == QuoteStatus.CONVERTED ? NOW : null);
        when(quotes.findByIdForUpdate(quote.id())).thenReturn(Optional.of(quote));
        when(quotes.findById(quote.id())).thenReturn(Optional.of(quote));
        return quote;
    }

    private static ErrorCode code(Throwable e) {
        return ((BusinessException) e).errorCode();
    }

    private Quotes.Create create(String sku, int cartons, List<Quotes.Tier> tiers) {
        return new Quotes.Create(UUID.randomUUID(), customer, project, new Quotes.Draft(NOW.plusSeconds(3600), null, List.of(new Quotes.Line(sku, cartons, tiers))));
    }

    @Test
    void aDraftIsCartonsOfTheCustomersOwnSkuInItsCartonUnit() {
        when(quotes.findByRequestId(any())).thenReturn(Optional.empty());
        when(quotes.nextNumber(any())).thenReturn("QT-9");
        ArgumentCaptor<Quote> saved = ArgumentCaptor.forClass(Quote.class);

        Quotes.QuoteView view = service.create(sales, create(SKU, 20, List.of(new Quotes.Tier(10, new BigDecimal("2000")))));

        verify(quotes).save(saved.capture());
        QuoteLine line = saved.getValue().offer().lines().getFirst();
        assertThat(line.uomConversionId()).isEqualTo(CARTON);
        assertThat(line.unitsPerCarton()).as("the carton unit's factor, fixed on the line").isEqualTo(50);
        assertThat(view.lines()).singleElement().satisfies(l -> {
            assertThat(l.measure()).isEqualTo("CARTON");
            assertThat(l.cartons()).isEqualTo(20);
            assertThat(l.units()).isEqualTo(1000);
            assertThat(l.proposedLineTotal()).isEqualByComparingTo("2000000");
        });
    }

    @Test
    void anotherCustomersSkuAStockVariantOrASkuWithoutACartonUnitIsNotQuoted() {
        when(quotes.findByRequestId(any())).thenReturn(Optional.empty());
        List<Quotes.Tier> tiers = List.of(new Quotes.Tier(10, new BigDecimal("2000")));
        org.mockito.Mockito.doThrow(new BusinessException(ErrorCode.VARIANT_NOT_FOUND)).when(customerSkus)
                .requireVisibleTo(List.of("LY12-OTHER-01"), customer);
        assertThatThrownBy(() -> service.create(sales, create("LY12-OTHER-01", 20, tiers)))
                .extracting(QuoteServiceTest::code).isEqualTo(ErrorCode.VARIANT_NOT_FOUND);
        when(customerSkus.ownerOf("CUP-PP-500")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.create(sales, create("CUP-PP-500", 20, tiers)))
                .extracting(QuoteServiceTest::code).isEqualTo(ErrorCode.CUSTOMER_SKU_REQUIRED);
        ownedByTheCustomer("LY16-ACME-01");
        when(units.conversionsOf(anyCollection())).thenReturn(Map.of());
        assertThatThrownBy(() -> service.create(sales, create("LY16-ACME-01", 20, tiers)))
                .extracting(QuoteServiceTest::code).isEqualTo(ErrorCode.CARTON_SPEC_MISSING);
        verify(quotes, never()).save(any());
    }

    @Test
    @org.junit.jupiter.api.DisplayName("B2.3: a line without tiers starts from its suggested price, at its cartons; with "
            + "no cost it stays for Sales to price")
    void aLineStartsFromItsSuggestedPrice() {
        when(quotes.findByRequestId(any())).thenReturn(Optional.empty());
        when(quotes.nextNumber(any())).thenReturn("QT-9");
        Quotes.QuoteView view = service.create(sales, create(SKU, 30, null));
        assertThat(view.lines().getFirst().tiers()).extracting(Quotes.Tier::minQuantity).containsExactly(30);
        assertThat(view.lines().getFirst().proposedUnitPrice()).isEqualByComparingTo("2");

        com.stockflow.order.internal.domain.CostBands none = new com.stockflow.order.internal.domain.CostBands(
                new com.stockflow.order.internal.domain.MarginPolicy(marginPolicies.company(), Map.of(), Map.of()),
                Map.of(), Map.of(), java.time.LocalDate.of(2026, 10, 14));
        org.mockito.Mockito.doReturn(none).when(marginPolicies).bandsOf(anyCollection(), any());
        Quotes.QuoteView unpriced = service.create(sales, create(SKU, 30, null));
        assertThat(unpriced.lines().getFirst().tiers()).as("no cost: nothing to start from").isEmpty();
    }

    // ------------------------------------------------------------------ strict mode (14 BR-25, §4.4 step 18; BR-S12)

    /** {@code ownership} refuses {@link #sales}: the customer is someone else's. */
    private void ownedByAnotherSalesperson() {
        org.mockito.Mockito.doThrow(new BusinessException(ErrorCode.CUSTOMER_OWNED_BY_OTHER_SALES, "owned"))
                .when(ownership).requireMayActFor(sales, customer);
    }

    @Test
    @org.junit.jupiter.api.DisplayName("BR-25 / case 17: a salesperson who does not look after the customer drafts no "
            + "quote for it; nothing is saved")
    void strictModeRefusesTheDraft() {
        ownedByAnotherSalesperson();

        assertThatThrownBy(() -> service.create(sales, create(SKU, 20, null)))
                .extracting(QuoteServiceTest::code).isEqualTo(ErrorCode.CUSTOMER_OWNED_BY_OTHER_SALES);
        verify(quotes, never()).save(any());
    }

    @Test
    @org.junit.jupiter.api.DisplayName("BR-25: editing, sending, opening a revision, cancelling and withdrawing a price "
            + "review are refused too, before anything changes")
    void strictModeRefusesEveryStepOfTheQuote() {
        ownedByAnotherSalesperson();
        Quote draft = stored(QuoteStatus.DRAFT);
        Quote asked = stored(QuoteStatus.CHANGES_REQUESTED);
        Quote sent = stored(QuoteStatus.SENT);
        Quote waiting = Quote.restore(UUID.randomUUID(), "QT-2", UUID.randomUUID(), customer, QuoteStatus.DRAFT, 1,
                draft.offer(), null, null, null, null, null, null, null, null, true);
        when(quotes.findByIdForUpdate(waiting.id())).thenReturn(Optional.of(waiting));

        List<org.assertj.core.api.ThrowableAssert.ThrowingCallable> steps = List.of(
                () -> service.edit(sales, draft.id(), 7, new Quotes.Draft(NOW.plusSeconds(3600), null,
                        List.of(new Quotes.Line(SKU, 20, null)))),
                () -> service.send(sales, draft.id(), 7),
                () -> service.reopen(sales, asked.id(), 7),
                () -> service.cancel(sales, sent.id(), 7, "not wanted"),
                () -> service.withdrawPriceReview(sales, waiting.id(), 7));
        for (var step : steps) {
            assertThatThrownBy(step).extracting(QuoteServiceTest::code)
                    .isEqualTo(ErrorCode.CUSTOMER_OWNED_BY_OTHER_SALES);
        }
        verify(quotes, never()).save(any());
        assertThat(draft.status()).isEqualTo(QuoteStatus.DRAFT);
        assertThat(sent.status()).isEqualTo(QuoteStatus.SENT);
        assertThat(waiting.priceReviewPending()).isTrue();
    }

    @Test
    @org.junit.jupiter.api.DisplayName("BR-25 not checked: the customer's acceptance and the conversion of an accepted "
            + "quote by any salesperson go on")
    void strictModeLeavesAcceptanceAndConversionAlone() {
        ownedByAnotherSalesperson();
        Quote sent = stored(QuoteStatus.SENT);
        service.accept(portal, sent.id(), new Quotes.Acceptance(7, Map.of()));

        Quote accepted = stored(QuoteStatus.ACCEPTED);
        when(quotedOrders.placeQuotedOrder(any())).thenReturn(new OrderSummary(UUID.randomUUID(), "SO-1", customer,
                OrderStatus.DRAFT, Money.vnd(5_400_000), List.of(), NOW));
        service.convert(sales, accepted.id(), new Quotes.Conversion(7, null, null));

        assertThat(accepted.status()).isEqualTo(QuoteStatus.CONVERTED);
        verify(ownership, never()).requireMayActFor(any(), any());
    }

    @Test
    @org.junit.jupiter.api.DisplayName("BR-25 not checked: the Sales Manager's price decision; BR-26: a draft records the "
            + "customer's owner of the moment, and D43: asking claims nobody")
    void priceDecisionsAreNotCheckedAndADraftRecordsTheOwner() {
        ownedByAnotherSalesperson();
        Quote waiting = Quote.restore(UUID.randomUUID(), "QT-3", UUID.randomUUID(), customer, QuoteStatus.DRAFT, 1,
                stored(QuoteStatus.DRAFT).offer(), null, null, null, null, null, null, null, null, true);
        when(quotes.findByIdForUpdate(waiting.id())).thenReturn(Optional.of(waiting));
        UUID asker = UUID.randomUUID();
        when(priceReviews.pending(waiting.id())).thenReturn(Optional.of(new QuotePriceReviews.Review(UUID.randomUUID(),
                waiting.id(), 1, null, NOW, asker, NOW.plusSeconds(3600), false, null, null, null, false)));

        service.rejectPrice(sales, waiting.id(), 7, "too low");

        assertThat(waiting.priceReviewPending()).isFalse();
        verify(ownership, never()).requireMayActFor(any(), any());

        UUID owner = UUID.randomUUID();
        when(ownership.ownerAtDrawingUp(customer)).thenReturn(owner);
        org.mockito.Mockito.doNothing().when(ownership).requireMayActFor(sales, customer);
        when(quotes.nextNumber(any())).thenReturn("QT-9");
        service.create(sales, create(SKU, 20, null));
        ArgumentCaptor<Quote> saved = ArgumentCaptor.forClass(Quote.class);
        verify(quotes, org.mockito.Mockito.times(2)).save(saved.capture());
        assertThat(saved.getAllValues().get(1).salesOwnerId()).isEqualTo(owner);
    }

    @Test
    void aNewDesignIsAcceptedWithoutASample() {
        // Print samples are approved on the Production Order, outside the quote (kltn-docs 17): nothing to wait for.
        Quote quote = stored(QuoteStatus.SENT);

        Quotes.QuoteView accepted = service.accept(portal, quote.id(), new Quotes.Acceptance(7, Map.of()));

        assertThat(accepted.status()).isEqualTo(QuoteStatus.ACCEPTED);
        assertThat(accepted.acceptedTotal()).as("20 cartons x 50 x 2,000, and 10% VAT (4B-3)")
                .isEqualByComparingTo("2200000");
        assertThat(accepted.accepted().subtotal()).isEqualByComparingTo("2000000");
    }

    @Test
    void conversionHandsTheOrderCoreTheAcceptedCartonsPiecesPricesUnderADerivedRequestId() {
        Quote quote = stored(QuoteStatus.ACCEPTED);
        UUID orderId = UUID.randomUUID();
        when(quotedOrders.placeQuotedOrder(any())).thenReturn(new OrderSummary(orderId, "SO-1", customer,
                OrderStatus.PENDING_PAYMENT, Money.vnd(5_400_000), List.of(), NOW));

        service.convert(sales, quote.id(), new Quotes.Conversion(7, null, null));

        ArgumentCaptor<PlaceOrderCommand> placed = ArgumentCaptor.forClass(PlaceOrderCommand.class);
        verify(quotedOrders).placeQuotedOrder(placed.capture());
        PlaceOrderCommand command = placed.getValue();
        assertThat(command.requestId()).isEqualTo(QuoteService.conversionRequestId(quote.id()));
        assertThat(command.customerId()).isEqualTo(customer);
        assertThat(command.snapshotCustomer()).isTrue();
        assertThat(command.lines()).singleElement().satisfies(line -> {
            assertThat(line.sku().code()).isEqualTo(SKU);
            assertThat(line.quantity()).as("60 cartons of 50 pieces").isEqualTo(3000);
            assertThat(line.unitPrice()).isEqualTo(Money.vnd(1800));
            assertThat(line.designSnapshotId()).as("the SKU is its design").isNull();
            // The fixture accepts 60 of a line planned as 20 in one batch: a split of other cartons stays behind.
            assertThat(line.carton()).isEqualTo(new PlaceOrderCommand.Carton(CARTON, 60, 50, null,
                    java.math.BigDecimal.ZERO));
        });
        assertThat(quote.status()).isEqualTo(QuoteStatus.CONVERTED);
        assertThat(quote.convertedOrderId()).isEqualTo(orderId);
    }

    @Test
    void conversionCarriesTheRequestedDeliveryDateOntoEveryLine() {
        java.time.LocalDate asked = java.time.LocalDate.of(2026, 12, 15);
        ownedByTheCustomer("LY16-ACME-01");
        Quote quote = stored(QuoteStatus.ACCEPTED, new Quote.Offer(NOW.plusSeconds(3600),
                null, asked, List.of(line(1, SKU, 20, 20, Money.vnd(2000)),
                        line(2, "LY16-ACME-01", 10, 10, Money.vnd(2000)))));
        when(quotedOrders.placeQuotedOrder(any())).thenReturn(new OrderSummary(UUID.randomUUID(), "SO-1", customer,
                OrderStatus.PENDING_PAYMENT, Money.vnd(3_000_000), List.of(), NOW));

        service.convert(sales, quote.id(), new Quotes.Conversion(7, null, null));

        ArgumentCaptor<PlaceOrderCommand> placed = ArgumentCaptor.forClass(PlaceOrderCommand.class);
        verify(quotedOrders).placeQuotedOrder(placed.capture());
        assertThat(placed.getValue().lines()).hasSize(2)
                .allSatisfy(line -> assertThat(line.requestedDeliveryDate()).isEqualTo(asked));
    }

    @Test
    void aQuoteWithoutADateConvertsToLinesWithoutOne() {
        Quote quote = stored(QuoteStatus.ACCEPTED);
        when(quotedOrders.placeQuotedOrder(any())).thenReturn(new OrderSummary(UUID.randomUUID(), "SO-1", customer,
                OrderStatus.PENDING_PAYMENT, Money.vnd(5_400_000), List.of(), NOW));

        service.convert(sales, quote.id(), new Quotes.Conversion(7, null, null));

        ArgumentCaptor<PlaceOrderCommand> placed = ArgumentCaptor.forClass(PlaceOrderCommand.class);
        verify(quotedOrders).placeQuotedOrder(placed.capture());
        assertThat(placed.getValue().lines()).singleElement()
                .satisfies(line -> assertThat(line.requestedDeliveryDate()).isNull());
    }

    @Test
    void aLegacyQuoteIsNeverPlacedAndAnAcceptedOneMayBeCancelledForThatAlone() {
        QuoteLine legacy = QuoteLine.legacy(UUID.randomUUID(), 1, new Sku("CUP-PP-500"), UUID.randomUUID(), null, 1000,
                List.of(PriceTier.of(1000, new BigDecimal("2000"))), 1000, Money.vnd(2000));
        Quote quote = stored(QuoteStatus.ACCEPTED, new Quote.Offer(NOW.plusSeconds(3600),
                null, List.of(legacy)));
        assertThat(service.get(sales, quote.id()).legacy()).isTrue();
        assertThat(service.get(sales, quote.id()).lines().getFirst().measure()).isEqualTo("UNIT");

        assertThatThrownBy(() -> service.convert(sales, quote.id(), new Quotes.Conversion(7, null, null)))
                .extracting(QuoteServiceTest::code).isEqualTo(ErrorCode.QUOTE_LINES_LEGACY);
        verify(quotedOrders, never()).placeQuotedOrder(any());

        service.cancel(sales, quote.id(), 7, "Drafted on blanks; quoted again on the customer's SKU");
        assertThat(quote.status()).isEqualTo(QuoteStatus.CANCELLED);
    }

    @Test
    void theRequestedDeliveryDateIsStoredWithTheDraftAndNeverInThePast() {
        when(quotes.findByRequestId(any())).thenReturn(Optional.empty());
        when(quotes.nextNumber(any())).thenReturn("QT-9");
        ArgumentCaptor<Quote> saved = ArgumentCaptor.forClass(Quote.class);
        // NOW is 2026-10-14 10:00 in Ho Chi Minh City: today there is a date that can still be asked for.
        java.time.LocalDate today = java.time.LocalDate.of(2026, 10, 14);
        Quotes.Line line = new Quotes.Line(SKU, 20, List.of(new Quotes.Tier(10, new BigDecimal("2000"))));

        service.create(sales, new Quotes.Create(UUID.randomUUID(), customer, project, new Quotes.Draft(NOW.plusSeconds(3600), null, List.of(line), today)));
        verify(quotes).save(saved.capture());
        assertThat(saved.getValue().offer().requestedDeliveryDate()).isEqualTo(today);

        assertThatThrownBy(() -> service.create(sales, new Quotes.Create(UUID.randomUUID(), customer, project,
                new Quotes.Draft(NOW.plusSeconds(3600), null, List.of(line),
                        today.minusDays(1)))))
                .satisfies(e -> assertThat(code(e)).isEqualTo(ErrorCode.VALIDATION_FAILED));
        verify(quotes, org.mockito.Mockito.times(1)).save(any());
    }

    @Test
    void aConvertedQuoteIsAnsweredWithoutPlacingAgainAndOnlyStaffConvert() {
        Quote converted = stored(QuoteStatus.CONVERTED);
        service.convert(sales, converted.id(), new Quotes.Conversion(1, null, null));
        verify(quotedOrders, never()).placeQuotedOrder(any());

        Quote accepted = stored(QuoteStatus.ACCEPTED);
        assertThatThrownBy(() -> service.convert(portal, accepted.id(), new Quotes.Conversion(7, null, null)))
                .extracting(QuoteServiceTest::code).isEqualTo(ErrorCode.FORBIDDEN);
        assertThatThrownBy(() -> service.convert(sales, accepted.id(), new Quotes.Conversion(6, null, null)))
                .as("a version not seen").extracting(QuoteServiceTest::code).isEqualTo(ErrorCode.OPTIMISTIC_LOCK);
        verify(quotedOrders, never()).placeQuotedOrder(any());
    }

    @Test
    void theConversionRequestIdIsStablePerQuoteAndDistinctAcrossQuotes() {
        UUID quote = UUID.randomUUID();
        assertThat(QuoteService.conversionRequestId(quote)).isEqualTo(QuoteService.conversionRequestId(quote));
        assertThat(QuoteService.conversionRequestId(quote)).isNotEqualTo(QuoteService.conversionRequestId(UUID.randomUUID()));
    }

    // ------------------------------------------------------------------------------------- 4B-3: VAT and fee lines

    private Quotes.Create createWithFees(List<Quotes.Fee> fees) {
        return new Quotes.Create(UUID.randomUUID(), customer, project, new Quotes.Draft(NOW.plusSeconds(3600), null, List.of(new Quotes.Line(SKU, 20, List.of(new Quotes.Tier(10,
                new BigDecimal("2000"))))), null, fees));
    }

    @Test
    void aFirstProductionGetsAPlateFeeTheSystemAddsEveryLineItsProductsVatAndTheTotalsAddUp() {
        when(quotes.findByRequestId(any())).thenReturn(Optional.empty());
        when(quotes.nextNumber(any())).thenReturn("QT-9");
        plateSets(production, 400_000L);

        Quotes.QuoteView unpriced = service.create(sales, createWithFees(List.of(
                new Quotes.Fee(com.stockflow.order.api.FeeKind.SHIPPING_FEE, null, new BigDecimal("300000")))));
        assertThat(unpriced.lines().getFirst().taxClass()).isEqualTo("STANDARD");
        assertThat(unpriced.lines().getFirst().taxRate()).isEqualByComparingTo("10");
        assertThat(unpriced.lines().getFirst().proposedTax()).isEqualByComparingTo("200000");
        assertThat(unpriced.fees()).extracting(Quotes.FeeView::kind).containsExactly(
                com.stockflow.order.api.FeeKind.PLATE_FEE, com.stockflow.order.api.FeeKind.SHIPPING_FEE);
        assertThat(unpriced.fees().getFirst().sku()).isEqualTo(SKU);
        assertThat(unpriced.fees().getFirst().amount()).as("added by the system, prefilled with the plates' cost "
                + "(B2.5)").isEqualByComparingTo("400000");
        assertThat(unpriced.fees().get(1).taxClass()).as("D31").isEqualTo("STANDARD");
        assertThat(unpriced.proposed().subtotal()).isEqualByComparingTo("2000000");
        // 2,000,000 of goods + 700,000 of fees; VAT 10% line by line: 200,000 + 40,000 + 30,000.
        assertThat(unpriced.proposed().fees()).isEqualByComparingTo("700000");
        assertThat(unpriced.proposedTotal()).isEqualByComparingTo("2970000");

        Quotes.QuoteView priced = service.create(sales, createWithFees(List.of(
                new Quotes.Fee(com.stockflow.order.api.FeeKind.PLATE_FEE, SKU, new BigDecimal("500000")),
                new Quotes.Fee(com.stockflow.order.api.FeeKind.SHIPPING_FEE, null, new BigDecimal("300000")))));
        // 2,000,000 of goods + 800,000 of fees; VAT 10% line by line: 200,000 + 50,000 + 30,000.
        assertThat(priced.proposed().subtotal()).isEqualByComparingTo("2000000");
        assertThat(priced.proposed().fees()).isEqualByComparingTo("800000");
        assertThat(priced.proposed().tax()).isEqualByComparingTo("280000");
        assertThat(priced.proposedTotal()).isEqualByComparingTo("3080000");
    }

    @Test
    void aQuoteTakesTheRatesInForceOnTheDayItIsDrawnUpNotTheClassesOwn() {
        // HĐ-7: NĐ 174/2025 reduces STANDARD to 8% through 2026; NOW is 14/10/2026 in Vietnam.
        when(taxRates.onDay(java.time.LocalDate.of(2026, 10, 14))).thenReturn(Map.of("STANDARD",
                new BigDecimal("8.00"), "REDUCED", new BigDecimal("5.00"), "EXEMPT", new BigDecimal("0.00")));
        when(quotes.findByRequestId(any())).thenReturn(Optional.empty());
        when(quotes.nextNumber(any())).thenReturn("QT-9");
        plateSets(production, 400_000L);

        Quotes.QuoteView view = service.create(sales, createWithFees(List.of(
                new Quotes.Fee(com.stockflow.order.api.FeeKind.PLATE_FEE, SKU, new BigDecimal("500000")),
                new Quotes.Fee(com.stockflow.order.api.FeeKind.SHIPPING_FEE, null, new BigDecimal("300000")))));

        assertThat(view.lines().getFirst().taxRate()).isEqualByComparingTo("8");
        assertThat(view.fees()).extracting(Quotes.FeeView::taxRate).allSatisfy(rate ->
                assertThat(rate).isEqualByComparingTo("8"));
        // 2,000,000 of goods + 800,000 of fees at 8%: 160,000 + 40,000 + 24,000.
        assertThat(view.proposed().tax()).isEqualByComparingTo("224000");
        verify(taxRates).onDay(java.time.LocalDate.of(2026, 10, 14));
    }

    @Test
    void aPlateFeeIsForAFirstProductionOfASkuOnTheQuoteAndThereIsOneShippingFeeAtMost() {
        when(quotes.findByRequestId(any())).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.create(sales, createWithFees(List.of(
                new Quotes.Fee(com.stockflow.order.api.FeeKind.PLATE_FEE, SKU, new BigDecimal("500000"))))))
                .as("a usable set: a reorder has no plate fee (BR-Q24)")
                .extracting(QuoteServiceTest::code).isEqualTo(ErrorCode.VALIDATION_FAILED);
        plateSets(production, 400_000L);
        assertThatThrownBy(() -> service.create(sales, createWithFees(List.of(
                new Quotes.Fee(com.stockflow.order.api.FeeKind.PLATE_FEE, "LY16-ACME-01", new BigDecimal("1"))))))
                .as("not a SKU on the quote").extracting(QuoteServiceTest::code).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThatThrownBy(() -> service.create(sales, createWithFees(List.of(
                new Quotes.Fee(com.stockflow.order.api.FeeKind.SHIPPING_FEE, null, new BigDecimal("1")),
                new Quotes.Fee(com.stockflow.order.api.FeeKind.SHIPPING_FEE, null, new BigDecimal("2"))))))
                .extracting(QuoteServiceTest::code).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThatThrownBy(() -> service.create(sales, createWithFees(List.of(
                new Quotes.Fee(com.stockflow.order.api.FeeKind.SHIPPING_FEE, null, new BigDecimal("100.5"))))))
                .as("whole VND, refused before Money rounds it").extracting(QuoteServiceTest::code)
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
        verify(quotes, never()).save(any());
    }

    @Test
    void conversionCarriesEachLinesVatRateAndTheFeeLines() {
        com.stockflow.order.internal.domain.QuoteFee plate = new com.stockflow.order.internal.domain.QuoteFee(
                UUID.randomUUID(), com.stockflow.order.api.FeeKind.PLATE_FEE, new Sku(SKU), Money.vnd(500_000),
                "STANDARD", new BigDecimal("10"));
        com.stockflow.order.internal.domain.QuoteFee shipping = new com.stockflow.order.internal.domain.QuoteFee(
                UUID.randomUUID(), com.stockflow.order.api.FeeKind.SHIPPING_FEE, null, Money.vnd(300_000), "STANDARD",
                new BigDecimal("10"));
        Quote quote = stored(QuoteStatus.ACCEPTED, new Quote.Offer(NOW.plusSeconds(3600),
                null, null, List.of(line(1, SKU, 20, 20, Money.vnd(2000))), List.of(plate, shipping)));
        when(quotedOrders.placeQuotedOrder(any())).thenReturn(new OrderSummary(UUID.randomUUID(), "SO-1", customer,
                OrderStatus.PENDING_PAYMENT, Money.vnd(3_080_000), List.of(), NOW));

        service.convert(sales, quote.id(), new Quotes.Conversion(7, null, null));

        ArgumentCaptor<PlaceOrderCommand> placed = ArgumentCaptor.forClass(PlaceOrderCommand.class);
        verify(quotedOrders).placeQuotedOrder(placed.capture());
        assertThat(placed.getValue().lines()).singleElement()
                .satisfies(l -> assertThat(l.taxRate()).isEqualByComparingTo("10"));
        assertThat(placed.getValue().fees()).extracting(PlaceOrderCommand.Fee::kind, f -> f.amount().amount().longValue())
                .containsExactly(org.assertj.core.groups.Tuple.tuple(com.stockflow.order.api.FeeKind.PLATE_FEE, 500_000L),
                        org.assertj.core.groups.Tuple.tuple(com.stockflow.order.api.FeeKind.SHIPPING_FEE, 300_000L));
    }

    @Test
    void theCustomersListReadsTheSentValidityOfEveryRevisingRowInOneStatement() {
        UUID revisingA = UUID.randomUUID();
        UUID revisingB = UUID.randomUUID();
        UUID sent = UUID.randomUUID();
        Instant draftValidity = NOW.plusSeconds(86_400);
        when(search.search(any(), any())).thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(
                new QuoteSearch.Row(revisingA, "QT-A", customer, QuoteStatus.DRAFT, 2, draftValidity, NOW, null, NOW,
                        "sales", 3),
                new QuoteSearch.Row(revisingB, "QT-B", customer, QuoteStatus.DRAFT, 3, draftValidity, NOW, null, NOW,
                        "sales", 5),
                new QuoteSearch.Row(sent, "QT-C", customer, QuoteStatus.SENT, 1, draftValidity, NOW, null, NOW,
                        "sales", 1))));
        when(search.lastSentValidUntil(anyCollection())).thenReturn(Map.of(revisingA, NOW.plusSeconds(60),
                revisingB, NOW.plusSeconds(120)));

        List<Quotes.Row> rows = service.list(portal, new Quotes.Criteria(null, null, null, 0, 20, null)).items();

        assertThat(rows).extracting(Quotes.Row::status).containsExactly(QuoteStatus.CHANGES_REQUESTED,
                QuoteStatus.CHANGES_REQUESTED, QuoteStatus.SENT);
        assertThat(rows).extracting(Quotes.Row::validUntil).containsExactly(NOW.plusSeconds(60), NOW.plusSeconds(120),
                draftValidity);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<java.util.Collection<UUID>> asked = ArgumentCaptor.forClass(java.util.Collection.class);
        verify(search).lastSentValidUntil(asked.capture());
        assertThat(asked.getValue()).containsExactlyInAnyOrder(revisingA, revisingB);
        // Nothing per row: no history and no quote loaded for a listed quote.
        verify(search, never()).history(any());
        verify(quotes, never()).findById(any());

        service.list(sales, new Quotes.Criteria(null, null, null, 0, 20, null));
        verify(search).lastSentValidUntil(any());   // staff list nothing as revising: still the one call above
    }

    @Test
    void eachLineSaysWhetherItsSkuMayStillBeQuotedAskedOnceForTheWholeQuote() {
        String stopped = "LY16-ACME-02";
        ownedByTheCustomer(stopped);
        Quote quote = stored(QuoteStatus.ACCEPTED, new Quote.Offer(NOW.plusSeconds(3600), null,
                List.of(line(1, SKU, 20, 20, Money.vnd(2000)), line(2, stopped, 20, 20, Money.vnd(2000)))));
        when(products.purchasability(anyCollection())).thenReturn(Map.of(SKU, com.stockflow.product.api.Purchasability
                .PURCHASABLE, stopped, com.stockflow.product.api.Purchasability.PRODUCT_DISCONTINUED));

        Quotes.QuoteView view = service.get(sales, quote.id());

        assertThat(view.lines()).extracting(Quotes.LineView::purchasability).containsExactly(
                com.stockflow.product.api.Purchasability.PURCHASABLE,
                com.stockflow.product.api.Purchasability.PRODUCT_DISCONTINUED);
        verify(products).purchasability(anyCollection());
    }

    @Test
    void theCustomersHistoryHasNoDraftRowNoAccountAndOnlyTheirOwnWords() {
        Quote quote = stored(QuoteStatus.CANCELLED);
        UUID orderNumberHolder = UUID.randomUUID();
        when(search.history(quote.id())).thenReturn(List.of(
                new QuoteSearch.Transition(1, null, QuoteStatus.DRAFT, null, null, NOW, sales.userId()),
                new QuoteSearch.Transition(1, QuoteStatus.DRAFT, QuoteStatus.SENT, null, null, NOW, sales.userId()),
                new QuoteSearch.Transition(1, QuoteStatus.SENT, QuoteStatus.CHANGES_REQUESTED, "cheaper please",
                        null, NOW, portalUser),
                new QuoteSearch.Transition(2, QuoteStatus.CHANGES_REQUESTED, QuoteStatus.DRAFT, null, null, NOW,
                        sales.userId()),
                new QuoteSearch.Transition(2, QuoteStatus.DRAFT, QuoteStatus.CANCELLED, "internal: margin too low",
                        null, NOW, orderNumberHolder)));

        Quotes.QuoteView mine = service.get(portal, quote.id());
        assertThat(mine.history()).extracting(Quotes.Transition::toStatus).containsExactly(QuoteStatus.SENT,
                QuoteStatus.CHANGES_REQUESTED, QuoteStatus.CANCELLED);
        assertThat(mine.history()).extracting(Quotes.Transition::reason).containsExactly(null, "cheaper please", null);
        assertThat(mine.history()).extracting(Quotes.Transition::changedBy).containsOnlyNulls();

        Quotes.QuoteView staff = service.get(sales, quote.id());
        assertThat(staff.history()).hasSize(5);
        assertThat(staff.history().getLast().reason()).isEqualTo("internal: margin too low");
        assertThat(staff.history().getFirst().changedBy()).isEqualTo(sales.userId());
    }

    @Test
    void aRowNamesItsCustomerAndTheOrderItBecameReadOnceForThePageAndNotADraftOrderToTheCustomer() {
        UUID confirmed = UUID.randomUUID();
        UUID drafted = UUID.randomUUID();
        when(search.search(any(), any())).thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(
                new QuoteSearch.Row(UUID.randomUUID(), "QT-A", customer, QuoteStatus.CONVERTED, 1, NOW, NOW, confirmed,
                        NOW, "sales", 3),
                new QuoteSearch.Row(UUID.randomUUID(), "QT-B", customer, QuoteStatus.CONVERTED, 1, NOW, NOW, drafted,
                        NOW, "sales", 3),
                new QuoteSearch.Row(UUID.randomUUID(), "QT-C", customer, QuoteStatus.SENT, 1, NOW.plusSeconds(60), NOW,
                        null, NOW, "sales", 1))));
        when(customers.labels(anyCollection())).thenReturn(Map.of(customer,
                new com.stockflow.customer.api.CustomerLabel(customer, "Acme Coffee", "ACME")));
        when(search.convertedOrders(anyCollection())).thenReturn(Map.of(
                confirmed, new QuoteSearch.ConvertedOrderRef(confirmed, "SO-1", "CONFIRMED"),
                drafted, new QuoteSearch.ConvertedOrderRef(drafted, "SO-2", "DRAFT")));

        List<Quotes.Row> staff = service.list(sales, new Quotes.Criteria(null, null, null, 0, 20, null)).items();

        assertThat(staff).extracting(Quotes.Row::customerName).containsOnly("Acme Coffee");
        assertThat(staff).extracting(Quotes.Row::customerCode).containsOnly("ACME");
        assertThat(staff).extracting(Quotes.Row::convertedOrderNumber).containsExactly("SO-1", "SO-2", null);
        // One read of each for the page, never one per row.
        verify(customers).labels(anyCollection());
        verify(search).convertedOrders(anyCollection());

        List<Quotes.Row> mine = service.list(portal, new Quotes.Criteria(null, null, null, 0, 20, null)).items();
        assertThat(mine).extracting(Quotes.Row::convertedOrderNumber).containsExactly("SO-1", null, null);
    }

    @Test
    void aQuoteNamesItsCustomerAndEachSkuForEveryoneAndWhoSentAndAnsweredItForTheBackOfficeOnly() {
        Quote quote = stored(QuoteStatus.ACCEPTED);
        when(customers.labels(anyCollection())).thenReturn(Map.of(customer,
                new com.stockflow.customer.api.CustomerLabel(customer, "Acme Coffee", "ACME")));
        when(identities.displayNames(anyCollection())).thenReturn(Map.of(sales.userId(), "Sales Person",
                portalUser, "Portal Buyer"));
        when(products.variantNamesOf(anyCollection())).thenReturn(Map.of(SKU, "Cup 12oz Acme"));
        when(products.nameForSku(SKU)).thenReturn(Optional.of("Paper cup 12oz"));

        Quotes.QuoteView staff = service.get(sales, quote.id());

        assertThat(staff.customerName()).isEqualTo("Acme Coffee");
        assertThat(staff.customerCode()).isEqualTo("ACME");
        assertThat(staff.sentByName()).isEqualTo("Sales Person");
        assertThat(staff.respondedByName()).isEqualTo("Portal Buyer");
        assertThat(staff.lines()).extracting(Quotes.LineView::productName).containsExactly("Paper cup 12oz");
        assertThat(staff.lines()).extracting(Quotes.LineView::variantName).containsExactly("Cup 12oz Acme");
        // Every account the view names, in one read.
        verify(identities).displayNames(anyCollection());

        Quotes.QuoteView mine = service.get(portal, quote.id());
        assertThat(mine.customerName()).isEqualTo("Acme Coffee");
        assertThat(mine.sentByName()).isNull();
        assertThat(mine.respondedByName()).isNull();
        assertThat(mine.lines()).extracting(Quotes.LineView::productName).containsExactly("Paper cup 12oz");
        verify(identities).displayNames(anyCollection());   // the customer's copy asked for no name
    }

    // ---- HOP-DONG-API-2 QF: the delivery plan of a quote ----------------------------------------------------------

    private Quote.Offer planned(Integer batches, String provinceCode, String provinceName) {
        return new Quote.Offer(NOW.plusSeconds(3600), null, null, List.of(line(1, SKU, 20, null, null)), List.of(),
                batches, provinceCode, provinceName);
    }

    @Test
    void aDraftAndItsEditCarryTheDeliveryPlan() {
        when(quotes.findByRequestId(any())).thenReturn(Optional.empty());
        when(quotes.nextNumber(any())).thenReturn("QT-9");
        ArgumentCaptor<Quote> saved = ArgumentCaptor.forClass(Quote.class);

        Quotes.QuoteView view = service.create(sales, new Quotes.Create(UUID.randomUUID(), customer, project, new Quotes.Draft(
                NOW.plusSeconds(3600), null, List.of(new Quotes.Line(SKU, 20, List.of(new Quotes.Tier(10,
                new BigDecimal("2000"))))), null, List.of(), 3, " 79 ", "Thành phố Hồ Chí Minh")));

        verify(quotes).save(saved.capture());
        assertThat(saved.getValue().offer().plannedDeliveryBatches()).isEqualTo(3);
        assertThat(saved.getValue().offer().deliveryProvinceCode()).as("trimmed").isEqualTo("79");
        assertThat(view.plannedDeliveryBatches()).isEqualTo(3);
        assertThat(view.deliveryProvinceCode()).isEqualTo("79");
        assertThat(view.deliveryProvinceName()).isEqualTo("Thành phố Hồ Chí Minh");

        Quote draft = stored(QuoteStatus.DRAFT, planned(3, "79", "Thành phố Hồ Chí Minh"));
        Quotes.QuoteView edited = service.edit(sales, draft.id(), 7, new Quotes.Draft(NOW.plusSeconds(3600), null,
                List.of(new Quotes.Line(SKU, 20, List.of(new Quotes.Tier(10, new BigDecimal("2000")))))));
        // VC-10: a draft saved now always has its batches - one when omitted - and each line its even split.
        assertThat(draft.offer().plannedDeliveryBatches()).as("omitted: one batch").isEqualTo(1);
        assertThat(draft.offer().lines().getFirst().batchCartons()).containsExactly(20);
        assertThat(edited.deliveryProvinceCode()).as("omitted clears it, as the requested date").isNull();
        assertThat(edited.deliveryAddress()).isNull();
        assertThat(edited.originWarehouseId()).isNull();

        assertThatThrownBy(() -> service.edit(sales, draft.id(), 7, new Quotes.Draft(NOW.plusSeconds(3600), null,
                List.of(new Quotes.Line(SKU, 20, null)), null, List.of(), null, "79", null)))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
                    assertThat(e.fieldErrors()).extracting(com.stockflow.common.api.FieldError::field)
                            .containsExactly("deliveryProvinceName");
                });
    }

    @Test
    void sendingKeepsThePlanAndTheAddressInTheOfferAsSentAndRecordsTheShippingEstimate() throws Exception {
        Quote draft = stored(QuoteStatus.DRAFT, planned(3, "79", "Thành phố Hồ Chí Minh"));
        ArgumentCaptor<String> offer = ArgumentCaptor.forClass(String.class);

        service.send(sales, draft.id(), 7);

        verify(quotes).recordTransition(org.mockito.ArgumentMatchers.eq(draft.id()), org.mockito.ArgumentMatchers.eq(1),
                any(), org.mockito.ArgumentMatchers.eq(QuoteStatus.SENT), any(), offer.capture(), any(), any());
        com.fasterxml.jackson.databind.JsonNode sent = new ObjectMapper().readTree(offer.getValue());
        assertThat(sent.path("plannedDeliveryBatches").asInt()).isEqualTo(3);
        // VC-7: with an address, the province is the address's own.
        assertThat(sent.path("deliveryProvinceCode").asText()).isEqualTo("79");
        assertThat(sent.path("deliveryProvinceName").asText()).isEqualTo("Thanh pho Ho Chi Minh");
        // VC-8: the customer accepts the address they were sent - never the book entry's id, nor a surcharge.
        assertThat(sent.path("deliveryAddress").path("line1").asText()).isEqualTo("12 Le Loi");
        assertThat(sent.path("deliveryAddress").has("addressId")).isFalse();
        assertThat(offer.getValue()).doesNotContain("urcharge").doesNotContain("batchCartons");
        // VC-14: in the send's own transaction, as the Sales account that sent it, with the offer's shipping.
        QuoteShippingSnapshots.SentLine line = new QuoteShippingSnapshots.SentLine(SKU, 20, List.of(7, 7, 6),
                BigDecimal.ZERO);
        verify(shippingSnapshots).requireEstimateMatches(draft.id(), "QT-1", 3, new QuoteShippingSnapshots.SentFreight(
                QuoteFreightFixtures.WAREHOUSE_ID, "addr:79|26734|12 le loi|||", List.of(line),
                BigDecimal.ZERO));
        verify(shippingSnapshots).recordAtSend(draft.id(), 1, 3, List.of(line), sales.userId(), NOW,
                new QuoteShippingSnapshots.SentFreight(QuoteFreightFixtures.WAREHOUSE_ID,
                        "addr:79|26734|12 le loi|||", List.of(line), BigDecimal.ZERO));
    }

    @Test
    @org.junit.jupiter.api.DisplayName("VC-14: a send with no shipping fee estimated for exactly its offer is refused "
            + "and nothing is written (the snapshot is no longer optional)")
    void aSendWithoutAMatchingEstimateIsRefused() {
        Quote draft = stored(QuoteStatus.DRAFT, planned(null, null, null));
        org.mockito.Mockito.doThrow(new BusinessException(ErrorCode.QUOTE_SHIPPING_ESTIMATE_STALE))
                .when(shippingSnapshots).requireEstimateMatches(any(), any(), any(), any());

        assertThatThrownBy(() -> service.send(sales, draft.id(), 7)).extracting(QuoteServiceTest::code)
                .isEqualTo(ErrorCode.QUOTE_SHIPPING_ESTIMATE_STALE);

        assertThat(draft.status()).isEqualTo(QuoteStatus.DRAFT);
        verify(quotes, never()).save(any());
        verify(shippingSnapshots, never()).recordAtSend(any(), org.mockito.ArgumentMatchers.anyInt(), any(), any(),
                any(), any(), any());
    }

    @Test
    void theCustomerReadsThePlanOfTheOfferLastSentAndNoneFromAnOfferSentBeforeIt() throws Exception {
        // Revision 1 goes to an address in Ha Noi.
        Quote.Offer hcm = QuoteFreightFixtures.deliverable(planned(2, null, null));
        com.stockflow.order.internal.domain.QuoteDeliveryAddress hanoi =
                new com.stockflow.order.internal.domain.QuoteDeliveryAddress(UUID.randomUUID(), "Tran B", "0912000000",
                        "1 Trang Tien", null, "00070", "Phuong Hoan Kiem", "01", "Thành phố Hà Nội", "VN", null, null);
        Quote first = storedAsGiven(QuoteStatus.DRAFT, new Quote.Offer(hcm.validUntil(), null, null, hcm.lines(),
                List.of(), 2, "01", "Thành phố Hà Nội", hanoi, QuoteFreightFixtures.WAREHOUSE_ID));
        ArgumentCaptor<String> offer = ArgumentCaptor.forClass(String.class);
        service.send(sales, first.id(), 7);
        verify(quotes).recordTransition(any(), org.mockito.ArgumentMatchers.anyInt(), any(), any(), any(),
                offer.capture(), any(), any());
        String asSent = offer.getValue();

        // Revision 2 is being written with another plan: the customer still reads revision 1's.
        Quote revising = stored(QuoteStatus.DRAFT, planned(5, "79", "Thành phố Hồ Chí Minh"));
        when(search.history(revising.id())).thenReturn(List.of(
                new QuoteSearch.Transition(1, QuoteStatus.DRAFT, QuoteStatus.SENT, null, asSent, NOW, sales.userId())));
        Quotes.QuoteView mine = service.get(portal, revising.id());
        assertThat(mine.plannedDeliveryBatches()).isEqualTo(2);
        assertThat(mine.deliveryProvinceCode()).isEqualTo("01");
        assertThat(mine.deliveryProvinceName()).isEqualTo("Thành phố Hà Nội");
        // VC-8: the customer reads the address they were sent - and none of the staff's figures (HOP-DONG-API Q2).
        assertThat(mine.deliveryAddress().line1()).isEqualTo("1 Trang Tien");
        assertThat(mine.deliveryAddressId()).isNull();
        assertThat(mine.originWarehouseId()).isNull();
        assertThat(mine.originWarehouseName()).isNull();
        assertThat(mine.shippingFeeDerived()).isFalse();
        assertThat(mine.freight()).isNull();
        assertThat(mine.lines()).allSatisfy(line -> {
            assertThat(line.batchCartons()).isNull();
            assertThat(line.shippingSurchargePerCarton()).isNull();
        });
        Quotes.QuoteView staff = service.get(sales, revising.id());
        assertThat(staff.plannedDeliveryBatches()).as("Sales reads the draft").isEqualTo(5);
        assertThat(staff.deliveryAddressId()).isEqualTo(QuoteFreightFixtures.ADDRESS_ID);
        assertThat(staff.originWarehouseId()).isEqualTo(QuoteFreightFixtures.WAREHOUSE_ID);
        assertThat(staff.originWarehouseName()).isEqualTo("Kho HCM");
        assertThat(staff.shippingFeeDerived()).isTrue();
        assertThat(staff.lines().getFirst().batchCartons()).containsExactly(4, 4, 4, 4, 4);
        assertThat(staff.lines().getFirst().shippingSurchargePerCarton()).isEqualByComparingTo("0");

        // An offer sent before the plan existed has none.
        com.fasterxml.jackson.databind.node.ObjectNode old =
                (com.fasterxml.jackson.databind.node.ObjectNode) new ObjectMapper().readTree(asSent);
        old.remove(List.of("plannedDeliveryBatches", "deliveryProvinceCode", "deliveryProvinceName",
                "deliveryAddress"));
        when(search.history(revising.id())).thenReturn(List.of(new QuoteSearch.Transition(1, QuoteStatus.DRAFT,
                QuoteStatus.SENT, null, old.toString(), NOW, sales.userId())));
        Quotes.QuoteView before = service.get(portal, revising.id());
        assertThat(before.plannedDeliveryBatches()).isNull();
        assertThat(before.deliveryProvinceCode()).isNull();
        assertThat(before.deliveryProvinceName()).isNull();
        assertThat(before.deliveryAddress()).as("an offer sent before the address").isNull();
    }

    /**
     * B2.5: plate sets for every SKU asked - {@code cost} null: a set in use and paid for, usable (no plate fee); else a
     * new design's set not made yet and owed, of that cost (a plate fee required, prefilled with the cost).
     */
    static void plateSets(PlateFees plates, Long cost) {
        org.mockito.Mockito.when(plates.feeFacts(org.mockito.ArgumentMatchers.anyCollection())).thenAnswer(call -> {
            Map<String, List<com.stockflow.order.internal.domain.PlateFeeRule.SetFacts>> facts =
                    new java.util.LinkedHashMap<>();
            for (Object sku : (java.util.Collection<?>) call.getArgument(0)) {
                boolean made = cost == null;
                com.stockflow.order.internal.domain.PlateSet set = new com.stockflow.order.internal.domain.PlateSet(
                        UUID.nameUUIDFromBytes(("plate-set:" + sku).getBytes()), "FLEXO", false, 4,
                        BigDecimal.valueOf(made ? 1_500_000 : cost),
                        com.stockflow.order.internal.domain.PlateSetCause.NEW_DESIGN, false, null,
                        made ? com.stockflow.order.internal.domain.PlateFeeState.NONE
                        : com.stockflow.order.internal.domain.PlateFeeState.OWED, UUID.randomUUID(),
                        null, null, made ? com.stockflow.order.internal.domain.PlateSetStatus.IN_USE
                        : com.stockflow.order.internal.domain.PlateSetStatus.NOT_MADE,
                        made ? UUID.randomUUID() : null, made ? java.time.LocalDate.of(2026, 1, 5) : null, null, null,
                        null, null, null, null, null, UUID.randomUUID(), java.time.Instant.EPOCH, 0);
                facts.put((String) sku, List.of(new com.stockflow.order.internal.domain.PlateFeeRule.SetFacts(set,
                        false, null, false, null)));
            }
            return facts;
        });
    }

}
