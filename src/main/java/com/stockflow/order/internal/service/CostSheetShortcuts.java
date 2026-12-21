package com.stockflow.order.internal.service;

import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.error.NotFoundException;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.design.api.QuoteRequests;
import com.stockflow.order.internal.domain.CostSheet;
import com.stockflow.order.internal.repository.CostSheetPersistenceMapper;
import com.stockflow.order.internal.repository.SkuCostSheetJpaRepository;
import com.stockflow.product.api.CustomerSku;
import com.stockflow.product.api.CustomerSkus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The Accountant's shortcuts around the cost sheet form (ADR-0021; KE-HOACH 3.2c T1, T3, T3b; B2.8): the list of
 * sheets about to expire, the SKUs whose figures may be copied into the form ("Chép từ mã khác"), and every SKU one
 * quote request waits a cost for, on one screen. All three only read: copying fills the form and saves nothing until
 * the Accountant saves it ({@code POST /cost-sheets} with {@code sourceSheetId}, origin ENTERED), and each SKU of a
 * quote request is saved by its own call, so one refused never holds another back. Costs are shown: every caller holds
 * {@code sales-cost-sheets:READ}, which Sales Staff never do. A fixed number of statements each.
 */
@Service
public class CostSheetShortcuts {

    /** At most this many sheets are offered to copy from. */
    static final int COPY_CANDIDATES_SHOWN = 20;

    /** At most this many SKUs drawn on the same variant are read to find them. */
    private static final int DRAWN_READ = 100;

    public record BreakView(int minCartons, BigDecimal unitCost) {
    }

    /**
     * A sheet in force ending soon ({@code GET /cost-sheets/expiring}): the SKUs in use first.
     *
     * @param daysLeft days from today to its last day (0: it ends today)
     * @param ownBand  it carries a SKU band of its own, which an extension keeps
     */
    public record ExpiringView(UUID sheetId, String sku, UUID customerSkuId, UUID customerId, String customerName,
                               LocalDate validUntil, long daysLeft, boolean inUse, boolean ownBand, long version) {
    }

    /**
     * A sheet whose figures may be copied into the form of {@code sku} ("Chép từ mã khác").
     *
     * @param revisedBy    it is the sheet of the SKU {@code sku}'s design revises
     * @param sameCustomer it is a SKU of the same customer
     */
    public record CopyCandidate(UUID sheetId, String sku, UUID customerSkuId, UUID customerId, String customerName,
                                boolean revisedBy, boolean sameCustomer, CostSheetService.State state,
                                LocalDate validFrom, LocalDate validUntil, List<BreakView> breaks) {
    }

    /** A SKU's sheet as the quote request screen shows it beside the request. */
    public record SheetSummary(UUID id, String sku, CostSheet.Status status, CostSheetService.State state,
                               CostSheet.Origin origin, LocalDate validFrom, LocalDate validUntil,
                               List<BreakView> breaks, long version) {
    }

    /**
     * One SKU of a quote request ({@code GET /cost-requests/by-quote-request/{id}}).
     *
     * @param currentSheet    the SKU's newest sheet in any state ("bảng cũ"), null when it never had one
     * @param revisionOfSheet the newest sheet of the SKU it revises, null when it revises none or that SKU has none
     */
    public record QuoteRequestEntry(CostRequestService.RequestView request, SheetSummary currentSheet,
                                    SheetSummary revisionOfSheet) {
    }

    private final CostSheetNotices notices;
    private final MarginPolicyReader policies;
    private final SkuCostSheetJpaRepository sheets;
    private final CustomerSkus customerSkus;
    private final SkuRevisions revisions;
    private final CustomerService customers;
    private final CostRequestService costRequests;
    private final QuoteRequests quoteRequests;
    private final Clock clock;

    CostSheetShortcuts(CostSheetNotices notices, MarginPolicyReader policies, SkuCostSheetJpaRepository sheets,
                       CustomerSkus customerSkus, SkuRevisions revisions, CustomerService customers,
                       CostRequestService costRequests, QuoteRequests quoteRequests, Clock clock) {
        this.notices = notices;
        this.policies = policies;
        this.sheets = sheets;
        this.customerSkus = customerSkus;
        this.revisions = revisions;
        this.customers = customers;
        this.costRequests = costRequests;
        this.quoteRequests = quoteRequests;
        this.clock = clock;
    }

    /**
     * The sheets in force ending within {@code withinDays} days (0 to 365; null: the policy's
     * {@code cost_expiry_notice_days}), as the Accountant's reminder lists them: the SKUs in use first (an open pricing
     * request, a live quote, an order within 12 months), then by last day and SKU.
     */
    @Transactional(readOnly = true)
    public List<ExpiringView> expiring(Integer withinDays) {
        LocalDate today = BusinessCalendar.date(clock.instant());
        int days = withinDays == null ? policies.company().costExpiryNoticeDays()
                : Math.max(0, Math.min(365, withinDays));
        List<CostSheetNotices.ExpiringSheet> found = notices.expiringSheets(today, days);
        if (found.isEmpty()) {
            return List.of();
        }
        Set<UUID> customerIds = new HashSet<>();
        found.forEach(e -> customerIds.add(e.sheet().customerId()));
        Map<UUID, String> names = customers.fullNames(customerIds);
        return found.stream().map(e -> new ExpiringView(e.sheet().sheetId(), e.sheet().sku(),
                e.sheet().customerSkuId(), e.sheet().customerId(), names.get(e.sheet().customerId()),
                e.sheet().validUntil(), ChronoUnit.DAYS.between(today, e.sheet().validUntil()), e.inUse(),
                e.sheet().ownBand(), e.sheet().version())).toList();
    }

    /**
     * The sheets in force - valid or past their last day - of the SKUs drawn on the same variant (quy cách) as
     * {@code sku}, and of the SKU its design revises: what "Chép từ mã khác" offers. The revised SKU first, then the
     * same customer's, then the valid ones, then the latest to end; at most {@value #COPY_CANDIDATES_SHOWN}. Saves
     * nothing.
     *
     * @throws BusinessException {@code CUSTOMER_SKU_NOT_FOUND}
     */
    @Transactional(readOnly = true)
    public List<CopyCandidate> copyCandidates(String sku) {
        String code = sku == null ? "" : sku.strip();
        CustomerSku target = customerSkus.find(code).orElseThrow(() -> new BusinessException(
                ErrorCode.CUSTOMER_SKU_NOT_FOUND, "Customer SKU " + code + " not found"));
        CustomerSku parent = revisions.parentOf(target).orElse(null);
        Map<String, CustomerSku> candidates = new LinkedHashMap<>();
        if (target.sourceSku() != null) {
            customerSkus.drawnOn(target.sourceSku(), DRAWN_READ)
                    .ifPresent(drawn -> drawn.skus().forEach(s -> candidates.put(s.sku(), s)));
        }
        if (parent != null) {
            candidates.put(parent.sku(), parent);
        }
        candidates.remove(target.sku());
        if (candidates.isEmpty()) {
            return List.of();
        }
        List<CostSheet> found = sheets.findActiveWithBreaks(candidates.keySet()).stream()
                .map(CostSheetPersistenceMapper::toDomain).toList();
        if (found.isEmpty()) {
            return List.of();
        }
        LocalDate today = BusinessCalendar.date(clock.instant());
        Set<UUID> customerIds = new HashSet<>();
        found.forEach(s -> customerIds.add(s.customerId()));
        Map<UUID, String> names = customers.fullNames(customerIds);
        String parentSku = parent == null ? null : parent.sku();
        return found.stream()
                .map(s -> new CopyCandidate(s.id(), s.sku(), s.customerSkuId(), s.customerId(),
                        names.get(s.customerId()), s.sku().equals(parentSku),
                        s.customerId().equals(target.ownerCustomerId()), CostSheetService.stateOf(s, today),
                        s.validFrom(), s.validUntil(), breaks(s)))
                .sorted(Comparator.comparing((CopyCandidate c) -> !c.revisedBy())
                        .thenComparing(c -> !c.sameCustomer())
                        .thenComparing(c -> c.state() != CostSheetService.State.VALID)
                        .thenComparing(CopyCandidate::validUntil, Comparator.reverseOrder())
                        .thenComparing(CopyCandidate::sku))
                .limit(COPY_CANDIDATES_SHOWN)
                .toList();
    }

    /**
     * Every SKU quote request {@code quoteRequestId} asks a cost for, each with its pricing request (open ones first),
     * its newest sheet and the newest sheet of the SKU it revises: the Accountant's one screen for the whole request
     * (LUONG-NGHIEP-VU step 3). Each SKU is still saved by its own {@code POST /cost-sheets}.
     *
     * @throws NotFoundException for a quote request that does not exist
     */
    @Transactional(readOnly = true)
    public List<QuoteRequestEntry> byQuoteRequest(UUID quoteRequestId) {
        quoteRequests.projectRequest(quoteRequestId)
                .orElseThrow(() -> new NotFoundException("design-project-quote-request", quoteRequestId));
        List<CostRequestService.RequestView> requests = costRequests.ofQuoteRequest(quoteRequestId);
        if (requests.isEmpty()) {
            return List.of();
        }
        Set<String> skus = new HashSet<>();
        requests.forEach(r -> {
            skus.add(r.sku());
            if (r.revisionOf() != null) {
                skus.add(r.revisionOf().sku());
            }
        });
        Map<String, CostSheet> newest = new HashMap<>();
        sheets.findAllOfSkusWithBreaks(skus).stream().map(CostSheetPersistenceMapper::toDomain)
                .forEach(s -> newest.putIfAbsent(s.sku(), s));
        LocalDate today = BusinessCalendar.date(clock.instant());
        List<QuoteRequestEntry> entries = new ArrayList<>(requests.size());
        for (CostRequestService.RequestView request : requests) {
            CostSheet current = newest.get(request.sku());
            CostSheet revised = request.revisionOf() == null ? null : newest.get(request.revisionOf().sku());
            entries.add(new QuoteRequestEntry(request, summary(current, today), summary(revised, today)));
        }
        return entries;
    }

    private static SheetSummary summary(CostSheet sheet, LocalDate today) {
        if (sheet == null) {
            return null;
        }
        return new SheetSummary(sheet.id(), sheet.sku(), sheet.status(), CostSheetService.stateOf(sheet, today),
                sheet.origin(), sheet.validFrom(), sheet.validUntil(), breaks(sheet), sheet.version());
    }

    private static List<BreakView> breaks(CostSheet sheet) {
        return sheet.breaks().stream().map(b -> new BreakView(b.minCartons(), b.unitCost())).toList();
    }
}
