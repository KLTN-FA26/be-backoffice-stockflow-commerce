package com.stockflow.order.internal.service;

import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.contracts.PlateSetExpiring;
import com.stockflow.order.internal.domain.PlateLimits;
import com.stockflow.order.internal.domain.PlateSetStatus;
import com.stockflow.order.internal.domain.PlateUsage;
import com.stockflow.order.internal.repository.PlateSetExpiryNoticeQueries;
import com.stockflow.order.internal.repository.PlateSetJpaRepository;
import com.stockflow.order.internal.repository.PlateUsageQuery;
import com.stockflow.product.api.CustomerSkus;
import org.springframework.context.ApplicationEventPublisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * "Khuôn sắp hết hạn lưu" (LUONG-NGHIEP-VU 4.4; KE-HOACH 3.11; B3.4): {@code plate_setting.expiry_notice_days} before
 * a kept set's storage period ends, the Production Coordinator and the customer's Sales are told
 * ({@link PlateSetExpiring}), so Sales can ask the customer to reorder before the plates must be paid for again.
 *
 * <p><b>Which sets.</b> A kept set in use, not expired, whose keep-until day is within the notice days of today
 * (Vietnam): from N days before it to the day itself. The day and "expired" are the domain's ({@link com.stockflow.order.internal.domain.PlateSet#keepUntil},
 * {@link com.stockflow.order.internal.domain.PlateSet#expired}) with the method's limits as the plate screen reads them ({@link PlateSetService#limitsOf});
 * the list's SQL ({@link PlateUsageQuery#page}, filter {@code expiringWithinDays}) only narrows what is loaded. A set
 * made for every run, one not made yet, a retired one, one worn by use and one whose method keeps plates without a time
 * limit have no period ending and are never announced. A day the application was down is caught up on the next run: a
 * period entered late into the window is announced then, still before it ends.</p>
 *
 * <p><b>Once per period.</b> A period is named by its last day; {@code ordering.plate_set_expiry_notice} keeps the
 * (set, day) pairs announced, written in the transaction that publishes, so a later run, or a second instance, publishes
 * nothing for it. "Vẫn dùng được" or a new production moves the day: a new period, announced in its turn.</p>
 *
 * <p>One event per customer of the set's SKUs (a set's SKUs are one customer's, {@code tg_plate_set_sku}). Reads take no
 * lock: a set retired or extended meanwhile is judged again on the next run.</p>
 *
 * <p><b>One transaction per set</b> (SOAT-LUONG-B B-3): the claim and its events commit set by set. A set retired
 * between the read and its claim is refused by {@code plate_set_expiry_notice}'s trigger; that set alone is skipped and
 * logged, the others are still told, and a rerun claims nothing already claimed.</p>
 */
@Service
public class PlateSetExpiryNotices {

    /** The ids of the narrowing list read at a time. */
    static final int PAGE = 500;

    /** What a run did: the Vietnam day it judged by and how many periods it announced. */
    public record Outcome(LocalDate day, int announced) {
    }

    private final PlateSetService plateSets;
    private final PlateSetJpaRepository sets;
    private final PlateUsageQuery usage;
    private final PlateSetExpiryNoticeQueries notices;
    private final CustomerSkus customerSkus;
    private final ApplicationEventPublisher events;
    private final TransactionTemplate tx;
    private final TransactionTemplate readOnly;

    private static final Logger log = LoggerFactory.getLogger(PlateSetExpiryNotices.class);

    PlateSetExpiryNotices(PlateSetService plateSets, PlateSetJpaRepository sets, PlateUsageQuery usage,
                          PlateSetExpiryNoticeQueries notices, CustomerSkus customerSkus,
                          ApplicationEventPublisher events, PlatformTransactionManager transactions) {
        this.tx = new TransactionTemplate(transactions);
        this.readOnly = new TransactionTemplate(transactions);
        this.readOnly.setReadOnly(true);
        this.plateSets = plateSets;
        this.sets = sets;
        this.usage = usage;
        this.notices = notices;
        this.customerSkus = customerSkus;
        this.events = events;
    }

    /** Announces, as of {@code now}, every period ending within the notice days that was not announced yet. */
    public Outcome announce(Instant now) {
        Objects.requireNonNull(now, "now");
        LocalDate today = BusinessCalendar.date(now);
        List<Ending> endings = readOnly.execute(status -> {
            int withinDays = plateSets.setting().expiryNoticeDays();
            Map<String, PlateLimits> limits = new HashMap<>();
            sets.methodCodes().forEach(code -> limits.put(code, plateSets.limitsOf(code)));
            return ending(limits, today, withinDays);
        });
        int announced = 0;
        for (Ending ending : endings) {
            try {
                if (Boolean.TRUE.equals(tx.execute(status -> {
                    if (!notices.claim(ending.setId(), ending.keepUntil(), today, now)) {
                        return false;
                    }
                    publish(ending, today);
                    return true;
                }))) {
                    announced++;
                }
            } catch (RuntimeException e) {
                // B-3: one set retired meanwhile must not cost every other set its notice; judged again next run.
                log.warn("Plate set {} was not announced (its storage ends {})", ending.setId(), ending.keepUntil(), e);
            }
        }
        return new Outcome(today, announced);
    }

    private record Ending(UUID setId, LocalDate keepUntil) {
    }

    /** The kept sets whose period ends from {@code today} to {@code withinDays} days after it, as the domain says. */
    private List<Ending> ending(Map<String, PlateLimits> limits, LocalDate today, int withinDays) {
        LocalDate last = today.plusDays(withinDays);
        PlateUsageQuery.Filter filter = new PlateUsageQuery.Filter(null, null, withinDays, null, null);
        List<Ending> found = new ArrayList<>();
        for (int page = 0; ; page++) {
            PlateUsageQuery.Page ids = usage.page(filter, limits, today, page, PAGE);
            if (ids.ids().isEmpty()) {
                break;
            }
            Map<UUID, PlateUsage> used = usage.usage(ids.ids());
            sets.findAllById(ids.ids()).stream().map(PlateSetService::toDomain).forEach(set -> {
                PlateLimits limit = limits.getOrDefault(set.methodCode(), PlateLimits.UNLIMITED);
                PlateUsage use = used.get(set.id());
                LocalDate keepUntil = set.keepUntil(limit, use);
                if (!set.perRun() && set.status() == PlateSetStatus.IN_USE && keepUntil != null
                        && !set.expired(limit, use, today) && !keepUntil.isAfter(last)) {
                    found.add(new Ending(set.id(), keepUntil));
                }
            });
            if ((long) (page + 1) * PAGE >= ids.total()) {
                break;
            }
        }
        found.sort(Comparator.comparing(Ending::keepUntil).thenComparing(Ending::setId));
        return found;
    }

    private void publish(Ending ending, LocalDate today) {
        List<PlateUsageQuery.SkuRef> refs = usage.skusOf(List.of(ending.setId()))
                .getOrDefault(ending.setId(), List.of());
        Map<String, UUID> owners = customerSkus.ownersOf(refs.stream().map(PlateUsageQuery.SkuRef::sku).toList());
        Map<UUID, List<String>> byCustomer = new LinkedHashMap<>();
        refs.forEach(ref -> byCustomer.computeIfAbsent(owners.get(ref.sku()), k -> new ArrayList<>()).add(ref.sku()));
        if (byCustomer.isEmpty()) {
            byCustomer.put(null, List.of());
        }
        byCustomer.forEach((customerId, skus) -> events.publishEvent(new PlateSetExpiring(ending.setId(),
                skus.stream().sorted().toList(), customerId, ending.keepUntil(), today)));
    }
}
