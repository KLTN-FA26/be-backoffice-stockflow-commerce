package com.stockflow.order.internal.domain;

import com.stockflow.common.domain.Money;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * P7b (14 BR-28, BR-50; GT-19, GT-27; impl-giao-p7-q2, q3, impl-giao-p7-nguong-dung-sai): the contract's shortfall terms.
 * The quantity tolerance is the small-shortfall threshold; Sales type the days to choose (7 unless they type another)
 * and whether the failed-delivery fee clause is printed; another value than the standard is a non-standard term. A
 * contract of before the rule has none of them. The database says it again
 * ({@code ck_sales_contract_shortfall_choice_days}, {@code tg_sales_contract_shortfall_terms}), tried in
 * {@code tools/db/qa/99_contract_shortfall_terms.sql}.
 */
class ContractShortfallTermsTest {

    private static final Instant NOW = Instant.parse("2026-12-12T03:00:00Z");
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 12);
    private static final ContractParty SELLER = new ContractParty("Seller", "0101", "1 A St", "Ms A", "Director");
    private static final ContractParty BUYER = new ContractParty("Buyer", null, "2 B St", "Mr B", "Owner");
    private static final ContractAgreement.Standard STANDARD = new ContractAgreement.Standard(8, 5, 6);

    private static Order order() {
        OrderLine line = Order.line(UUID.randomUUID(), new Sku("LY-A"), 1000, Money.vnd(2_000), null)
                .withTax(BigDecimal.TEN).withCartons(UUID.randomUUID(), 20, 50);
        return Order.draft(OrderNumber.of(TODAY, 3), UUID.randomUUID(), UUID.randomUUID(), List.of(line), NOW);
    }

    private static SalesContract draft(Order order) {
        List<DeliveryBatch> schedule = ContractTerms.schedule(order, List.of(new ContractTerms.BatchEntry(
                TODAY.plusDays(20), TODAY.plusDays(20),
                List.of(new ContractTerms.LineEntry(order.lines().getFirst().id(), 20)))));
        List<PlannedInstallment> plan = ContractTerms.plan(order, 1, List.of(new ContractTerms.InstallmentEntry(
                "On signing", PaymentMilestone.ON_SIGNING, null, new BigDecimal("100"), null, null)), false, null);
        return SalesContract.draft(UUID.randomUUID(), "HD-9", order, SELLER, BUYER, 2, schedule, plan);
    }

    private static ContractAgreement terms(Integer tolerance, Integer days, Boolean feeClause) {
        return new ContractAgreement(null, null, tolerance, null, null, null, days, feeClause);
    }

    @Test
    @DisplayName("GT-19, q3: a draft is given the standard terms - 7 days, the fee clause printed - and stays standard")
    void aDraftCarriesTheStandardTerms() {
        Order order = order();
        SalesContract contract = draft(order);
        contract.reviseAgreement(order, ContractAgreement.NONE, STANDARD);
        assertThat(contract.shortfallChoiceDays()).isEqualTo(7);
        assertThat(contract.failedDeliveryFeeClause()).isTrue();
        assertThat(contract.nonStandard()).isFalse();
        assertThat(contract.shortfallThresholdPercent(5)).as("the configured tolerance when none is typed")
                .isEqualTo(5);
    }

    @Test
    @DisplayName("impl-giao-p7-nguong-dung-sai: the threshold is the contract's own tolerance, 0 included")
    void theThresholdIsTheTolerance() {
        Order order = order();
        SalesContract contract = draft(order);
        contract.reviseAgreement(order, terms(0, 10, true), STANDARD);
        assertThat(contract.shortfallThresholdPercent(5)).isZero();
        assertThat(contract.shortfallChoiceDays()).isEqualTo(10);
    }

    @Test
    @DisplayName("BR-50: other days, or the fee clause taken out, are non-standard terms - as another tolerance is")
    void otherTermsAreNonStandard() {
        assertThat(terms(null, 7, true).deviates(STANDARD)).isFalse();
        assertThat(terms(null, 10, true).deviates(STANDARD)).isTrue();
        assertThat(terms(null, 7, false).deviates(STANDARD)).isTrue();
        assertThat(terms(3, 7, true).deviates(STANDARD)).as("a tolerance other than the default, as before").isTrue();
        assertThat(terms(null, null, null).deviates(STANDARD)).as("a contract of before the rule").isFalse();
    }

    @Test
    @DisplayName("1 to 30 days to choose")
    void daysWithinRange() {
        assertThatThrownBy(() -> terms(null, 0, true)).isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThatThrownBy(() -> terms(null, 31, true)).isInstanceOf(BusinessException.class);
        assertThat(terms(null, 30, true).shortfallChoiceDays()).isEqualTo(30);
    }

    @Test
    @DisplayName("GT-27: a contract of before the rule has no threshold and no days")
    void aContractOfBeforeTheRule() {
        SalesContract contract = draft(order()).restoreAgreement(terms(5, null, null), false);
        assertThat(contract.shortfallChoiceDays()).isNull();
        assertThat(contract.failedDeliveryFeeClause()).isNull();
        assertThat(contract.shortfallThresholdPercent(5)).isNull();
        assertThat(contract.agreement().beforeShortfallTerms()).isTrue();
    }

    @Test
    @DisplayName("Typed terms are kept, signers named as before")
    void typedTermsKept() {
        ContractAgreement typed = terms(2, 14, false).withShortfallTerms();
        assertThat(typed.shortfallChoiceDays()).isEqualTo(14);
        assertThat(typed.failedDeliveryFeeClause()).isFalse();
        ContractAgreement named = typed.withRepresentatives(SELLER, BUYER);
        assertThat(named.shortfallChoiceDays()).isEqualTo(14);
        assertThat(named.seller().name()).isEqualTo("Ms A");
    }
}
