package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.logging.LogSafe;
import com.stockflow.fulfillment.internal.repository.DispatchLoadJpaRepository;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.identity.api.StaffContact;
import com.stockflow.notification.api.Inbox;
import com.stockflow.notification.api.InboxMessage;
import com.stockflow.notification.api.InboxSeverity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.List;
import java.util.Locale;
import java.util.ResourceBundle;
import java.util.UUID;

/**
 * The in-app notices of a freight overrun review (VC-12, O-23; HOP-DONG-API §3.6): a request tells whoever may approve
 * it - the holders of {@code fulfillment-freight-overruns:APPROVE} whose data scope reaches the load's warehouse, by
 * permission and never by role name, so the matrix screen decides who is told - except the one who asked, who may not
 * approve it; a decision tells the one who asked. No e-mail (O-23).
 *
 * <p>After commit ({@link ApplicationModuleListener}): a request or decision rolled back tells nobody, and a notice the
 * inbox failed to take is retried by the event publication registry. The inbox is idempotent per recipient and key
 * ({@code freight-overrun:<reviewId>:requested|decided}), so a retry posts nothing twice. Titles and bodies are the
 * system's words from the Vietnamese bundle, never text a user typed ({@code notification/api/Inbox}): a rejection's
 * reason stays on the request, and the notice says to read it there (review fix 2026-12-01; the precedent is
 * {@code inbox.sales.contract.termsReview.rejected.body}).</p>
 */
@Component
public class FreightOverrunNotices {

    static final String CATEGORY = "FREIGHT_OVERRUN";
    static final String SOURCE_TYPE = "FREIGHT_OVERRUN_REVIEW";
    static final String LINK = "/admin/freight-overruns/";
    static final String APPROVERS = FulfillmentPermissions.FREIGHT_OVERRUNS + ":APPROVE";

    private static final Logger log = LoggerFactory.getLogger(FreightOverrunNotices.class);

    private final Inbox inbox;
    private final IdentityService identity;
    private final DispatchLoadJpaRepository loads;

    public FreightOverrunNotices(Inbox inbox, IdentityService identity, DispatchLoadJpaRepository loads) {
        this.inbox = inbox;
        this.identity = identity;
        this.loads = loads;
    }

    @ApplicationModuleListener
    public void requested(FreightOverrunReviewRequested event) {
        UUID warehouseId = loads.findById(event.loadId()).map(l -> l.getWarehouseId()).orElse(null);
        List<UUID> approvers = identity.notificationRecipientsHolding(APPROVERS, warehouseId).stream()
                .map(StaffContact::userId).filter(id -> !id.equals(event.requestedBy())).distinct().toList();
        if (approvers.isEmpty()) {
            log.warn("Freight overrun review {}: nobody may approve it", event.reviewId());
            return;
        }
        ResourceBundle m = bundle();
        String requester = identity.displayNames(List.of(event.requestedBy())).getOrDefault(event.requestedBy(), "?");
        int told = inbox.post(approvers, new InboxMessage(CATEGORY, InboxSeverity.WARN,
                m.getString("inbox.freight.overrun.requested.title").formatted(event.loadCode()),
                m.getString("inbox.freight.overrun.requested.body").formatted(event.loadCode(), requester,
                        money(event.priceExclVat()), event.overrunPercent() == null ? "-"
                                : event.overrunPercent().stripTrailingZeros().toPlainString()),
                LINK + event.reviewId(), SOURCE_TYPE, event.reviewId().toString(),
                "freight-overrun:" + event.reviewId() + ":requested"));
        log.info("Freight overrun review {}: {} approver(s) told", LogSafe.text(event.reviewId().toString()), told);
    }

    @ApplicationModuleListener
    public void decided(FreightOverrunReviewDecided event) {
        ResourceBundle m = bundle();
        boolean approved = "APPROVED".equals(event.outcome());
        String key = approved ? "inbox.freight.overrun.approved" : "inbox.freight.overrun.rejected";
        // The approved price is a system figure; a rejection's reason is text the approver typed, which the inbox
        // never carries (notification/api/Inbox): the body says where to read it (review fix 2026-12-01).
        String second = approved ? money(event.priceExclVat()) : "";
        inbox.post(List.of(event.requestedBy()), new InboxMessage(CATEGORY,
                approved ? InboxSeverity.INFO : InboxSeverity.WARN,
                m.getString(key + ".title").formatted(event.loadCode()),
                truncated(m.getString(key + ".body").formatted(event.loadCode(), second)),
                LINK + event.reviewId(), SOURCE_TYPE, event.reviewId().toString(),
                "freight-overrun:" + event.reviewId() + ":decided"));
    }

    /** Whole VND with thousands dots, as the screens write it. */
    static String money(BigDecimal amount) {
        if (amount == null) {
            return "-";
        }
        DecimalFormat format = new DecimalFormat("#,##0", DecimalFormatSymbols.getInstance(Locale.forLanguageTag("vi")));
        return format.format(amount.setScale(0, java.math.RoundingMode.HALF_UP)) + " đ";
    }

    private static String truncated(String body) {
        return body.length() <= InboxMessage.BODY_MAX ? body : body.substring(0, InboxMessage.BODY_MAX);
    }

    private static ResourceBundle bundle() {
        return ResourceBundle.getBundle("i18n.messages", Locale.forLanguageTag("vi"));
    }
}
