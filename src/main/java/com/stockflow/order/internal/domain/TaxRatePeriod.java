package com.stockflow.order.internal.domain;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * A VAT rate a tax class has from {@code validFrom} to {@code validTo}, both included ({@code ordering.tax_rate_period},
 * WF-05 E2): a temporary rate over the class's own ({@link TaxRates#onDay} takes the period covering the day, else the
 * class's rate). The Accountant keeps them (owner 21/12/2026).
 *
 * <p>Rules, stated twice - here and in the table (V20261120000200): the first day is not after the last
 * ({@code ck_tax_rate_period_days}); {@code 0 <= rate < 100} with two decimals ({@code ck_tax_rate_period_rate},
 * {@code NUMERIC(5,2)}); two periods of one class never share a day ({@code ex_tax_rate_period_overlap}), so
 * {@code onDay} always has one answer. Which other periods exist is not this object's to see: the service checks the
 * overlap first for a readable answer and the exclusion constraint decides a race.</p>
 *
 * <p>Only a period that has not started - first day after today - is added, changed or removed: a quote, contract or
 * invoice already drawn up at the rate of a day keeps it, so a day that has come never changes its rate. That rule
 * depends on the clock and lives here only.</p>
 */
public record TaxRatePeriod(UUID id, String taxClass, BigDecimal rate, LocalDate validFrom, LocalDate validTo,
                            String note) {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final int MAX_NOTE = 500;

    public TaxRatePeriod {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(taxClass, "taxClass");
        Objects.requireNonNull(rate, "rate");
        Objects.requireNonNull(validFrom, "validFrom");
        Objects.requireNonNull(validTo, "validTo");
        note = note == null || note.isBlank() ? null : note.strip();
    }

    /**
     * A period as typed, checked against the classes that exist and today.
     *
     * @throws BusinessException {@code TAX_RATE_PERIOD_INVALID} naming each field at fault
     */
    public static TaxRatePeriod draw(UUID id, String taxClass, BigDecimal rate, LocalDate validFrom, LocalDate validTo,
                                     String note, Set<String> classes, LocalDate today) {
        List<FieldError> errors = new java.util.ArrayList<>();
        if (taxClass == null || !classes.contains(taxClass)) {
            errors.add(new FieldError("taxClass", "Unknown tax class", "UNKNOWN"));
        }
        if (rate == null || rate.signum() < 0 || rate.compareTo(HUNDRED) >= 0
                || rate.stripTrailingZeros().scale() > 2) {
            errors.add(new FieldError("rate", "A rate from 0 to under 100, two decimals at most", "OUT_OF_RANGE"));
        }
        if (validFrom == null || !validFrom.isAfter(today)) {
            errors.add(new FieldError("validFrom", "A period starts after today", "NOT_AFTER_TODAY"));
        }
        if (validTo == null || (validFrom != null && validTo.isBefore(validFrom))) {
            errors.add(new FieldError("validTo", "The last day is not before the first", "BEFORE_FIRST_DAY"));
        }
        if (note != null && note.strip().length() > MAX_NOTE) {
            errors.add(new FieldError("note", "At most 500 characters", "TOO_LONG"));
        }
        if (!errors.isEmpty()) {
            throw new BusinessException(ErrorCode.TAX_RATE_PERIOD_INVALID, "The VAT rate period is not valid",
                    errors);
        }
        return new TaxRatePeriod(id, taxClass, rate, validFrom, validTo, note);
    }

    /** Whether the period's first day has come: from then on it is read-only. */
    public boolean startedBy(LocalDate today) {
        return !validFrom.isAfter(today);
    }

    /** @throws BusinessException {@code TAX_RATE_PERIOD_STARTED} once the first day has come */
    public void requireNotStarted(LocalDate today) {
        if (startedBy(today)) {
            throw new BusinessException(ErrorCode.TAX_RATE_PERIOD_STARTED,
                    "The period started on " + validFrom + " and is read-only", List.of(),
                    Map.of("validFrom", validFrom.toString()));
        }
    }

    /** Whether the two share a class and a day. */
    public boolean overlaps(TaxRatePeriod other) {
        return taxClass.equals(other.taxClass)
                && !validFrom.isAfter(other.validTo) && !other.validFrom.isAfter(validTo);
    }

    /**
     * @param others the class's other periods (this one, by id, is skipped)
     * @throws BusinessException {@code TAX_RATE_PERIOD_OVERLAP} naming the first period sharing a day
     */
    public void requireNoOverlap(Collection<TaxRatePeriod> others) {
        for (TaxRatePeriod other : others) {
            if (!other.id.equals(id) && overlaps(other)) {
                throw new BusinessException(ErrorCode.TAX_RATE_PERIOD_OVERLAP,
                        "Another period of " + taxClass + " runs from " + other.validFrom + " to " + other.validTo,
                        List.of(), Map.of("otherPeriodId", other.id.toString()));
            }
        }
    }
}
