package com.stockflow.customer.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.customer.api.CustomerLabel;
import com.stockflow.customer.api.DefaultPaymentSchedule;
import com.stockflow.customer.api.PaymentMilestone;
import com.stockflow.customer.api.ResponsibleKind;
import com.stockflow.customer.api.ResponsibleSales;
import com.stockflow.customer.api.SalesOwnership;
import com.stockflow.customer.internal.domain.CreditProfile;
import com.stockflow.customer.internal.domain.CreditProfileRepository;
import com.stockflow.customer.internal.domain.CustomerRepository;
import com.stockflow.customer.internal.domain.PaymentSchedule;
import com.stockflow.customer.internal.domain.PaymentScheduleRepository;
import com.stockflow.customer.internal.repository.CustomerSearchRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.UUID;

/** See {@link PaymentSchedules}. */
@Service
@Transactional
class PaymentScheduleService implements PaymentSchedules {

    private static final Logger log = LoggerFactory.getLogger(PaymentScheduleService.class);
    private static final BigDecimal HUNDRED = new BigDecimal("100.00");
    /** The unset schedule's one installment, named as the contract drafted from it prints it (Vietnamese bundle). */
    private static final String ON_SIGNING = ResourceBundle.getBundle("i18n.messages", Locale.forLanguageTag("vi"))
            .getString("contract.installment.onSigning");

    private final CustomerRepository customers;
    private final CreditProfileRepository creditProfiles;
    private final PaymentScheduleRepository schedules;
    private final SalesOwnership ownership;
    private final ResponsibleSales responsible;
    private final CustomerSearchRepository labels;
    private final Clock clock;

    PaymentScheduleService(CustomerRepository customers, CreditProfileRepository creditProfiles,
                           PaymentScheduleRepository schedules, SalesOwnership ownership, ResponsibleSales responsible,
                           CustomerSearchRepository labels, Clock clock) {
        this.customers = customers;
        this.creditProfiles = creditProfiles;
        this.schedules = schedules;
        this.ownership = ownership;
        this.responsible = responsible;
        this.labels = labels;
        this.clock = clock;
    }

    @Override
    @Transactional(readOnly = true)
    public DefaultPaymentSchedule defaultPaymentSchedule(UUID customerId) {
        if (!customers.existsById(customerId)) {
            throw new BusinessException(ErrorCode.CUSTOMER_NOT_FOUND, "No customer " + customerId);
        }
        return schedules.findByCustomerId(customerId).map(PaymentScheduleService::view)
                .orElseGet(() -> unset(customerId));
    }

    @Override
    @Auditable(action = AuditAction.UPDATE, resourceType = "customer-payment-schedule",
            resourceId = "#command.customerId()")
    public DefaultPaymentSchedule save(Save command) {
        lockCustomer(command.customerId());
        if (!command.approver()) {
            // Sales propose (KE-HOACH §0 Q4), and only for a customer they act for (BR-S12 strict mode): checked under
            // the row lock, so an owner change committing meanwhile is seen. Accounting sets any customer's.
            ownership.requireMayActFor(command.by(), command.customerId(), BusinessCalendar.date(clock.instant()));
        }
        Optional<PaymentSchedule> existing = schedules.findByCustomerId(command.customerId());
        long current = existing.map(PaymentSchedule::version).orElse(-1L);
        if (existing.isPresent() && command.expectedVersion() == null) {
            // Someone else set the first schedule meanwhile: the caller has not read it.
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK, ("Customer %s already has a default payment "
                    + "schedule: read it and send its version").formatted(command.customerId()));
        }
        if (command.expectedVersion() != null && command.expectedVersion() != current) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK, "The default payment schedule of customer %s "
                    .formatted(command.customerId()) + "changed since it was read");
        }
        Optional<CreditProfile> terms = creditProfiles.findByCustomerId(command.customerId());
        Integer creditDays = terms.map(CreditProfile::creditTermDays).orElse(null);
        List<FieldError> missing = new ArrayList<>();
        List<PaymentSchedule.Installment> lines = new ArrayList<>();
        for (int i = 0; i < command.installments().size(); i++) {
            Line line = command.installments().get(i);
            if (line == null || line.name() == null || line.percent() == null || line.milestone() == null) {
                missing.add(FieldError.of("installments[" + i + "]", "name, percent and milestone are required"));
                continue;
            }
            // 18 §4 step 5: the credit term is the days an installment after delivery gets unless Sales says otherwise.
            int days = line.dueDays() != null ? line.dueDays()
                    : line.milestone() == PaymentMilestone.AFTER_DELIVERY && creditDays != null ? creditDays : 0;
            lines.add(new PaymentSchedule.Installment(line.name(), line.percent(), line.milestone(), days));
        }
        if (!missing.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Invalid payment schedule", missing);
        }
        boolean credit = terms.map(CreditCheck::approvedCredit).orElse(false);
        var now = clock.instant();
        PaymentSchedule schedule = existing.map(found -> {
            found.replace(lines, command.note(), command.by(), command.approver(), credit, now);
            return found;
        }).orElseGet(() -> PaymentSchedule.create(command.customerId(), lines, command.note(), command.by(),
                command.approver(), credit, now));
        PaymentSchedule saved = schedules.save(schedule);
        log.info("Customer {}: default payment schedule of {} installment(s) set by {}{}", command.customerId(),
                saved.installments().size(), command.by(), !saved.paysAfterDelivery() ? ""
                        : saved.awaitingApproval() ? ", paying after delivery, awaiting accounting"
                        : ", paying after delivery, approved by " + saved.approvedBy());
        return view(saved);
    }

    @Override
    @Auditable(action = AuditAction.APPROVE, resourceType = "customer-payment-schedule", resourceId = "#customerId")
    public DefaultPaymentSchedule approve(UUID customerId, long expectedVersion, UUID by) {
        lockCustomer(customerId);
        PaymentSchedule schedule = schedules.findByCustomerId(customerId).orElseThrow(() -> new BusinessException(
                ErrorCode.NOT_FOUND, "Customer %s has no default payment schedule".formatted(customerId)));
        if (schedule.version() != expectedVersion) {
            throw new BusinessException(ErrorCode.OPTIMISTIC_LOCK, "The default payment schedule of customer %s "
                    .formatted(customerId) + "changed since it was read");
        }
        boolean credit = creditProfiles.findByCustomerId(customerId).map(CreditCheck::approvedCredit).orElse(false);
        if (!schedule.approve(by, credit, clock.instant())) {
            return view(schedule);
        }
        PaymentSchedule saved = schedules.save(schedule);
        log.info("Customer {}: default payment schedule approved by {}", customerId, by);
        return view(saved);
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<QueueEntry> queue(boolean awaitingApproval, Set<UUID> customerIds, int page, int size) {
        PageResponse<PaymentSchedule> found = schedules.queue(awaitingApproval, customerIds, page, size);
        if (found.items().isEmpty()) {
            return PageResponse.of(List.of(), found.page(), found.size(), found.totalElements());
        }
        List<UUID> ids = found.items().stream().map(PaymentSchedule::customerId).toList();
        Map<UUID, CustomerLabel> names = labels.labels(ids);
        Map<UUID, UUID> owners = workingOwners(ids);
        return found.map(s -> {
            CustomerLabel label = names.get(s.customerId());
            return new QueueEntry(s.customerId(), label == null ? null : label.code(),
                    label == null ? null : label.name(), owners.get(s.customerId()), view(s));
        });
    }

    /**
     * The working owner of each customer that has one today, as the order progress read names it (review BN-4): the
     * owner whether or not a cover acts, and none for a customer waiting for an owner or whose owner left or is no
     * longer a salesperson - the stored id would name someone who no longer answers for it.
     */
    private Map<UUID, UUID> workingOwners(List<UUID> customerIds) {
        Map<UUID, UUID> owners = new HashMap<>();
        responsible.responsibleFor(customerIds, BusinessCalendar.date(clock.instant())).forEach((customerId, who) -> {
            if (who.kind() != ResponsibleKind.MANAGERS && who.ownerId() != null) {
                owners.put(customerId, who.ownerId());
            }
        });
        return owners;
    }

    /** The customer row lock the credit terms take too: one of the two writers waits for the other (18 BR-03). */
    private void lockCustomer(UUID customerId) {
        customers.findForUpdate(customerId).orElseThrow(() ->
                new BusinessException(ErrorCode.CUSTOMER_NOT_FOUND, "No customer " + customerId));
    }

    /**
     * No schedule set: everything on signing, due within {@link DefaultPaymentSchedule#DEFAULT_ON_SIGNING_DUE_DAYS}
     * days. Never credit - that is a schedule accounting approves (15 BR-12). Until
     * 4B-10 a deposit customer's terms gave the deposit share on signing and the rest before delivery; customers have
     * no payment terms of their own any more.
     */
    static DefaultPaymentSchedule unset(UUID customerId) {
        return new DefaultPaymentSchedule(customerId, false, List.of(new DefaultPaymentSchedule.Installment(1,
                ON_SIGNING, HUNDRED, PaymentMilestone.ON_SIGNING, DefaultPaymentSchedule.DEFAULT_ON_SIGNING_DUE_DAYS)),
                null, null, null, null, null, -1L);
    }

    static DefaultPaymentSchedule view(PaymentSchedule s) {
        List<DefaultPaymentSchedule.Installment> lines = new ArrayList<>();
        for (int i = 0; i < s.installments().size(); i++) {
            PaymentSchedule.Installment line = s.installments().get(i);
            lines.add(new DefaultPaymentSchedule.Installment(i + 1, line.name(), line.percent(), line.milestone(),
                    line.dueDays()));
        }
        return new DefaultPaymentSchedule(s.customerId(), true, lines, s.setBy(), s.setAt(), s.approvedBy(),
                s.approvedAt(), s.note(), s.version());
    }
}
