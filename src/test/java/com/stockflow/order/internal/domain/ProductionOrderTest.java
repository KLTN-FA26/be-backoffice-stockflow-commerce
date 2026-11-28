package com.stockflow.order.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 4A-2 (kltn-docs 17 §5.3, BR-06, BR-23, BR-24, B33): a production order's life, decided by the aggregate - the
 * coordinator sends a draft straight to its producer, with no approval step (owner, 2026-11-20); 4A-5
 * (kltn-docs 03 BR-01, BR-02, BR-10, BR-15; 17 §4.3 step 11): what can be received against it, and what a receipt
 * does to it.
 */
class ProductionOrderTest {

    private static final Instant NOW = Instant.parse("2026-11-09T03:00:00Z");
    private static final UUID COORDINATOR = UUID.randomUUID();
    private static final UUID SENDER = UUID.randomUUID();
    /** A Sales Manager of before 2026-11-20, on the historical rows restored below. */
    private static final UUID MANAGER = UUID.randomUUID();
    private static final UUID LINE = UUID.randomUUID();
    private static final UUID LINE_A = UUID.randomUUID();
    private static final UUID LINE_B = UUID.randomUUID();
    /** The order line of the lid line of {@code stored}. */
    private static final UUID LINE_B_ORDER_LINE = UUID.randomUUID();
    private static final UUID RECEIVER = UUID.randomUUID();

    private static ProductionOrder drawn(boolean firstTime) {
        return ProductionOrder.drawUp("PRD-20261109-0001", UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID(), LocalDate.of(2026, 12, 1), firstTime,
                List.of(new ProductionOrder.Line(UUID.randomUUID(), LINE, "CUP-12OZ-ACME", 8, 50, UUID.randomUUID(),
                        "a".repeat(64), null, 0)), COORDINATOR, NOW);
    }

    private static ErrorCode code(Throwable thrown) {
        return ((BusinessException) thrown).errorCode();
    }

    private static ProductionOrder.Draft draft(ProductionOrder order, int cartons, boolean sample, String waiver) {
        return new ProductionOrder.Draft(order.producerId(), LocalDate.of(2026, 11, 28),
                "deliver before noon", sample, waiver, Map.of(LINE, new ProductionOrder.LineEdit(cartons, "label A")));
    }

    @Test
    @DisplayName("17 §5.3: the edges, and nothing more")
    void edges() {
        assertThat(ProductionOrderStatus.DRAFT.next()).containsExactlyInAnyOrder(ProductionOrderStatus.SENT,
                ProductionOrderStatus.CANCELLED);
        assertThat(ProductionOrderStatus.PENDING_APPROVAL.next()).as("history only since 2026-11-20").isEmpty();
        assertThat(ProductionOrderStatus.IN_PRODUCTION.cancellable()).as("BR-06: not once mass printing started")
                .isFalse();
        for (ProductionOrderStatus terminal : EnumSet.of(ProductionOrderStatus.RECEIVED,
                ProductionOrderStatus.CANCELLED, ProductionOrderStatus.CLOSED)) {
            assertThat(terminal.next()).isEmpty();
            assertThat(terminal.open()).isFalse();
        }
        assertThat(ProductionOrderStatus.edges()).hasSize(15).contains("SAMPLE_PENDING>IN_PRODUCTION",
                "PARTIALLY_RECEIVED>CLOSED");
    }

    @Test
    @DisplayName("drawn up as a DRAFT with its history; a SKU never produced wants a print sample by default (BR-24)")
    void drawnUp() {
        ProductionOrder order = drawn(true);
        assertThat(order.status()).isEqualTo(ProductionOrderStatus.DRAFT);
        assertThat(order.sampleApprovalRequired()).isTrue();
        assertThat(order.lines().getFirst().totalUnits()).isEqualTo(400);
        assertThat(order.outstandingCartons(LINE)).isEqualTo(8);
        assertThat(order.pullChanges()).singleElement().satisfies(change -> {
            assertThat(change.from()).isNull();
            assertThat(change.to()).isEqualTo(ProductionOrderStatus.DRAFT);
        });
        assertThat(drawn(false).sampleApprovalRequired()).isFalse();
    }

    @Test
    @DisplayName("edited while a draft: never above what the batch lacks; a default sample waived only with a reason")
    void edited() {
        ProductionOrder order = drawn(true);
        assertThatThrownBy(() -> order.edit(draft(order, 9, true, null), Map.of(LINE, 8)))
                .extracting(ProductionOrderTest::code).isEqualTo(ErrorCode.PRODUCTION_ORDER_EXCEEDS_SHORTAGE);
        assertThatThrownBy(() -> order.edit(draft(order, 8, false, " "), Map.of(LINE, 8)))
                .extracting(ProductionOrderTest::code).isEqualTo(ErrorCode.VALIDATION_FAILED);
        order.edit(draft(order, 5, false, "the customer saw the same print last month"), Map.of(LINE, 8));
        assertThat(order.lines().getFirst().cartons()).isEqualTo(5);
        assertThat(order.lines().getFirst().packingRequirements()).isEqualTo("label A");
        assertThat(order.sampleApprovalRequired()).isFalse();
        assertThat(order.needByDate()).isEqualTo(LocalDate.of(2026, 11, 28));

        order.send(COORDINATOR, NOW);
        assertThatThrownBy(() -> order.edit(draft(order, 5, true, null), Map.of(LINE, 8)))
                .as("B33: settled once sent").extracting(ProductionOrderTest::code)
                .isEqualTo(ErrorCode.PRODUCTION_ORDER_STATUS_INVALID);
    }

    @Test
    @DisplayName("17 §4.3 step 7: the coordinator sends a draft to its producer - who sent it and when, no approval")
    void sendMovesADraftToSentAndRecordsWhoSentIt() {
        ProductionOrder order = drawn(false);
        order.pullChanges();

        order.send(SENDER, NOW.plusSeconds(120));

        assertThat(order.status()).isEqualTo(ProductionOrderStatus.SENT);
        assertThat(order.sentBy()).isEqualTo(SENDER);
        assertThat(order.sentAt()).isEqualTo(NOW.plusSeconds(120));
        assertThat(order.approvedBy()).as("nobody approves it any more").isNull();
        assertThat(order.approvedAt()).isNull();
        assertThat(order.submittedAt()).isNull();
        assertThat(order.sentAndOpen()).isTrue();
        assertThat(order.pullChanges()).singleElement().satisfies(change -> {
            assertThat(change.from()).isEqualTo(ProductionOrderStatus.DRAFT);
            assertThat(change.to()).isEqualTo(ProductionOrderStatus.SENT);
            assertThat(change.by()).isEqualTo(SENDER);
            assertThat(change.at()).isEqualTo(NOW.plusSeconds(120));
        });
    }

    @Test
    @DisplayName("17 §4.3 step 8: accepting keeps the coordinator's note, trimmed - who at the producer said it")
    void acceptKeepsATrimmedNote() {
        ProductionOrder order = stored(ProductionOrderStatus.SENT, false);

        order.accept(NOW.atZone(java.time.ZoneOffset.UTC).toLocalDate().plusDays(5), "  anh Hùng, Zalo  ", COORDINATOR, NOW);

        assertThat(order.status()).isEqualTo(ProductionOrderStatus.ACCEPTED);
        assertThat(order.acceptanceNote()).isEqualTo("anh Hùng, Zalo");
    }

    @Test
    @DisplayName("a blank or missing acceptance note is no note")
    void aBlankNoteIsNoNote() {
        LocalDate day = LocalDate.of(2026, 12, 20);
        ProductionOrder blank = stored(ProductionOrderStatus.SENT, false);
        blank.accept(day, "   ", COORDINATOR, NOW);
        ProductionOrder none = stored(ProductionOrderStatus.SENT, false);
        none.accept(day, null, COORDINATOR, NOW);

        assertThat(blank.acceptanceNote()).isNull();
        assertThat(none.acceptanceNote()).isNull();
    }

    @Test
    @DisplayName("an acceptance note over 500 characters is refused, and the order stays SENT")
    void aNoteOver500CharactersIsRefused() {
        ProductionOrder order = stored(ProductionOrderStatus.SENT, false);

        assertThatThrownBy(() -> order.accept(LocalDate.of(2026, 12, 20), "x".repeat(501), COORDINATOR, NOW))
                .extracting(ProductionOrderTest::code).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(order.status()).isEqualTo(ProductionOrderStatus.SENT);
        assertThat(order.acceptanceNote()).isNull();
    }

    @Test
    @DisplayName("only a draft is sent: a sent one, or one pending approval from before 2026-11-20, is refused")
    void sendRefusesAnOrderThatIsNotADraft() {
        ProductionOrder order = drawn(false);
        order.send(SENDER, NOW);
        assertThatThrownBy(() -> order.send(SENDER, NOW.plusSeconds(60))).extracting(ProductionOrderTest::code)
                .isEqualTo(ErrorCode.PRODUCTION_ORDER_STATUS_INVALID);
        assertThat(order.sentAt()).as("the first sending stays").isEqualTo(NOW);

        ProductionOrder pending = stored(ProductionOrderStatus.PENDING_APPROVAL, false);
        assertThatThrownBy(() -> pending.send(SENDER, NOW)).extracting(ProductionOrderTest::code)
                .isEqualTo(ErrorCode.PRODUCTION_ORDER_STATUS_INVALID);
        assertThat(pending.status()).isEqualTo(ProductionOrderStatus.PENDING_APPROVAL);
        assertThat(pending.sentBy()).isNull();
    }

    @Test
    @DisplayName("BR-23 rewritten: the coordinator who drew it up sends it - no second person")
    void theCoordinatorWhoDrewItUpMaySendIt() {
        ProductionOrder order = drawn(false);
        order.send(order.drawnUpBy(), NOW);
        assertThat(order.status()).isEqualTo(ProductionOrderStatus.SENT);
        assertThat(order.sentBy()).isEqualTo(COORDINATOR);
    }

    @Test
    @DisplayName("R2, 17 §4.5 / BR-26: a moved window moves a DRAFT's needed-by date; the same date, or an order "
            + "already sent, keeps it")
    void followsAMovedWindowWhileADraft() {
        ProductionOrder order = drawn(false);
        assertThat(order.followWindow(LocalDate.of(2026, 12, 1))).as("the same date").isFalse();
        assertThat(order.followWindow(null)).isFalse();
        assertThat(order.followWindow(LocalDate.of(2026, 12, 20))).isTrue();
        assertThat(order.needByDate()).isEqualTo(LocalDate.of(2026, 12, 20));

        order.send(COORDINATOR, NOW);
        assertThat(order.followWindow(LocalDate.of(2027, 1, 5))).as("sent: the coordinator tells the producer")
                .isFalse();
        assertThat(order.needByDate()).isEqualTo(LocalDate.of(2026, 12, 20));
    }

    @Test
    @DisplayName("BR-06: cancelled before mass printing, closed after it - both with a reason")
    void cancelledOrClosed() {
        ProductionOrder sent = drawn(false);
        sent.send(COORDINATOR, NOW);
        assertThatThrownBy(() -> sent.close("stopped", COORDINATOR, NOW)).extracting(ProductionOrderTest::code)
                .isEqualTo(ErrorCode.PRODUCTION_ORDER_STATUS_INVALID);
        assertThatThrownBy(() -> sent.cancel(null, COORDINATOR, NOW)).extracting(ProductionOrderTest::code)
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
        sent.cancel("the customer cancelled the order", COORDINATOR, NOW);
        assertThat(sent.status()).isEqualTo(ProductionOrderStatus.CANCELLED);
        assertThat(sent.outstandingCartons(LINE)).as("nothing more on its way").isZero();

        ProductionOrder printing = new ProductionOrder(UUID.randomUUID(), "PRD-20261109-0002", UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), LocalDate.of(2026, 12, 1),
                ProductionOrderStatus.IN_PRODUCTION, false, false, null, null, COORDINATOR, NOW, MANAGER,
                NOW, null, NOW, MANAGER, NOW, null, null, null, null, null, null, List.of(), 3L);
        assertThatThrownBy(() -> printing.cancel("too late", COORDINATOR, NOW)).extracting(ProductionOrderTest::code)
                .isEqualTo(ErrorCode.PRODUCTION_ORDER_STATUS_INVALID);
        printing.close("the producer stopped before delivering anything", COORDINATOR, NOW);
        assertThat(printing.status()).isEqualTo(ProductionOrderStatus.CLOSED);
        assertThat(printing.closingReason()).isEqualTo("the producer stopped before delivering anything");
    }

    /**
     * A production order as stored in {@code status}, two lines: 8 cartons of 50 and 2 of 50, none received - sent, when
     * it was, the way it was before 2026-11-20 (approved by the Sales Manager, who is its sender).
     */
    private static ProductionOrder stored(ProductionOrderStatus status, boolean sample) {
        boolean sent = status != ProductionOrderStatus.DRAFT && status != ProductionOrderStatus.PENDING_APPROVAL;
        boolean started = status == ProductionOrderStatus.IN_PRODUCTION
                || status == ProductionOrderStatus.PARTIALLY_RECEIVED || status == ProductionOrderStatus.RECEIVED;
        return new ProductionOrder(UUID.randomUUID(), "PRD-20261109-0003", UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), LocalDate.of(2026, 12, 1), status, sample,
                sample, null, null, COORDINATOR, sent ? NOW : null, sent ? MANAGER : null,
                sent ? NOW : null, null, sent ? NOW : null, sent ? MANAGER : null, started ? NOW : null, null, null,
                null, null, null, null,
                List.of(new ProductionOrder.Line(LINE_A, LINE, "CUP-12OZ-ACME", 8, 50, UUID.randomUUID(),
                                "a".repeat(64), null, 0),
                        new ProductionOrder.Line(LINE_B, LINE_B_ORDER_LINE, "LID-12OZ-ACME", 2, 50, UUID.randomUUID(),
                                "b".repeat(64), null, 0)), 4L);
    }

    @Test
    @DisplayName("UNH-R2-1129: before mass printing a shortage card's dropped cartons come off its lines - a line left "
            + "with none leaves it, an order left with no line is refused (cancel it); from IN_PRODUCTION nothing changes")
    void reduceCartonsBeforeMassPrinting() {
        for (ProductionOrderStatus before : EnumSet.of(ProductionOrderStatus.DRAFT, ProductionOrderStatus.SENT,
                ProductionOrderStatus.ACCEPTED, ProductionOrderStatus.SAMPLE_PENDING)) {
            ProductionOrder order = stored(before, false);
            order.reduceCartons(Map.of(LINE, 3));
            assertThat(order.lines()).as("%s: 3 of 8 cartons dropped", before).extracting(ProductionOrder.Line::cartons)
                    .containsExactly(5, 2);
        }
        ProductionOrder order = stored(ProductionOrderStatus.SENT, false);
        order.reduceCartons(Map.of(LINE, 8));
        assertThat(order.lines()).as("a line left with nothing leaves").extracting(ProductionOrder.Line::sku)
                .containsExactly("LID-12OZ-ACME");
        assertThatThrownBy(() -> stored(ProductionOrderStatus.SENT, false)
                .reduceCartons(Map.of(LINE, 8, LINE_B_ORDER_LINE, 2)))
                .as("nothing left: cancel it instead").extracting(ProductionOrderTest::code)
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThatThrownBy(() -> stored(ProductionOrderStatus.SENT, false).reduceCartons(Map.of(LINE, 9)))
                .as("more than it makes").extracting(ProductionOrderTest::code).isEqualTo(ErrorCode.VALIDATION_FAILED);
        for (ProductionOrderStatus started : EnumSet.of(ProductionOrderStatus.IN_PRODUCTION,
                ProductionOrderStatus.PARTIALLY_RECEIVED, ProductionOrderStatus.CLOSED)) {
            assertThatThrownBy(() -> stored(started, false).reduceCartons(Map.of(LINE, 1)))
                    .as("%s: not lowered", started).extracting(ProductionOrderTest::code)
                    .isEqualTo(ErrorCode.PRODUCTION_ORDER_STATUS_INVALID);
        }
        assertThat(stored(ProductionOrderStatus.IN_PRODUCTION, false).beforeMassPrinting()).isFalse();
    }

    @Test
    @DisplayName("03 BR-01, BR-15: received while in production, or sent / accepted with no print sample to approve")
    void receivableRule() {
        assertThat(stored(ProductionOrderStatus.IN_PRODUCTION, true).receivable()).isTrue();
        assertThat(stored(ProductionOrderStatus.PARTIALLY_RECEIVED, true).receivable()).isTrue();
        assertThat(stored(ProductionOrderStatus.SENT, false).receivable()).as("the goods came before the start")
                .isTrue();
        assertThat(stored(ProductionOrderStatus.ACCEPTED, false).receivable()).isTrue();
        for (ProductionOrderStatus waiting : EnumSet.of(ProductionOrderStatus.SENT, ProductionOrderStatus.ACCEPTED,
                ProductionOrderStatus.SAMPLE_PENDING)) {
            ProductionOrder sample = stored(waiting, true);
            assertThat(sample.receivable()).as("%s with a print sample to approve", waiting).isFalse();
            assertThat(sample.whyNotReceivable()).get().asString().contains("print sample", "BR-15");
        }
        for (ProductionOrderStatus closed : EnumSet.of(ProductionOrderStatus.DRAFT,
                ProductionOrderStatus.PENDING_APPROVAL, ProductionOrderStatus.RECEIVED, ProductionOrderStatus.CLOSED,
                ProductionOrderStatus.CANCELLED)) {
            ProductionOrder order = stored(closed, false);
            assertThat(order.receivable()).as(closed.name()).isFalse();
            assertThat(order.whyNotReceivable()).get().asString().contains("BR-01");
        }
        assertThat(stored(ProductionOrderStatus.IN_PRODUCTION, false).whyNotReceivable()).isEmpty();
    }

    @Test
    @DisplayName("03 BR-15, BR-10: goods on a SENT order put it in production first, then PARTIALLY_RECEIVED")
    void receivingPutsASentOrderInProductionFirst() {
        ProductionOrder order = stored(ProductionOrderStatus.SENT, false);
        Instant at = NOW.plusSeconds(3600);

        order.receive(Map.of(LINE_A, 5), "GR-20261109-0001", RECEIVER, at);

        assertThat(order.status()).isEqualTo(ProductionOrderStatus.PARTIALLY_RECEIVED);
        assertThat(order.productionStartedAt()).as("mass printing started when the goods were received").isEqualTo(at);
        assertThat(order.lines()).extracting(ProductionOrder.Line::receivedCartons).containsExactly(5, 0);
        assertThat(order.outstandingCartons(LINE)).isEqualTo(3);
        assertThat(order.pullChanges()).satisfiesExactly(
                change -> {
                    assertThat(change.from()).isEqualTo(ProductionOrderStatus.SENT);
                    assertThat(change.to()).isEqualTo(ProductionOrderStatus.IN_PRODUCTION);
                    assertThat(change.reason()).contains("GR-20261109-0001", "before mass printing", "BR-15");
                    assertThat(change.by()).isEqualTo(RECEIVER);
                    assertThat(change.at()).isEqualTo(at);
                },
                change -> {
                    assertThat(change.from()).isEqualTo(ProductionOrderStatus.IN_PRODUCTION);
                    assertThat(change.to()).isEqualTo(ProductionOrderStatus.PARTIALLY_RECEIVED);
                    assertThat(change.reason()).contains("GR-20261109-0001", "BR-10");
                    assertThat(change.by()).isEqualTo(RECEIVER);
                });

        ProductionOrder accepted = stored(ProductionOrderStatus.ACCEPTED, false);
        accepted.receive(Map.of(LINE_A, 8, LINE_B, 2), "GR-20261109-0002", RECEIVER, at);
        assertThat(accepted.status()).as("everything at once").isEqualTo(ProductionOrderStatus.RECEIVED);
        assertThat(accepted.pullChanges()).extracting(ProductionOrder.Change::to)
                .containsExactly(ProductionOrderStatus.IN_PRODUCTION, ProductionOrderStatus.RECEIVED);
    }

    @Test
    @DisplayName("17 §4.3 step 11: partly, partly again (no new status), then in full; a short receipt never closes it")
    void receivedPartlyThenInFull() {
        ProductionOrder order = stored(ProductionOrderStatus.IN_PRODUCTION, true);
        Instant started = order.productionStartedAt();

        order.receive(Map.of(LINE_A, 3), "GR-1", RECEIVER, NOW);
        assertThat(order.status()).isEqualTo(ProductionOrderStatus.PARTIALLY_RECEIVED);
        assertThat(order.pullChanges()).singleElement().satisfies(change ->
                assertThat(change.from()).isEqualTo(ProductionOrderStatus.IN_PRODUCTION));

        order.receive(Map.of(LINE_A, 4, LINE_B, 1), "GR-2", RECEIVER, NOW);
        assertThat(order.status()).isEqualTo(ProductionOrderStatus.PARTIALLY_RECEIVED);
        assertThat(order.pullChanges()).as("the status did not change: nothing to keep").isEmpty();
        assertThat(order.lines()).extracting(ProductionOrder.Line::receivedCartons).containsExactly(7, 1);
        assertThat(order.sentAndOpen()).isTrue();

        order.receive(Map.of(LINE_A, 1, LINE_B, 1), "GR-3", RECEIVER, NOW);
        assertThat(order.status()).isEqualTo(ProductionOrderStatus.RECEIVED);
        assertThat(order.pullChanges()).singleElement().satisfies(change -> {
            assertThat(change.from()).isEqualTo(ProductionOrderStatus.PARTIALLY_RECEIVED);
            assertThat(change.to()).isEqualTo(ProductionOrderStatus.RECEIVED);
            assertThat(change.reason()).contains("GR-3");
        });
        assertThat(order.lines()).allMatch(ProductionOrder.Line::fullyReceived);
        assertThat(order.productionStartedAt()).as("set once, when mass printing started").isEqualTo(started);
        assertThat(order.outstandingCartons(LINE)).isZero();
        assertThat(order.receivable()).as("received in full: nothing more comes").isFalse();
        assertThatThrownBy(() -> order.receive(Map.of(LINE_A, 1), "GR-4", RECEIVER, NOW))
                .extracting(ProductionOrderTest::code).isEqualTo(ErrorCode.PRODUCTION_ORDER_NOT_RECEIVABLE);
    }

    @Test
    @DisplayName("03 BR-02: never more cartons than a line orders - every line over is named, nothing changes")
    void neverReceivedBeyondWhatIsOrdered() {
        ProductionOrder order = stored(ProductionOrderStatus.SENT, false);
        assertThatThrownBy(() -> order.receive(Map.of(LINE_A, 9, LINE_B, 3), "GR-1", RECEIVER, NOW))
                .satisfies(e -> assertThat(code(e)).isEqualTo(ErrorCode.RECEIPT_EXCEEDS_PRODUCTION_ORDER))
                .hasMessageContaining("CUP-12OZ-ACME").hasMessageContaining("LID-12OZ-ACME");
        assertThat(order.status()).as("refused before anything moved").isEqualTo(ProductionOrderStatus.SENT);
        assertThat(order.productionStartedAt()).isNull();
        assertThat(order.lines()).extracting(ProductionOrder.Line::receivedCartons).containsExactly(0, 0);
        assertThat(order.pullChanges()).isEmpty();

        order.receive(Map.of(LINE_A, 8), "GR-2", RECEIVER, NOW);
        assertThatThrownBy(() -> order.receive(Map.of(LINE_A, 1), "GR-3", RECEIVER, NOW))
                .extracting(ProductionOrderTest::code).isEqualTo(ErrorCode.RECEIPT_EXCEEDS_PRODUCTION_ORDER);
    }

    @Test
    @DisplayName("03 BR-15: nothing received against a sample still to approve, a draft, or a closed order")
    void notReceivableIsRefused() {
        for (ProductionOrder refused : List.of(stored(ProductionOrderStatus.SENT, true),
                stored(ProductionOrderStatus.SAMPLE_PENDING, true), stored(ProductionOrderStatus.DRAFT, false),
                stored(ProductionOrderStatus.PENDING_APPROVAL, false), stored(ProductionOrderStatus.CLOSED, false),
                stored(ProductionOrderStatus.CANCELLED, false))) {
            ProductionOrderStatus before = refused.status();
            assertThatThrownBy(() -> refused.receive(Map.of(LINE_A, 1), "GR-1", RECEIVER, NOW))
                    .as(before.name()).extracting(ProductionOrderTest::code)
                    .isEqualTo(ErrorCode.PRODUCTION_ORDER_NOT_RECEIVABLE);
            assertThat(refused.status()).isEqualTo(before);
        }
        ProductionOrder order = stored(ProductionOrderStatus.IN_PRODUCTION, false);
        assertThatThrownBy(() -> order.receive(Map.of(), "GR-1", RECEIVER, NOW))
                .extracting(ProductionOrderTest::code).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThatThrownBy(() -> order.receive(Map.of(UUID.randomUUID(), 1), "GR-1", RECEIVER, NOW))
                .as("not one of its lines").extracting(ProductionOrderTest::code).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThatThrownBy(() -> order.receive(Map.of(LINE_A, 0), "GR-1", RECEIVER, NOW))
                .extracting(ProductionOrderTest::code).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(order.status()).isEqualTo(ProductionOrderStatus.IN_PRODUCTION);
    }

    @Test
    @DisplayName("the order's shipping warehouse moved: received there while not yet sent")
    void receivedWhereTheOrderShipsFrom() {
        ProductionOrder order = drawn(false);
        UUID elsewhere = UUID.randomUUID();
        assertThat(order.receiveAt(elsewhere)).isTrue();
        assertThat(order.receivingWarehouseId()).isEqualTo(elsewhere);
        order.send(COORDINATOR, NOW);
        assertThat(order.receiveAt(UUID.randomUUID())).as("sent: delivered where it was sent to").isFalse();
        assertThat(order.receivingWarehouseId()).isEqualTo(elsewhere);
    }

    // ---- replacements (SCRUM-839, 17 §4.13, BR-31) ----------------------------------------------------------------

    private static ProductionOrder.Replacement writtenOff(int cartons) {
        return new ProductionOrder.Replacement(UUID.randomUUID(), java.util.stream.IntStream.range(0, cartons)
                .mapToObj(i -> new ProductionOrder.WriteOff(UUID.randomUUID(), "CUP-12OZ-ACME")).toList());
    }

    private static ProductionOrder replacement(int cartons, ProductionOrder.Replacement replacement) {
        return ProductionOrder.drawUpReplacement("PRD-20261109-0002", UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), LocalDate.of(2026, 12, 1),
                List.of(new ProductionOrder.Line(UUID.randomUUID(), LINE, "CUP-12OZ-ACME", cartons, 50,
                        UUID.randomUUID(), "a".repeat(64), null, 0)), replacement, COORDINATOR, NOW);
    }

    @Test
    @DisplayName("a replacement is a DRAFT of kind REPLACEMENT, no print sample by default, naming what it makes up")
    void replacementDrawnUp() {
        ProductionOrder.Replacement made = writtenOff(2);
        ProductionOrder order = replacement(2, made);

        assertThat(order.kind()).isEqualTo(ProductionOrderKind.REPLACEMENT);
        assertThat(order.status()).isEqualTo(ProductionOrderStatus.DRAFT);
        assertThat(order.sampleApprovalRequired()).isFalse();
        assertThat(order.sampleRequiredByDefault()).isFalse();
        assertThat(order.replacement()).contains(made);
        assertThat(drawn(false).kind()).isEqualTo(ProductionOrderKind.STANDARD);
        assertThat(drawn(false).replacement()).isEmpty();
    }

    @Test
    @DisplayName("a replacement makes no more cartons of a SKU than were written off of it, drawn up or edited")
    void replacementWithinItsWriteOffs() {
        assertThatThrownBy(() -> replacement(3, writtenOff(2))).extracting(ProductionOrderTest::code)
                .isEqualTo(ErrorCode.PRODUCTION_ORDER_EXCEEDS_WRITE_OFFS);
        ProductionOrder order = replacement(1, writtenOff(2));
        assertThat(order.maxCartons(Map.of(LINE, 5))).as("the write-offs cap what the batch lacks")
                .containsEntry(LINE, 2);
        assertThat(order.maxCartons(Map.of(LINE, 1))).as("and the batch caps the write-offs").containsEntry(LINE, 1);
        assertThat(drawn(false).maxCartons(Map.of(LINE, 5))).as("a standard one: what the batch lacks")
                .containsEntry(LINE, 5);

        assertThatThrownBy(() -> order.edit(new ProductionOrder.Draft(order.producerId(), order.needByDate(), null,
                false, null, Map.of(LINE, new ProductionOrder.LineEdit(3, null))), Map.of(LINE, 5)))
                .extracting(ProductionOrderTest::code).isEqualTo(ErrorCode.PRODUCTION_ORDER_EXCEEDS_WRITE_OFFS);
        order.edit(new ProductionOrder.Draft(order.producerId(), order.needByDate(), null, false, null,
                Map.of(LINE, new ProductionOrder.LineEdit(2, null))), order.maxCartons(Map.of(LINE, 5)));
        assertThat(order.lines().getFirst().cartons()).isEqualTo(2);
    }

    @Test
    @DisplayName("a replacement names at least one write-off, each once, and makes only SKUs written off")
    void replacementNamesItsWriteOffs() {
        assertThatThrownBy(() -> new ProductionOrder.Replacement(UUID.randomUUID(), List.of()))
                .extracting(ProductionOrderTest::code).isEqualTo(ErrorCode.VALIDATION_FAILED);
        UUID twice = UUID.randomUUID();
        assertThatThrownBy(() -> new ProductionOrder.Replacement(UUID.randomUUID(), List.of(
                new ProductionOrder.WriteOff(twice, "CUP-12OZ-ACME"), new ProductionOrder.WriteOff(twice,
                        "CUP-12OZ-ACME")))).extracting(ProductionOrderTest::code)
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
        ProductionOrder.Replacement otherSku = new ProductionOrder.Replacement(UUID.randomUUID(), List.of(
                new ProductionOrder.WriteOff(UUID.randomUUID(), "BOWL-ACME")));
        assertThatThrownBy(() -> replacement(1, otherSku)).extracting(ProductionOrderTest::code)
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
    }
}
