package com.stockflow.order.internal.service;

import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.order.api.QuotePriceBands;
import com.stockflow.order.internal.domain.CostBands;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * The order module's answer to {@link QuotePriceBands}: one {@link MarginPolicyReader#bandsOf} picture of the costs and
 * the margin policy for every SKU asked, read on today's Vietnam day as the quote's price check reads it, so the two
 * never measure one break differently. Hands out the floor and the suggested price only, never the cost or the pair.
 */
@Component
class QuotePriceBandsAdapter implements QuotePriceBands {

    private final MarginPolicyReader marginPolicies;
    private final Clock clock;

    QuotePriceBandsAdapter(MarginPolicyReader marginPolicies, Clock clock) {
        this.marginPolicies = marginPolicies;
        this.clock = clock;
    }

    @Override
    @Transactional(readOnly = true)
    public Map<Asked, Band> bandsOf(Collection<Asked> asked) {
        if (asked == null || asked.isEmpty()) {
            return Map.of();
        }
        LocalDate today = LocalDate.ofInstant(clock.instant(), BusinessCalendar.ZONE);
        CostBands bands = marginPolicies.bandsOf(asked.stream().filter(Objects::nonNull).map(Asked::sku)
                .filter(Objects::nonNull).distinct().toList(), today);
        Map<Asked, Band> found = new LinkedHashMap<>();
        for (Asked one : asked) {
            if (one == null || one.sku() == null || one.cartons() < 1 || found.containsKey(one)) {
                continue;
            }
            CostBands.Reading reading = bands.read(one.sku(), one.cartons());
            if (reading.priced()) {
                found.put(one, new Band(reading.band().floorUnitPrice(), reading.band().suggestedUnitPrice(),
                        reading.cost().sheet().validUntil()));
            }
        }
        return Map.copyOf(found);
    }
}
