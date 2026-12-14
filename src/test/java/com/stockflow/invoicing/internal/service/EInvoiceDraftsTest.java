package com.stockflow.invoicing.internal.service;

import com.stockflow.common.config.SellerProperties;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.customer.api.CustomerLegalProfile;
import com.stockflow.customer.api.CustomerLegalProfiles;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.CustomerSummary;
import com.stockflow.contracts.EInvoiceNeedsAttention;
import com.stockflow.invoicing.internal.domain.CorrectionBasis;
import com.stockflow.invoicing.internal.domain.EInvoice;
import com.stockflow.invoicing.internal.domain.EInvoiceFixtures;
import com.stockflow.invoicing.internal.domain.EInvoiceLine;
import com.stockflow.invoicing.internal.domain.EInvoiceRepository;
import com.stockflow.invoicing.internal.domain.FeeAllocation;
import com.stockflow.invoicing.internal.domain.EInvoiceStatus;
import com.stockflow.invoicing.internal.domain.EInvoiceType;
import com.stockflow.order.api.DeliveredShipment;
import com.stockflow.order.api.DeliveredShipments;
import com.stockflow.order.api.FeeKind;
import com.stockflow.order.api.OrderShippingFee;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What goes on the draft of a delivered shipment (plan §1.4): cartons at the carton's price with the VAT rate of the day
 * of delivery, the plate fees on the order's first invoice, the shipment's share of the shipping fee, the seller and the
 * buyer copied - and the accountant's corrections. The ports are mocked: the arithmetic and the rules are the subject.
 */
class EInvoiceDraftsTest {

    private static final Instant DELIVERED_AT = Instant.parse("2026-11-12T03:00:00Z");
    private static final UUID ORDER = UUID.randomUUID();
    private static final UUID CUSTOMER = UUID.randomUUID();
    private static final UUID LINE_CUP = UUID.randomUUID();
    private static final UUID LINE_LID = UUID.randomUUID();
    private static final String CUP = "CUP12-0398765432-01";
    private static final String LID = "LID90-0398765432-01";
    private static final BigDecimal TEN = new BigDecimal("10.00");

    private final EInvoiceRepository invoices = mock(EInvoiceRepository.class);
    private final DeliveredShipments shipments = mock(DeliveredShipments.class);
    private final CustomerLegalProfiles legalProfiles = mock(CustomerLegalProfiles.class);
    private final CustomerService customers = mock(CustomerService.class);
    private final SellerProperties seller = new SellerProperties("CONG TY TNHH BAO BI", "0312345678",
            "1 Le Loi, P. Ben Nghe, TP HCM", "Nguyen Van A", "Giam doc");
    private final Clock clock = Clock.fixed(DELIVERED_AT.plusSeconds(60), ZoneOffset.UTC);
    private final org.springframework.context.ApplicationEventPublisher events =
            mock(org.springframework.context.ApplicationEventPublisher.class);
    private final EInvoiceProviders providers = mock(EInvoiceProviders.class);
    private EInvoiceDrafts drafts;
    /** The invoices "in the database": what a later draft of the same order sees. */
    private final List<EInvoice> saved = new java.util.ArrayList<>();
    /** Originals reduced in full for a failed delivery ({@code reversed_at}, written in SQL): out of the order's fees. */
    private final java.util.Set<UUID> reversed = new java.util.HashSet<>();

    @BeforeEach
    void setUp() {
        drafts = new EInvoiceDrafts(invoices, shipments, legalProfiles, customers, seller, events, clock, providers);
        when(invoices.findLiveOriginalOfShipment(any())).thenReturn(Optional.empty());
        when(invoices.nextCode(any())).thenReturn("EINV-20261112-0001");
        when(invoices.save(any())).thenAnswer(call -> {
            EInvoice invoice = call.getArgument(0);
            saved.removeIf(other -> other.id().equals(invoice.id()));
            saved.add(invoice);
            return invoice;
        });
        // What the database answers from the order's originals that were not voided (EInvoiceRepositoryAdapter).
        when(invoices.invoicedOfOrder(any())).thenAnswer(call -> {
            long units = 0;
            BigDecimal goods = BigDecimal.ZERO;
            BigDecimal shipping = BigDecimal.ZERO;
            List<BigDecimal> addressChange = new java.util.ArrayList<>();
            java.util.Set<UUID> redeliveryCases = new java.util.HashSet<>();
            java.util.Set<String> plateSkus = new java.util.HashSet<>();
            for (EInvoice invoice : saved) {
                if (!invoice.orderId().equals(call.getArgument(0)) || invoice.status() == EInvoiceStatus.VOIDED_DRAFT
                        || invoice.type() != EInvoiceType.ORIGINAL || reversed.contains(invoice.id())) {
                    continue;
                }
                for (EInvoiceLine line : invoice.lines()) {
                    if (line.kind() == EInvoiceLine.Kind.GOODS) {
                        units += (long) line.quantity() * (line.unitsPerCarton() == null ? 1 : line.unitsPerCarton());
                        goods = goods.add(line.amount());
                    } else if (line.feeKind() == EInvoiceLine.FeeKind.SHIPPING_FEE) {
                        shipping = shipping.add(line.amount());
                    } else if (line.feeKind() == EInvoiceLine.FeeKind.ADDRESS_CHANGE_FEE) {
                        addressChange.add(line.amount());
                    } else if (line.feeKind() == EInvoiceLine.FeeKind.REDELIVERY_FEE) {
                        redeliveryCases.add(line.deliveryFailureCaseId());
                    } else {
                        plateSkus.add(line.sku());
                    }
                }
            }
            return new FeeAllocation.Invoiced(units, shipping, plateSkus, goods, addressChange, redeliveryCases);
        });
        when(legalProfiles.legalProfile(CUSTOMER)).thenReturn(Optional.of(new CustomerLegalProfile(CUSTOMER,
                "Cong ty Tra Sua", "0398765432", "12 Nguyen Hue, TP HCM", "Tran Van B", "Giam doc",
                "ke.toan@trasua.example.com", null, 3)));
        // The order's rest invoices and their reductions, as EInvoiceRepositoryAdapter reads them (audit r3 LM-2).
        when(invoices.findUnissuedShippingFeeInvoice(any())).thenAnswer(call -> saved.stream()
                .filter(invoice -> invoice.orderId().equals(call.getArgument(0)) && invoice.shipmentId() == null
                        && invoice.type() == EInvoiceType.ORIGINAL
                        && java.util.Set.of(EInvoiceStatus.DRAFT, EInvoiceStatus.REJECTED, EInvoiceStatus.SUBMITTING)
                        .contains(invoice.status())).findFirst());
        // An original of the rest or what replaced it (confirmation audit CF-4); a replaced one is REPLACED, not ISSUED.
        when(invoices.findIssuedShippingFeeInvoices(any())).thenAnswer(call -> saved.stream()
                .filter(invoice -> invoice.orderId().equals(call.getArgument(0)) && invoice.shipmentId() == null
                        && invoice.type() != EInvoiceType.ADJUSTMENT && invoice.status() == EInvoiceStatus.ISSUED)
                .toList().reversed());
        when(invoices.shippingFeeReducedOf(any())).thenAnswer(call -> saved.stream()
                .filter(invoice -> call.getArgument(0).equals(invoice.originalEInvoiceId())
                        && invoice.correctionBasis() == CorrectionBasis.DELIVERY_FAILED
                        && invoice.status() != EInvoiceStatus.VOIDED_DRAFT)
                .flatMap(invoice -> invoice.lines().stream())
                .filter(line -> line.feeKind() == EInvoiceLine.FeeKind.SHIPPING_FEE)
                .map(EInvoiceLine::amount).reduce(BigDecimal.ZERO, BigDecimal::add));
        when(invoices.findByIdForUpdate(any())).thenAnswer(call -> saved.stream()
                .filter(invoice -> invoice.id().equals(call.getArgument(0))).findFirst());
        when(invoices.correctionsOf(any())).thenReturn(EInvoice.Corrections.NONE);
    }

    /** The saved invoice {@code id} sent and issued under {@code number}. */
    private void issue(UUID id, int number) {
        EInvoice invoice = saved.stream().filter(candidate -> candidate.id().equals(id)).findFirst().orElseThrow();
        invoice.submit(com.stockflow.invoicing.internal.domain.EInvoiceFixtures.SERIES, null, DELIVERED_AT);
        invoice.issued(number, "SBX" + number, "SBXL" + number, DELIVERED_AT, "einvoices/" + number + ".xml",
                "einvoices/" + number + ".pdf", DELIVERED_AT);
    }

    /** The order's fees: the shipping fee of 100,000 (110,000 with VAT), {@code waived} of it, and the cups' plate fee. */
    private OrderShippingFee feesWaiving(long orderUnits, String waived) {
        return new OrderShippingFee(ORDER, "SO-20261101-0007", CUSTOMER, "HD-20261101-0007", "VND",
                new DeliveredShipment.Fee(FeeKind.SHIPPING_FEE, null, new BigDecimal("100000"), TEN, TEN), orderUnits,
                null, List.of(new DeliveredShipment.Fee(FeeKind.PLATE_FEE, CUP, new BigDecimal("500000"), TEN, TEN)),
                new com.stockflow.order.api.ShippingFeeWaiver(new BigDecimal(waived), new BigDecimal("110000")));
    }

    /**
     * An order of 40 cartons of cups (50 a carton, 2,000 a piece) and 10 cartons of lids (100 a carton, 500 a piece),
     * a plate fee of 500,000 for the cups and a shipping fee of 100,000 - 3,000 pieces in all; this shipment carries
     * {@code cupCartons} and {@code lidCartons}.
     */
    private DeliveredShipment shipment(UUID shipmentId, int cupCartons, int lidCartons) {
        return shipment(shipmentId, cupCartons, lidCartons, 3000, DELIVERED_AT);
    }

    /** The same, of an order that means to deliver {@code orderUnits} pieces, delivered when the carrier says. */
    private DeliveredShipment shipment(UUID shipmentId, int cupCartons, int lidCartons, long orderUnits,
                                       Instant deliveredAt) {
        List<DeliveredShipment.Line> lines = new java.util.ArrayList<>();
        if (cupCartons > 0) {
            lines.add(new DeliveredShipment.Line(LINE_CUP, CUP, "Ly giay 12oz", cupCartons, 50, cupCartons * 50,
                    new BigDecimal("2000"), TEN, TEN));
        }
        if (lidCartons > 0) {
            lines.add(new DeliveredShipment.Line(LINE_LID, LID, "Nap 90mm", lidCartons, 100, lidCartons * 100,
                    new BigDecimal("500"), TEN, TEN));
        }
        return new DeliveredShipment(ORDER, "SO-20261101-0007", CUSTOMER, "HD-20261101-0007", shipmentId,
                "SO-20261101-0007-S1", null, deliveredAt, "VND", lines,
                List.of(new DeliveredShipment.Fee(FeeKind.PLATE_FEE, CUP, new BigDecimal("500000"), TEN, TEN),
                        new DeliveredShipment.Fee(FeeKind.SHIPPING_FEE, null, new BigDecimal("100000"), TEN, TEN)),
                orderUnits, cupCartons * 50L + lidCartons * 100L);
    }

    private EInvoice.Snapshot drawUp(DeliveredShipment delivered) {
        when(shipments.find(ORDER, delivered.shipmentId())).thenReturn(Optional.of(delivered));
        EInvoiceDrafts.DrawnUp drawn = drafts.drawUp(ORDER, delivered.shipmentId());
        assertThat(drawn.created()).isTrue();
        return drawn.invoice();
    }

    @Test
    @DisplayName("the first delivery: cartons x the carton price, the plate fee whole, its share of the shipping fee")
    void theFirstDelivery() {
        EInvoice.Snapshot invoice = drawUp(shipment(UUID.randomUUID(), 20, 5));
        verify(invoices).lockOrder(ORDER);

        assertThat(invoice.status()).isEqualTo(EInvoiceStatus.DRAFT);
        assertThat(invoice.issueDate()).isEqualTo(LocalDate.of(2026, 11, 12));
        assertThat(invoice.orderNumber()).isEqualTo("SO-20261101-0007");
        assertThat(invoice.contractNumber()).isEqualTo("HD-20261101-0007");
        assertThat(invoice.lines()).extracting(EInvoiceLine::lineNo, EInvoiceLine::kind, EInvoiceLine::sku,
                EInvoiceLine::unit, EInvoiceLine::quantity, EInvoiceLine::unitsPerCarton,
                line -> line.unitPrice().toPlainString(), line -> line.amount().toPlainString(),
                line -> line.taxAmount().toPlainString()).containsExactly(
                // 20 cartons x (50 x 2,000) and 5 cartons x (100 x 500)
                tuple(1, EInvoiceLine.Kind.GOODS, CUP, "Thùng", 20, 50, "100000", "2000000", "200000"),
                tuple(2, EInvoiceLine.Kind.GOODS, LID, "Thùng", 5, 100, "50000", "250000", "25000"),
                // the plate fee whole; 1,500 of the order's 3,000 pieces -> half of the shipping fee
                tuple(3, EInvoiceLine.Kind.FEE, CUP, "Lần", 1, null, "500000", "500000", "50000"),
                tuple(4, EInvoiceLine.Kind.FEE, null, "Lần", 1, null, "50000", "50000", "5000"));
        assertThat(invoice.lines().get(2).feeKind()).isEqualTo(EInvoiceLine.FeeKind.PLATE_FEE);
        assertThat(invoice.lines().get(2).itemName()).isEqualTo("Phí khuôn / bản in (" + CUP + ")");
        assertThat(invoice.lines().get(3).feeKind()).isEqualTo(EInvoiceLine.FeeKind.SHIPPING_FEE);
        assertThat(invoice.lines().get(3).itemName()).isEqualTo("Phí vận chuyển (lần giao SO-20261101-0007-S1)");
        assertThat(invoice.subtotal()).isEqualByComparingTo("2800000");
        assertThat(invoice.taxTotal()).isEqualByComparingTo("280000");
        assertThat(invoice.grandTotal()).isEqualByComparingTo("3080000");
        assertThat(invoice.amountInWords()).isEqualTo("Ba triệu không trăm tám mươi nghìn đồng");
    }

    @Test
    @DisplayName("a later delivery carries no plate fee, and the shipping shares of all deliveries add up to the fee")
    void laterDeliveries() {
        EInvoice.Snapshot first = drawUp(shipment(UUID.randomUUID(), 13, 0));    // 650 pieces
        EInvoice.Snapshot second = drawUp(shipment(UUID.randomUUID(), 13, 3));   // 950 pieces
        EInvoice.Snapshot third = drawUp(shipment(UUID.randomUUID(), 14, 7));    // 1,400 pieces

        assertThat(first.lines()).extracting(EInvoiceLine::feeKind).containsExactly(null,
                EInvoiceLine.FeeKind.PLATE_FEE, EInvoiceLine.FeeKind.SHIPPING_FEE);
        assertThat(second.lines()).extracting(EInvoiceLine::feeKind).as("no plate fee after the first delivery")
                .containsExactly(null, null, EInvoiceLine.FeeKind.SHIPPING_FEE);
        assertThat(third.lines()).extracting(EInvoiceLine::feeKind).containsExactly(null, null,
                EInvoiceLine.FeeKind.SHIPPING_FEE);
        BigDecimal shipping = BigDecimal.ZERO;
        for (EInvoice.Snapshot invoice : List.of(first, second, third)) {
            shipping = shipping.add(invoice.lines().getLast().amount());
        }
        // 650, 950 and 1,400 of 3,000 pieces: 21,667 + 31,666 + 46,667
        assertThat(first.lines().getLast().amount()).isEqualByComparingTo("21667");
        assertThat(second.lines().getLast().amount()).isEqualByComparingTo("31666");
        assertThat(third.lines().getLast().amount()).isEqualByComparingTo("46667");
        assertThat(shipping).as("the order's shipping fee, to the dong").isEqualByComparingTo("100000");
    }

    @Test
    @DisplayName("review finding 1: deliveries recorded against the carrier's clock - the plate fee once, the shipping "
            + "fee once")
    void deliveriesRecordedOutOfTimeOrder() {
        // An order of 1,000 pieces. Shipment A (400) is recorded first, delivered 10/11 09:00. Shipment B (600) is
        // recorded afterwards from a carrier report that puts its delivery at 09/11 16:00 - before A's.
        EInvoice.Snapshot a = drawUp(shipment(UUID.randomUUID(), 8, 0, 1000, Instant.parse("2026-11-10T02:00:00Z")));
        EInvoice.Snapshot b = drawUp(shipment(UUID.randomUUID(), 12, 0, 1000, Instant.parse("2026-11-09T09:00:00Z")));

        assertThat(a.lines()).extracting(EInvoiceLine::feeKind, line -> line.amount().toPlainString())
                .containsExactly(tuple(null, "800000"), tuple(EInvoiceLine.FeeKind.PLATE_FEE, "500000"),
                        tuple(EInvoiceLine.FeeKind.SHIPPING_FEE, "40000"));
        // B is the earlier delivery by the carrier's clock and the second invoice: no plate fee again, and the rest
        // of the shipping fee - not a share measured from "nothing delivered before".
        assertThat(b.lines()).extracting(EInvoiceLine::feeKind, line -> line.amount().toPlainString())
                .containsExactly(tuple(null, "1200000"), tuple(EInvoiceLine.FeeKind.SHIPPING_FEE, "60000"));
        assertThat(b.issueDate()).as("each invoice is still dated its own delivery")
                .isEqualTo(LocalDate.of(2026, 11, 9));
        assertThat(a.subtotal().add(b.subtotal())).as("goods 2,000,000 + plate 500,000 + shipping 100,000")
                .isEqualByComparingTo("2600000");

        // Three deliveries recorded in an order unlike their times: the shares still add up to the fee.
        saved.clear();
        BigDecimal shipping = BigDecimal.ZERO;
        int plateFees = 0;
        Instant[] carrierTimes = {Instant.parse("2026-11-12T02:00:00Z"), Instant.parse("2026-11-10T02:00:00Z"),
                Instant.parse("2026-11-11T02:00:00Z")};
        int[] cartons = {7, 6, 7};
        for (int i = 0; i < 3; i++) {
            EInvoice.Snapshot invoice = drawUp(shipment(UUID.randomUUID(), cartons[i], 0, 1000, carrierTimes[i]));
            for (EInvoiceLine line : invoice.lines()) {
                if (line.feeKind() == EInvoiceLine.FeeKind.SHIPPING_FEE) {
                    shipping = shipping.add(line.amount());
                } else if (line.feeKind() == EInvoiceLine.FeeKind.PLATE_FEE) {
                    plateFees++;
                }
            }
        }
        assertThat(plateFees).isEqualTo(1);
        assertThat(shipping).isEqualByComparingTo("100000");
    }

    @Test
    @DisplayName("review finding 2: part of the order closed between two deliveries - the invoices still carry the fee")
    void aClosureBetweenDeliveries() {
        // 5,000 pieces ordered; 40 cartons (2,000) delivered: 40,000 of the 100,000 shipping fee.
        EInvoice.Snapshot first = drawUp(shipment(UUID.randomUUID(), 40, 0, 5000, DELIVERED_AT));
        assertThat(first.lines().getLast().amount()).isEqualByComparingTo("40000");
        // 1,000 pieces are closed: the order now means to deliver 4,000, and the next 2,000 complete it.
        EInvoice.Snapshot second = drawUp(shipment(UUID.randomUUID(), 40, 0, 4000, DELIVERED_AT));
        assertThat(second.lines().getLast().feeKind()).isEqualTo(EInvoiceLine.FeeKind.SHIPPING_FEE);
        assertThat(second.lines().getLast().amount()).as("60,000 - not the 50,000 of a fee re-measured against 4,000")
                .isEqualByComparingTo("60000");
        assertThat(second.lines().getLast().taxAmount()).isEqualByComparingTo("6000");
    }

    @Test
    @DisplayName("a voided draft's fees are free again: the invoice drawn up in its place carries them")
    void aVoidedDraftGivesItsFeesBack() {
        UUID shipmentId = UUID.randomUUID();
        EInvoice.Snapshot draft = drawUp(shipment(shipmentId, 20, 5));
        EInvoice voided = saved.getFirst();
        voided.voidDraft("drawn up by mistake", null, DELIVERED_AT);

        EInvoice.Snapshot again = drawUp(shipment(shipmentId, 20, 5));

        assertThat(again.id()).isNotEqualTo(draft.id());
        assertThat(again.lines()).extracting(EInvoiceLine::feeKind, line -> line.amount().toPlainString())
                .containsExactly(tuple(null, "2000000"), tuple(null, "250000"),
                        tuple(EInvoiceLine.FeeKind.PLATE_FEE, "500000"), tuple(EInvoiceLine.FeeKind.SHIPPING_FEE, "50000"));
    }

    @Test
    @DisplayName("review finding 4: a line whose order fixed no VAT rate is flagged, whatever rate was looked up")
    void aLineWithoutVatOnTheOrderIsFlagged() {
        UUID shipmentId = UUID.randomUUID();
        DeliveredShipment delivered = new DeliveredShipment(ORDER, "SO-20261101-0007", CUSTOMER, null, shipmentId,
                null, null, DELIVERED_AT, "VND",
                List.of(new DeliveredShipment.Line(LINE_CUP, CUP, "Ly giay 12oz", 10, 50, 500,
                        new BigDecimal("2000"), TEN, null)), List.of(), 500, 500);

        EInvoice.Snapshot invoice = drawUp(delivered);

        assertThat(invoice.lines().getFirst().taxAmount()).as("the day's rate is on the draft: 1,000,000 at 10%")
                .isEqualByComparingTo("100000");
        assertThat(invoice.warnings()).as("and the draft is not issued without the accountant")
                .containsExactly(EInvoice.Warning.TAX_RATE_NOT_ON_CONTRACT);

        // A fee without a rate on the order is flagged the same way.
        saved.clear();
        DeliveredShipment feeOnly = new DeliveredShipment(ORDER, "SO-20261101-0007", CUSTOMER, null,
                UUID.randomUUID(), null, null, DELIVERED_AT, "VND", shipment(shipmentId, 1, 0).lines(),
                List.of(new DeliveredShipment.Fee(FeeKind.SHIPPING_FEE, null, new BigDecimal("100000"), TEN, null)),
                50, 50);
        assertThat(drawUp(feeOnly).warnings()).containsExactly(EInvoice.Warning.TAX_RATE_NOT_ON_CONTRACT);
    }

    @Test
    @DisplayName("review finding 7: a shipment whose invoice was replaced gets no second original (E4 decides)")
    void aReplacedOriginalIsNotDrawnUpAgain() {
        UUID shipmentId = UUID.randomUUID();
        when(invoices.hasReplacedOriginalOfShipment(shipmentId)).thenReturn(true);

        assertThatThrownBy(() -> drafts.drawUp(ORDER, shipmentId)).extracting(EInvoiceDraftsTest::code)
                .isEqualTo(ErrorCode.EINVOICE_NOT_INVOICEABLE);
        verify(shipments, never()).find(any(), any());
        verify(invoices, never()).save(any());
    }

    @Test
    @DisplayName("the rate of the day of delivery is the invoice's; where it is not the contract's, the draft is flagged")
    void theRateOfTheDay() {
        UUID shipmentId = UUID.randomUUID();
        BigDecimal eight = new BigDecimal("8.00");
        DeliveredShipment delivered = new DeliveredShipment(ORDER, "SO-20261101-0007", CUSTOMER, null, shipmentId,
                null, null, DELIVERED_AT, "VND",
                List.of(new DeliveredShipment.Line(LINE_CUP, CUP, "Ly giay 12oz", 10, 50, 500,
                        new BigDecimal("2000"), eight, TEN)),
                List.of(new DeliveredShipment.Fee(FeeKind.SHIPPING_FEE, null, new BigDecimal("100000"), eight, TEN)),
                500, 500);

        EInvoice.Snapshot invoice = drawUp(delivered);

        assertThat(invoice.lines()).extracting(line -> line.taxRate().toPlainString(),
                line -> line.taxAmount().toPlainString()).containsExactly(tuple("8.00", "80000"),
                tuple("8.00", "8000"));
        assertThat(invoice.lines().getLast().itemName()).as("no shipment code to name").isEqualTo("Phí vận chuyển");
        assertThat(invoice.warnings()).containsExactly(EInvoice.Warning.TAX_RATE_DIFFERS_FROM_CONTRACT);
    }

    @Test
    @DisplayName("a line not ordered in cartons is counted in pieces at the piece's price")
    void piecesWhenNotInCartons() {
        UUID shipmentId = UUID.randomUUID();
        DeliveredShipment delivered = new DeliveredShipment(ORDER, "SO-20261101-0007", CUSTOMER, null, shipmentId,
                null, null, DELIVERED_AT, "VND",
                List.of(new DeliveredShipment.Line(LINE_CUP, CUP, "Ly giay 12oz", null, null, 30,
                        new BigDecimal("2000"), TEN, TEN)), List.of(), 30, 30);

        EInvoiceLine line = drawUp(delivered).lines().getFirst();

        assertThat(line.unit()).isEqualTo("Cái");
        assertThat(line.quantity()).isEqualTo(30);
        assertThat(line.unitsPerCarton()).isNull();
        assertThat(line.amount()).isEqualByComparingTo("60000");
    }

    @Test
    @DisplayName("the seller and the buyer are copied: the buyer from its legal profile, with its invoice e-mail")
    void thePartiesAreCopied() {
        EInvoice.Snapshot invoice = drawUp(shipment(UUID.randomUUID(), 20, 5));

        assertThat(invoice.seller().name()).isEqualTo("CONG TY TNHH BAO BI");
        assertThat(invoice.seller().taxCode()).isEqualTo("0312345678");
        assertThat(invoice.seller().address()).isEqualTo("1 Le Loi, P. Ben Nghe, TP HCM");
        assertThat(invoice.buyer().name()).isEqualTo("Cong ty Tra Sua");
        assertThat(invoice.buyer().taxCode()).isEqualTo("0398765432");
        assertThat(invoice.buyer().address()).isEqualTo("12 Nguyen Hue, TP HCM");
        assertThat(invoice.buyer().email()).isEqualTo("ke.toan@trasua.example.com");
        assertThat(invoice.warnings()).isEmpty();
    }

    @Test
    @DisplayName("a customer without a legal profile still gets its draft - from its record, without an address, flagged")
    void aBuyerWithoutLegalProfile() {
        when(legalProfiles.legalProfile(CUSTOMER)).thenReturn(Optional.empty());
        when(customers.findById(CUSTOMER)).thenReturn(Optional.of(new CustomerSummary(CUSTOMER, null, "Cong ty Tra Sua",
                "lien.he@trasua.example.com", null, null, null, "ACTIVE", 0, DELIVERED_AT)));

        EInvoice.Snapshot invoice = drawUp(shipment(UUID.randomUUID(), 20, 5));

        assertThat(invoice.buyer().name()).isEqualTo("Cong ty Tra Sua");
        assertThat(invoice.buyer().taxCode()).isNull();
        assertThat(invoice.buyer().address()).isNull();
        assertThat(invoice.buyer().email()).as("the contact e-mail: the invoice e-mail's default")
                .isEqualTo("lien.he@trasua.example.com");
        assertThat(invoice.warnings()).containsExactly(EInvoice.Warning.BUYER_PROFILE_INCOMPLETE);
        verify(events).publishEvent(new com.stockflow.contracts.EInvoiceBuyerIncomplete(invoice.id(), invoice.code(),
                invoice.orderId(), invoice.orderNumber(), CUSTOMER,
                List.of(com.stockflow.contracts.EInvoiceBuyerIncomplete.Missing.TAX_CODE,
                        com.stockflow.contracts.EInvoiceBuyerIncomplete.Missing.ADDRESS)));
    }

    @Test
    @DisplayName("HĐ-8: a buyer without an invoice e-mail is flagged on its own, and Sales are told what is missing")
    void aBuyerWithoutInvoiceEmail() {
        when(legalProfiles.legalProfile(CUSTOMER)).thenReturn(Optional.of(new CustomerLegalProfile(CUSTOMER,
                "Cong ty Tra Sua", "0398765432", "12 Nguyen Hue, TP HCM", "Tran Van B", "Giam doc", null, null,
                3)));

        EInvoice.Snapshot invoice = drawUp(shipment(UUID.randomUUID(), 20, 5));

        assertThat(invoice.buyer().email()).isNull();
        assertThat(invoice.warnings()).containsExactly(EInvoice.Warning.BUYER_EMAIL_MISSING);
        verify(events).publishEvent(new com.stockflow.contracts.EInvoiceBuyerIncomplete(invoice.id(), invoice.code(),
                invoice.orderId(), invoice.orderNumber(), CUSTOMER,
                List.of(com.stockflow.contracts.EInvoiceBuyerIncomplete.Missing.EMAIL)));
    }

    @Test
    @DisplayName("a complete buyer tells Sales nothing")
    void aCompleteBuyerTellsNobody() {
        drawUp(shipment(UUID.randomUUID(), 20, 5));

        verify(events, never()).publishEvent(any(Object.class));
    }

    @Test
    @DisplayName("21 BR-01: a shipment that has its invoice gets no second one - the one in force is returned")
    void oneInvoicePerShipment() {
        EInvoice inForce = EInvoiceFixtures.draft();
        UUID shipmentId = inForce.shipmentId();
        when(invoices.findLiveOriginalOfShipment(shipmentId)).thenReturn(Optional.of(inForce));

        EInvoiceDrafts.DrawnUp drawn = drafts.drawUp(inForce.orderId(), shipmentId);

        assertThat(drawn.created()).isFalse();
        assertThat(drawn.invoice().id()).isEqualTo(inForce.id());
        verify(shipments, never()).find(any(), any());
        verify(invoices, never()).save(any());
    }

    @Test
    @DisplayName("nothing is drawn up for a shipment that is not delivered, in another currency, or without a seller")
    void notInvoiceable() {
        UUID shipmentId = UUID.randomUUID();
        when(shipments.find(ORDER, shipmentId)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> drafts.drawUp(ORDER, shipmentId)).extracting(EInvoiceDraftsTest::code)
                .isEqualTo(ErrorCode.EINVOICE_NOT_INVOICEABLE);

        DeliveredShipment dollars = new DeliveredShipment(ORDER, "SO-1", CUSTOMER, null, shipmentId, null, null,
                DELIVERED_AT, "USD", shipment(shipmentId, 1, 0).lines(), List.of(), 50, 50);
        when(shipments.find(ORDER, shipmentId)).thenReturn(Optional.of(dollars));
        assertThatThrownBy(() -> drafts.drawUp(ORDER, shipmentId)).extracting(EInvoiceDraftsTest::code)
                .isEqualTo(ErrorCode.EINVOICE_NOT_INVOICEABLE);

        DeliveredShipment nothing = new DeliveredShipment(ORDER, "SO-1", CUSTOMER, null, shipmentId, null, null,
                DELIVERED_AT, "VND", List.of(), shipment(shipmentId, 1, 0).fees(), 50, 0);
        when(shipments.find(ORDER, shipmentId)).thenReturn(Optional.of(nothing));
        assertThatThrownBy(() -> drafts.drawUp(ORDER, shipmentId)).as("fees alone are not a delivery")
                .extracting(EInvoiceDraftsTest::code).isEqualTo(ErrorCode.EINVOICE_NOT_INVOICEABLE);

        when(shipments.find(ORDER, shipmentId)).thenReturn(Optional.of(shipment(shipmentId, 1, 0)));
        EInvoiceDrafts noSeller = new EInvoiceDrafts(invoices, shipments, legalProfiles, customers,
                new SellerProperties("CONG TY", " ", "1 Le Loi", "A", "Giam doc"), events, clock, providers);
        assertThatThrownBy(() -> noSeller.drawUp(ORDER, shipmentId)).extracting(EInvoiceDraftsTest::code)
                .isEqualTo(ErrorCode.SELLER_PROFILE_UNAVAILABLE);
        verify(invoices, never()).save(any());
    }

    @Test
    @DisplayName("E0 L6: a delivery without a delivery time is refused with its own code, never dated today")
    void aDeliveryWithoutATimeIsRefused() {
        UUID shipmentId = UUID.randomUUID();
        when(shipments.find(ORDER, shipmentId)).thenReturn(Optional.of(shipment(shipmentId, 1, 0, 3000, null)));
        assertThatThrownBy(() -> drafts.drawUp(ORDER, shipmentId)).extracting(EInvoiceDraftsTest::code)
                .isEqualTo(ErrorCode.EINVOICE_DELIVERY_TIME_MISSING);
        verify(invoices, never()).save(any());
    }

    @Test
    @DisplayName("the accountant corrects the buyer and a line's name on a draft, against the version read")
    void revise() {
        EInvoice draft = EInvoiceFixtures.draft();
        UUID line = draft.lines().getFirst().id();
        when(invoices.findByIdForUpdate(draft.id())).thenReturn(Optional.of(draft));

        EInvoice.Snapshot revised = drafts.revise(new EInvoiceDrafts.Revise(draft.id(), 0, " Cong ty TNHH Tra Sua ",
                "0398 765 432 001", null, " KE.TOAN@TraSua.example.com ", Map.of(line, "Ly giay 12oz in logo")));

        assertThat(revised.buyer().name()).isEqualTo("Cong ty TNHH Tra Sua");
        assertThat(revised.buyer().taxCode()).as("13 digits: a dependent unit's 10-3").isEqualTo("0398765432-001");
        assertThat(revised.buyer().address()).as("left out: unchanged").isEqualTo(EInvoiceFixtures.BUYER.address());
        assertThat(revised.buyer().email()).isEqualTo("ke.toan@trasua.example.com");
        assertThat(revised.lines().getFirst().itemName()).isEqualTo("Ly giay 12oz in logo");
        assertThat(revised.grandTotal()).isEqualByComparingTo(draft.snapshot().grandTotal());

        assertThatThrownBy(() -> drafts.revise(new EInvoiceDrafts.Revise(draft.id(), 5, null, null, null, null, null)))
                .as("a stale version").extracting(EInvoiceDraftsTest::code).isEqualTo(ErrorCode.OPTIMISTIC_LOCK);
        for (String wrong : new String[] {"12345", "03987654321", "0398765432-01", "abcdefghij"}) {
            assertThatThrownBy(() -> drafts.revise(new EInvoiceDrafts.Revise(draft.id(), 0, null, wrong, null, null,
                    null))).as("tax code %s", wrong).extracting(EInvoiceDraftsTest::code)
                    .isEqualTo(ErrorCode.VALIDATION_FAILED);
        }
        assertThatThrownBy(() -> drafts.revise(new EInvoiceDrafts.Revise(draft.id(), 0, null, null, null, "khong phai",
                null))).extracting(EInvoiceDraftsTest::code).isEqualTo(ErrorCode.VALIDATION_FAILED);

        // Sent blank: cleared, and the draft waits for it.
        EInvoice.Snapshot cleared = drafts.revise(new EInvoiceDrafts.Revise(draft.id(), 0, null, " ", null, null,
                null));
        assertThat(cleared.buyer().taxCode()).isNull();
        assertThat(cleared.warnings()).containsExactly(EInvoice.Warning.BUYER_PROFILE_INCOMPLETE);
    }

    @Test
    @DisplayName("the buyer is copied again from the profile; an invoice that is not a draft is not touched")
    void refreshBuyer() {
        EInvoice draft = EInvoice.drawUpOriginal(UUID.randomUUID(), "EINV-20261112-0009",
                new EInvoice.Delivery(ORDER, "SO-1", null, UUID.randomUUID(), null, null, CUSTOMER,
                        LocalDate.of(2026, 11, 12)), EInvoiceFixtures.SELLER,
                new com.stockflow.invoicing.internal.domain.InvoiceParty("Cong ty Tra Sua", null, null, null),
                EInvoiceFixtures.lines(), false, false);
        when(invoices.findByIdForUpdate(draft.id())).thenReturn(Optional.of(draft));

        EInvoice.Snapshot refreshed = drafts.refreshBuyer(draft.id(), 0);
        assertThat(refreshed.buyer().taxCode()).isEqualTo("0398765432");
        assertThat(refreshed.buyer().email()).isEqualTo("ke.toan@trasua.example.com");
        assertThat(refreshed.warnings()).isEmpty();

        EInvoice issued = EInvoiceFixtures.in(EInvoiceStatus.ISSUED);
        when(invoices.findByIdForUpdate(issued.id())).thenReturn(Optional.of(issued));
        when(legalProfiles.legalProfile(issued.customerId())).thenReturn(Optional.of(new CustomerLegalProfile(
                issued.customerId(), "Ten Moi", "0300000000", "Dia chi moi", "A", "B", "moi@example.com", null, 1)));
        assertThatThrownBy(() -> drafts.refreshBuyer(issued.id(), 0)).extracting(EInvoiceDraftsTest::code)
                .isEqualTo(ErrorCode.EINVOICE_NOT_DRAFT);
        assertThat(issued.buyer()).as("21 BR-06: an issued invoice keeps the buyer it was issued to")
                .isEqualTo(EInvoiceFixtures.BUYER);

        when(invoices.findByIdForUpdate(any())).thenReturn(Optional.empty());
        assertThatThrownBy(() -> drafts.refreshBuyer(UUID.randomUUID(), 0)).extracting(EInvoiceDraftsTest::code)
                .isEqualTo(ErrorCode.EINVOICE_NOT_FOUND);
    }

    @Test
    @DisplayName("21 §4.5: a delivery corrected to a failure voids the shipment's draft - an invoice at the provider is "
            + "marked to be settled when it answers, an issued one left for its reduction")
    void aCorrectedDeliveryVoidsTheDraft() {
        UUID noInvoice = UUID.randomUUID();
        assertThat(drafts.voidForCorrectedDelivery(ORDER, noInvoice)).isEqualTo(EInvoiceDrafts.CorrectionOutcome.NO_INVOICE);

        for (EInvoiceStatus unsent : new EInvoiceStatus[] {EInvoiceStatus.DRAFT, EInvoiceStatus.REJECTED}) {
            EInvoice invoice = EInvoiceFixtures.in(unsent);
            when(invoices.findLiveOriginalOfShipment(invoice.shipmentId())).thenReturn(Optional.of(invoice));
            when(invoices.findByIdForUpdate(invoice.id())).thenReturn(Optional.of(invoice));

            assertThat(drafts.voidForCorrectedDelivery(invoice.orderId(), invoice.shipmentId())).as("%s", unsent)
                    .isEqualTo(EInvoiceDrafts.CorrectionOutcome.VOIDED);
            assertThat(invoice.status()).isEqualTo(EInvoiceStatus.VOIDED_DRAFT);
            assertThat(invoice.snapshot().voidedBy()).as("the system's doing").isNull();
            assertThat(invoice.snapshot().voidReason()).contains("corrected to a failure");
        }
        EInvoice atProvider = EInvoiceFixtures.in(EInvoiceStatus.SUBMITTING);
        when(invoices.findLiveOriginalOfShipment(atProvider.shipmentId())).thenReturn(Optional.of(atProvider));
        when(invoices.findByIdForUpdate(atProvider.id())).thenReturn(Optional.of(atProvider));
        assertThat(drafts.voidForCorrectedDelivery(atProvider.orderId(), atProvider.shipmentId()))
                .isEqualTo(EInvoiceDrafts.CorrectionOutcome.AWAITING_PROVIDER);
        assertThat(atProvider.status()).as("it may exist in law: never voided").isEqualTo(EInvoiceStatus.SUBMITTING);
        verify(invoices).markDeliveryFailed(atProvider.id(), clock.instant());

        EInvoice issued = EInvoiceFixtures.in(EInvoiceStatus.ISSUED);
        when(invoices.findLiveOriginalOfShipment(issued.shipmentId())).thenReturn(Optional.of(issued));
        when(invoices.findByIdForUpdate(issued.id())).thenReturn(Optional.of(issued));
        assertThat(drafts.voidForCorrectedDelivery(issued.orderId(), issued.shipmentId()))
                .isEqualTo(EInvoiceDrafts.CorrectionOutcome.LEFT_FOR_ADJUSTMENT);
        assertThat(issued.status()).isEqualTo(EInvoiceStatus.ISSUED);
        verify(invoices, never()).markDeliveryFailed(eq(issued.id()), any());
    }

    @Test
    @DisplayName("WF-05 HĐ-3: an invoice marked while at the provider is reduced in full once issued, voided once "
            + "refused, and left alone while it waits or when it was never marked")
    void anAnswerForAFailedDeliveryIsSettled() {
        when(invoices.correctionsOf(any())).thenReturn(EInvoice.Corrections.NONE);

        EInvoice issued = EInvoiceFixtures.in(EInvoiceStatus.ISSUED);
        UUID shipment = issued.snapshot().shipmentId();
        when(invoices.findById(issued.id())).thenReturn(Optional.of(issued));
        when(invoices.findByIdForUpdate(issued.id())).thenReturn(Optional.of(issued));
        when(invoices.findLiveOriginalOfShipment(shipment)).thenReturn(Optional.of(issued));
        when(invoices.deliveryFailed(issued.id())).thenReturn(true);

        EInvoiceDrafts.Settled settled = drafts.settleCorrectedDelivery(issued.id());
        assertThat(settled.settlement()).isEqualTo(EInvoiceDrafts.Settlement.REVERSED);
        assertThat(settled.released()).isTrue();
        assertThat(settled.deliveredAgain()).as("the shipment is not delivered now").isFalse();
        EInvoice reversal = saved.stream().filter(i -> i.type() == EInvoiceType.ADJUSTMENT).findFirst().orElseThrow();
        assertThat(reversal.snapshot().correctionBasis()).isEqualTo(CorrectionBasis.DELIVERY_FAILED);
        assertThat(reversal.snapshot().originalEInvoiceId()).isEqualTo(issued.id());
        verify(invoices).markReversed(issued.id(), clock.instant());
        verify(events).publishEvent(argThat((Object e) -> e instanceof EInvoiceNeedsAttention attention
                && attention.cause() == EInvoiceNeedsAttention.Cause.DELIVERY_FAILED_REVERSAL_DRAWN_UP
                && attention.einvoiceId().equals(reversal.id())));

        EInvoice refused = EInvoiceFixtures.in(EInvoiceStatus.REJECTED);
        when(invoices.findById(refused.id())).thenReturn(Optional.of(refused));
        when(invoices.findByIdForUpdate(refused.id())).thenReturn(Optional.of(refused));
        when(invoices.deliveryFailed(refused.id())).thenReturn(true);
        EInvoiceDrafts.Settled voided = drafts.settleCorrectedDelivery(refused.id());
        assertThat(voided.settlement()).isEqualTo(EInvoiceDrafts.Settlement.VOIDED);
        assertThat(voided.deliveredAgain()).isFalse();
        assertThat(refused.status()).as("never corrected and sent again").isEqualTo(EInvoiceStatus.VOIDED_DRAFT);
        assertThat(drafts.settleCorrectedDelivery(refused.id()).settlement()).as("heard again")
                .isEqualTo(EInvoiceDrafts.Settlement.DONE_BEFORE);

        EInvoice waiting = EInvoiceFixtures.in(EInvoiceStatus.SUBMITTING);
        when(invoices.findById(waiting.id())).thenReturn(Optional.of(waiting));
        when(invoices.findByIdForUpdate(waiting.id())).thenReturn(Optional.of(waiting));
        when(invoices.deliveryFailed(waiting.id())).thenReturn(true);
        assertThat(drafts.settleCorrectedDelivery(waiting.id()).settlement())
                .isEqualTo(EInvoiceDrafts.Settlement.WAITING);

        EInvoice unmarked = EInvoiceFixtures.in(EInvoiceStatus.REJECTED);
        when(invoices.findById(unmarked.id())).thenReturn(Optional.of(unmarked));
        when(invoices.findByIdForUpdate(unmarked.id())).thenReturn(Optional.of(unmarked));
        assertThat(drafts.settleCorrectedDelivery(unmarked.id()).settlement())
                .isEqualTo(EInvoiceDrafts.Settlement.WAITING);
        assertThat(unmarked.status()).as("a refusal of a delivered shipment is the accountant's to correct")
                .isEqualTo(EInvoiceStatus.REJECTED);
    }

    @Test
    @DisplayName("review finding 5: the shipment delivered after all before the answer was settled - an issued invoice "
            + "stands (no reduction, nothing drawn up again); a refused one loses its mark and is told as a refusal")
    void anAnswerForAShipmentDeliveredAfterAllIsKept() {
        when(invoices.correctionsOf(any())).thenReturn(EInvoice.Corrections.NONE);
        EInvoice issued = EInvoiceFixtures.in(EInvoiceStatus.ISSUED);
        UUID shipment = issued.snapshot().shipmentId();
        when(invoices.findById(issued.id())).thenReturn(Optional.of(issued));
        when(invoices.findByIdForUpdate(issued.id())).thenReturn(Optional.of(issued));
        when(invoices.findLiveOriginalOfShipment(shipment)).thenReturn(Optional.of(issued));
        when(invoices.deliveryFailed(issued.id())).thenReturn(true);
        when(shipments.find(issued.orderId(), shipment)).thenReturn(Optional.of(shipment(shipment, 20, 0)));

        EInvoiceDrafts.Settled kept = drafts.settleCorrectedDelivery(issued.id());
        assertThat(kept.settlement()).isEqualTo(EInvoiceDrafts.Settlement.DELIVERED_AFTER_ALL);
        assertThat(kept.released()).as("nothing to draw up again").isFalse();
        verify(invoices, never()).markReversed(any(), any());
        assertThat(saved).as("no reduction").noneMatch(i -> i.type() == EInvoiceType.ADJUSTMENT);

        EInvoice refused = EInvoiceFixtures.in(EInvoiceStatus.REJECTED);
        when(invoices.findById(refused.id())).thenReturn(Optional.of(refused));
        when(invoices.findByIdForUpdate(refused.id())).thenReturn(Optional.of(refused));
        when(invoices.deliveryFailed(refused.id())).thenReturn(true);
        when(shipments.find(refused.orderId(), refused.snapshot().shipmentId()))
                .thenReturn(Optional.of(shipment(refused.snapshot().shipmentId(), 20, 0)));
        assertThat(drafts.settleCorrectedDelivery(refused.id()).settlement())
                .isEqualTo(EInvoiceDrafts.Settlement.DELIVERED_AFTER_ALL);
        assertThat(refused.status()).as("corrected and sent again as any refusal").isEqualTo(EInvoiceStatus.REJECTED);
        verify(invoices).clearDeliveryFailed(refused.id());
        verify(events).publishEvent(argThat((Object e) -> e instanceof EInvoiceNeedsAttention attention
                && attention.cause() == EInvoiceNeedsAttention.Cause.REJECTED
                && attention.einvoiceId().equals(refused.id())));
    }

    @Test
    @DisplayName("review finding 5: corrected back to delivered while the provider has the invoice - its mark is "
            + "taken back; a marked refusal not settled yet is told as a refusal")
    void aDeliveryRestoredTakesTheMarkBack() {
        EInvoice atProvider = EInvoiceFixtures.in(EInvoiceStatus.SUBMITTING);
        EInvoice refused = EInvoiceFixtures.in(EInvoiceStatus.REJECTED);
        UUID shipment = atProvider.snapshot().shipmentId();
        when(invoices.findUnsettledDeliveryFailedOfShipment(shipment)).thenReturn(List.of(atProvider, refused));
        when(invoices.findByIdForUpdate(atProvider.id())).thenReturn(Optional.of(atProvider));
        when(invoices.findByIdForUpdate(refused.id())).thenReturn(Optional.of(refused));
        when(invoices.clearDeliveryFailed(any())).thenReturn(true);

        assertThat(drafts.restoreDelivered(atProvider.orderId(), shipment)).isEqualTo(2);

        verify(invoices).clearDeliveryFailed(atProvider.id());
        verify(invoices).clearDeliveryFailed(refused.id());
        verify(events, times(1)).publishEvent(any(EInvoiceNeedsAttention.class));
        verify(events).publishEvent(argThat((Object e) -> e instanceof EInvoiceNeedsAttention attention
                && attention.einvoiceId().equals(refused.id())));
    }

    @Test
    @DisplayName("audit r2 M-3 (HĐ-3 step 4): delivered again on a LATER day is a new delivery - the issued invoice of "
            + "the failed day is reduced and released for a new original, never kept as if the goods passed that day")
    void aRedeliveryOnAnotherDayIsSettledAsAFailure() {
        when(invoices.correctionsOf(any())).thenReturn(EInvoice.Corrections.NONE);
        EInvoice issued = EInvoiceFixtures.in(EInvoiceStatus.ISSUED);
        UUID shipment = issued.snapshot().shipmentId();
        when(invoices.findById(issued.id())).thenReturn(Optional.of(issued));
        when(invoices.findByIdForUpdate(issued.id())).thenReturn(Optional.of(issued));
        when(invoices.findLiveOriginalOfShipment(shipment)).thenReturn(Optional.of(issued));
        when(invoices.deliveryFailed(issued.id())).thenReturn(true);
        when(shipments.find(issued.orderId(), shipment)).thenReturn(Optional.of(
                shipment(shipment, 20, 0, 3000, Instant.parse("2026-11-14T03:00:00Z"))));

        EInvoiceDrafts.Settled settled = drafts.settleCorrectedDelivery(issued.id());

        assertThat(settled.settlement()).isEqualTo(EInvoiceDrafts.Settlement.REVERSED);
        assertThat(settled.released()).isTrue();
        assertThat(settled.deliveredAgain()).as("the caller draws the 14th's original up").isTrue();
        verify(invoices).markReversed(issued.id(), clock.instant());
    }

    @Test
    @DisplayName("audit r2 M-3: delivered again on a later day while the invoice is at the provider - its mark stays, "
            + "so the provider's answer settles it as a failure and the new day gets its own original")
    void aRedeliveryOnAnotherDayKeepsTheMark() {
        EInvoice atProvider = EInvoiceFixtures.in(EInvoiceStatus.SUBMITTING);
        UUID shipment = atProvider.snapshot().shipmentId();
        when(invoices.findUnsettledDeliveryFailedOfShipment(shipment)).thenReturn(List.of(atProvider));
        when(invoices.findByIdForUpdate(atProvider.id())).thenReturn(Optional.of(atProvider));
        when(shipments.find(atProvider.orderId(), shipment)).thenReturn(Optional.of(
                shipment(shipment, 20, 0, 3000, Instant.parse("2026-11-14T03:00:00Z"))));

        assertThat(drafts.restoreDelivered(atProvider.orderId(), shipment)).isZero();

        verify(invoices, never()).clearDeliveryFailed(any());
    }

    @Test
    @DisplayName("audit r2 M-3 (BE-29 kept for the same day): an issued invoice reduced for a failure, delivered again "
            + "on a later day - the reduction stands and the invoice stays reversed; nothing of the new day is voided")
    void aRedeliveryOnAnotherDayTakesNoReductionBack() {
        EInvoice reversed = EInvoiceFixtures.in(EInvoiceStatus.ISSUED);
        UUID shipment = reversed.snapshot().shipmentId();
        when(invoices.findReversedOfShipment(shipment)).thenReturn(Optional.of(reversed));
        when(shipments.find(reversed.orderId(), shipment)).thenReturn(Optional.of(
                shipment(shipment, 20, 0, 3000, Instant.parse("2026-11-14T03:00:00Z"))));

        assertThat(drafts.restoreDelivered(reversed.orderId(), shipment)).isZero();

        verify(invoices, never()).clearReversed(any());
        verify(invoices, never()).findLiveDeliveryFailedReductionOf(any());
        assertThat(saved).as("nothing voided").isEmpty();
    }

    @Test
    @DisplayName("second review, finding 1: a correction to a failure heard after the shipment was corrected back to "
            + "delivered changes nothing - its draft is not voided, its invoice not reduced or marked")
    void aLateFailureOfADeliveredShipmentChangesNothing() {
        EInvoice draft = EInvoiceFixtures.in(EInvoiceStatus.DRAFT);
        UUID shipment = draft.snapshot().shipmentId();
        when(invoices.findLiveOriginalOfShipment(shipment)).thenReturn(Optional.of(draft));
        when(invoices.findByIdForUpdate(draft.id())).thenReturn(Optional.of(draft));
        when(shipments.find(draft.orderId(), shipment)).thenReturn(Optional.of(shipment(shipment, 20, 0)));

        assertThat(drafts.voidForCorrectedDelivery(draft.orderId(), shipment))
                .isEqualTo(EInvoiceDrafts.CorrectionOutcome.NO_INVOICE);
        assertThat(drafts.reverseForCorrectedDelivery(draft.orderId(), shipment)).isEmpty();
        assertThat(draft.status()).isEqualTo(EInvoiceStatus.DRAFT);
        verify(invoices, never()).markDeliveryFailed(any(), any());
        verify(invoices, never()).markReversed(any(), any());
    }

    @Test
    @DisplayName("review finding 4: a replacement of the issued original on its way when the delivery is corrected - "
            + "drawn up or refused, it is voided and the original left for its reduction; at the provider, it is the "
            + "one marked")
    void aReplacementOnItsWayAtTheCorrection() {
        EInvoice original = EInvoiceFixtures.in(EInvoiceStatus.ISSUED);
        EInvoice draft = EInvoiceFixtures.replacement(original, 20);
        when(invoices.findLiveOriginalOfShipment(original.shipmentId())).thenReturn(Optional.of(original));
        when(invoices.findByIdForUpdate(original.id())).thenReturn(Optional.of(original));
        when(invoices.findPendingReplacementOf(original.id())).thenReturn(Optional.of(draft));
        when(invoices.findByIdForUpdate(draft.id())).thenReturn(Optional.of(draft));

        assertThat(drafts.voidForCorrectedDelivery(original.orderId(), original.shipmentId()))
                .isEqualTo(EInvoiceDrafts.CorrectionOutcome.LEFT_FOR_ADJUSTMENT);
        assertThat(draft.status()).isEqualTo(EInvoiceStatus.VOIDED_DRAFT);
        assertThat(original.status()).isEqualTo(EInvoiceStatus.ISSUED);

        EInvoice other = EInvoiceFixtures.in(EInvoiceStatus.ISSUED);
        EInvoice atProvider = EInvoiceFixtures.agreed(EInvoiceFixtures.replacement(other, 20));
        atProvider.submit(EInvoiceFixtures.SERIES, null, EInvoiceFixtures.NOW);
        when(invoices.findLiveOriginalOfShipment(other.shipmentId())).thenReturn(Optional.of(other));
        when(invoices.findByIdForUpdate(other.id())).thenReturn(Optional.of(other));
        when(invoices.findPendingReplacementOf(other.id())).thenReturn(Optional.of(atProvider));
        when(invoices.findByIdForUpdate(atProvider.id())).thenReturn(Optional.of(atProvider));

        assertThat(drafts.voidForCorrectedDelivery(other.orderId(), other.shipmentId()))
                .isEqualTo(EInvoiceDrafts.CorrectionOutcome.AWAITING_PROVIDER);
        verify(invoices).markDeliveryFailed(atProvider.id(), clock.instant());
        verify(invoices, never()).markDeliveryFailed(eq(other.id()), any());
    }

    @Test
    @DisplayName("review finding 4: a marked replacement the provider refused is voided, and the original it would "
            + "have replaced - still in force - reduced in full")
    void aRefusedReplacementLeavesItsOriginalReduced() {
        when(invoices.correctionsOf(any())).thenReturn(EInvoice.Corrections.NONE);
        EInvoice original = EInvoiceFixtures.in(EInvoiceStatus.ISSUED);
        EInvoice replacement = EInvoiceFixtures.agreed(EInvoiceFixtures.replacement(original, 20));
        replacement.submit(EInvoiceFixtures.SERIES, null, EInvoiceFixtures.NOW);
        replacement.rejected("INVALID_BUYER_TAX_CODE", "sai ma so thue");
        UUID shipment = original.snapshot().shipmentId();
        when(invoices.findById(replacement.id())).thenReturn(Optional.of(replacement));
        when(invoices.findByIdForUpdate(replacement.id())).thenReturn(Optional.of(replacement));
        when(invoices.findByIdForUpdate(original.id())).thenReturn(Optional.of(original));
        when(invoices.findLiveOriginalOfShipment(shipment)).thenReturn(Optional.of(original));
        when(invoices.deliveryFailed(replacement.id())).thenReturn(true);

        EInvoiceDrafts.Settled settled = drafts.settleCorrectedDelivery(replacement.id());

        assertThat(settled.settlement()).isEqualTo(EInvoiceDrafts.Settlement.REVERSED);
        assertThat(replacement.status()).isEqualTo(EInvoiceStatus.VOIDED_DRAFT);
        EInvoice reversal = saved.stream().filter(i -> i.type() == EInvoiceType.ADJUSTMENT).findFirst().orElseThrow();
        assertThat(reversal.snapshot().originalEInvoiceId()).isEqualTo(original.id());
        assertThat(reversal.snapshot().correctionBasis()).isEqualTo(CorrectionBasis.DELIVERY_FAILED);
        verify(invoices).markReversed(original.id(), clock.instant());
    }

    @Test
    @DisplayName("WF-05 review, defect 4: a draft drawn up before a rule existed is checked again just before the "
            + "automatic issuing - a rate that is no longer the day's, or no e-mail, holds it back with its warning")
    void theAutomaticIssuingChecksADraftAgain() {
        UUID shipment = UUID.randomUUID();
        drawUp(shipment(shipment, 20, 0));
        EInvoice draft = saved.getLast();
        when(invoices.findByIdForUpdate(draft.id())).thenReturn(Optional.of(draft));

        assertThat(drafts.recheckForAutomaticIssue(draft.id())).as("nothing changed: sent").isTrue();
        assertThat(draft.snapshot().warnings()).isEmpty();

        // The reduction to 8% was entered after the draft was drawn up at 10%; the contract said 10%.
        BigDecimal eight = new BigDecimal("8.00");
        DeliveredShipment now = shipment(shipment, 20, 0);
        when(shipments.find(ORDER, shipment)).thenReturn(Optional.of(new DeliveredShipment(now.orderId(),
                now.orderNumber(), now.customerId(), now.contractNumber(), now.shipmentId(), now.shipmentCode(), null,
                now.deliveredAt(), now.currency(), now.lines().stream().map(l -> new DeliveredShipment.Line(
                        l.orderLineId(), l.sku(), l.name(), l.cartons(), l.unitsPerCarton(), l.units(), l.unitPrice(),
                        eight, l.contractTaxRate())).toList(),
                now.fees().stream().map(fee -> new DeliveredShipment.Fee(fee.kind(), fee.sku(), fee.amount(), eight,
                        fee.contractTaxRate())).toList(), now.orderUnits(), now.unitsInShipment())));

        assertThat(drafts.recheckForAutomaticIssue(draft.id())).isFalse();
        assertThat(draft.snapshot().warnings()).containsExactly(EInvoice.Warning.TAX_RATE_OUT_OF_DATE);
        verify(invoices, times(2)).save(draft);
        assertThat(drafts.recheckForAutomaticIssue(draft.id())).as("a draft with a warning is not taken").isFalse();

        // A draft drawn up before the e-mail became a warning (HĐ-8): its buyer has none. Stored, and since WF-05
        // Q-22 (BR-06) it holds nothing back: the e-mail is not invoice content, the original leaves on its day.
        UUID other = UUID.randomUUID();
        when(legalProfiles.legalProfile(CUSTOMER)).thenReturn(Optional.of(new CustomerLegalProfile(CUSTOMER,
                "Cong ty Tra Sua", "0398765432", "12 Nguyen Hue, TP HCM", "Tran Van B", "Giam doc", null, null, 3)));
        drawUp(shipment(other, 20, 0));
        EInvoice noEmail = saved.getLast();
        EInvoice old = EInvoice.restore(EInvoiceFixtures.withoutWarnings(noEmail.snapshot()));
        when(invoices.findByIdForUpdate(old.id())).thenReturn(Optional.of(old));
        assertThat(drafts.recheckForAutomaticIssue(old.id())).isTrue();
        assertThat(old.snapshot().warnings()).containsExactly(EInvoice.Warning.BUYER_EMAIL_MISSING);

        // Its delivery corrected to a failure since: not sent, left to the correction, nothing stored.
        UUID failed = UUID.randomUUID();
        when(legalProfiles.legalProfile(CUSTOMER)).thenReturn(Optional.of(new CustomerLegalProfile(CUSTOMER,
                "Cong ty Tra Sua", "0398765432", "12 Nguyen Hue, TP HCM", "Tran Van B", "Giam doc",
                "ke.toan@trasua.example.com", null, 3)));
        drawUp(shipment(failed, 20, 0));
        EInvoice orphan = saved.getLast();
        when(invoices.findByIdForUpdate(orphan.id())).thenReturn(Optional.of(orphan));
        when(shipments.find(ORDER, failed)).thenReturn(Optional.empty());
        assertThat(drafts.recheckForAutomaticIssue(orphan.id())).isFalse();
        assertThat(orphan.snapshot().warnings()).isEmpty();
    }

    private static ErrorCode code(Throwable thrown) {
        assertThat(thrown).isInstanceOf(BusinessException.class);
        return ((BusinessException) thrown).errorCode();
    }

    /** The order's shipping fee of 100,000 whole, the order now meaning to deliver {@code orderUnits} pieces. */
    private OrderShippingFee shippingFee(long orderUnits) {
        return shippingFee(orderUnits, DELIVERED_AT);
    }

    /** The same, its last delivery at {@code lastDeliveredAt} (null: nothing was delivered). */
    private OrderShippingFee shippingFee(long orderUnits, Instant lastDeliveredAt) {
        return new OrderShippingFee(ORDER, "SO-20261101-0007", CUSTOMER, "HD-20261101-0007", "VND",
                new DeliveredShipment.Fee(FeeKind.SHIPPING_FEE, null, new BigDecimal("100000"), TEN, TEN), orderUnits,
                lastDeliveredAt);
    }

    @Test
    @DisplayName("integration item a: the rest closed after every delivery was invoiced - the rest of the shipping fee "
            + "goes on an original of its own, no shipment, one fee line, dated the day the rest was closed (E0 M5); "
            + "drawn up once")
    void theShippingFeeRestOnAnInvoiceOfItsOwn() {
        // 5,000 pieces ordered, 2,000 delivered and invoiced with 40,000 of the fee; the other 3,000 are closed.
        drawUp(shipment(UUID.randomUUID(), 40, 0, 5000, DELIVERED_AT));
        Instant closedAt = DELIVERED_AT.plus(java.time.Duration.ofDays(3));
        when(shipments.orderFees(ORDER, closedAt)).thenReturn(Optional.of(shippingFee(2000)));
        when(invoices.findLiveShippingFeeInvoice(ORDER)).thenAnswer(call -> saved.stream()
                .filter(invoice -> invoice.shipmentId() == null && invoice.status() != EInvoiceStatus.VOIDED_DRAFT)
                .findFirst());

        EInvoiceDrafts.DrawnUp rest = drafts.drawUpShippingFeeRest(ORDER, closedAt).orElseThrow();

        assertThat(rest.created()).isTrue();
        assertThat(rest.invoice().shipmentId()).isNull();
        assertThat(rest.invoice().issueDate()).as("the day the rest was closed, not the last delivery's: no later number under an earlier date")
                .isEqualTo(BusinessCalendar.date(closedAt))
                .isAfter(BusinessCalendar.date(DELIVERED_AT));
        assertThat(rest.invoice().lines()).singleElement().satisfies(line -> {
            assertThat(line.feeKind()).isEqualTo(EInvoiceLine.FeeKind.SHIPPING_FEE);
            assertThat(line.amount()).isEqualByComparingTo("60000");
            assertThat(line.taxAmount()).isEqualByComparingTo("6000");
        });

        EInvoiceDrafts.DrawnUp again = drafts.drawUpShippingFeeRest(ORDER, closedAt).orElseThrow();
        assertThat(again.created()).isFalse();
        assertThat(again.invoice().id()).isEqualTo(rest.invoice().id());
    }

    @Test
    @DisplayName("integration item a: while a delivery is still to be invoiced, closing draws nothing - that delivery "
            + "takes the rest of the fee")
    void aDeliveryStillToBeInvoicedTakesTheRest() {
        // 5,000 ordered, 2,000 invoiced, 1,000 closed: 2,000 more are on their way (or delivered, not drawn up yet).
        drawUp(shipment(UUID.randomUUID(), 40, 0, 5000, DELIVERED_AT));
        when(shipments.orderFees(any(), any())).thenReturn(Optional.of(shippingFee(4000)));

        assertThat(drafts.drawUpShippingFeeRest(ORDER, DELIVERED_AT)).isEmpty();
        assertThat(saved).as("nothing drawn up").hasSize(1);

        EInvoice.Snapshot last = drawUp(shipment(UUID.randomUUID(), 40, 0, 4000, DELIVERED_AT));
        assertThat(last.lines().getLast().amount()).as("the last delivery makes the fee whole")
                .isEqualByComparingTo("60000");
    }

    // ---- WF-05 BE-62 (Q-19): the plate fee of an order whose goods all came back ------------------------------------

    /** The order's fees on {@code on}: the shipping fee of 100,000 and the plate fee of 500,000 for the cups. */
    private OrderShippingFee orderFees(long orderUnits) {
        return new OrderShippingFee(ORDER, "SO-20261101-0007", CUSTOMER, "HD-20261101-0007", "VND",
                new DeliveredShipment.Fee(FeeKind.SHIPPING_FEE, null, new BigDecimal("100000"), TEN, TEN), orderUnits,
                null, List.of(new DeliveredShipment.Fee(FeeKind.PLATE_FEE, CUP, new BigDecimal("500000"), TEN, TEN)));
    }

    @Test
    @DisplayName("BE-62 (Q-19): every shipment came back - the plate fee, kept, goes on an invoice of its own (no "
            + "shipment, fees only); the failed trip's shipping fee is waived, so not on it; drawn up once")
    void thePlateFeeOfAnOrderWhoseGoodsAllCameBackIsInvoiced() {
        Instant settledAt = DELIVERED_AT.plus(java.time.Duration.ofDays(5));
        when(shipments.orderFees(ORDER, settledAt)).thenReturn(Optional.of(orderFees(0)));
        when(invoices.findLiveShippingFeeInvoice(ORDER)).thenAnswer(call -> saved.stream()
                .filter(invoice -> invoice.shipmentId() == null && invoice.status() != EInvoiceStatus.VOIDED_DRAFT)
                .findFirst());

        EInvoiceDrafts.DrawnUp plates = drafts.drawUpShippingFeeRest(ORDER, settledAt).orElseThrow();

        assertThat(plates.created()).isTrue();
        assertThat(plates.invoice().shipmentId()).isNull();
        assertThat(plates.invoice().lines()).singleElement().satisfies(line -> {
            assertThat(line.feeKind()).isEqualTo(EInvoiceLine.FeeKind.PLATE_FEE);
            assertThat(line.sku()).isEqualTo(CUP);
            assertThat(line.amount()).isEqualByComparingTo("500000");
        });
        assertThat(drafts.drawUpShippingFeeRest(ORDER, settledAt).orElseThrow().created()).as("once").isFalse();
    }

    @Test
    @DisplayName("BE-62: a plate fee a delivery's invoice already carries is not invoiced again, nor a shipping fee "
            + "the deliveries' invoices carry whole")
    void aPlateFeeCarriedByADeliveryIsNotInvoicedAgain() {
        drawUp(shipment(UUID.randomUUID(), 20, 0, 1000, DELIVERED_AT));
        when(shipments.orderFees(any(), any())).thenReturn(Optional.of(orderFees(1000)));

        assertThat(drafts.drawUpShippingFeeRest(ORDER, DELIVERED_AT)).isEmpty();
        assertThat(saved).hasSize(1);
    }

    /** {@code d} as the order tells it once value is said: the order's goods value now and what was waived. */
    private static DeliveredShipment withValue(DeliveredShipment d, String orderGoodsValue, String waived,
                                               String feeGross) {
        return new DeliveredShipment(d.orderId(), d.orderNumber(), d.customerId(), d.contractNumber(), d.shipmentId(),
                d.shipmentCode(), d.deliveryBatchId(), d.deliveredAt(), d.currency(), d.lines(), d.fees(),
                d.orderUnits(), d.unitsInShipment(), new BigDecimal(orderGoodsValue),
                new com.stockflow.order.api.ShippingFeeWaiver(new BigDecimal(waived), new BigDecimal(feeGross)));
    }

    @Test
    @DisplayName("Q-19 (owner 2026-11-23): a shipment of lids invoiced, then a shipment of cups worth far more came "
            + "back - the fee is shared by value, so the lids' invoice carried only their share; the last delivery "
            + "takes what payment keeps less that, and the closing draws nothing more")
    void theShareWaivedForAReturnedShipmentIsNotInvoiced() {
        // The order: 40 cartons of cups (4,000,000) and 10 of lids (500,000) = 4,500,000; fee 100,000 (110,000 with
        // VAT). Lids delivered first, while nothing had come back: 500,000 of 4,500,000 -> 11,111.
        EInvoice.Snapshot lids = drawUp(withValue(shipment(UUID.randomUUID(), 0, 10, 3000, DELIVERED_AT), "4500000",
                "0", "110000"));
        assertThat(lids.lines().getLast().amount()).as("by pieces it would have been a third").isEqualByComparingTo("11111");
        // 20 cartons of cups (2,000,000 before tax) came back: payment waived round(110,000 x 2,200,000 / 4,950,000)
        // = 48,889 with VAT -> 100,000 - round(100,000 x 48,889 / 110,000 = 44,444.5) = 55,555 kept. The other 20
        // cartons are delivered last and take the rest: 55,555 - 11,111. With VAT the two invoices carry 61,110 of the
        // 61,111 payment keeps: a dong of VAT rounding, never more.
        EInvoice.Snapshot cups = drawUp(withValue(shipment(UUID.randomUUID(), 20, 0, 2000, DELIVERED_AT), "2500000",
                "48889", "110000"));
        assertThat(cups.lines()).extracting(EInvoiceLine::feeKind).as("the plate fee went on the lids' invoice")
                .doesNotContain(EInvoiceLine.FeeKind.PLATE_FEE);
        assertThat(cups.lines().getLast().amount()).isEqualByComparingTo("44444");
        BigDecimal invoicedFee = lids.lines().getLast().amount().add(cups.lines().getLast().amount());
        assertThat(invoicedFee).as("what payment keeps, before tax").isEqualByComparingTo("55555");

        OrderShippingFee fees = shippingFee(2000);
        when(shipments.orderFees(any(), any())).thenReturn(Optional.of(new OrderShippingFee(fees.orderId(),
                fees.orderNumber(), fees.customerId(), fees.contractNumber(), fees.currency(), fees.fee(),
                fees.orderUnits(), fees.lastDeliveredAt(), List.of(), new com.stockflow.order.api.ShippingFeeWaiver(
                new BigDecimal("48889"), new BigDecimal("110000")))));
        assertThat(drafts.drawUpShippingFeeRest(ORDER, DELIVERED_AT)).as("nothing of the fee is left to invoice")
                .isEmpty();
    }

    @Test
    @DisplayName("Q-19 (owner 23/11): nothing delivered after a carrier return, the rest closed before it shipped - "
            + "the whole shipping fee is waived (W = the fee), keptNet = 0: the closing invoice carries plate fees only, "
            + "and the order waits for no shipping rest")
    void nothingDeliveredWaivesTheWholeFee() {
        Instant settledAt = DELIVERED_AT.plus(java.time.Duration.ofDays(5));
        OrderShippingFee fees = orderFees(0);
        when(shipments.orderFees(ORDER, settledAt)).thenReturn(Optional.of(new OrderShippingFee(fees.orderId(),
                fees.orderNumber(), fees.customerId(), fees.contractNumber(), fees.currency(), fees.fee(), 0, null,
                fees.plateFees(), new com.stockflow.order.api.ShippingFeeWaiver(new BigDecimal("110000"),
                new BigDecimal("110000")))));
        when(invoices.findLiveShippingFeeInvoice(ORDER)).thenReturn(Optional.empty());

        EInvoiceDrafts.DrawnUp closing = drafts.drawUpShippingFeeRest(ORDER, settledAt).orElseThrow();

        assertThat(closing.invoice().lines()).extracting(EInvoiceLine::feeKind)
                .containsExactly(EInvoiceLine.FeeKind.PLATE_FEE);
        assertThat(FeeAllocation.shippingFeeOwed(new BigDecimal("100000"), new BigDecimal("110000"),
                new BigDecimal("110000"))).isZero();
    }

    // ---- audit r3 LM-2: the rest of the fees decided again --------------------------------------------------------

    @Test
    @DisplayName("audit r3 LM-2 (TT-5, then GH-2 / HĐ-3, then GH-1): batch 1 delivered and invoiced with the plate fee, "
            + "batch 2 closed and its shipping share on an issued rest invoice; batch 1 then corrected to a failure and "
            + "brought back - the plate fee goes on a new rest invoice, the shipping fee payment now waives is taken off "
            + "the issued rest invoice by a reduction, and the order stops waiting; once")
    void theRestIsDecidedAgainWhenTheDeliveryIsUndone() {
        // 2,000 pieces; batch 1 (1,000) delivered: the plate fee and 50,000 of the fee on its invoice.
        EInvoice.Snapshot batchOne = drawUp(shipment(UUID.randomUUID(), 20, 0, 2000, DELIVERED_AT));
        assertThat(batchOne.lines()).extracting(EInvoiceLine::feeKind).contains(EInvoiceLine.FeeKind.PLATE_FEE);
        issue(batchOne.id(), 1);
        // Batch 2 closed before it left, nothing came back: nothing waived, the rest invoice carries the other 50,000.
        Instant closedAt = DELIVERED_AT.plus(java.time.Duration.ofDays(2));
        when(shipments.orderFees(ORDER, closedAt)).thenReturn(Optional.of(feesWaiving(1000, "0")));
        EInvoice.Snapshot rest = drafts.drawUpShippingFeeRest(ORDER, closedAt).orElseThrow().invoice();
        assertThat(rest.lines()).singleElement().satisfies(line -> {
            assertThat(line.feeKind()).isEqualTo(EInvoiceLine.FeeKind.SHIPPING_FEE);
            assertThat(line.amount()).isEqualByComparingTo("50000");
        });
        issue(rest.id(), 2);
        // Batch 1 corrected to a failure (its invoice reduced to nothing, out of the order's fees), then brought back:
        // nothing delivered, the whole fee waived (Q-19, owner 23/11).
        reversed.add(batchOne.id());
        Instant settledAt = closedAt.plus(java.time.Duration.ofDays(3));
        OrderShippingFee after = feesWaiving(0, "110000");
        when(shipments.orderFees(ORDER, settledAt)).thenReturn(Optional.of(after));
        assertThat(EInvoiceDrafts.feeRestOf(invoices, after).outstanding()).as("the order waits on it").isTrue();

        EInvoiceDrafts.DrawnUp again = drafts.drawUpShippingFeeRest(ORDER, settledAt).orElseThrow();

        assertThat(again.created()).isTrue();
        assertThat(again.invoice().id()).isNotEqualTo(rest.id());
        assertThat(again.invoice().type()).isEqualTo(EInvoiceType.ORIGINAL);
        assertThat(again.invoice().shipmentId()).isNull();
        assertThat(again.invoice().lines()).as("the plate fee, and no shipping fee: it is waived").singleElement()
                .satisfies(line -> {
                    assertThat(line.feeKind()).isEqualTo(EInvoiceLine.FeeKind.PLATE_FEE);
                    assertThat(line.sku()).isEqualTo(CUP);
                    assertThat(line.amount()).isEqualByComparingTo("500000");
                });
        EInvoice reduction = saved.stream().filter(invoice -> rest.id().equals(invoice.originalEInvoiceId()))
                .collect(java.util.stream.Collectors.collectingAndThen(java.util.stream.Collectors.toList(),
                        found -> { assertThat(found).hasSize(1); return found.getFirst(); }));
        assertThat(reduction.type()).isEqualTo(EInvoiceType.ADJUSTMENT);
        assertThat(reduction.correctionBasis()).isEqualTo(CorrectionBasis.DELIVERY_FAILED);
        assertThat(reduction.status()).as("the accountant issues it").isEqualTo(EInvoiceStatus.DRAFT);
        assertThat(reduction.lines()).singleElement().satisfies(line -> {
            assertThat(line.feeKind()).isEqualTo(EInvoiceLine.FeeKind.SHIPPING_FEE);
            assertThat(line.amount()).isEqualByComparingTo("-50000");
        });
        assertThat(EInvoiceDrafts.feeRestOf(invoices, after).outstanding()).as("nothing left to wait for").isFalse();

        int count = saved.size();
        EInvoiceDrafts.DrawnUp third = drafts.drawUpShippingFeeRest(ORDER, settledAt).orElseThrow();
        assertThat(third.created()).as("once").isFalse();
        assertThat(saved).hasSize(count);
    }

    @Test
    @DisplayName("audit r3 LM-2: the rest invoice still a draft when the delivery is undone - voided and drawn up "
            + "again with the plate fee only; one at the provider is waited for")
    void aRestDraftIsDrawnUpAgain() {
        EInvoice.Snapshot batchOne = drawUp(shipment(UUID.randomUUID(), 20, 0, 2000, DELIVERED_AT));
        issue(batchOne.id(), 1);
        Instant closedAt = DELIVERED_AT.plus(java.time.Duration.ofDays(2));
        when(shipments.orderFees(ORDER, closedAt)).thenReturn(Optional.of(feesWaiving(1000, "0")));
        EInvoice.Snapshot rest = drafts.drawUpShippingFeeRest(ORDER, closedAt).orElseThrow().invoice();
        reversed.add(batchOne.id());
        Instant settledAt = closedAt.plus(java.time.Duration.ofDays(3));
        when(shipments.orderFees(ORDER, settledAt)).thenReturn(Optional.of(feesWaiving(0, "110000")));

        EInvoiceDrafts.DrawnUp again = drafts.drawUpShippingFeeRest(ORDER, settledAt).orElseThrow();

        assertThat(saved.stream().filter(invoice -> invoice.id().equals(rest.id())).findFirst().orElseThrow().status())
                .isEqualTo(EInvoiceStatus.VOIDED_DRAFT);
        assertThat(again.created()).isTrue();
        assertThat(again.invoice().lines()).extracting(EInvoiceLine::feeKind)
                .containsExactly(EInvoiceLine.FeeKind.PLATE_FEE);
        assertThat(saved).noneMatch(invoice -> invoice.type() == EInvoiceType.ADJUSTMENT);

        // At the provider, it is not touched: decided again once it is answered.
        EInvoice redrawn = saved.stream().filter(invoice -> invoice.id().equals(again.invoice().id())).findFirst()
                .orElseThrow();
        redrawn.submit(com.stockflow.invoicing.internal.domain.EInvoiceFixtures.SERIES, null, settledAt);
        when(shipments.orderFees(ORDER, settledAt)).thenReturn(Optional.of(feesWaiving(0, "0")));
        EInvoiceDrafts.DrawnUp waiting = drafts.drawUpShippingFeeRest(ORDER, settledAt).orElseThrow();
        assertThat(waiting.created()).isFalse();
        assertThat(waiting.invoice().id()).isEqualTo(redrawn.id());
    }

    /**
     * LM-2's start: batch 1 (1,000 of 2,000 pieces) delivered and invoiced with the plate fee, the rest closed and its
     * invoice issued with the other 50,000 of the shipping fee; then batch 1 undone and brought back, the whole fee
     * waived. Returns the issued rest invoice and the fees after.
     */
    private EInvoice restIssuedThenWaived(Instant settledAt) {
        EInvoice.Snapshot batchOne = drawUp(shipment(UUID.randomUUID(), 20, 0, 2000, DELIVERED_AT));
        issue(batchOne.id(), 1);
        Instant closedAt = DELIVERED_AT.plus(java.time.Duration.ofDays(2));
        when(shipments.orderFees(ORDER, closedAt)).thenReturn(Optional.of(feesWaiving(1000, "0")));
        EInvoice.Snapshot rest = drafts.drawUpShippingFeeRest(ORDER, closedAt).orElseThrow().invoice();
        issue(rest.id(), 2);
        reversed.add(batchOne.id());
        when(shipments.orderFees(ORDER, settledAt)).thenReturn(Optional.of(feesWaiving(0, "110000")));
        return saved.stream().filter(invoice -> invoice.id().equals(rest.id())).findFirst().orElseThrow();
    }

    private void verifyPortalNotice(UUID invoiceId) {
        verify(events, org.mockito.Mockito.atLeastOnce()).publishEvent(argThat((Object e) ->
                e instanceof EInvoiceNeedsAttention attention
                        && attention.cause() == EInvoiceNeedsAttention.Cause.REDUCE_ON_PROVIDER_PORTAL
                        && attention.einvoiceId().equals(invoiceId)));
    }

    @Test
    @DisplayName("confirmation audit CF-4: the issued rest invoice was replaced before the delivery was undone - the "
            + "replacement is the rest invoice: not adjusted (Q-9), its waived 50,000 left to the provider's portal "
            + "with a notice, and the order waits for that record instead of closing with the fee still billed")
    void aReplacedRestInvoicesWaivedFeeIsLeftToThePortal() {
        Instant settledAt = DELIVERED_AT.plus(java.time.Duration.ofDays(5));
        EInvoice original = restIssuedThenWaived(settledAt);
        EInvoice replacement = EInvoice.drawUpReplacement(UUID.randomUUID(), "EINV-20261117-0009", original,
                "Sai ten nguoi mua", original.buyer(), List.of(EInvoiceLine.fee(UUID.randomUUID(), 1,
                        EInvoiceLine.FeeKind.SHIPPING_FEE, null, "Phi van chuyen phan con lai", "Lan",
                        new BigDecimal("50000"), TEN)), LocalDate.of(2026, 11, 15), EInvoice.Corrections.NONE);
        replacement.attachAgreement("einvoices/2026/11/15/agreement.pdf", "BB-03/2026", LocalDate.of(2026, 11, 15),
                LocalDate.of(2026, 11, 15));
        saved.add(replacement);
        issue(replacement.id(), 3);
        original.replaced();
        OrderShippingFee after = feesWaiving(0, "110000");

        drafts.drawUpShippingFeeRest(ORDER, settledAt);

        assertThat(saved).as("a replacement is never adjusted").noneMatch(invoice -> invoice.type()
                == EInvoiceType.ADJUSTMENT);
        verifyPortalNotice(replacement.id());
        assertThat(EInvoiceDrafts.feeRestOf(invoices, after).outstanding()).as("the order waits for the record")
                .isTrue();
        assertThat(EInvoiceDrafts.portalShareOf(invoices, after, replacement.id())).isEqualByComparingTo("50000");
        assertThat(EInvoiceDrafts.portalShareOf(invoices, after, original.id())).isZero();

        // A draw-up again keeps the plate fee's rest draft as it is: nothing voided and drawn up again.
        int count = saved.size();
        drafts.drawUpShippingFeeRest(ORDER, settledAt);
        assertThat(saved).hasSize(count).noneMatch(invoice -> invoice.status() == EInvoiceStatus.VOIDED_DRAFT);
    }

    @Test
    @DisplayName("confirmation audit CF-10: the rest invoice came from a provider no longer usable - its reduction, "
            + "voided as unsendable, is not drawn up again; the waived 50,000 is the portal's and the order waits "
            + "for it")
    void aRestReductionVoidedAsUnsendableIsNotDrawnUpAgain() {
        Instant settledAt = DELIVERED_AT.plus(java.time.Duration.ofDays(5));
        EInvoice rest = restIssuedThenWaived(settledAt);
        OrderShippingFee after = feesWaiving(0, "110000");
        drafts.drawUpShippingFeeRest(ORDER, settledAt);
        EInvoice reduction = saved.stream().filter(invoice -> rest.id().equals(invoice.originalEInvoiceId()))
                .findFirst().orElseThrow();
        assertThat(EInvoiceDrafts.portalShareOf(invoices, after, rest.id())).as("drawn up here").isZero();

        // The accountant voids it: no provider can send it (EINVOICE_ORIGINAL_PROVIDER_UNAVAILABLE).
        reduction.voidDraft("SePay khong nhan hoa don cua nha cung cap cu", EInvoice.VoidReasonCode.UNSENDABLE_REVERSAL,
                UUID.randomUUID(), settledAt);
        when(invoices.hasVoidedUnsendableReversal(rest.id())).thenReturn(true);
        int count = saved.size();

        drafts.drawUpShippingFeeRest(ORDER, settledAt);

        assertThat(saved).as("not drawn up again, to be voided again").hasSize(count);
        verifyPortalNotice(rest.id());
        assertThat(EInvoiceDrafts.feeRestOf(invoices, after).outstanding()).isTrue();
        assertThat(EInvoiceDrafts.portalShareOf(invoices, after, rest.id())).isEqualByComparingTo("50000");
    }

    // ---- WF-05 BE-25 (V8): the manual issue makes the automatic issue's checks ------------------------------------

    @Test
    @DisplayName("BE-25: a draft whose shipment is no longer delivered is not issued by hand either "
            + "(EINVOICE_NOT_INVOICEABLE)")
    void aDraftOfAShipmentNoLongerDeliveredIsNotIssued() {
        UUID shipmentId = UUID.randomUUID();
        EInvoice.Snapshot draft = drawUp(shipment(shipmentId, 20, 0));
        when(invoices.findByIdForUpdate(draft.id())).thenAnswer(call -> saved.stream()
                .filter(invoice -> invoice.id().equals(draft.id())).findFirst());
        when(shipments.find(ORDER, shipmentId)).thenReturn(Optional.empty());

        assertThat(code(catchThrowable(() -> drafts.recheckForIssue(draft.id(), draft.version(), Set.of()))))
                .isEqualTo(ErrorCode.EINVOICE_NOT_INVOICEABLE);
    }

    @Test
    @DisplayName("BE-25, Q-21: a product that lost its tax class since the draft was drawn up, and a buyer the "
            + "customer's profile now names otherwise, are what the accountant must acknowledge; the warning is "
            + "stored on the draft either way")
    void whatChangedSinceTheDraftMustBeAcknowledged() {
        UUID shipmentId = UUID.randomUUID();
        EInvoice.Snapshot draft = drawUp(shipment(shipmentId, 20, 0));
        when(invoices.findByIdForUpdate(draft.id())).thenAnswer(call -> saved.stream()
                .filter(invoice -> invoice.id().equals(draft.id())).findFirst());
        DeliveredShipment now = shipment(shipmentId, 20, 0);
        DeliveredShipment classLost = new DeliveredShipment(now.orderId(), now.orderNumber(), now.customerId(),
                now.contractNumber(), now.shipmentId(), now.shipmentCode(), now.deliveryBatchId(), now.deliveredAt(),
                now.currency(), List.of(new DeliveredShipment.Line(LINE_CUP, CUP, "Ly giay 12oz", 20, 50, 1000,
                        new BigDecimal("2000"), TEN, TEN, true)), now.fees(), now.orderUnits(), now.unitsInShipment());
        when(shipments.find(ORDER, shipmentId)).thenReturn(Optional.of(classLost));
        when(legalProfiles.legalProfile(CUSTOMER)).thenReturn(Optional.of(new CustomerLegalProfile(CUSTOMER,
                "Cong ty Tra Sua Moi", "0398765432", "12 Nguyen Hue, TP HCM", "Tran Van B", "Giam doc",
                "ke.toan@trasua.example.com", null, 4)));

        EInvoiceDrafts.IssueCheck check = drafts.recheckForIssue(draft.id(), draft.version(), Set.of());
        assertThat(check.unacknowledged()).containsExactlyInAnyOrder("TAX_CLASS_UNKNOWN",
                EInvoiceDrafts.BUYER_PROFILE_CHANGED);
        assertThat(saved.stream().filter(invoice -> invoice.id().equals(draft.id())).findFirst().orElseThrow()
                .snapshot().warnings()).contains(EInvoice.Warning.TAX_CLASS_UNKNOWN);

        EInvoiceDrafts.IssueCheck acknowledged = drafts.recheckForIssue(draft.id(), check.version(),
                Set.of("TAX_CLASS_UNKNOWN", EInvoiceDrafts.BUYER_PROFILE_CHANGED));
        assertThat(acknowledged.unacknowledged()).isEmpty();
        assertThat(code(catchThrowable(() -> drafts.recheckForIssue(draft.id(), check.version() + 7, Set.of()))))
                .isEqualTo(ErrorCode.OPTIMISTIC_LOCK);
    }

    // ---- HOP-DONG-API-2 C3.2: the address-change surcharge, carried whole, once ---------------------------------------

    private static DeliveredShipment.AddressChangeFee surcharge(String amount, BigDecimal rate, BigDecimal fixed) {
        return new DeliveredShipment.AddressChangeFee(UUID.randomUUID(), java.time.LocalDate.of(2026, 11, 2),
                new BigDecimal(amount), rate, fixed);
    }

    /** {@link #shipment} with the order's address-change surcharges. */
    private DeliveredShipment surcharged(UUID shipmentId, int cupCartons, long orderUnits,
                                         DeliveredShipment.AddressChangeFee... fees) {
        DeliveredShipment plain = shipment(shipmentId, cupCartons, 0, orderUnits, DELIVERED_AT);
        return new DeliveredShipment(plain.orderId(), plain.orderNumber(), plain.customerId(), plain.contractNumber(),
                plain.shipmentId(), plain.shipmentCode(), plain.deliveryBatchId(), plain.deliveredAt(), plain.currency(),
                plain.lines(), plain.fees(), plain.orderUnits(), plain.unitsInShipment(), plain.orderGoodsValue(),
                plain.shippingFeeWaiver(), List.of(fees));
    }

    private static List<EInvoiceLine> surchargeLines(EInvoice.Snapshot invoice) {
        return invoice.lines().stream().filter(line -> line.feeKind() == EInvoiceLine.FeeKind.ADDRESS_CHANGE_FEE)
                .toList();
    }

    @Test
    @DisplayName("C3.2: the first delivery's draft carries the surcharge as one fee line at the day's STANDARD rate, "
            + "beside its share of the shipping fee; the next delivery's carries none")
    void theFirstDeliveryCarriesTheSurchargeWhole() {
        EInvoice.Snapshot first = drawUp(surcharged(UUID.randomUUID(), 20, 3000, surcharge("1000000", TEN, TEN)));

        assertThat(surchargeLines(first)).singleElement().satisfies(line -> {
            assertThat(line.kind()).isEqualTo(EInvoiceLine.Kind.FEE);
            assertThat(line.sku()).isNull();
            assertThat(line.orderLineId()).isNull();
            assertThat(line.quantity()).isEqualTo(1);
            assertThat(line.amount()).isEqualByComparingTo("1000000");
            assertThat(line.taxRate()).isEqualByComparingTo("10");
            assertThat(line.taxAmount()).isEqualByComparingTo("100000");
            assertThat(line.itemName()).isEqualTo("Phụ phí vận chuyển do đổi địa điểm giao hàng");
        });
        assertThat(first.lines().getLast().feeKind()).as("after the order's fee lines")
                .isEqualTo(EInvoiceLine.FeeKind.ADDRESS_CHANGE_FEE);
        assertThat(first.lines()).anyMatch(line -> line.feeKind() == EInvoiceLine.FeeKind.SHIPPING_FEE);
        assertThat(first.warnings()).doesNotContain(EInvoice.Warning.TAX_RATE_DIFFERS_FROM_CONTRACT);

        EInvoice.Snapshot second = drawUp(surcharged(UUID.randomUUID(), 20, 3000, surcharge("1000000", TEN, TEN)));
        assertThat(surchargeLines(second)).isEmpty();
    }

    @Test
    @DisplayName("C3.2, BE-2 review m2: two changes of 15,005 at 8% and of 1,000,005 at 10% are a line each, each at the "
            + "rate its change fixed: the invoice states exactly the VAT the fee items collected (1,200 + 100,001), "
            + "where one line of their sum would state another; the one fixed at 8% on a day of 10% is flagged, never "
            + "recomputed (D34)")
    void twoSurchargesAreALineEachAtTheirOwnVat() {
        BigDecimal eight = new BigDecimal("8.00");
        // As the fee items collected them (ShippingAddressChangeService.surchargeTax: Vat.of, half up, per change).
        BigDecimal collectedVat = new BigDecimal("1200").add(new BigDecimal("100001"));
        EInvoice.Snapshot invoice = drawUp(surcharged(UUID.randomUUID(), 20, 3000, surcharge("15005", TEN, eight),
                surcharge("1000005", TEN, TEN)));

        assertThat(surchargeLines(invoice)).hasSize(2);
        assertThat(surchargeLines(invoice).get(0)).satisfies(line -> {
            assertThat(line.amount()).isEqualByComparingTo("15005");
            assertThat(line.taxRate()).as("the rate the change fixed, not the day's").isEqualByComparingTo("8");
            assertThat(line.taxAmount()).isEqualByComparingTo("1200");
        });
        assertThat(surchargeLines(invoice).get(1)).satisfies(line -> {
            assertThat(line.amount()).isEqualByComparingTo("1000005");
            assertThat(line.taxRate()).isEqualByComparingTo("10");
            assertThat(line.taxAmount()).isEqualByComparingTo("100001");
        });
        assertThat(surchargeLines(invoice).stream().map(EInvoiceLine::taxAmount).reduce(BigDecimal.ZERO,
                BigDecimal::add)).as("what was collected").isEqualByComparingTo(collectedVat);
        assertThat(EInvoiceLine.vat(new BigDecimal("1015010"), TEN)).as("one line of the sum would not")
                .isNotEqualByComparingTo(collectedVat);
        assertThat(invoice.warnings()).as("the day's 10% is not the 8% the first change fixed")
                .contains(EInvoice.Warning.TAX_RATE_DIFFERS_FROM_CONTRACT);

        EInvoice.Snapshot next = drawUp(surcharged(UUID.randomUUID(), 20, 3000, surcharge("15005", TEN, eight),
                surcharge("1000005", TEN, TEN)));
        assertThat(surchargeLines(next)).as("both carried once").isEmpty();
    }

    @Test
    @DisplayName("C3.2, D34: a surcharge line keeps its change's rate; when the day's STANDARD rate is another by the "
            + "time the draft is issued, the draft is flagged TAX_RATE_DIFFERS_FROM_CONTRACT, not recomputed, and the "
            + "automatic issuing leaves it to the accountant")
    void aSurchargeFixedAtAnotherRateThanTheDaysIsFlagged() {
        UUID shipment = UUID.randomUUID();
        EInvoice.Snapshot drawn = drawUp(surcharged(shipment, 20, 3000, surcharge("1000000", TEN, TEN)));
        assertThat(drawn.warnings()).as("the day's rate is the change's").isEmpty();
        EInvoice draft = saved.getLast();
        when(invoices.findByIdForUpdate(draft.id())).thenReturn(Optional.of(draft));

        // The day's STANDARD rate is 8% now; the change fixed - and its fee item collected - 10%.
        when(shipments.find(ORDER, shipment)).thenReturn(Optional.of(surcharged(shipment, 20, 3000,
                surcharge("1000000", new BigDecimal("8.00"), TEN))));

        assertThat(drafts.recheckForAutomaticIssue(draft.id())).isFalse();
        assertThat(draft.snapshot().warnings()).containsExactly(EInvoice.Warning.TAX_RATE_DIFFERS_FROM_CONTRACT);
        assertThat(surchargeLines(draft.snapshot())).singleElement().satisfies(line -> {
            assertThat(line.taxRate()).as("still the change's rate").isEqualByComparingTo("10");
            assertThat(line.taxAmount()).isEqualByComparingTo("100000");
        });
    }

    @Test
    @DisplayName("C3.2: an invoice that carried it and is reduced in full leaves it to the next original")
    void aReversedInvoiceLeavesTheSurchargeToTheNext() {
        EInvoice.Snapshot first = drawUp(surcharged(UUID.randomUUID(), 20, 3000, surcharge("1000000", TEN, TEN)));
        reversed.add(first.id());

        EInvoice.Snapshot next = drawUp(surcharged(UUID.randomUUID(), 20, 3000, surcharge("1000000", TEN, TEN)));
        assertThat(surchargeLines(next)).singleElement()
                .satisfies(line -> assertThat(line.amount()).isEqualByComparingTo("1000000"));
    }

    /** The order's fees for its rest: the shipping fee, the cups' plate fee and the surcharges. */
    private OrderShippingFee restFees(long orderUnits, DeliveredShipment.AddressChangeFee... fees) {
        OrderShippingFee plain = orderFees(orderUnits);
        return new OrderShippingFee(plain.orderId(), plain.orderNumber(), plain.customerId(), plain.contractNumber(),
                plain.currency(), plain.fee(), plain.orderUnits(), plain.lastDeliveredAt(), plain.plateFees(),
                plain.shippingFeeWaiver(), List.of(fees));
    }

    @Test
    @DisplayName("C3.2: every shipment came back, the deliveries are over - the rest invoice carries the surcharge "
            + "after the plate fee, at the rate its change fixed, and stands on the next call (without / carries)")
    void theRestInvoiceCarriesTheSurchargeNoDeliveryCarried() {
        Instant settledAt = DELIVERED_AT.plus(java.time.Duration.ofDays(5));
        BigDecimal eight = new BigDecimal("8.00");
        when(shipments.orderFees(ORDER, settledAt)).thenReturn(Optional.of(restFees(0,
                surcharge("1000000", eight, TEN))));

        EInvoiceDrafts.DrawnUp rest = drafts.drawUpShippingFeeRest(ORDER, settledAt).orElseThrow();

        assertThat(rest.created()).isTrue();
        assertThat(rest.invoice().issueDate()).isEqualTo(BusinessCalendar.date(settledAt));
        assertThat(rest.invoice().lines()).extracting(EInvoiceLine::feeKind)
                .containsExactly(EInvoiceLine.FeeKind.PLATE_FEE, EInvoiceLine.FeeKind.ADDRESS_CHANGE_FEE);
        assertThat(surchargeLines(rest.invoice())).singleElement().satisfies(line -> {
            assertThat(line.amount()).isEqualByComparingTo("1000000");
            assertThat(line.taxRate()).as("the rate the change fixed and collected, not the closing day's")
                    .isEqualByComparingTo("10");
            assertThat(line.taxAmount()).isEqualByComparingTo("100000");
        });

        EInvoiceDrafts.DrawnUp again = drafts.drawUpShippingFeeRest(ORDER, settledAt).orElseThrow();
        assertThat(again.created()).as("measured without itself, it carries just that").isFalse();
        assertThat(again.invoice().id()).isEqualTo(rest.invoice().id());
    }

    @Test
    @DisplayName("C3.2: while the deliveries are not over the rest owes no surcharge - the next delivery carries it")
    void noSurchargeOnTheRestWhileADeliveryIsToCome() {
        EInvoiceDrafts.FeeRest rest = EInvoiceDrafts.feeRestOf(invoices, restFees(3000,
                surcharge("1000000", TEN, TEN)));
        assertThat(rest.addressChange()).isEqualByComparingTo("0");
        assertThat(rest.toDrawUp()).isFalse();
        when(shipments.orderFees(any(), any())).thenReturn(Optional.of(restFees(3000, surcharge("1000000", TEN, TEN))));
        assertThat(drafts.drawUpShippingFeeRest(ORDER, DELIVERED_AT)).isEmpty();

        EInvoiceDrafts.FeeRest over = EInvoiceDrafts.feeRestOf(invoices, restFees(0, surcharge("1000000", TEN, TEN)));
        assertThat(over.addressChange()).isEqualByComparingTo("1000000");
        assertThat(over.toDrawUp()).isTrue();
    }

    // ---- WF-05 redelivery spec PR 2 (21 BR-16): the redelivery fee, once, by its case ---------------------------------

    private static DeliveredShipment.RedeliveryFee redelivery(UUID caseId, String amount, BigDecimal rate,
                                                              BigDecimal fixed) {
        return new DeliveredShipment.RedeliveryFee(caseId, new BigDecimal(amount), rate, fixed,
                "SO-20261101-0007-S1");
    }

    /** {@link #shipment} carrying again the goods of the cases whose fees these are. */
    private DeliveredShipment redelivered(UUID shipmentId, DeliveredShipment.RedeliveryFee... fees) {
        DeliveredShipment plain = shipment(shipmentId, 20, 0, 3000, DELIVERED_AT);
        return new DeliveredShipment(plain.orderId(), plain.orderNumber(), plain.customerId(), plain.contractNumber(),
                plain.shipmentId(), plain.shipmentCode(), plain.deliveryBatchId(), plain.deliveredAt(), plain.currency(),
                plain.lines(), plain.fees(), plain.orderUnits(), plain.unitsInShipment(), plain.orderGoodsValue(),
                plain.shippingFeeWaiver(), List.of(), List.of(fees));
    }

    private static List<EInvoiceLine> redeliveryLines(EInvoice.Snapshot invoice) {
        return invoice.lines().stream().filter(line -> line.feeKind() == EInvoiceLine.FeeKind.REDELIVERY_FEE)
                .toList();
    }

    @Test
    @DisplayName("21 BR-16, review money M3: the redelivery shipment's original carries its case's fee at the rate of "
            + "the invoice day - flagged when the case fixed another; two cases of the same amount are two lines; a "
            + "second original of the order carries neither again")
    void theRedeliveryFeeRidesOnItsShipmentOncePerCase() {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        BigDecimal eight = new BigDecimal("8.00");
        EInvoice.Snapshot invoice = drawUp(redelivered(UUID.randomUUID(), redelivery(first, "500000", TEN, eight),
                redelivery(second, "500000", TEN, TEN)));

        assertThat(redeliveryLines(invoice)).hasSize(2);
        assertThat(redeliveryLines(invoice).get(0)).satisfies(line -> {
            assertThat(line.deliveryFailureCaseId()).isEqualTo(first);
            assertThat(line.sku()).isNull();
            assertThat(line.amount()).isEqualByComparingTo("500000");
            assertThat(line.taxRate()).as("the rate of the invoice day, not the 8 fixed at the decision")
                    .isEqualByComparingTo("10");
            assertThat(line.taxAmount()).isEqualByComparingTo("50000");
            assertThat(line.itemName()).isEqualTo("Phí vận chuyển giao lại hàng (lô SO-20261101-0007-S1)");
        });
        assertThat(redeliveryLines(invoice).get(1).deliveryFailureCaseId()).isEqualTo(second);
        assertThat(invoice.warnings()).contains(EInvoice.Warning.TAX_RATE_DIFFERS_FROM_CONTRACT);

        EInvoice.Snapshot next = drawUp(redelivered(UUID.randomUUID(), redelivery(first, "500000", TEN, eight),
                redelivery(second, "500000", TEN, TEN)));
        assertThat(redeliveryLines(next)).as("each case once").isEmpty();
    }

    @Test
    @DisplayName("21 BR-16: an original that carried the fee and is reduced in full leaves it to the shipment's next "
            + "original")
    void aReversedInvoiceLeavesTheRedeliveryFeeToTheNext() {
        UUID caseId = UUID.randomUUID();
        UUID shipment = UUID.randomUUID();
        EInvoice.Snapshot first = drawUp(redelivered(shipment, redelivery(caseId, "300000", TEN, TEN)));
        reversed.add(first.id());

        EInvoice.Snapshot again = drawUp(redelivered(UUID.randomUUID(), redelivery(caseId, "300000", TEN, TEN)));
        assertThat(redeliveryLines(again)).singleElement()
                .satisfies(line -> assertThat(line.deliveryFailureCaseId()).isEqualTo(caseId));
    }

    /** The order's fees for its rest, with the fees of redeliveries that never arrived. */
    private OrderShippingFee restWithRedeliveries(long orderUnits, DeliveredShipment.RedeliveryFee... fees) {
        OrderShippingFee plain = orderFees(orderUnits);
        return new OrderShippingFee(plain.orderId(), plain.orderNumber(), plain.customerId(), plain.contractNumber(),
                plain.currency(), plain.fee(), plain.orderUnits(), plain.lastDeliveredAt(), plain.plateFees(),
                plain.shippingFeeWaiver(), List.of(), List.of(fees));
    }

    @Test
    @DisplayName("Owner 2026-12-01: a redelivery that came back again - its fee charged, no delivery to carry it - "
            + "rides on the fee-rest invoice once the deliveries are over, at its case's rate; the rest stands on the "
            + "next call; never while a delivery is still to come")
    void aRedeliveryThatNeverArrivedIsInvoicedOnTheRest() {
        UUID caseId = UUID.randomUUID();
        Instant closedAt = DELIVERED_AT.plus(java.time.Duration.ofDays(9));
        EInvoiceDrafts.FeeRest early = EInvoiceDrafts.feeRestOf(invoices, restWithRedeliveries(3000,
                redelivery(caseId, "500000", TEN, TEN)));
        assertThat(early.redeliveries()).as("a delivery is still to come").isEmpty();

        when(shipments.orderFees(ORDER, closedAt)).thenReturn(Optional.of(restWithRedeliveries(0,
                redelivery(caseId, "500000", TEN, TEN))));
        EInvoiceDrafts.DrawnUp rest = drafts.drawUpShippingFeeRest(ORDER, closedAt).orElseThrow();

        assertThat(rest.created()).isTrue();
        assertThat(rest.invoice().shipmentId()).isNull();
        assertThat(redeliveryLines(rest.invoice())).singleElement().satisfies(line -> {
            assertThat(line.deliveryFailureCaseId()).isEqualTo(caseId);
            assertThat(line.amount()).isEqualByComparingTo("500000");
            assertThat(line.taxAmount()).isEqualByComparingTo("50000");
            assertThat(line.itemName()).as("it names its trip").isEqualTo("Phí vận chuyển giao lại hàng (lô SO-20261101-0007-S1)");
        });
        EInvoiceDrafts.DrawnUp again = drafts.drawUpShippingFeeRest(ORDER, closedAt).orElseThrow();
        assertThat(again.created()).as("measured without itself, it carries just that").isFalse();
        assertThat(again.invoice().id()).isEqualTo(rest.invoice().id());
    }

    @Test
    @DisplayName("Owner 2026-12-01: the fee of a redelivery that never arrived rides on the next goods invoice drawn - "
            + "another shipment's - naming its own trip; then neither a later invoice nor the rest carries it again")
    void aRedeliveryThatNeverArrivedRidesOnTheNextInvoice() {
        UUID caseId = UUID.randomUUID();
        DeliveredShipment.RedeliveryFee orphan = new DeliveredShipment.RedeliveryFee(caseId, new BigDecimal("400000"),
                TEN, TEN, "SO-20261101-0007-S2");
        EInvoice.Snapshot next = drawUp(redelivered(UUID.randomUUID(), orphan));
        assertThat(redeliveryLines(next)).singleElement().satisfies(line -> {
            assertThat(line.deliveryFailureCaseId()).isEqualTo(caseId);
            assertThat(line.itemName()).isEqualTo("Phí vận chuyển giao lại hàng (lô SO-20261101-0007-S2)");
        });
        assertThat(redeliveryLines(drawUp(redelivered(UUID.randomUUID(), orphan)))).isEmpty();
        assertThat(EInvoiceDrafts.feeRestOf(invoices, restWithRedeliveries(0, orphan)).redeliveries()).isEmpty();
    }

    @Test
    @DisplayName("Owner 2026-12-01: a redelivery fee already on an invoice in force is not put on the rest again")
    void aRedeliveryFeeInvoicedAlreadyIsNotOnTheRest() {
        UUID caseId = UUID.randomUUID();
        drawUp(redelivered(UUID.randomUUID(), redelivery(caseId, "500000", TEN, TEN)));

        EInvoiceDrafts.FeeRest rest = EInvoiceDrafts.feeRestOf(invoices, restWithRedeliveries(0,
                redelivery(caseId, "500000", TEN, TEN)));
        assertThat(rest.redeliveries()).isEmpty();
    }

    // ---- P6: the invoice follows the cartons received (21 §4.1, §4.4, BR-19; TT-9) ------------------------------------

    /** The shipment's original not voided, replaced nor reversed, as the database answers it. */
    private void liveOriginalsFromSaved() {
        when(invoices.findLiveOriginalOfShipment(any())).thenAnswer(call -> saved.stream()
                .filter(invoice -> call.getArgument(0).equals(invoice.shipmentId())
                        && invoice.type() == EInvoiceType.ORIGINAL && invoice.status() != EInvoiceStatus.VOIDED_DRAFT
                        && !reversed.contains(invoice.id()))
                .findFirst());
    }

    private List<EInvoice> adjustmentsOf(UUID originalId) {
        return saved.stream().filter(invoice -> originalId.equals(invoice.originalEInvoiceId())).toList();
    }

    @Test
    @DisplayName("P6 21 §4.1: delivered with exceptions, the draft carries the cartons received - drawn up when there "
            + "is none")
    void aDeliveryWithExceptionsIsDrawnUpByTheCartonsReceived() {
        UUID shipmentId = UUID.randomUUID();
        liveOriginalsFromSaved();
        when(shipments.find(ORDER, shipmentId)).thenReturn(Optional.of(shipment(shipmentId, 8, 0)));

        EInvoiceDrafts.CorrectionFollowed followed = drafts.followCorrectedDelivery(ORDER, shipmentId);

        assertThat(followed.outcome()).isEqualTo(EInvoiceDrafts.Followed.DRAWN_UP);
        assertThat(followed.drawn()).singleElement().satisfies(draft -> assertThat(draft.lines())
                .filteredOn(line -> line.kind() == EInvoiceLine.Kind.GOODS)
                .extracting(EInvoiceLine::orderLineId, EInvoiceLine::quantity)
                .containsExactly(tuple(LINE_CUP, 8)));
    }

    @Test
    @DisplayName("P6: a draft that says other cartons is voided and drawn up again by the new count; the same count "
            + "again changes nothing")
    void aDraftIsDrawnUpAgain() {
        UUID shipmentId = UUID.randomUUID();
        liveOriginalsFromSaved();
        EInvoice.Snapshot first = drawUp(shipment(shipmentId, 10, 0));
        when(shipments.find(ORDER, shipmentId)).thenReturn(Optional.of(shipment(shipmentId, 8, 0)));

        EInvoiceDrafts.CorrectionFollowed followed = drafts.followCorrectedDelivery(ORDER, shipmentId);

        assertThat(followed.outcome()).isEqualTo(EInvoiceDrafts.Followed.REDRAWN);
        assertThat(saved.stream().filter(i -> i.id().equals(first.id())).findFirst().orElseThrow().status())
                .isEqualTo(EInvoiceStatus.VOIDED_DRAFT);
        assertThat(followed.drawn()).singleElement().satisfies(draft -> assertThat(draft.lines())
                .filteredOn(line -> line.kind() == EInvoiceLine.Kind.GOODS).extracting(EInvoiceLine::quantity)
                .containsExactly(8));
        // P6 plan: the fee lines stay as the draft had them - the shipping fee share is not worked out again from 8.
        assertThat(followed.drawn().getFirst().lines()).filteredOn(line -> line.kind() == EInvoiceLine.Kind.FEE)
                .extracting(EInvoiceLine::feeKind, EInvoiceLine::amount)
                .containsExactlyElementsOf(first.lines().stream().filter(line -> line.kind() == EInvoiceLine.Kind.FEE)
                        .map(line -> tuple(line.feeKind(), line.amount())).toList());
        assertThat(first.lines()).as("the fixture's draft carries fee lines")
                .anyMatch(line -> line.feeKind() == EInvoiceLine.FeeKind.SHIPPING_FEE);
        assertThat(drafts.followCorrectedDelivery(ORDER, shipmentId).outcome())
                .isEqualTo(EInvoiceDrafts.Followed.UNCHANGED);
    }

    @Test
    @DisplayName("P6 BR-19, TT-9: issued, fewer cartons received - a decrease of the difference at the original's "
            + "price and rate, basis DELIVERY_CORRECTED, no fee line; more received - an increase")
    void anIssuedInvoiceIsAdjustedByTheDifference() {
        UUID shipmentId = UUID.randomUUID();
        liveOriginalsFromSaved();
        EInvoice.Snapshot original = drawUp(shipment(shipmentId, 10, 0));
        issue(original.id(), 101);
        when(shipments.find(ORDER, shipmentId)).thenReturn(Optional.of(shipment(shipmentId, 8, 0)));

        EInvoiceDrafts.CorrectionFollowed fewer = drafts.followCorrectedDelivery(ORDER, shipmentId);

        assertThat(fewer.outcome()).isEqualTo(EInvoiceDrafts.Followed.ADJUSTED);
        EInvoice.Snapshot decrease = fewer.drawn().getFirst();
        assertThat(decrease.type()).isEqualTo(EInvoiceType.ADJUSTMENT);
        assertThat(decrease.correctionBasis()).isEqualTo(CorrectionBasis.DELIVERY_CORRECTED);
        assertThat(decrease.lines()).extracting(EInvoiceLine::kind, EInvoiceLine::orderLineId, EInvoiceLine::quantity,
                EInvoiceLine::unitPrice).containsExactly(tuple(EInvoiceLine.Kind.GOODS, LINE_CUP, -2,
                new BigDecimal("100000")));
        // 2 cartons x 100,000 = 200,000 before VAT, 20,000 VAT: rounded as any line.
        assertThat(decrease.subtotal()).isEqualByComparingTo("-200000");
        assertThat(decrease.taxTotal()).isEqualByComparingTo("-20000");
        assertThat(decrease.agreementFileKey()).as("no agreement asked (q1 of P6)").isNull();

        // The decrease issued: the invoices now say 8. Corrected again to 10: an increase of 2.
        when(invoices.issuedDeliveryCorrectionLinesOf(original.id())).thenReturn(decrease.lines());
        when(shipments.find(ORDER, shipmentId)).thenReturn(Optional.of(shipment(shipmentId, 10, 0)));
        EInvoiceDrafts.CorrectionFollowed more = drafts.followCorrectedDelivery(ORDER, shipmentId);
        assertThat(more.drawn()).singleElement().satisfies(increase -> {
            assertThat(increase.lines()).extracting(EInvoiceLine::quantity).containsExactly(2);
            assertThat(increase.grandTotal()).isEqualByComparingTo("220000");
        });
    }

    @Test
    @DisplayName("P6: cartons moved from one line to another - a decrease and an increase, each one way")
    void aMoveBetweenLinesIsTwoAdjustments() {
        UUID shipmentId = UUID.randomUUID();
        liveOriginalsFromSaved();
        EInvoice.Snapshot original = drawUp(shipment(shipmentId, 10, 0));
        issue(original.id(), 102);
        when(shipments.find(ORDER, shipmentId)).thenReturn(Optional.of(shipment(shipmentId, 9, 2)));

        EInvoiceDrafts.CorrectionFollowed followed = drafts.followCorrectedDelivery(ORDER, shipmentId);

        assertThat(followed.drawn()).hasSize(2);
        assertThat(followed.drawn().get(0).lines()).extracting(EInvoiceLine::orderLineId, EInvoiceLine::quantity)
                .containsExactly(tuple(LINE_CUP, -1));
        assertThat(followed.drawn().get(1).lines()).extracting(EInvoiceLine::orderLineId, EInvoiceLine::quantity,
                EInvoiceLine::unitPrice).containsExactly(tuple(LINE_LID, 2, new BigDecimal("50000")));
        assertThat(adjustmentsOf(original.id())).hasSize(2);
    }

    @Test
    @DisplayName("P6: at the provider it is marked and followed when the provider answers; being corrected "
            + "otherwise, it is left to the accountant")
    void atTheProviderOrBeingCorrected() {
        UUID shipmentId = UUID.randomUUID();
        liveOriginalsFromSaved();
        EInvoice.Snapshot original = drawUp(shipment(shipmentId, 10, 0));
        saved.stream().filter(i -> i.id().equals(original.id())).findFirst().orElseThrow()
                .submit(EInvoiceFixtures.SERIES, null, DELIVERED_AT);
        when(shipments.find(ORDER, shipmentId)).thenReturn(Optional.of(shipment(shipmentId, 8, 0)));

        assertThat(drafts.followCorrectedDelivery(ORDER, shipmentId).outcome())
                .isEqualTo(EInvoiceDrafts.Followed.AWAITING_PROVIDER);
        verify(invoices).markDeliveryCorrected(eq(original.id()), any());

        saved.stream().filter(i -> i.id().equals(original.id())).findFirst().orElseThrow().issued(103, "SBX103",
                "SBXL103", DELIVERED_AT, "einvoices/103.xml", "einvoices/103.pdf", DELIVERED_AT);
        when(invoices.findUnissuedCorrectionsOf(original.id())).thenReturn(List.of(EInvoiceFixtures.draft()));
        assertThat(drafts.followCorrectedDelivery(ORDER, shipmentId).outcome())
                .isEqualTo(EInvoiceDrafts.Followed.LEFT_FOR_ACCOUNTANT);
        assertThat(adjustmentsOf(original.id())).isEmpty();
    }

    @Test
    @DisplayName("P6: a corrected delivery's adjustment is kept as a failed delivery's reduction - never voided by hand; "
            + "corrected again before it left, the system voids it (DELIVERY_CORRECTED_BACK) and works the difference "
            + "out again")
    void aCorrectedDeliverysAdjustmentIsKept() {
        UUID shipmentId = UUID.randomUUID();
        liveOriginalsFromSaved();
        EInvoice.Snapshot original = drawUp(shipment(shipmentId, 10, 0));
        issue(original.id(), 104);
        when(shipments.find(ORDER, shipmentId)).thenReturn(Optional.of(shipment(shipmentId, 8, 0)));
        EInvoice.Snapshot first = drafts.followCorrectedDelivery(ORDER, shipmentId).drawn().getFirst();
        EInvoice firstAdjustment = saved.stream().filter(i -> i.id().equals(first.id())).findFirst().orElseThrow();

        assertThat(catchThrowable(() -> firstAdjustment.voidDraft("nhầm", UUID.randomUUID(), DELIVERED_AT)))
                .isInstanceOf(BusinessException.class);

        // Corrected again to 9 before the decrease of 2 was issued: it goes, and a decrease of 1 takes its place.
        // What the database answers: the adjustments of the original neither voided nor issued.
        when(invoices.findUnissuedCorrectionsOf(original.id())).thenAnswer(call -> saved.stream()
                .filter(i -> original.id().equals(i.originalEInvoiceId())
                        && i.status() != EInvoiceStatus.VOIDED_DRAFT && i.status() != EInvoiceStatus.ISSUED)
                .toList());
        when(shipments.find(ORDER, shipmentId)).thenReturn(Optional.of(shipment(shipmentId, 9, 0)));
        EInvoiceDrafts.CorrectionFollowed again = drafts.followCorrectedDelivery(ORDER, shipmentId);

        assertThat(firstAdjustment.status()).isEqualTo(EInvoiceStatus.VOIDED_DRAFT);
        assertThat(firstAdjustment.snapshot().voidReasonCode()).isEqualTo(EInvoice.VoidReasonCode.DELIVERY_CORRECTED_BACK);
        assertThat(again.outcome()).isEqualTo(EInvoiceDrafts.Followed.ADJUSTED);
        assertThat(again.drawn()).singleElement().satisfies(decrease -> assertThat(decrease.lines())
                .extracting(EInvoiceLine::quantity).containsExactly(-1));
    }
}
