package com.stockflow.chat.internal.service;

import com.stockflow.common.domain.BusinessHours;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalTime;
import java.time.Period;
import java.time.ZoneId;
import java.util.Set;

/**
 * Sales chat settings ({@code stockflow.chat}). The defaults are the owner's decisions of 2026-11-13 (kltn-docs 16 §4.1
 * step 3, open questions F3, F5); a deployment changes them here, not in code.
 *
 * @param businessZone         the zone business hours are read in
 * @param businessDays         the days Sales answer
 * @param businessOpens        when they start, {@code HH:mm}
 * @param businessCloses       when they stop, {@code HH:mm}
 * @param firstResponseTarget  how soon the first answer is due, counted in business hours (BR-09): 15 minutes
 * @param resolutionTarget     how soon a conversation is to be resolved, in working days of the business hours (BR-09):
 *                             2 - asked on Saturday at 17:00, due on Tuesday at 17:00. Days only: a month of working
 *                             days is no calendar month, so months and years are refused
 * @param autoCloseAfter       how long a conversation waits on a silent customer before it is auto-closed (16 §5)
 * @param reopenWindow         how long after it is resolved or auto-closed the customer's word reopens it, after which
 *                             it is closed for good (16 §5)
 * @param editWindow           how long its author may still edit or delete a message
 * @param customerNoticePeriod one notice to an offline customer per conversation per period, however many replies
 * @param slaJobBatch          conversations one run of an SLA job handles at most
 * @param typingInterval       at most one typing signal per person per conversation in this time; the rest are dropped
 * @param presenceTimeout      a staff socket silent this long (no heartbeat, no frame) shows the agent as away
 * @param maxPageSize          the most messages or conversations one request returns
 * @param claimMakesOwner      whether a salesperson who claims a conversation of a customer with no active Sales owner
 *                             becomes the customer's owner (sales-owner plan BR-S05, 16 BR-13: on by default). Off,
 *                             only a Sales Manager assigns owners and a claim takes the conversation alone
 * @param maxOpenGeneralPerCustomer how many open general conversations a customer may have at once (CHAT-HOP-DONG D2
 *                             [OWNER] O1: 3); a "new conversation" past it is refused with the open ones named. 0: no cap
 * @param staffNoticePeriod    one "the customer wrote" bell to an away agent per conversation per period (D10 B2)
 * @param staffNoticeWhenOnline whether that bell goes to an agent who is online too (D10 [OWNER] O8: no, the live
 *                             badge tells them)
 * @param snoozeMin            the earliest an agent's reminder may be set for, from now (D8)
 * @param snoozeMax            the latest (D8: 30 days)
 */
@ConfigurationProperties(prefix = "stockflow.chat")
public record ChatProperties(
        @DefaultValue("Asia/Ho_Chi_Minh") String businessZone,
        @DefaultValue({"MONDAY", "TUESDAY", "WEDNESDAY", "THURSDAY", "FRIDAY", "SATURDAY"}) Set<DayOfWeek> businessDays,
        @DefaultValue("08:00") String businessOpens,
        @DefaultValue("17:30") String businessCloses,
        @DefaultValue("PT15M") Duration firstResponseTarget,
        @DefaultValue("P2D") Period resolutionTarget,
        @DefaultValue("P7D") Duration autoCloseAfter,
        @DefaultValue("P14D") Duration reopenWindow,
        @DefaultValue("PT5M") Duration editWindow,
        @DefaultValue("PT1H") Duration customerNoticePeriod,
        @DefaultValue("100") int slaJobBatch,
        @DefaultValue("PT2S") Duration typingInterval,
        @DefaultValue("PT90S") Duration presenceTimeout,
        @DefaultValue("100") int maxPageSize,
        @DefaultValue("true") boolean claimMakesOwner,
        @DefaultValue("3") int maxOpenGeneralPerCustomer,
        @DefaultValue("PT15M") Duration staffNoticePeriod,
        @DefaultValue("false") boolean staffNoticeWhenOnline,
        @DefaultValue("PT5M") Duration snoozeMin,
        @DefaultValue("P30D") Duration snoozeMax) {

    public ChatProperties {
        requirePositive(firstResponseTarget, "first-response-target");
        if (resolutionTarget == null || resolutionTarget.getYears() != 0 || resolutionTarget.getMonths() != 0
                || resolutionTarget.getDays() < 1) {
            throw new IllegalArgumentException("stockflow.chat.resolution-target is a positive number of working days");
        }
        requirePositive(autoCloseAfter, "auto-close-after");
        requirePositive(reopenWindow, "reopen-window");
        requirePositive(editWindow, "edit-window");
        requirePositive(customerNoticePeriod, "customer-notice-period");
        requirePositive(typingInterval, "typing-interval");
        requirePositive(presenceTimeout, "presence-timeout");
        requirePositive(staffNoticePeriod, "staff-notice-period");
        requirePositive(snoozeMin, "snooze-min");
        requirePositive(snoozeMax, "snooze-max");
        if (maxOpenGeneralPerCustomer < 0 || snoozeMax.compareTo(snoozeMin) < 0) {
            throw new IllegalArgumentException("stockflow.chat.max-open-general-per-customer is 0 or more, and "
                    + "snooze-max is not shorter than snooze-min");
        }
        if (maxPageSize < 1 || slaJobBatch < 1) {
            throw new IllegalArgumentException("stockflow.chat.max-page-size and sla-job-batch must be at least 1");
        }
        businessHours(businessZone, businessDays, businessOpens, businessCloses);
    }

    /**
     * The hours the chat's clocks count in. The defaults are {@link BusinessHours#standard()}, the calendar other
     * modules count in; a deployment that changes them here changes the chat's clocks only.
     */
    public BusinessHours businessHours() {
        return businessHours(businessZone, businessDays, businessOpens, businessCloses);
    }

    /** A page size the caller asked for, kept between 1 and {@link #maxPageSize}. */
    public int pageSize(Integer requested, int fallback) {
        int size = requested == null ? fallback : requested;
        return Math.max(1, Math.min(size, maxPageSize));
    }

    private static BusinessHours businessHours(String zone, Set<DayOfWeek> days, String opens, String closes) {
        return new BusinessHours(ZoneId.of(zone), days, LocalTime.parse(opens), LocalTime.parse(closes));
    }

    private static void requirePositive(Duration value, String name) {
        if (value == null || value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException("stockflow.chat." + name + " must be positive");
        }
    }
}
