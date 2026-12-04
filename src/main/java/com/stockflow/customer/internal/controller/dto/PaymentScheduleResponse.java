package com.stockflow.customer.internal.controller.dto;

import com.stockflow.customer.api.DefaultPaymentSchedule;
import com.stockflow.customer.api.PaymentMilestone;
import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * A customer's default payment schedule on the wire (role screens S-1). Its own type, not {@link DefaultPaymentSchedule}:
 * the screen needs {@code awaitingApproval} and {@code paysAfterDelivery}, which are plain methods of that record and
 * were never serialised, and the names of who set and who approved it.
 */
@Schema(name = "PaymentSchedule")
public record PaymentScheduleResponse(
        UUID customerId,
        @Schema(description = "false: nobody set one; the installments are then everything on signing")
        boolean configured,
        List<Installment> installments,
        UUID setBy,
        @Schema(description = "The display name of setBy; null when none was set, or the account is gone")
        String setByName,
        Instant setAt,
        @Schema(description = "Who approved its installments after delivery; null when it has none or while they "
                + "await accounting")
        UUID approvedBy,
        @Schema(description = "The display name of approvedBy")
        String approvedByName,
        Instant approvedAt,
        String note,
        @Schema(description = "-1 when none was set; send it back as expectedVersion")
        long version,
        @Schema(description = "Some installment falls due after delivery (credit)")
        boolean paysAfterDelivery,
        @Schema(description = "It pays after delivery and accounting has not approved it: no contract is drafted on it")
        boolean awaitingApproval) {

    /** One installment, in order. */
    @Schema(name = "PaymentScheduleInstallment")
    public record Installment(int seq, String name, BigDecimal percent, PaymentMilestone milestone, int dueDays) { }

    /** The schedule with the names {@code names} gives its people (one {@code displayNames} call per response). */
    public static PaymentScheduleResponse of(DefaultPaymentSchedule schedule, Map<UUID, String> names) {
        return new PaymentScheduleResponse(schedule.customerId(), schedule.configured(),
                schedule.installments().stream().map(i -> new Installment(i.seq(), i.name(), i.percent(),
                        i.milestone(), i.dueDays())).toList(),
                schedule.setBy(), schedule.setBy() == null ? null : names.get(schedule.setBy()), schedule.setAt(),
                schedule.approvedBy(), schedule.approvedBy() == null ? null : names.get(schedule.approvedBy()),
                schedule.approvedAt(), schedule.note(), schedule.version(), schedule.paysAfterDelivery(),
                schedule.awaitingApproval());
    }
}
