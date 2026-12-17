package com.stockflow.order.internal.domain;

import com.stockflow.common.domain.BusinessHours;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A pricing request (ADR-0021; BR-Q20, BR-Q21): its sources, what it still misses, how it ends, its reminders. */
class CostRequestTest {

    /** 10:00 in Vietnam on 15 December 2026. */
    private static final Instant NOW = Instant.parse("2026-12-15T03:00:00Z");
    private static final Instant DUE = NOW.plus(Duration.ofHours(8));
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 15);
    private static final UUID SKU_ID = UUID.randomUUID();
    private static final UUID CUSTOMER = UUID.randomUUID();
    private static final UUID SALES = UUID.randomUUID();
    private static final CostRequest.SkuFacts SKU = new CostRequest.SkuFacts(SKU_ID, "LY-1", CUSTOMER);

    private static CostRequest open(CostRequest.Source first) {
        return CostRequest.open(UUID.randomUUID(), SKU, null, first, NOW, DUE);
    }

    private static CostRequest.Source fromRequest(UUID quoteRequestId, Integer... cartons) {
        return CostRequest.Source.quoteRequest(UUID.randomUUID(), quoteRequestId, null, List.of(cartons), NOW);
    }

    private static CostSheet sheet(UUID skuId, int... minCartons) {
        List<CostBreak> breaks = java.util.Arrays.stream(minCartons)
                .mapToObj(m -> new CostBreak(m, BigDecimal.valueOf(1000 - m))).toList();
        return CostSheet.enter(UUID.randomUUID(), new CostSheet.Entry(skuId, "LY-1", CUSTOMER, TODAY,
                TODAY.plusDays(90), breaks, null, null, UUID.randomUUID(), NOW));
    }

    private static void notOpen(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).errorCode())
                        .isEqualTo(ErrorCode.COST_REQUEST_NOT_OPEN));
    }

    @Test
    @DisplayName("Opens OPEN with its first source; its cartons are the live sources' counts, sorted, each once")
    void opens() {
        UUID quoteRequest = UUID.randomUUID();
        CostRequest request = open(fromRequest(quoteRequest, 50, 10, 50));
        request.add(CostRequest.Source.salesAsk(UUID.randomUUID(), null, List.of(100, 10), SALES, NOW));

        assertThat(request.status()).isEqualTo(CostRequest.Status.OPEN);
        assertThat(request.cartons()).containsExactly(10, 50, 100);
        assertThat(request.sources()).hasSize(2);
        assertThat(request.dueAt()).isEqualTo(DUE);
    }

    @Test
    @DisplayName("A due time not after the opening, a revision of itself, or no carton count is a caller's mistake")
    void openRefusesNonsense() {
        assertThatThrownBy(() -> CostRequest.open(UUID.randomUUID(), SKU, null, fromRequest(UUID.randomUUID(), 1),
                NOW, NOW)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CostRequest.open(UUID.randomUUID(), SKU, new CostRequest.RevisionOf(SKU_ID, "X"),
                fromRequest(UUID.randomUUID(), 1), NOW, DUE)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> fromRequest(UUID.randomUUID()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> fromRequest(UUID.randomUUID(), 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("A quote request names one source per request: its later asks recount it and name the drawn quote once")
    void quoteRequestFollowed() {
        UUID quoteRequest = UUID.randomUUID();
        CostRequest request = open(fromRequest(quoteRequest, 10));

        assertThatThrownBy(() -> request.add(fromRequest(quoteRequest, 20)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(request.followQuoteRequest(quoteRequest, List.of(10), null)).isFalse();
        assertThat(request.followQuoteRequest(quoteRequest, List.of(20, 30), null)).isTrue();
        assertThat(request.cartons()).containsExactly(20, 30);

        UUID quote = UUID.randomUUID();
        assertThat(request.followQuoteRequest(quoteRequest, List.of(20, 30), quote)).isTrue();
        assertThat(request.followQuoteRequest(quoteRequest, List.of(20, 30), UUID.randomUUID())).isFalse();
        assertThat(request.liveSourceOfQuoteRequest(quoteRequest).orElseThrow().quoteId()).isEqualTo(quote);
    }

    @Test
    @DisplayName("SOAT-CODE-3 #1: a quote request whose source was withdrawn asks again with a new one; the cartons are "
            + "the union of the live sources; a withdrawn source is never recounted")
    void withdrawnQuoteRequestAsksAgain() {
        UUID quoteRequest = UUID.randomUUID();
        CostRequest request = open(fromRequest(quoteRequest, 100));
        request.add(CostRequest.Source.salesAsk(UUID.randomUUID(), null, List.of(300), SALES, NOW));
        request.withdrawWhere(s -> quoteRequest.equals(s.quoteRequestId()), NOW.plusSeconds(1));
        assertThat(request.cartons()).containsExactly(300);
        assertThat(request.liveSourceOfQuoteRequest(quoteRequest)).isEmpty();

        request.add(fromRequest(quoteRequest, 100));
        assertThat(request.cartons()).containsExactly(100, 300);
        assertThat(request.sources()).filteredOn(s -> quoteRequest.equals(s.quoteRequestId())).hasSize(2)
                .filteredOn(CostRequest.Source::live).singleElement()
                .satisfies(s -> assertThat(s.cartons()).containsExactly(100));
        assertThatThrownBy(() -> request.add(fromRequest(quoteRequest, 50)))
                .as("still one live source per quote request").isInstanceOf(IllegalStateException.class);
        CostRequest.Source withdrawn = request.sources().stream().filter(s -> !s.live()).findFirst().orElseThrow();
        assertThatThrownBy(() -> withdrawn.recount(List.of(5))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("SOAT-CODE-3 #2: a quote followed - its sources keep only the counts it still carries, those with none "
            + "left are withdrawn, other sources untouched, nothing asked for more")
    void quoteFollowed() {
        UUID quote = UUID.randomUUID();
        UUID quoteRequest = UUID.randomUUID();
        CostRequest request = open(CostRequest.Source.quoteRequest(UUID.randomUUID(), quoteRequest, quote,
                List.of(40), NOW));
        request.add(CostRequest.Source.salesAsk(UUID.randomUUID(), quote, List.of(40, 300), SALES, NOW));
        request.add(CostRequest.Source.salesAsk(UUID.randomUUID(), null, List.of(7), SALES, NOW));

        assertThat(request.followQuote(quote, List.of(40, 300), NOW.plusSeconds(1))).as("unchanged").isFalse();
        assertThat(request.followQuote(quote, List.of(300, 500), NOW.plusSeconds(2))).isTrue();
        assertThat(request.cartons()).as("40 left the quote; 500 nobody asked").containsExactly(7, 300);
        assertThat(request.liveSourceOfQuoteRequest(quoteRequest)).isEmpty();

        assertThat(request.followQuote(quote, List.of(), NOW.plusSeconds(3))).as("the quote ended").isTrue();
        assertThat(request.cartons()).containsExactly(7);
        assertThat(request.hasLiveSource()).as("the ask from no quote stays").isTrue();
        assertThat(request.followQuote(UUID.randomUUID(), List.of(), NOW.plusSeconds(4))).isFalse();
    }

    @Test
    @DisplayName("SOAT-CODE-3 #10: due one whole working day on for the policy's eight hours, the lunch break inside")
    void dueOneWorkingDay() {
        BusinessHours calendar = BusinessHours.standard();
        // Tuesday 15/12 10:00 in Vietnam: due Wednesday 10:00, not Tuesday 18:00-ish working hours short.
        assertThat(CostRequest.dueAt(calendar, NOW, 8)).isEqualTo(Instant.parse("2026-12-16T03:00:00Z"));
        // Opened at the opening (08:00): due at the closing that day, the whole day.
        assertThat(CostRequest.dueAt(calendar, Instant.parse("2026-12-15T01:00:00Z"), 8))
                .isEqualTo(Instant.parse("2026-12-15T10:30:00Z"));
        // Saturday 19/12 17:00: half an hour that day, the rest from Monday's opening - Sunday is no working day.
        assertThat(CostRequest.dueAt(calendar, Instant.parse("2026-12-19T10:00:00Z"), 8))
                .isEqualTo(Instant.parse("2026-12-21T10:00:00Z"));
        assertThat(CostRequest.dueAt(calendar, NOW, 4)).as("half a day").isEqualTo(NOW.plus(Duration.ofMinutes(285)));
        assertThatThrownBy(() -> CostRequest.dueAt(calendar, NOW, 0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Withdrawing sources keeps the others; with none left the request has no live source")
    void withdraw() {
        UUID quoteRequest = UUID.randomUUID();
        UUID quote = UUID.randomUUID();
        CostRequest request = open(fromRequest(quoteRequest, 10));
        request.add(CostRequest.Source.salesAsk(UUID.randomUUID(), quote, List.of(40), SALES, NOW));

        assertThat(request.withdrawWhere(s -> quoteRequest.equals(s.quoteRequestId()), NOW.plusSeconds(5))).isTrue();
        assertThat(request.cartons()).containsExactly(40);
        assertThat(request.hasLiveSource()).isTrue();
        assertThat(request.withdrawWhere(s -> quoteRequest.equals(s.quoteRequestId()), NOW)).isFalse();

        assertThat(request.withdrawWhere(s -> quote.equals(s.quoteId()), NOW.plusSeconds(6))).isTrue();
        assertThat(request.hasLiveSource()).isFalse();
        assertThat(request.cartons()).isEmpty();
        assertThat(request.sources()).allMatch(s -> s.withdrawnAt() != null);
    }

    @Test
    @DisplayName("Missing cartons: no sheet misses all; a sheet misses the counts below its lowest break")
    void missing() {
        CostRequest request = open(fromRequest(UUID.randomUUID(), 5, 10, 50));

        assertThat(request.missingCartons(Optional.empty(), TODAY)).containsExactly(5, 10, 50);
        assertThat(request.missingCartons(Optional.of(sheet(SKU_ID, 10, 50)), TODAY)).containsExactly(5);
        assertThat(request.coveredBy(Optional.of(sheet(SKU_ID, 10)), TODAY)).isFalse();
        assertThat(request.coveredBy(Optional.of(sheet(SKU_ID, 1)), TODAY)).isTrue();
        assertThat(request.missingCartons(Optional.of(sheet(SKU_ID, 1)), TODAY.plusDays(91)))
                .containsExactly(5, 10, 50);
    }

    @Test
    @DisplayName("BR-Q21: fulfilled only by a sheet of its SKU pricing every count; then final")
    void fulfil() {
        CostRequest request = open(fromRequest(UUID.randomUUID(), 5, 10));

        assertThatThrownBy(() -> request.fulfil(sheet(SKU_ID, 10), TODAY, NOW))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> request.fulfil(sheet(UUID.randomUUID(), 1), TODAY, NOW))
                .isInstanceOf(IllegalArgumentException.class);

        CostSheet sheet = sheet(SKU_ID, 1, 10);
        request.fulfil(sheet, TODAY, NOW);
        assertThat(request.status()).isEqualTo(CostRequest.Status.FULFILLED);
        assertThat(request.fulfilledBySheetId()).isEqualTo(sheet.id());
        assertThat(request.fulfilledAt()).isEqualTo(NOW);
        notOpen(() -> request.cancel(CostRequest.CancelKind.BY_SALES, "late", NOW));
        notOpen(() -> request.add(CostRequest.Source.salesAsk(UUID.randomUUID(), null, List.of(1), SALES, NOW)));
    }

    @Test
    @DisplayName("Sales cancel with a reason, stripped; the system without one; every source goes with it")
    void cancel() {
        CostRequest bySales = open(fromRequest(UUID.randomUUID(), 5));
        assertThatThrownBy(() -> bySales.cancel(CostRequest.CancelKind.BY_SALES, "  ", NOW))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).errorCode())
                        .isEqualTo(ErrorCode.VALIDATION_FAILED));
        assertThatThrownBy(() -> bySales.cancel(CostRequest.CancelKind.BY_SALES, "x".repeat(501), NOW))
                .isInstanceOf(BusinessException.class);
        bySales.cancel(CostRequest.CancelKind.BY_SALES, "  customer dropped it ", NOW.plusSeconds(1));
        assertThat(bySales.status()).isEqualTo(CostRequest.Status.CANCELLED);
        assertThat(bySales.cancelReason()).isEqualTo("customer dropped it");
        assertThat(bySales.hasLiveSource()).isFalse();
        notOpen(() -> bySales.cancel(CostRequest.CancelKind.REQUEST_CLOSED, null, NOW));

        CostRequest retired = open(fromRequest(UUID.randomUUID(), 5));
        retired.cancel(CostRequest.CancelKind.SKU_RETIRED, "ignored", NOW);
        assertThat(retired.cancelKind()).isEqualTo(CostRequest.CancelKind.SKU_RETIRED);
        assertThat(retired.cancelReason()).isNull();
    }

    @Test
    @DisplayName("A withdrawal is never dated before the source was asked (ck_cost_request_source_withdrawn)")
    void withdrawalNotBeforeAsk() {
        CostRequest request = open(fromRequest(UUID.randomUUID(), 5));
        request.withdrawWhere(s -> true, NOW.minusSeconds(60));
        assertThat(request.sources().get(0).withdrawnAt()).isEqualTo(NOW);
    }

    @Test
    @DisplayName("BR-Q20: the reminder within the lead, the overdue notice from the due time, each once")
    void reminders() {
        Duration lead = Duration.ofHours(2);
        CostRequest request = open(fromRequest(UUID.randomUUID(), 5));

        assertThat(request.remindNow(DUE.minus(Duration.ofHours(3)), lead)).isFalse();
        assertThat(request.remindNow(DUE.minus(lead), lead)).isTrue();
        assertThat(request.overdueNoticeNow(DUE.minusSeconds(1))).isFalse();
        request.markReminded(DUE.minus(lead));
        assertThat(request.remindNow(DUE.minusSeconds(60), lead)).isFalse();
        assertThatThrownBy(() -> request.markReminded(DUE)).isInstanceOf(IllegalStateException.class);

        assertThat(request.overdue(DUE)).isTrue();
        assertThat(request.remindNow(DUE, lead)).isFalse();
        assertThat(request.overdueNoticeNow(DUE)).isTrue();
        request.markOverdueNotified(DUE);
        assertThat(request.overdueNoticeNow(DUE.plusSeconds(60))).isFalse();

        CostRequest closed = open(fromRequest(UUID.randomUUID(), 5));
        closed.cancel(CostRequest.CancelKind.REQUEST_CLOSED, null, NOW);
        assertThat(closed.overdue(DUE)).isFalse();
        assertThat(closed.overdueNoticeNow(DUE)).isFalse();
    }
}
