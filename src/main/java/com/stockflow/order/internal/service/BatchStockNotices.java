package com.stockflow.order.internal.service;

import com.stockflow.identity.api.IdentityService;
import com.stockflow.identity.api.StaffContact;
import com.stockflow.notification.api.Inbox;
import com.stockflow.notification.api.InboxMessage;
import com.stockflow.notification.api.InboxSeverity;
import com.stockflow.order.internal.domain.DeliveryBatch;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.ResourceBundle;
import java.util.UUID;

/**
 * The two hand-offs that follow what an order holds (flow audit 2026-12-03, L5 and L7; kltn-docs 00 §6):
 *
 * <ul>
 *   <li><b>A delivery batch short with no production order covering it</b> - what the stock held and the open
 *       production orders do not bring, as {@link ProductionOrderService#shortage} counts it (the count a production
 *       order is drawn up from): the holders of {@value #DRAWS_UP} are told, once per batch, with a link that opens the
 *       draw-up for it.</li>
 *   <li><b>A delivery batch held in full that the warehouse may release now</b> ({@link OrderReleases#readiness}, the
 *       release's own checks): the warehouse managers of the shipping warehouse - holders of {@value #RELEASES}
 *       assigned to it - are told, once per batch (once per order for an order released whole).</li>
 * </ul>
 *
 * <p>After the commit that changed the holds ({@link OrderStockHeld}), in a transaction of its own: a hold rolled back
 * tells nobody, and a notice that fails does not undo the hold. System text only - numbers and codes. The inbox is
 * idempotent on the dedupe key, so a redelivered event, or a batch short again after its production order was
 * cancelled, posts nothing new.</p>
 */
@Service
@Transactional
public class BatchStockNotices {

    private static final Logger log = LoggerFactory.getLogger(BatchStockNotices.class);

    static final String CATEGORY = "ORDER_FLOW";
    /** Who draws a production order up (17 §4.3 step 6), as the role matrix says. */
    static final String DRAWS_UP = "production-orders:CREATE";
    /** Who releases an order to the warehouse (17 BR-03). */
    static final String RELEASES = "sales-order-releases:UPDATE";

    private final OrderRepository orders;
    private final ProductionOrderService productionOrders;
    private final OrderReleases releases;
    private final IdentityService identity;
    private final Inbox inbox;

    BatchStockNotices(OrderRepository orders, ProductionOrderService productionOrders, OrderReleases releases,
                      IdentityService identity, Inbox inbox) {
        this.orders = orders;
        this.productionOrders = productionOrders;
        this.releases = releases;
        this.identity = identity;
        this.inbox = inbox;
    }

    /**
     * Tells whoever is next what the order's holds now say.
     *
     * @return how many recipients were newly told
     */
    public int afterHolding(UUID orderId) {
        Order order = orders.findById(new OrderId(orderId)).orElse(null);
        if (order == null || !order.paidByContract() || order.shippingWarehouseId() == null) {
            return 0;
        }
        ResourceBundle texts = ResourceBundle.getBundle("i18n.messages", Locale.forLanguageTag("vi"));
        return shortBatches(order, texts) + releasable(order, texts);
    }

    private int shortBatches(Order order, ResourceBundle texts) {
        if (!ProductionOrderService.PRODUCIBLE.contains(order.status())) {
            return 0;
        }
        ProductionOrderService.Shortage shortage = productionOrders.shortage(order.id().value());
        if (shortage == null) {
            return 0;
        }
        List<UUID> coordinators = null;
        int told = 0;
        String number = order.orderNumber().value();
        for (DeliveryBatch batch : shortage.schedule()) {
            int lacking = shortage.lackingByBatch().getOrDefault(batch.id(), Map.of()).values().stream()
                    .mapToInt(Integer::intValue).filter(cartons -> cartons > 0).sum();
            if (lacking <= 0) {
                continue;
            }
            if (coordinators == null) {
                coordinators = recipients(DRAWS_UP, null);
                if (coordinators.isEmpty()) {
                    log.warn("Order {}: a delivery batch is short and nobody holds {} - nobody was told", number,
                            DRAWS_UP);
                    return 0;
                }
            }
            told += inbox.post(coordinators, new InboxMessage(CATEGORY, InboxSeverity.WARN,
                    texts.getString("inbox.order.batch-short.title").formatted(batch.seq(), number, lacking),
                    texts.getString("inbox.order.batch-short.body").formatted(batch.seq(), number, lacking),
                    "/production/schedule?tab=batches&drawOrder=%s&drawBatch=%d".formatted(order.id().value(),
                            batch.seq()),
                    "ORDER", order.id().value().toString(), "batch-short:" + batch.id()));
        }
        return told;
    }

    private int releasable(Order order, ResourceBundle texts) {
        OrderReleases.ReleaseReadiness readiness = releases.readiness(order.id().value());
        boolean goods = OrderReleases.ReleasePlan.BATCH.equals(readiness.kind())
                || OrderReleases.ReleasePlan.ORDER.equals(readiness.kind());
        if (!readiness.releasable() || !goods) {
            return 0;
        }
        String number = order.orderNumber().value();
        List<UUID> managers = recipients(RELEASES, order.shippingWarehouseId());
        if (managers.isEmpty()) {
            log.warn("Order {}: a delivery batch may be released and nobody holds {} at its warehouse - nobody was "
                    + "told", number, RELEASES);
            return 0;
        }
        int seq = readiness.batchSeq() == null ? 1 : readiness.batchSeq();
        int cartons = readiness.neededCartons() == null ? 0 : readiness.neededCartons();
        UUID subject = readiness.deliveryBatchId() == null ? order.id().value() : readiness.deliveryBatchId();
        return inbox.post(managers, new InboxMessage(CATEGORY, InboxSeverity.INFO,
                texts.getString("inbox.order.batch-releasable.title").formatted(seq, number),
                texts.getString("inbox.order.batch-releasable.body").formatted(seq, number, cartons),
                "/admin/orders/" + order.id().value(), "ORDER", order.id().value().toString(),
                "batch-releasable:" + subject));
    }

    /**
     * Audit D1: Sales decided to deliver again the goods of a failed delivery - on a trip of their own, or with the next
     * batch - so the warehouse managers of the warehouse the goods came back to (holders of {@value #RELEASES} assigned
     * to it) are told to release it, once per case and decision ({@code redelivery-decided:<case>:<moment>}): a
     * decision withdrawn and taken again is a new one. In the decision's transaction. Numbers and codes only.
     *
     * @param batchSeq the batch the goods ride with (WITH_NEXT_BATCH); null for a trip of their own
     * @return how many recipients were newly told
     */
    public int redeliveryDecided(Order order, UUID caseId, String receiptNumber, UUID warehouseId, Integer batchSeq,
                                 Instant decidedAt) {
        String number = order.orderNumber().value();
        List<UUID> managers = recipients(RELEASES, warehouseId);
        if (managers.isEmpty()) {
            log.warn("Order {}: the goods of receipt {} are to be delivered again and nobody holds {} at their warehouse "
                    + "- nobody was told", number, receiptNumber, RELEASES);
            return 0;
        }
        ResourceBundle texts = ResourceBundle.getBundle("i18n.messages", Locale.forLanguageTag("vi"));
        String mode = batchSeq == null ? "own-trip" : "with-next-batch";
        return inbox.post(managers, new InboxMessage(CATEGORY, InboxSeverity.INFO,
                texts.getString("inbox.order.redelivery-decided." + mode + ".title").formatted(number),
                texts.getString("inbox.order.redelivery-decided." + mode + ".body").formatted(number, receiptNumber,
                        batchSeq == null ? 0 : batchSeq),
                "/admin/orders/" + order.id().value(), "ORDER", order.id().value().toString(),
                "redelivery-decided:%s:%d".formatted(caseId, decidedAt.toEpochMilli())));
    }

    private List<UUID> recipients(String permission, UUID warehouseId) {
        return identity.notificationRecipientsHolding(permission, warehouseId).stream().map(StaffContact::userId)
                .distinct().toList();
    }
}
