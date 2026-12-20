package com.stockflow.order.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.order.internal.domain.TaxRatePeriod;
import com.stockflow.order.internal.domain.TaxRatePeriods;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * The VAT rate periods the Accountant keeps (owner 21/12/2026; {@link TaxRatePeriod} says the rules). A write checks
 * the class's other periods first for a readable refusal; {@code ex_tax_rate_period_overlap} decides two writes racing.
 * An edit and a removal lock the period's row before reading whether it has started. Nothing caches the rates, so the
 * next quote or invoice reads the change.
 */
@Service
public class TaxRatePeriodService {

    /** The rates as the screen shows them: each class's own, and every period with whether it is still editable. */
    public record RatesView(List<ClassView> classes, List<PeriodView> periods) {
    }

    public record ClassView(String taxClass, BigDecimal rate) {
    }

    /** {@code state}: PAST (ended), CURRENT (covers today) or UPCOMING (starts after today, the only editable). */
    public record PeriodView(UUID id, String taxClass, BigDecimal rate, LocalDate validFrom, LocalDate validTo,
                             String note, String state) {
    }

    /** What the Accountant types. */
    public record PeriodCommand(String taxClass, BigDecimal rate, LocalDate validFrom, LocalDate validTo,
                                String note) {
    }

    private final TaxRatePeriods periods;
    private final Clock clock;

    public TaxRatePeriodService(TaxRatePeriods periods, Clock clock) {
        this.periods = periods;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public RatesView view() {
        LocalDate today = today();
        List<ClassView> classes = periods.classRates().entrySet().stream()
                .map(e -> new ClassView(e.getKey(), e.getValue())).toList();
        return new RatesView(classes, periods.all().stream().map(p -> view(p, today)).toList());
    }

    @Transactional
    @Auditable(action = AuditAction.CREATE, resourceType = "tax-rate-period", resourceId = "#result?.id()")
    public PeriodView create(PeriodCommand command, UUID actor) {
        Objects.requireNonNull(actor, "actor");
        LocalDate today = today();
        TaxRatePeriod period = draw(Identifiers.newId(), command, today);
        period.requireNoOverlap(periods.ofClass(period.taxClass()));
        periods.insert(period, actor.toString());
        return view(period, today);
    }

    @Transactional
    @Auditable(action = AuditAction.UPDATE, resourceType = "tax-rate-period", resourceId = "#id")
    public PeriodView update(UUID id, PeriodCommand command) {
        LocalDate today = today();
        locked(id).requireNotStarted(today);
        TaxRatePeriod period = draw(id, command, today);
        period.requireNoOverlap(periods.ofClass(period.taxClass()));
        periods.update(period);
        return view(period, today);
    }

    @Transactional
    @Auditable(action = AuditAction.DELETE, resourceType = "tax-rate-period", resourceId = "#id")
    public void delete(UUID id) {
        locked(id).requireNotStarted(today());
        periods.delete(id);
    }

    private TaxRatePeriod locked(UUID id) {
        return periods.findForUpdate(id).orElseThrow(() -> new BusinessException(ErrorCode.TAX_RATE_PERIOD_NOT_FOUND));
    }

    private TaxRatePeriod draw(UUID id, PeriodCommand command, LocalDate today) {
        return TaxRatePeriod.draw(id, command.taxClass(), command.rate(), command.validFrom(), command.validTo(),
                command.note(), periods.classRates().keySet(), today);
    }

    private static PeriodView view(TaxRatePeriod p, LocalDate today) {
        String state = p.validTo().isBefore(today) ? "PAST" : p.startedBy(today) ? "CURRENT" : "UPCOMING";
        return new PeriodView(p.id(), p.taxClass(), p.rate(), p.validFrom(), p.validTo(), p.note(), state);
    }

    private LocalDate today() {
        return BusinessCalendar.date(clock.instant());
    }
}
