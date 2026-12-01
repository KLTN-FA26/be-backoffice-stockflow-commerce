package com.stockflow.fulfillment.internal.service;

import com.stockflow.contracts.OrderRemainderClosed;
import com.stockflow.fulfillment.internal.domain.PickStatus;
import com.stockflow.fulfillment.internal.entity.PackJpaEntity;
import com.stockflow.fulfillment.internal.repository.PackJpaRepository;
import com.stockflow.fulfillment.internal.repository.PickJpaRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.Optional;

/**
 * Sales closed the rest of a partly fulfilled order (kltn-docs 17 §4.8 step 33; owner decision WF4-CLOSE-REST,
 * 2026-11-13): the warehouse stops the closed part, the way a cancellation stops the whole order (17 §4.8 step 32,
 * {@link OrderCancellationListener}), and keeps what is labelled.
 *
 * <ul>
 *   <li>A task with a labelled carton - in a shipment waiting at dispatch, or labelled and not completed into one - goes
 *       on: its open pick lines are cancelled (their holds were released by the closure), its cartons not labelled are
 *       REMOVED into the put-back queue, back onto a bin, and a task back at PICKING for a top-up is PICKED again. Its
 *       check is COMPLETED when nothing labelled is left to ship, so the labelled cartons are handed over as before.</li>
 *   <li>A task with nothing labelled is cancelled whole, as a cancelled order's is: picked or staged cartons wait in the
 *       put-back queue, its open lines and its check are cancelled.</li>
 * </ul>
 *
 * <p>The order kept exactly the labelled units (it asked {@code LabelledCartons} under its lock, and every label takes
 * that lock and is refused once the rest is closed), so what stays here is what the order still wants. Each pick is
 * locked before anything changes, the lock a pick confirmation and the check station take first. Idempotent: the event
 * is delivered at least once, and a closed rest leaves nothing to close again.</p>
 *
 * <p>A termination of a failed delivery (reason {@code DELIVERY_FAILED}, 17 §4.15 step 64 (c)) keeps nothing labelled:
 * the order closed every undelivered unit. A task none of whose goods left is stopped as a cancelled order's is - a
 * shipment waiting at dispatch cancelled, its cartons to the put-back queue. A task whose goods left (round 2 N1: a
 * batch handed over, delivered, or come back since) is never cancelled: only what still waits is stopped, its cartons
 * queued on their own, and a task back at PICKING is PICKED again (round 3 m-3).</p>
 */
@Component("fulfillmentOrderRemainderClosedListener")
class OrderRemainderClosedListener {

    private static final Logger log = LoggerFactory.getLogger(OrderRemainderClosedListener.class);

    private final PickJpaRepository picks;
    private final PackJpaRepository packs;
    private final PickListService pickLists;
    private final CartonCheckService cartonChecks;
    private final Clock clock;

    OrderRemainderClosedListener(PickJpaRepository picks, PackJpaRepository packs, PickListService pickLists,
                                 CartonCheckService cartonChecks, Clock clock) {
        this.picks = picks;
        this.packs = packs;
        this.pickLists = pickLists;
        this.cartonChecks = cartonChecks;
        this.clock = clock;
    }

    @ApplicationModuleListener
    public void on(OrderRemainderClosed event) {
        if (DELIVERY_FAILED.equals(event.reasonCode())) {
            // WF-05 redelivery review money M3 (17 §4.15 step 64 (c)): Sales terminated what a failed delivery left
            // undelivered - the order kept nothing labelled, so every task still open is stopped as a cancelled order's
            // is (OrderCancellationListener): a shipment waiting at dispatch cancelled, its cartons to the put-back
            // queue. The customer who cancelled is sent nothing more.
            picks.lockAllByOrderId(event.orderId()).forEach(pick -> cancelWhole(pick, event));
            return;
        }
        picks.lockAllByOrderId(event.orderId()).forEach(pick -> {
            if (pick.getStatus() == PickStatus.CANCELLED) {
                return;
            }
            Optional<PackJpaEntity> pack = packs.findByPickId(pick.getId());
            if (pack.isPresent() && cartonChecks.closeRestForOrder(pick, pack.get(), event.closedBy())) {
                pickLists.cancelOpenLines(pick);
                if (pick.pickedOnClosedRest(clock.instant())) {
                    picks.save(pick);
                }
                log.info("Rest of order {} closed: task {} keeps its labelled cartons", event.orderNumber(),
                        pick.getId());
                return;
            }
            pick.cancel(clock.instant());
            picks.save(pick);
            pickLists.cancelOpenLines(pick);
            pack.ifPresent(found -> {
                cartonChecks.cancelForClosedRest(pick, found, event.closedBy());
                found.cancel();
                packs.save(found);
            });
            log.info("Rest of order {} closed: task {} cancelled{}", event.orderNumber(), pick.getId(),
                    pick.isNeedsPutBack() ? "; picked goods to be put back" : "");
        });
    }

    private static final String DELIVERY_FAILED = "DELIVERY_FAILED";

    private void cancelWhole(com.stockflow.fulfillment.internal.entity.PickJpaEntity pick, OrderRemainderClosed event) {
        if (pick.getStatus() == PickStatus.CANCELLED) {
            return;
        }
        Optional<PackJpaEntity> packed = packs.findByPickId(pick.getId());
        if (packed.isPresent() && cartonChecks.goodsLeft(packed.get())) {
            // WF-05 redelivery review round 2 N1: goods of this task left - a batch delivered, a shipment that came back
            // and was received since. The task is not cancelled (its put-back would book stock that is with the
            // customer, or back already); only what still waits - a shipment at dispatch, cartons not shipped - is
            // stopped, those cartons going to the put-back queue on their own.
            cartonChecks.cancelForOrder(pick, packed.get(),
                    com.stockflow.fulfillment.internal.domain.CartonCheck.RemovalReason.REMAINDER_CLOSED,
                    event.closedBy());
            pickLists.cancelOpenLines(pick);
            // Round 3 m-3: a task back at PICKING for a top-up has every line picked or cancelled now - PICKED again,
            // off the pickers' queue, as the generic closure leaves it.
            if (pick.pickedOnClosedRest(clock.instant())) {
                picks.save(pick);
            }
            log.info("Order {} terminated after a failed delivery: task {} kept, its goods left; what waited is "
                    + "stopped", event.orderNumber(), pick.getId());
            return;
        }
        if (!pick.cancel(clock.instant())) {
            return;
        }
        picks.save(pick);
        pickLists.cancelOpenLines(pick);
        packs.findByPickId(pick.getId()).ifPresent(pack -> {
            cartonChecks.cancelForOrder(pick, pack);
            pack.cancel();
            packs.save(pack);
        });
        log.info("Order {} terminated after a failed delivery: task {} cancelled{}", event.orderNumber(), pick.getId(),
                pick.isNeedsPutBack() ? "; picked goods to be put back" : "");
    }
}
