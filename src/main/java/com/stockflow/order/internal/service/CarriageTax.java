package com.stockflow.order.internal.service;

import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.domain.Money;
import com.stockflow.order.internal.domain.TaxRates;
import com.stockflow.order.internal.domain.Vat;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * The VAT of a charge for carriage the order agrees after signing - an address change's shipping surcharge (17 BR-16,
 * D54) and a redelivery fee (17 §4.15 step 64a, D58 (4)). Both are a price of carriage, as the order's shipping fee
 * line is, so they take its class and its arithmetic: the STANDARD class (D31) at its rate on the day the charge was
 * agreed, fixed there, and the VAT line by line, half up to the dong, as {@code OrderFee.of} taxes the shipping fee.
 * One definition, so the two fee items, and the invoice lines that state what they collected, cannot drift apart.
 */
final class CarriageTax {

    private CarriageTax() {
    }

    /**
     * The STANDARD rate on {@code at}'s business day.
     *
     * @throws IllegalStateException when no STANDARD rate is in force that day: the tax table is incomplete, a defect
     */
    static BigDecimal rateOn(TaxRates taxRates, Instant at) {
        BigDecimal rate = taxRates.onDay(BusinessCalendar.date(at)).get(TaxRates.STANDARD);
        if (rate == null) {
            throw new IllegalStateException("No STANDARD VAT rate on " + BusinessCalendar.date(at));
        }
        return Vat.rate(rate);
    }

    /** The VAT of {@code net} whole dong at {@code rate}: {@code Vat.of}, half up to the dong. */
    static BigDecimal taxOf(BigDecimal net, BigDecimal rate) {
        return Vat.of(new Money(net, Money.VND), rate).amount();
    }
}
