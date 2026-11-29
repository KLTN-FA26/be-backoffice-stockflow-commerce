package com.stockflow.order.internal.controller;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.api.CancellationFee;
import com.stockflow.order.api.FeeBearer;
import com.stockflow.order.internal.controller.dto.CancellationFeeRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * HOP-DONG-API-2 §C7 (D46): who bears a cancellation or closure fee is required whenever a fee is given, with no
 * default; it is refused without a fee; the company bears an agreed amount, never a share.
 */
class FeeBearerRequestTest {

    private static final CancellationFeeRequest AGREED = new CancellationFeeRequest(new BigDecimal("300000"),
            "In hong", "300 ly in theo mau");

    private static ErrorCode refusal(Runnable call) {
        return catchThrowableOfType(BusinessException.class, call::run).errorCode();
    }

    @Test
    @DisplayName("an agreed amount or a share with nobody bearing it: CANCELLATION_FEE_BEARER_REQUIRED - no default")
    void requiredWithAFee() {
        assertThat(refusal(() -> OrderWebMapper.toFee(AGREED, null, null)))
                .isEqualTo(ErrorCode.CANCELLATION_FEE_BEARER_REQUIRED);
        assertThat(refusal(() -> OrderWebMapper.toFee(null, null, BigDecimal.TEN)))
                .isEqualTo(ErrorCode.CANCELLATION_FEE_BEARER_REQUIRED);
    }

    @Test
    @DisplayName("a bearer with no fee - none, or a share of 0 - is VALIDATION_FAILED")
    void refusedWithoutAFee() {
        assertThat(refusal(() -> OrderWebMapper.toFee(null, FeeBearer.CUSTOMER, null)))
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(refusal(() -> OrderWebMapper.toFee(null, FeeBearer.COMPANY, BigDecimal.ZERO)))
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
    }

    @Test
    @DisplayName("the company bears an agreed amount, not a share: COMPANY with a share is VALIDATION_FAILED")
    void companyDisablesTheShare() {
        assertThat(refusal(() -> OrderWebMapper.toFee(null, FeeBearer.COMPANY, new BigDecimal("10"))))
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(OrderWebMapper.toFee(null, FeeBearer.CUSTOMER, new BigDecimal("10")))
                .as("a share's bearer is the customer, recorded by the order").isNull();
    }

    @Test
    @DisplayName("the agreed amount carries who bears it; no fee and no bearer is no fee")
    void theBearerTravelsInsideTheFee() {
        CancellationFee company = OrderWebMapper.toFee(AGREED, FeeBearer.COMPANY, null);
        assertThat(company.bearer()).isEqualTo(FeeBearer.COMPANY);
        assertThat(company.borneByCompany()).isTrue();
        assertThat(OrderWebMapper.toFee(AGREED, FeeBearer.CUSTOMER, null).borneByCompany()).isFalse();
        assertThat(OrderWebMapper.toFee(null, null, null)).isNull();
        assertThat(new CancellationFee(BigDecimal.ONE, "r", "d").bearer())
                .as("the internal callers' form is the customer's").isEqualTo(FeeBearer.CUSTOMER);
    }
}
