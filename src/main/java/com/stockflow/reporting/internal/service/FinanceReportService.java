package com.stockflow.reporting.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.api.PageResponse;
import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.persistence.Pages;
import com.stockflow.customer.api.CustomerSummaries;
import com.stockflow.customer.api.CustomerSummary;
import com.stockflow.fulfillment.api.VehicleCosts;
import com.stockflow.invoicing.api.EInvoiceFigures;
import com.stockflow.order.api.SignedContracts;
import com.stockflow.payment.api.FinanceFigures;
import com.stockflow.payment.api.FinanceFigures.InstallmentSet;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The accountant's finance screens (owner decision 2026-12-05, "Duyệt màn tài chính"): Việc của bạn's money cells, the
 * Tổng quan tài chính overview, the lists behind each figure and Thanh toán theo hợp đồng.
 *
 * <p>Nothing is worked out here: every figure is its owner's - the installments, receipts and bank feed the payment
 * module's ({@link FinanceFigures}), the invoices the invoicing module's ({@link EInvoiceFigures}), the vehicles the
 * fulfillment module's ({@link VehicleCosts}), the signed contracts the order module's ({@link SignedContracts}) - and
 * this lays them side by side, adding who the customers are. Each list is read with the same predicate as its figure,
 * so a figure and the rows a click opens never disagree.</p>
 *
 * <p>The period is of Asia/Ho_Chi_Minh business days, both ends included, at most {@link #MAX_DAYS} days (the sales
 * dashboard's own limit, kltn-docs 17 §4.11 step 43). It bounds what happened in it - money received, invoices issued,
 * vehicles handed over, contracts signed; what is owed, overdue or due soon is always as of today (15 §4.7 step 21).</p>
 */
@Service
public class FinanceReportService {

    /** The longest period: a year and a day (kltn-docs 17 §4.11 step 43). */
    public static final int MAX_DAYS = 366;

    /** A figure: what it adds up to, how many rows make it, of how many customers. */
    public record Figure(BigDecimal amount, long items, long customers) {
        static Figure of(FinanceFigures.ItemTotals totals) {
            return new Figure(totals.amount(), totals.items(), totals.customers());
        }
    }

    /**
     * The overview of {@code from} to {@code to}; see the controller for each field. {@code dueNext30},
     * {@code dueOrOverdue}, {@code raised} and {@code dso} were added by option A (owner decision 2026-12-05).
     */
    public record Overview(LocalDate asOf, LocalDate from, LocalDate to, Figure overdue, Figure dueSoon, Figure open,
                           Figure overdueReceivable, Map<InstallmentSet, Figure> aging,
                           FinanceFigures.MoneyCount unmatched, FinanceFigures.MoneyCount received,
                           List<FinanceFigures.DayTotal> receivedByDay, EInvoiceFigures.Figures einvoices,
                           VehicleCosts.Totals vehicleCost, Figure dueNext30, Figure dueOrOverdue,
                           FinanceFigures.MoneyCount raised, BigDecimal dso) {
    }

    /** One open installment with its customer's name. */
    public record InstallmentRow(FinanceFigures.OpenItem item, String customerName) {
    }

    /** A page of installment rows and the totals of the whole filter. */
    public record InstallmentRows(PageResponse<InstallmentRow> rows, Figure totals) {
    }

    /** One order on a trip. */
    public record TripOrder(UUID orderId, String orderNumber, UUID customerId, String customerName) {
    }

    /** One trip handed over with its orders. */
    public record TripRow(VehicleCosts.Trip trip, List<TripOrder> orders) {
    }

    /** A page of trips and the totals of the whole period. */
    public record TripRows(PageResponse<TripRow> rows, VehicleCosts.Totals totals) {
    }

    /** One signed contract and where its money stands. */
    public record ContractRow(SignedContracts.SignedContract contract, String customerName, BigDecimal value,
                              BigDecimal paid, BigDecimal owed, BigDecimal overdue, BigDecimal notYetDue,
                              BigDecimal reduced) {
    }

    /** The totals of every contract of the filter. */
    public record ContractTotals(long contracts, BigDecimal value, BigDecimal paid, BigDecimal owed,
                                 BigDecimal overdue, BigDecimal notYetDue, BigDecimal reduced) {
    }

    /** A page of contracts and the totals of the whole filter. */
    public record ContractRows(PageResponse<ContractRow> rows, ContractTotals totals) {
    }

    /** The aging buckets of 15 §4.7, in order. */
    public static final List<InstallmentSet> AGING = List.of(InstallmentSet.NOT_YET_DUE, InstallmentSet.OVERDUE_1_30,
            InstallmentSet.OVERDUE_31_60, InstallmentSet.OVERDUE_61_90, InstallmentSet.OVERDUE_OVER_90);

    /** How a contract page may be sorted; the last signed first by default. */
    private static final Map<String, Comparator<ContractRow>> CONTRACT_SORTS = Map.of(
            "signedOn", Comparator.comparing((ContractRow r) -> r.contract().signedOn()),
            "value", Comparator.comparing(ContractRow::value),
            "owed", Comparator.comparing(ContractRow::owed),
            "overdue", Comparator.comparing(ContractRow::overdue));

    private final FinanceFigures figures;
    private final EInvoiceFigures einvoices;
    private final VehicleCosts vehicles;
    private final SignedContracts contracts;
    private final CustomerSummaries customers;
    private final Clock clock;

    FinanceReportService(FinanceFigures figures, EInvoiceFigures einvoices, VehicleCosts vehicles,
                         SignedContracts contracts, CustomerSummaries customers, Clock clock) {
        this.figures = figures;
        this.einvoices = einvoices;
        this.vehicles = vehicles;
        this.contracts = contracts;
        this.customers = customers;
        this.clock = clock;
    }

    /** Today, the Asia/Ho_Chi_Minh business day the "as of now" figures are of. */
    public LocalDate today() {
        return BusinessCalendar.date(clock.instant());
    }

    /**
     * @throws BusinessException 400 {@code VALIDATION_FAILED} for a period missing an end, ending before it starts or
     *                           longer than {@link #MAX_DAYS} days
     */
    public Overview overview(LocalDate from, LocalDate to) {
        period(from, to);
        LocalDate today = today();
        Map<InstallmentSet, Figure> aging = new java.util.EnumMap<>(InstallmentSet.class);
        for (InstallmentSet bucket : AGING) {
            aging.put(bucket, Figure.of(figures.totals(bucket, today, null)));
        }
        List<FinanceFigures.DayTotal> byDay = everyDay(from, to, figures.receivedByDay(from, to, null));
        FinanceFigures.MoneyCount received = new FinanceFigures.MoneyCount(
                byDay.stream().map(FinanceFigures.DayTotal::amount).reduce(BigDecimal.ZERO, BigDecimal::add),
                byDay.stream().mapToLong(FinanceFigures.DayTotal::count).sum());
        Figure open = Figure.of(figures.totals(InstallmentSet.OPEN, today, null));
        FinanceFigures.MoneyCount raised = figures.raised(from, to);
        return new Overview(today, from, to, Figure.of(figures.totals(InstallmentSet.OVERDUE, today, null)),
                Figure.of(figures.totals(InstallmentSet.DUE_SOON, today, null)), open,
                Figure.of(figures.totals(InstallmentSet.OVERDUE_RECEIVABLE, today, null)), aging,
                figures.unmatchedTransfers(), received, byDay, einvoices.figures(from, to),
                vehicles.totals(start(from), start(to.plusDays(1))),
                Figure.of(figures.totals(InstallmentSet.DUE_30, today, null)),
                Figure.of(figures.totals(InstallmentSet.DUE_OR_OVERDUE, today, null)), raised,
                to.equals(today) ? dso(open.amount(), raised.amount(), ChronoUnit.DAYS.between(from, to) + 1) : null);
    }

    /**
     * Days sales outstanding (owner decision 2026-12-05, option A): what is still to be collected ({@code OPEN}, "Phải
     * thu còn lại", the same figure as the overview's) times the days of the period, over what became owed in it
     * ({@link FinanceFigures#raised}). One decimal; null when nothing became owed. The overview gives it only for a
     * period ending today: the module keeps what is owed now, not a balance on a past day (kltn-docs 15 BR-20), so
     * {@code OPEN} is today's and cannot close an earlier period.
     */
    static BigDecimal dso(BigDecimal open, BigDecimal raised, long days) {
        if (raised == null || raised.signum() <= 0) {
            return null;
        }
        return open.multiply(BigDecimal.valueOf(days)).divide(raised, 1, java.math.RoundingMode.HALF_UP);
    }

    /** The rows behind one installment figure, as of today. */
    public InstallmentRows installments(InstallmentSet set, UUID customerId, UUID contractId, int page, int size,
                                        String sort) {
        if (set == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Which figure's rows: set is required",
                    List.of(FieldError.of("set", "required")));
        }
        FinanceFigures.OpenItems found = figures.items(set, today(), customerId, contractId, page, size, sort);
        Map<UUID, CustomerSummary> named = names(found.rows().items().stream()
                .map(FinanceFigures.OpenItem::customerId).toList());
        return new InstallmentRows(found.rows().map(item -> new InstallmentRow(item, name(named, item.customerId()))),
                Figure.of(found.totals()));
    }

    /** The vehicles handed over in the period, with their orders and customers. */
    public TripRows vehicleCosts(LocalDate from, LocalDate to, int page, int size) {
        period(from, to);
        Instant start = start(from);
        Instant end = start(to.plusDays(1));
        PageResponse<VehicleCosts.Trip> trips = vehicles.trips(start, end, page, size);
        Map<UUID, SignedContracts.OrderRef> orders = contracts.orders(trips.items().stream()
                .flatMap(t -> t.orderIds().stream()).collect(Collectors.toCollection(LinkedHashSet::new)));
        Map<UUID, CustomerSummary> named = names(orders.values().stream()
                .map(SignedContracts.OrderRef::customerId).toList());
        return new TripRows(trips.map(trip -> new TripRow(trip, trip.orderIds().stream().map(orders::get)
                .filter(Objects::nonNull)
                .map(o -> new TripOrder(o.orderId(), o.orderNumber(), o.customerId(), name(named, o.customerId())))
                .sorted(Comparator.comparing(TripOrder::orderNumber)).toList())),
                vehicles.totals(start, end));
    }

    /**
     * The contracts signed in the period and where their money stands today. Few contracts are signed in a year, so
     * they are read whole, sorted and paged here, and the totals cover every one of them.
     *
     * @param sort {@code signedOn} (default, the last signed first), {@code value}, {@code owed} or {@code overdue},
     *             with {@code ,asc} or {@code ,desc}
     */
    public ContractRows contracts(LocalDate from, LocalDate to, UUID customerId, int page, int size, String sort) {
        period(from, to);
        var pageable = Pages.of(page, size);
        List<SignedContracts.SignedContract> signed = contracts.signedBetween(from, to, customerId);
        Map<UUID, FinanceFigures.ContractStanding> standing = figures.contracts(
                signed.stream().map(SignedContracts.SignedContract::contractId).toList(), today()).stream()
                .collect(Collectors.toMap(FinanceFigures.ContractStanding::contractId, Function.identity()));
        Map<UUID, CustomerSummary> named = names(signed.stream().map(SignedContracts.SignedContract::customerId)
                .toList());
        List<ContractRow> rows = new ArrayList<>();
        for (SignedContracts.SignedContract contract : signed) {
            FinanceFigures.ContractStanding money = standing.get(contract.contractId());
            if (money == null) {
                // Signed, so it has installments (15 §4.1 step 1); none is a plan with nothing in it - nothing to show.
                continue;
            }
            rows.add(new ContractRow(contract, name(named, contract.customerId()), money.value(), money.paid(),
                    money.owed(), money.overdue(), money.notYetDue(), money.reduced()));
        }
        rows.sort(contractOrder(sort));
        ContractTotals totals = new ContractTotals(rows.size(), sum(rows, ContractRow::value),
                sum(rows, ContractRow::paid), sum(rows, ContractRow::owed), sum(rows, ContractRow::overdue),
                sum(rows, ContractRow::notYetDue), sum(rows, ContractRow::reduced));
        int first = (int) Math.min(pageable.getOffset(), rows.size());
        int last = Math.min(first + pageable.getPageSize(), rows.size());
        return new ContractRows(PageResponse.of(rows.subList(first, last), pageable.getPageNumber(),
                pageable.getPageSize(), rows.size()), totals);
    }

    private static Comparator<ContractRow> contractOrder(String sort) {
        Comparator<ContractRow> byDefault = CONTRACT_SORTS.get("signedOn").reversed()
                .thenComparing(r -> r.contract().contractNumber(), Comparator.reverseOrder());
        if (sort == null || sort.isBlank()) {
            return byDefault;
        }
        String[] parts = sort.strip().split(",", 2);
        Comparator<ContractRow> chosen = CONTRACT_SORTS.get(parts[0].strip());
        if (chosen == null) {
            throw new BusinessException(ErrorCode.UNSUPPORTED_PARAMETER, "Cannot sort by '%s'. Allowed: %s"
                    .formatted(parts[0].strip(), String.join(", ", CONTRACT_SORTS.keySet().stream().sorted().toList())));
        }
        if (parts.length > 1 && "desc".equalsIgnoreCase(parts[1].strip())) {
            chosen = chosen.reversed();
        }
        return chosen.thenComparing(byDefault);
    }

    private static BigDecimal sum(List<ContractRow> rows, Function<ContractRow, BigDecimal> field) {
        return rows.stream().map(field).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /** Every day of the period, a day without receipts as zero. */
    private static List<FinanceFigures.DayTotal> everyDay(LocalDate from, LocalDate to,
                                                          List<FinanceFigures.DayTotal> days) {
        Map<LocalDate, FinanceFigures.DayTotal> byDay = new HashMap<>();
        days.forEach(d -> byDay.put(d.day(), d));
        List<FinanceFigures.DayTotal> all = new ArrayList<>();
        for (LocalDate day = from; !day.isAfter(to); day = day.plusDays(1)) {
            all.add(byDay.getOrDefault(day, new FinanceFigures.DayTotal(day, BigDecimal.ZERO, 0)));
        }
        return all;
    }

    private Map<UUID, CustomerSummary> names(Collection<UUID> ids) {
        Set<UUID> wanted = ids.stream().filter(Objects::nonNull).collect(Collectors.toCollection(LinkedHashSet::new));
        return wanted.isEmpty() ? Map.of() : customers.summariesOf(wanted);
    }

    private static String name(Map<UUID, CustomerSummary> named, UUID customerId) {
        CustomerSummary summary = customerId == null ? null : named.get(customerId);
        return summary == null ? null : summary.fullName();
    }

    /** The first instant of a business day. */
    private static Instant start(LocalDate day) {
        return day.atStartOfDay(BusinessCalendar.ZONE).toInstant();
    }

    private static void period(LocalDate from, LocalDate to) {
        List<FieldError> errors = new ArrayList<>();
        if (from == null) {
            errors.add(FieldError.of("from", "required"));
        }
        if (to == null) {
            errors.add(FieldError.of("to", "required"));
        }
        if (errors.isEmpty() && to.isBefore(from)) {
            errors.add(FieldError.of("to", "must not be before from"));
        }
        if (errors.isEmpty() && ChronoUnit.DAYS.between(from, to) + 1 > MAX_DAYS) {
            errors.add(FieldError.of("to", "at most " + MAX_DAYS + " days from from"));
        }
        if (!errors.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "A period is from - to, at most " + MAX_DAYS
                    + " days", errors);
        }
    }
}
