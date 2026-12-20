package com.stockflow.order.internal.domain;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Port of {@code ordering.tax_rate_period} and the classes of {@code ordering.tax_rate} it belongs to. */
public interface TaxRatePeriods {

    /** Every class with its own rate, by class name. */
    Map<String, BigDecimal> classRates();

    /** Every period, by class then first day. */
    List<TaxRatePeriod> all();

    /** The periods of one class. */
    List<TaxRatePeriod> ofClass(String taxClass);

    /** The period, its row locked until the transaction ends. */
    Optional<TaxRatePeriod> findForUpdate(UUID id);

    void insert(TaxRatePeriod period, String createdBy);

    void update(TaxRatePeriod period);

    void delete(UUID id);
}
