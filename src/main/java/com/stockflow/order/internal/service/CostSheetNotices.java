package com.stockflow.order.internal.service;

import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.domain.BusinessHours;
import com.stockflow.contracts.CostSheetDigestDue;
import com.stockflow.contracts.CostSheetsExpiring;
import com.stockflow.order.internal.repository.CostSheetNoticeQueries;
import com.stockflow.order.internal.repository.CostSheetNoticeQueries.Kind;
import com.stockflow.product.api.CustomerSku;
import com.stockflow.product.api.CustomerSkus;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The two cost sheet notices that run once a working day (ADR-0021; KE-HOACH 3.2c T1, T4; B2.8), on the common working
 * calendar ({@link BusinessHours#standard()}, Mon-Sat, no public holiday decided):
 * <ul>
 *   <li>{@link #remindExpiring}: from the opening hour, the Accountant is told in one notice of the sheets in force
 *       whose last day falls within {@code cost_expiry_notice_days} - the SKUs in use first ({@link CostSheetsExpiring});</li>
 *   <li>{@link #sendDigest}: from {@code cost_digest_time}, the Sales Manager is told in one notice of the sheets saved
 *       that no digest told yet - entered, extended or copied ({@link CostSheetDigestDue}), in place of a notice per
 *       sheet. The below-floor price review is not in it: that notice stays immediate.</li>
 * </ul>
 *
 * <p>Each runs at most once a Vietnam day: the row of {@code ordering.cost_sheet_notice_run} is written in the
 * transaction that publishes the event, so a second run that day - the next tick of the job, another instance - finds
 * it and publishes nothing; the notification side dedupes by day as well. A day with nothing to tell writes its row and
 * publishes nothing. Both are called with the moment to act as of, so the jobs pass their clock and the tests a day of
 * their choosing.</p>
 */
@Service
public class CostSheetNotices {

    /** An order placed within this many months makes its SKUs "in use" (KE-HOACH 3.2c T1). */
    static final int ORDERS_IN_USE_MONTHS = 12;

    /** What a run did: {@code ran} false when it was not due or had run already that day. */
    public record Outcome(boolean ran, LocalDate day, int sheets) {

        static Outcome notDue(LocalDate day) {
            return new Outcome(false, day, 0);
        }
    }

    private final CostSheetNoticeQueries queries;
    private final MarginPolicyReader policies;
    private final ApplicationEventPublisher events;
    private final CustomerSkus customerSkus;

    CostSheetNotices(CostSheetNoticeQueries queries, MarginPolicyReader policies, ApplicationEventPublisher events,
                     CustomerSkus customerSkus) {
        this.queries = queries;
        this.policies = policies;
        this.events = events;
        this.customerSkus = customerSkus;
    }

    /**
     * The Accountant's reminder of {@code now}'s Vietnam day, if it is a working day, the opening hour has come and it
     * has not run that day.
     */
    @Transactional
    public Outcome remindExpiring(Instant now) {
        Objects.requireNonNull(now, "now");
        BusinessHours hours = BusinessHours.standard();
        LocalDate today = BusinessCalendar.date(now);
        if (!hours.isWorkingDay(today) || now.isBefore(at(today, hours.opens()))
                || queries.ran(Kind.EXPIRY_REMINDER, today)) {
            return Outcome.notDue(today);
        }
        List<CostSheetsExpiring.Sheet> sheets = expiring(today, policies.company().costExpiryNoticeDays());
        if (!queries.claim(Kind.EXPIRY_REMINDER, today, null, now, sheets.size(), now)) {
            return Outcome.notDue(today);
        }
        if (!sheets.isEmpty()) {
            events.publishEvent(new CostSheetsExpiring(today, sheets));
        }
        return new Outcome(true, today, sheets.size());
    }

    /** A sheet in force ending soon, and whether its SKU is in use. */
    public record ExpiringSheet(CostSheetNoticeQueries.Ending sheet, boolean inUse) {
    }

    /**
     * The sheets in force ending from {@code today} to {@code withinDays} days after it, of SKUs still ACTIVE, the SKUs
     * in use first, then by last day and SKU: the reminder's list, and {@code GET /cost-sheets/expiring}'s. A sheet of a
     * BLOCKED or OBSOLETE SKU is left out (SOAT-CODE-5 F3): it keeps its status ACTIVE, but extending it is refused
     * ({@code COST_SHEET_SKU_INACTIVE}), so listing it under "Gia hạn" would offer a click that cannot work. The SKUs'
     * status is {@code product}'s, read in one call - no cross-schema join.
     */
    @Transactional(readOnly = true)
    public List<ExpiringSheet> expiringSheets(LocalDate today, int withinDays) {
        List<CostSheetNoticeQueries.Ending> found = queries.endingBetween(today, today.plusDays(withinDays));
        Map<String, CustomerSku> skus = found.isEmpty() ? Map.of()
                : customerSkus.findAll(found.stream().map(CostSheetNoticeQueries.Ending::sku).distinct().toList());
        List<CostSheetNoticeQueries.Ending> ending = found.stream()
                .filter(e -> skus.containsKey(e.sku()) && "ACTIVE".equals(skus.get(e.sku()).status()))
                .toList();
        Set<String> inUse = queries.inUse(ending.stream().map(CostSheetNoticeQueries.Ending::sku).toList(),
                inUseSince(today));
        return ending.stream()
                .map(e -> new ExpiringSheet(e, inUse.contains(e.sku())))
                .sorted(IN_USE_FIRST)
                .toList();
    }

    private List<CostSheetsExpiring.Sheet> expiring(LocalDate today, int withinDays) {
        return expiringSheets(today, withinDays).stream()
                .map(e -> new CostSheetsExpiring.Sheet(e.sheet().sheetId(), e.sheet().sku(), e.sheet().customerId(),
                        e.sheet().validUntil(), e.inUse()))
                .toList();
    }

    /** The Vietnam start of the day {@value #ORDERS_IN_USE_MONTHS} months before {@code today}. */
    static Instant inUseSince(LocalDate today) {
        return today.minusMonths(ORDERS_IN_USE_MONTHS).atStartOfDay(BusinessCalendar.ZONE).toInstant();
    }

    /** In use first, then by last day, then by SKU. */
    static final Comparator<ExpiringSheet> IN_USE_FIRST =
            Comparator.comparing((ExpiringSheet s) -> !s.inUse())
                    .thenComparing(s -> s.sheet().validUntil())
                    .thenComparing(s -> s.sheet().sku());

    /**
     * The Sales Manager's digest of {@code now}'s Vietnam day, if it is a working day, the digest time has come and it
     * has not run that day: every sheet entered up to {@code now} that no digest listed - since the first digest's
     * window, or before any digest since the previous working day's digest time. Its window (covered_from) is the
     * previous digest's covered_until, the day's news; the sheets it lists are written with its run row.
     *
     * <p>Not a window on {@code entered_at} alone (SOAT-CODE-5 F2): a sheet's {@code entered_at} is taken before its
     * transaction commits, so one entered before a digest read and committed after it would have fallen between two
     * windows. What was listed is kept instead, so such a sheet goes in the next digest, and none goes in two.</p>
     */
    @Transactional
    public Outcome sendDigest(Instant now) {
        Objects.requireNonNull(now, "now");
        BusinessHours hours = BusinessHours.standard();
        LocalDate today = BusinessCalendar.date(now);
        LocalTime digestTime = policies.company().costDigestTime();
        if (!hours.isWorkingDay(today) || now.isBefore(at(today, digestTime)) || queries.ran(Kind.DIGEST, today)) {
            return Outcome.notDue(today);
        }
        Instant from = queries.lastCoveredBefore(Kind.DIGEST, today)
                .orElseGet(() -> at(previousWorkingDay(hours, today), digestTime));
        if (!from.isBefore(now)) {
            return Outcome.notDue(today);
        }
        Instant floor = queries.firstDigestFrom().filter(first -> first.isBefore(from)).orElse(from);
        List<CostSheetDigestDue.Sheet> sheets = queries.notDigested(floor, now).stream()
                .map(s -> new CostSheetDigestDue.Sheet(s.sheetId(), s.sku(), s.customerId(), s.origin(),
                        s.previousOverride()))
                .toList();
        if (!queries.claim(Kind.DIGEST, today, from, now, sheets.size(), now)) {
            return Outcome.notDue(today);
        }
        queries.listed(today, sheets.stream().map(CostSheetDigestDue.Sheet::sheetId).toList());
        if (!sheets.isEmpty()) {
            events.publishEvent(new CostSheetDigestDue(today, sheets));
        }
        return new Outcome(true, today, sheets.size());
    }

    static LocalDate previousWorkingDay(BusinessHours hours, LocalDate day) {
        LocalDate previous = day.minusDays(1);
        while (!hours.isWorkingDay(previous)) {
            previous = previous.minusDays(1);
        }
        return previous;
    }

    private static Instant at(LocalDate day, LocalTime time) {
        return ZonedDateTime.of(day, time, BusinessCalendar.ZONE).toInstant();
    }
}
