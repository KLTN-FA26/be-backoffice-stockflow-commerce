package com.stockflow.order.internal.service;

import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.customer.api.CustomerService;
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
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The Accountant's shortcuts around the cost entry (ADR-0021; KE-HOACH 3.2c T1, T3; HOP-DONG-API §4.4): the list of
 * sheets about to expire, and the sheets whose figures may be copied into a pricing request's cost entry ("Chép từ mã
 * khác"). Both only read: copying fills the form and saves nothing until the Accountant enters the request's costs.
 * Costs are shown: every caller holds {@code sales-cost-sheets:READ}, which Sales Staff never do. A fixed number of
 * statements each. (The per-quote-request cost screen, T3b, went with the per-SKU cost requests: D17.)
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
     * @param pricingRequestId the pricing request whose line it costs, and its number
     */
    public record ExpiringView(UUID sheetId, String sku, UUID customerSkuId, UUID customerId, String customerName,
                               LocalDate validUntil, long daysLeft, boolean inUse, boolean ownBand, long version,
                               UUID pricingRequestId, String pricingRequestNumber) {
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

    private final CostSheetNotices notices;
    private final MarginPolicyReader policies;
    private final SkuCostSheetJpaRepository sheets;
    private final CustomerSkus customerSkus;
    private final SkuRevisions revisions;
    private final CustomerService customers;
    private final Clock clock;

    CostSheetShortcuts(CostSheetNotices notices, MarginPolicyReader policies, SkuCostSheetJpaRepository sheets,
                       CustomerSkus customerSkus, SkuRevisions revisions, CustomerService customers,
                       Clock clock) {
        this.notices = notices;
        this.policies = policies;
        this.sheets = sheets;
        this.customerSkus = customerSkus;
        this.revisions = revisions;
        this.customers = customers;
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
                e.sheet().ownBand(), e.sheet().version(), e.sheet().pricingRequestId(),
                e.sheet().pricingRequestNumber())).toList();
    }

    /**
     * The sheets in force - valid or past their last day - of {@code sku} itself across its pricing requests (its latest
     * costs), of the SKUs drawn on the same variant (quy cách), and of the SKU its design revises: what "Chép từ mã
     * khác" offers. The SKU's own first, then the revised SKU, then the same customer's, then the valid ones, then the
     * latest to end; at most {@value #COPY_CANDIDATES_SHOWN}. Saves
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
        candidates.put(target.sku(), target);
        List<CostSheet> found = sheets.findInForceOfSkusWithBreaks(candidates.keySet()).stream()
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
                .sorted(Comparator.comparing((CopyCandidate c) -> !c.sku().equals(target.sku()))
                        .thenComparing(c -> !c.revisedBy())
                        .thenComparing(c -> !c.sameCustomer())
                        .thenComparing(c -> c.state() != CostSheetService.State.VALID)
                        .thenComparing(CopyCandidate::validUntil, Comparator.reverseOrder())
                        .thenComparing(CopyCandidate::sku))
                .limit(COPY_CANDIDATES_SHOWN)
                .toList();
    }

    private static List<BreakView> breaks(CostSheet sheet) {
        return sheet.breaks().stream().map(b -> new BreakView(b.minCartons(), b.unitCost())).toList();
    }
}
