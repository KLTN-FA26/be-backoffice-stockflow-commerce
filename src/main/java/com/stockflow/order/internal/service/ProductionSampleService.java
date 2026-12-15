package com.stockflow.order.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.security.AssignedWarehouses;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.common.storage.DownloadLink;
import com.stockflow.common.storage.FileCategory;
import com.stockflow.common.storage.FileTransfers;
import com.stockflow.common.storage.IncomingFiles;
import com.stockflow.common.storage.PreparedFiles;
import com.stockflow.common.storage.StagedUploads;
import com.stockflow.common.storage.StoredFile;
import com.stockflow.common.storage.UploadSlot;
import com.stockflow.common.storage.UploadSlotRequest;
import com.stockflow.contracts.SampleRoundChanged;
import com.stockflow.contracts.SampleRoundReminderDue;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.ProductionOrder;
import com.stockflow.order.internal.domain.ProductionOrderRepository;
import com.stockflow.order.internal.domain.ProductionOrderStatus;
import com.stockflow.order.internal.domain.ReprintReason;
import com.stockflow.order.internal.domain.SalesContract;
import com.stockflow.order.internal.domain.SalesContractRepository;
import com.stockflow.order.internal.domain.SampleRound;
import com.stockflow.order.internal.domain.SampleRoundRepository;
import com.stockflow.order.internal.domain.SampleRounds;
import com.stockflow.order.internal.repository.ProductionOrderReferences;
import com.stockflow.product.api.CustomerSkus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Print sample rounds (4A-4; kltn-docs 17 §4.3 steps 9-10, BR-24; 13 §4.3 step 5, BR-03, BR-13; 14 BR-18; answers per
 * SKU since the owner's decision of 2026-12-03, D137).
 *
 * <ul>
 *   <li><b>The Production Coordinator</b> uploads the photos and videos of what the producer printed, each naming the
 *       SKU (production-order line) it shows: round 1 once the producer accepted the order, which moves it to
 *       SAMPLE_PENDING; a new round, with the reprint reason, of the SKUs the customer sent back. They record when a
 *       physical sample went out, add photos to a round still waiting, and work from a queue of the production orders
 *       that need them ({@link #queue}).</li>
 *   <li><b>The customer</b> who owns the production order sees their rounds and answers each SKU once: approved, or
 *       printed again with a note - or the whole round at once, the same answer for every SKU still waiting. When every
 *       SKU of the order is approved mass printing starts and the producer is told. Another customer's round does not
 *       exist for them. A round waiting too long is reminded to them once a day ({@link #remindWaiting}).</li>
 *   <li>Every view carries the contract's free sample rounds against the rounds counted so far: past them is the
 *       coordinator's and Sales' warning, never a refusal (14 BR-18).</li>
 * </ul>
 *
 * <p>Every write locks the sales order, then the production order (the order every production-order write keeps -
 * {@code ProductionOrderService}), and writes the round before the production order it moves:
 * {@code tg_production_order_sample} reads the round. The rounds need no version of their own: a round is opened or
 * answered only under that lock, and whether it may be is decided from the rounds read under it - two coordinators
 * opening round 2 together, or a customer answering twice, find the first one's round there.</p>
 *
 * <p>Files are checked, scanned and stored before any lock is taken, then adopted by the short transaction that
 * records them, as {@code ShipmentPodFiles} does; an upload attached by an earlier try of the same request answers
 * with what it made. Links to them are short-lived and never logged.</p>
 *
 * <p>Each change of a round - opened, photos added, SKUs answered - is published as {@link SampleRoundChanged}: the
 * chat keeps the approval card the system posted in step, and the notification module tells the customer of a round
 * opened or shown more (the bell and an e-mail).</p>
 */
@Service
@Transactional
public class ProductionSampleService {

    private static final Logger log = LoggerFactory.getLogger(ProductionSampleService.class);
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    /** Rounds reminded in one run at most; the rest wait for the next run of the day. */
    static final int REMINDERS_PER_RUN = 200;

    /**
     * A production order's rounds, its contract's free sample rounds against those counted, and the names of its SKUs
     * (a customer's own SKU's product name; absent for one that is not).
     *
     * @param salesOrderNumber the number of the sales order it prints for (flow audit 2026-12-03 round 3, G4): the
     *                         customer knows their order by its number, not the production order's code; null when the
     *                         order cannot be read
     */
    public record RoundsView(ProductionOrder order, SampleRounds rounds, SampleRounds.Allowance allowance,
                             Map<String, String> skuNames, String salesOrderNumber) {

        public RoundsView {
            skuNames = skuNames == null ? Map.of() : Map.copyOf(skuNames);
        }

        public RoundsView(ProductionOrder order, SampleRounds rounds, SampleRounds.Allowance allowance,
                          Map<String, String> skuNames) {
            this(order, rounds, allowance, skuNames, null);
        }

        public String skuName(String sku) {
            return sku == null ? null : skuNames.get(sku);
        }
    }

    /** What the coordinator's queue says a production order needs (D137). */
    public enum QueueState {
        /** ACCEPTED, a sample to approve, no round yet: upload round 1. */
        NEEDS_ROUND,
        /** The latest round waits for the customer, who has a photo or video of every SKU still waiting. */
        AWAITING_CUSTOMER,
        /**
         * Audit P1: the latest round waits, but some SKU in it still waiting has no photo or video - the customer cannot
         * answer it: add the photos. Not reminded to the customer while nothing in it is answerable.
         */
        NEEDS_MEDIA,
        /** The latest round came back with SKUs to print again: open the next round. */
        REPRINT_REQUESTED
    }

    /**
     * One production order of the coordinator's queue.
     *
     * @param latest       its latest round; null for {@link QueueState#NEEDS_ROUND}
     * @param waitingSince since when it has been in this state: the round opened, or answered, or the producer's
     *                     acceptance for a round still to open
     * @param daysWaiting  whole days since then, in the business's zone
     */
    public record QueueItem(ProductionOrder order, QueueState state, SampleRound latest, Instant waitingSince,
                            long daysWaiting) {
    }

    private final ProductionOrderRepository productionOrders;
    private final SampleRoundRepository sampleRounds;
    private final OrderRepository orders;
    private final SalesContractRepository contracts;
    private final FileTransfers transfers;
    private final StagedUploads staged;
    private final TransactionOperations tx;
    private final ProductionOrderDispatch dispatch;
    private final OrderEventPublisher events;
    private final CustomerSkus customerSkus;
    private final ProductionOrderReferences references;
    private final PlateSetService plateSets;
    private final Clock clock;
    private final int reminderAfterDays;

    ProductionSampleService(ProductionOrderRepository productionOrders, SampleRoundRepository sampleRounds,
                            OrderRepository orders, SalesContractRepository contracts, FileTransfers transfers,
                            StagedUploads staged, TransactionOperations tx, ProductionOrderDispatch dispatch,
                            OrderEventPublisher events, CustomerSkus customerSkus,
                            ProductionOrderReferences references, PlateSetService plateSets, Clock clock,
                            @Value("${stockflow.order.sample-reminder.after-days:2}") int reminderAfterDays) {
        if (reminderAfterDays < 1) {
            throw new IllegalArgumentException("stockflow.order.sample-reminder.after-days must be at least 1");
        }
        this.events = events;
        this.productionOrders = productionOrders;
        this.sampleRounds = sampleRounds;
        this.orders = orders;
        this.contracts = contracts;
        this.transfers = transfers;
        this.staged = staged;
        this.tx = tx;
        this.dispatch = dispatch;
        this.customerSkus = customerSkus;
        this.references = references;
        this.plateSets = plateSets;
        this.clock = clock;
        this.reminderAfterDays = reminderAfterDays;
    }

    // ---- the coordinator --------------------------------------------------------------------------------------------

    /** A production order's rounds; a warehouse-bound caller sees those received at their warehouses only. */
    @Transactional(readOnly = true)
    public RoundsView rounds(UUID productionOrderId) {
        return view(visible(productionOrderId));
    }

    /**
     * A slot to upload one photo or video of a print sample of this production order straight to the object store
     * (FileCategory.PRINT_SAMPLE - a video is too large to pass through the backend).
     *
     * @throws BusinessException {@code PRODUCTION_ORDER_NOT_FOUND}; {@code PRODUCTION_ORDER_SAMPLE_NOT_REQUIRED}
     */
    @Transactional(readOnly = true)
    public UploadSlot beginUpload(UUID productionOrderId, UploadSlotRequest request, UUID by) {
        ProductionOrder production = visible(productionOrderId);
        requireSampleWanted(production);
        if (production.status() != ProductionOrderStatus.ACCEPTED
                && production.status() != ProductionOrderStatus.SAMPLE_PENDING) {
            throw new BusinessException(ErrorCode.PRODUCTION_ORDER_STATUS_INVALID, ("Production order %s is %s: print "
                    + "samples are uploaded once the producer accepted it and until the customer approves one")
                    .formatted(production.code(), production.status()));
        }
        return staged.begin(FileCategory.PRINT_SAMPLE, by, request);
    }

    /** {@link #open(UUID, ReprintReason, LocalDate, IncomingFiles, List, UUID)} naming no SKU: one-line orders only. */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public RoundsView open(UUID productionOrderId, ReprintReason reason, LocalDate sentOn, IncomingFiles files,
                           UUID by) {
        return open(productionOrderId, reason, sentOn, files, null, by);
    }

    /**
     * Opens the next round of the production order's print sample with {@code files} (17 §4.3 step 9): round 1 moves it
     * from ACCEPTED to SAMPLE_PENDING and shows every SKU; a later round shows the SKUs the customer sent back and says
     * why they are printed again. Not transactional itself: the files are prepared first.
     *
     * @param reason  null for round 1; PRINT_DEFECT or CUSTOMER_CHANGE after
     * @param sentOn  the day a physical sample went to the customer, if one did
     * @param lineIds the production-order line (SKU) each file shows, in the files' order; may be left out only for a
     *                production order of one line
     * @throws BusinessException {@code PRODUCTION_ORDER_NOT_FOUND}; {@code PRODUCTION_ORDER_SAMPLE_NOT_REQUIRED};
     *         {@code PRODUCTION_ORDER_STATUS_INVALID}; {@code SAMPLE_ROUND_NOT_OPENABLE};
     *         {@code SAMPLE_ROUND_LINE_NOT_FOUND}; {@code VALIDATION_FAILED}
     */
    @Auditable(action = AuditAction.CREATE, resourceType = "production-sample-round", resourceId = "#productionOrderId")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public RoundsView open(UUID productionOrderId, ReprintReason reason, LocalDate sentOn, IncomingFiles files,
                           List<UUID> lineIds, UUID by) {
        requireFileCount(files);
        Optional<RoundsView> replay = replay(productionOrderId, null, files, by);
        if (replay.isPresent()) {
            return replay.get();
        }
        // Refused before the files are read and stored, where the bytes would not change the answer.
        List<UUID> lines = tx.execute(status -> {
            ProductionOrder production = visible(productionOrderId);
            requireSampleWanted(production);
            return linesOfFiles(production, files.count(), lineIds);
        });
        try (PreparedFiles prepared = files.prepare(FileCategory.PRINT_SAMPLE, transfers, staged)) {
            return tx.execute(status -> {
                ProductionOrder production = lockedAfterItsOrder(productionOrderId);
                SampleRounds rounds = sampleRounds.of(productionOrderId);
                Instant now = clock.instant();
                SampleRound opened = rounds.open(production, reason, sentOn, media(prepared, lines, by, now), by, now,
                        today());
                // The round first: tg_production_order_sample lets the production order wait for its sample once
                // round 1 is there.
                sampleRounds.insert(opened);
                ProductionOrder saved = opened.roundNo() == 1 ? productionOrders.save(production) : production;
                prepared.adopt();
                roundChanged(saved, opened, SampleRoundChanged.OPENED, now);
                RoundsView view = view(saved, rounds);
                log.info("Production order {}: print sample round {} opened with {} SKU(s), {} file(s)", saved.code(),
                        opened.roundNo(), opened.lines().size(), opened.media().size());
                if (view.allowance().exceeded()) {
                    log.warn("Production order {}: {} print sample round(s) counted, {} free on the contract (14 BR-18)",
                            saved.code(), view.allowance().counted(), view.allowance().free());
                }
                return view;
            });
        }
    }

    /** {@link #addMedia(UUID, UUID, IncomingFiles, List, UUID)} naming no SKU: one-line orders only. */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public RoundsView addMedia(UUID productionOrderId, UUID roundId, IncomingFiles files, UUID by) {
        return addMedia(productionOrderId, roundId, files, null, by);
    }

    /**
     * More photos or videos for the round still waiting for the customer, each of a SKU of it still waiting. Tells the
     * customer (the card, the bell, an e-mail). Not transactional itself: the files are prepared first.
     *
     * @param lineIds the production-order line (SKU) each file shows, in the files' order
     * @throws BusinessException {@code PRODUCTION_ORDER_NOT_FOUND}; {@code SAMPLE_ROUND_NOT_FOUND};
     *         {@code SAMPLE_ROUND_ANSWERED}; {@code SAMPLE_ROUND_LINE_NOT_FOUND}; {@code PRODUCTION_ORDER_STATUS_INVALID};
     *         {@code VALIDATION_FAILED}
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "production-sample-round", resourceId = "#roundId",
            details = "{productionOrderId: #productionOrderId}")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public RoundsView addMedia(UUID productionOrderId, UUID roundId, IncomingFiles files, List<UUID> lineIds,
                               UUID by) {
        requireFileCount(files);
        Optional<RoundsView> replay = replay(productionOrderId, roundId, files, by);
        if (replay.isPresent()) {
            return replay.get();
        }
        List<UUID> lines = tx.execute(status -> {
            ProductionOrder production = visible(productionOrderId);
            sampleRounds.of(productionOrderId).waitingFor(production, roundId);
            return linesOfFiles(production, files.count(), lineIds);
        });
        try (PreparedFiles prepared = files.prepare(FileCategory.PRINT_SAMPLE, transfers, staged)) {
            return tx.execute(status -> {
                ProductionOrder production = lockedAfterItsOrder(productionOrderId);
                SampleRounds rounds = sampleRounds.of(productionOrderId);
                Instant now = clock.instant();
                List<SampleRound.Media> media = media(prepared, lines, by, now);
                SampleRound round = rounds.addMedia(production, roundId, media);
                sampleRounds.addMedia(roundId, media);
                prepared.adopt();
                // The card shows what the customer answers on; the customer hears there is more to see.
                roundChanged(production, round, SampleRoundChanged.MEDIA_ADDED, now);
                return view(production, rounds);
            });
        }
    }

    /**
     * The day a physical sample of the round went to the customer (17 §4.3 step 9), while the round waits.
     *
     * @throws BusinessException {@code PRODUCTION_ORDER_NOT_FOUND}; {@code SAMPLE_ROUND_NOT_FOUND};
     *         {@code SAMPLE_ROUND_ANSWERED}; {@code PRODUCTION_ORDER_STATUS_INVALID}; {@code VALIDATION_FAILED}
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "production-sample-round", resourceId = "#roundId",
            details = "{productionOrderId: #productionOrderId}")
    public RoundsView physicalSampleSent(UUID productionOrderId, UUID roundId, LocalDate on) {
        ProductionOrder production = lockedAfterItsOrder(productionOrderId);
        SampleRounds rounds = sampleRounds.of(productionOrderId);
        sampleRounds.update(rounds.physicalSampleSent(production, roundId, on, today()));
        return view(production, rounds);
    }

    /** A short link showing one photo or video of a round in the page; never logged. */
    @Transactional(readOnly = true)
    public DownloadLink mediaLink(UUID productionOrderId, UUID roundId, UUID mediaId) {
        RoundsView view = view(visible(productionOrderId));
        return transfers.viewLink(mediaOf(view.rounds(), roundId, mediaId).storageKey());
    }

    /**
     * The coordinator's queue of print sample work (D137): production orders with a round to open, waiting for the
     * customer, or with SKUs sent back, the one touched last first (SORT-COL-0303).
     * The row's need-by date is shown, not ordered by. A warehouse-bound caller sees those received at
     * their warehouses, as on the production-order list.
     *
     * @param state null for all three
     */
    @Transactional(readOnly = true)
    public PageResponse<QueueItem> queue(QueueState state, UUID producerId, UUID customerId, int page, int size) {
        Pages.of(page, size);
        Set<UUID> warehouses = WarehouseScope.restriction().map(AssignedWarehouses::ids).orElse(null);
        SampleRoundRepository.IdPage found = sampleRounds.queue(state == null ? null : state.name(), producerId,
                customerId, warehouses, page, size);
        Map<UUID, ProductionOrder> byId = productionOrders.findAllById(found.ids()).stream()
                .collect(Collectors.toMap(ProductionOrder::id, Function.identity()));
        Map<UUID, SampleRounds> rounds = sampleRounds.of(found.ids());
        Map<UUID, Instant> accepted = found.ids().isEmpty() ? Map.of() : references.acceptedAt(found.ids());
        Instant now = clock.instant();
        List<QueueItem> items = new ArrayList<>();
        for (UUID id : found.ids()) {
            ProductionOrder production = byId.get(id);
            if (production == null) {
                continue;
            }
            SampleRound latest = Optional.ofNullable(rounds.get(id)).flatMap(SampleRounds::latest).orElse(null);
            QueueState itemState;
            Instant since;
            if (latest == null) {
                itemState = QueueState.NEEDS_ROUND;
                since = accepted.getOrDefault(id, production.sentAt());
            } else if (latest.awaitingAnswer()) {
                itemState = latest.waitingWithoutMedia().isEmpty() ? QueueState.AWAITING_CUSTOMER
                        : QueueState.NEEDS_MEDIA;
                since = latest.openedAt();
            } else {
                itemState = QueueState.REPRINT_REQUESTED;
                since = latest.answeredAt();
            }
            items.add(new QueueItem(production, itemState, latest, since, daysSince(since, now)));
        }
        return PageResponse.of(items, page, size, found.total());
    }

    // ---- the customer -----------------------------------------------------------------------------------------------

    /**
     * The customer's production orders whose print sample waits for them (13 §4.3 step 5), with every round - the one
     * waiting and the answers before it.
     */
    @Transactional(readOnly = true)
    public List<RoundsView> awaiting(UUID customerId) {
        List<UUID> ids = sampleRounds.awaitingCustomer(customerId);
        List<RoundsView> views = views(customerId, ids);
        views.sort(Comparator.comparing(v -> v.rounds().waiting().map(SampleRound::openedAt).orElse(Instant.MAX)));
        return views;
    }

    /**
     * Every production order of the customer's with print sample rounds - the storefront's print-sample page
     * ({@code /my-designs/print-samples}): those with a round waiting for them first, then the latest opened first.
     */
    @Transactional(readOnly = true)
    public PageResponse<RoundsView> customerRounds(UUID customerId, int page, int size) {
        Pages.of(page, size);
        SampleRoundRepository.IdPage found = sampleRounds.ofCustomer(customerId, page, size);
        return PageResponse.of(views(customerId, found.ids()), page, size, found.total());
    }

    /**
     * The production order of one of the customer's own rounds, whatever its status now - a round answered meanwhile
     * shows its answer (13 edge cases).
     *
     * @throws BusinessException {@code SAMPLE_ROUND_NOT_FOUND} for no such round, or another customer's
     */
    @Transactional(readOnly = true)
    public RoundsView customerRound(UUID customerId, UUID roundId) {
        return view(ownedBy(customerId, roundId));
    }

    /** A short link showing one photo or video of the customer's own round; never logged. */
    @Transactional(readOnly = true)
    public DownloadLink customerMediaLink(UUID customerId, UUID roundId, UUID mediaId) {
        RoundsView view = view(ownedBy(customerId, roundId));
        return transfers.viewLink(mediaOf(view.rounds(), roundId, mediaId).storageKey());
    }

    /**
     * The customer's one answer for every SKU of their round still waiting (13 BR-13; the whole-round answer kept from
     * before D137): see {@link #answerSkus}.
     *
     * @param userId the customer's portal account: who answered
     * @throws BusinessException as {@link #answerSkus}
     */
    @Auditable(action = AuditAction.APPROVE, resourceType = "production-sample-round", resourceId = "#roundId",
            details = "{answer: #answer}")
    public RoundsView answer(UUID customerId, UUID userId, UUID roundId, SampleRound.Result answer, String note) {
        return answered(customerId, userId, roundId, (production, rounds, now) -> rounds.answerAll(production,
                customerId, roundId, answer, note, userId, now));
    }

    /**
     * The customer's answers to SKUs of their round (13 BR-13, D137), each once. The round closes when every SKU in it
     * is answered; every SKU of the production order approved, it goes into mass production - the sales order records
     * that printing started (BR-11), in this transaction - and its producer is told to print the batch (B31). Sent back,
     * the production order stays SAMPLE_PENDING for the coordinator to open the next round with those SKUs.
     *
     * @param answers by production-order line id
     * @throws BusinessException {@code SAMPLE_ROUND_NOT_FOUND} for no such round or another customer's;
     *         {@code SAMPLE_ROUND_ANSWERED}; {@code SAMPLE_ROUND_LINE_NOT_FOUND}; {@code SAMPLE_ROUND_LINE_NO_MEDIA};
     *         {@code PRODUCTION_ORDER_STATUS_INVALID} once the production order is no longer pending;
     *         {@code VALIDATION_FAILED} for no answer, or a reprint request with no note;
     *         {@code PLATE_SET_STATE_INVALID} when approving would start printing with retired plates
     */
    @Auditable(action = AuditAction.APPROVE, resourceType = "production-sample-round", resourceId = "#roundId")
    public RoundsView answerSkus(UUID customerId, UUID userId, UUID roundId, Map<UUID, SampleRounds.Answer> answers) {
        return answered(customerId, userId, roundId, (production, rounds, now) -> rounds.answer(production, customerId,
                roundId, answers, userId, now));
    }

    @FunctionalInterface
    private interface Answering {
        SampleRound apply(ProductionOrder production, SampleRounds rounds, Instant now);
    }

    private RoundsView answered(UUID customerId, UUID userId, UUID roundId, Answering answering) {
        UUID productionOrderId = ownedBy(customerId, roundId).id();
        ProductionOrder production = lockedAfterItsOrder(productionOrderId);
        SampleRounds rounds = sampleRounds.of(productionOrderId);
        Instant now = clock.instant();
        SampleRound answered = answering.apply(production, rounds, now);
        if (answered.result() == SampleRound.Result.APPROVED) {
            // SOAT-CODE-2 #1, #3, #8: approved, it goes into production - the plate locks before anything is written,
            // and each line's set settled while it may still change.
            plateSets.prepareForProduction(production.id(), production.producerId());
        }
        // The SKUs and the round first: tg_production_order_sample starts mass printing once every SKU is approved.
        sampleRounds.update(answered);
        ProductionOrder saved = production;
        if (answered.result() == SampleRound.Result.APPROVED) {
            saved = productionOrders.save(production);
            // B31: the producer is told to print the batch, once per approval - after commit, by notification.
            dispatch.sampleApproved(saved, now);
        }
        roundChanged(saved, answered, SampleRoundChanged.ANSWERED, now);
        if (staffNotices != null) {
            staffNotices.answered(saved, answered, now);   // audit P3: the coordinator hears of it
        }
        log.info("Production order {}: print sample round {} answered by its customer ({})", saved.code(),
                answered.roundNo(), answered.result() == null ? "SKUs still waiting" : answered.result());
        return view(saved, rounds);
    }

    // ---- reminders --------------------------------------------------------------------------------------------------

    /**
     * Reminds the customers of rounds waiting longer than {@code stockflow.order.sample-reminder.after-days} (default
     * 2; D137): each round at most once a business day - the claim marks it reminded in the statement that finds it -
     * published as {@link SampleRoundReminderDue} for the notification module. Takes no production-order lock: it
     * writes only the round's reminder day, and a round answered meanwhile is simply not claimed.
     *
     * @return how many rounds were reminded
     */
    public int remindWaiting() {
        Instant now = clock.instant();
        LocalDate today = today();
        List<SampleRoundRepository.ReminderDue> due = sampleRounds.claimReminders(
                now.minus(Duration.ofDays(reminderAfterDays)), today, REMINDERS_PER_RUN);
        for (SampleRoundRepository.ReminderDue round : due) {
            events.publish(new SampleRoundReminderDue(round.roundId(), round.productionOrderId(),
                    round.productionOrderCode(), round.customerId(), round.roundNo(), round.openedAt(),
                    (int) daysSince(round.openedAt(), now), today));
            if (round.reminders() >= UNANSWERED_AFTER_REMINDERS) {
                tellSalesUnanswered(round);
            }
        }
        if (!due.isEmpty()) {
            log.info("Print sample reminders: {} round(s) waiting over {} day(s) reminded", due.size(),
                    reminderAfterDays);
        }
        return due.size();
    }

    /** Audit P4: from this many reminders of a round still waiting, whoever looks after the customer is told. */
    static final int UNANSWERED_AFTER_REMINDERS = 3;

    /** Once per round (its dedupe key): a later reminder of the same round adds no second notice. */
    private void tellSalesUnanswered(SampleRoundRepository.ReminderDue round) {
        SalesFollowUpService told = salesFollowUps == null ? null : salesFollowUps.getIfAvailable();
        if (told == null) {
            return;
        }
        productionOrders.findById(round.productionOrderId()).ifPresent(production -> told.sampleRoundUnanswered(
                production.salesOrderId(), orders.findById(new com.stockflow.order.internal.domain.OrderId(
                        production.salesOrderId())).map(o -> o.orderNumber().value()).orElse(null),
                round.customerId(), round.roundId(), round.productionOrderCode(), round.roundNo(), round.reminders()));
    }

    private org.springframework.beans.factory.ObjectProvider<SalesFollowUpService> salesFollowUps;
    private SampleRoundStaffNotices staffNotices;

    /** Sales told of a round left unanswered (P4), the coordinators of an answer (P3); set after construction. */
    @org.springframework.beans.factory.annotation.Autowired
    void notices(org.springframework.beans.factory.ObjectProvider<SalesFollowUpService> followUps,
                 org.springframework.beans.factory.ObjectProvider<SampleRoundStaffNotices> staff) {
        this.salesFollowUps = followUps;
        this.staffNotices = staff.getIfAvailable();
    }

    // ---- shared -----------------------------------------------------------------------------------------------------

    /**
     * The production order of a round, whatever its status, read for the chat's sample approval card - which shows the
     * round to the customer it belongs to and to Sales (kltn-docs 16 §4.5 step 11).
     */
    @Transactional(readOnly = true)
    public Optional<RoundsView> ofRound(UUID roundId) {
        return sampleRounds.productionOrderOf(roundId).flatMap(productionOrders::findById).map(this::view);
    }

    /**
     * Tells the modules that follow sample rounds - the chat's approval card (16 §4.5, BR-10), the customer's bell and
     * e-mail - that a round was opened, shows more, or was answered. Published in the round's transaction, delivered
     * after commit.
     */
    private void roundChanged(ProductionOrder production, SampleRound round, String change, Instant at) {
        events.publish(new SampleRoundChanged(round.id(), production.id(), production.code(), production.customerId(),
                round.roundNo(), round.result() == null ? "WAITING" : round.result().name(), at, change));
    }

    private List<RoundsView> views(UUID customerId, List<UUID> ids) {
        if (ids.isEmpty()) {
            return new ArrayList<>();
        }
        Map<UUID, SampleRounds> rounds = sampleRounds.of(ids);
        Map<UUID, ProductionOrder> byId = productionOrders.findAllById(ids).stream()
                .collect(Collectors.toMap(ProductionOrder::id, Function.identity()));
        Map<String, String> names = names(byId.values());
        Map<UUID, String> orderNumbers = references.orderNumbers(byId.values().stream()
                .map(ProductionOrder::salesOrderId).filter(java.util.Objects::nonNull).distinct().toList());
        List<RoundsView> views = new ArrayList<>();
        for (UUID id : ids) {
            ProductionOrder production = byId.get(id);
            if (production != null && customerId.equals(production.customerId())) {
                SampleRounds of = rounds.getOrDefault(id, new SampleRounds(id, List.of()));
                views.add(new RoundsView(production, of, allowance(production, of), names,
                        orderNumbers.get(production.salesOrderId())));
            }
        }
        return views;
    }

    private RoundsView view(ProductionOrder production) {
        return view(production, sampleRounds.of(production.id()));
    }

    private RoundsView view(ProductionOrder production, SampleRounds rounds) {
        String orderNumber = production.salesOrderId() == null ? null
                : references.orderNumbers(List.of(production.salesOrderId())).get(production.salesOrderId());
        return new RoundsView(production, rounds, allowance(production, rounds), names(List.of(production)),
                orderNumber);
    }

    /** The product names of the production orders' SKUs, a customer's own; one read for them all. */
    private Map<String, String> names(java.util.Collection<ProductionOrder> productions) {
        Set<String> skus = new HashSet<>();
        productions.forEach(p -> p.lines().forEach(line -> skus.add(line.sku())));
        if (skus.isEmpty()) {
            return Map.of();
        }
        Map<String, String> names = new LinkedHashMap<>();
        customerSkus.findAll(skus).forEach((sku, own) -> names.put(sku, own.name()));
        return Collections.unmodifiableMap(names);
    }

    /** 14 BR-18: the free sample rounds of the order's live contract; unknown once it is gone. */
    private SampleRounds.Allowance allowance(ProductionOrder production, SampleRounds rounds) {
        Integer free = contracts.findLiveByOrderId(production.salesOrderId()).map(SalesContract::freeSampleRounds)
                .orElse(null);
        return rounds.allowance(free);
    }

    private ProductionOrder ownedBy(UUID customerId, UUID roundId) {
        return sampleRounds.productionOrderOf(roundId).flatMap(productionOrders::findById)
                .filter(production -> production.customerId().equals(customerId))
                .orElseThrow(() -> new BusinessException(ErrorCode.SAMPLE_ROUND_NOT_FOUND, "No print sample round "
                        + roundId));
    }

    /**
     * The production order locked after its sales order - the lock order of every write to a production order
     * ({@code ProductionOrderService}); the progress listener reloads the sales order under the lock already held.
     */
    private ProductionOrder lockedAfterItsOrder(UUID productionOrderId) {
        UUID salesOrderId = visible(productionOrderId).salesOrderId();
        orders.findByIdForUpdate(new OrderId(salesOrderId)).orElseThrow();
        return productionOrders.findByIdForUpdate(productionOrderId).orElseThrow(() -> notFound(productionOrderId));
    }

    /** A warehouse-bound caller sees the production orders coming to their warehouses, as on the production order. */
    private ProductionOrder visible(UUID productionOrderId) {
        return productionOrders.findById(productionOrderId)
                .filter(production -> WarehouseScope.restriction()
                        .map(allowed -> allowed.ids().contains(production.receivingWarehouseId())).orElse(true))
                .orElseThrow(() -> notFound(productionOrderId));
    }

    private static void requireSampleWanted(ProductionOrder production) {
        if (!production.sampleApprovalRequired()) {
            throw new BusinessException(ErrorCode.PRODUCTION_ORDER_SAMPLE_NOT_REQUIRED, ("Production order %s has no "
                    + "print sample to approve (BR-24)").formatted(production.code()));
        }
    }

    /**
     * The SKU each of {@code count} files shows (D137): as named, one per file; named by no one only on a production
     * order of one line, which leaves no doubt.
     *
     * @throws BusinessException {@code VALIDATION_FAILED}
     */
    private static List<UUID> linesOfFiles(ProductionOrder production, int count, List<UUID> lineIds) {
        if (lineIds == null || lineIds.isEmpty()) {
            if (production.lines().size() != 1) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, ("Production order %s prints %d SKUs: each "
                        + "photo or video names the line it shows (productionOrderLineIds)").formatted(
                        production.code(), production.lines().size()));
            }
            return Collections.nCopies(count, production.lines().get(0).id());
        }
        if (lineIds.size() != count || lineIds.stream().anyMatch(java.util.Objects::isNull)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "productionOrderLineIds names one line per file, "
                    + "in the files' order");
        }
        return List.copyOf(lineIds);
    }

    /** Refused before anything is read or stored: a request's file count is known from the request alone. */
    private static void requireFileCount(IncomingFiles files) {
        if (files == null || files.count() < 1 || files.count() > SampleRounds.MEDIA_PER_UPLOAD_MAX) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, ("A print sample round takes 1 to %d photos or "
                    + "videos at once").formatted(SampleRounds.MEDIA_PER_UPLOAD_MAX));
        }
    }

    /**
     * Every upload of the request already shown by a round of this production order ({@code roundId}'s, when named) was
     * attached by an earlier try of this request, which committed without its caller learning it: the answer is the
     * rounds as they are, not a second round. Only some of them attached, or attached to another round or production
     * order, is no earlier try of this request - refused rather than answered as if it had done something.
     *
     * @throws BusinessException {@code CONFLICT}
     */
    private Optional<RoundsView> replay(UUID productionOrderId, UUID roundId, IncomingFiles files, UUID by) {
        if (!(files instanceof IncomingFiles.Uploaded uploaded)) {
            return Optional.empty();
        }
        List<String> keys = uploaded.uploadIds().stream()
                .map(id -> staged.keyOf(FileCategory.PRINT_SAMPLE, by, id))
                .flatMap(Optional::stream).toList();
        return tx.execute(status -> {
            Map<String, UUID> stored = sampleRounds.roundsOfKeys(keys);
            if (stored.isEmpty()) {
                return Optional.empty();
            }
            RoundsView view = view(visible(productionOrderId));
            Set<UUID> own = new HashSet<>();
            view.rounds().rounds().forEach(round -> own.add(round.id()));
            boolean earlierTry = stored.size() == uploaded.uploadIds().size() && stored.values().stream()
                    .allMatch(round -> own.contains(round) && (roundId == null || round.equals(roundId)));
            if (!earlierTry) {
                throw new BusinessException(ErrorCode.CONFLICT, ("%d of the uploads are attached to a print sample "
                        + "round already: upload the files again").formatted(stored.size()));
            }
            return Optional.of(view);
        });
    }

    private static List<SampleRound.Media> media(PreparedFiles prepared, List<UUID> lines, UUID by, Instant at) {
        List<PreparedFiles.PreparedFile> files = prepared.files();
        List<SampleRound.Media> media = new ArrayList<>();
        for (int i = 0; i < files.size(); i++) {
            StoredFile stored = files.get(i).file();
            String name = stored.originalName() == null || stored.originalName().isBlank() ? "sample"
                    : stored.originalName().length() > 255 ? stored.originalName().substring(0, 255)
                    : stored.originalName();
            media.add(new SampleRound.Media(Identifiers.newId(), lines.get(i), stored.key(), name,
                    stored.contentType(), stored.sizeBytes(), by, at));
        }
        return media;
    }

    private static SampleRound.Media mediaOf(SampleRounds rounds, UUID roundId, UUID mediaId) {
        return rounds.find(roundId).flatMap(round -> round.media().stream()
                        .filter(media -> media.id().equals(mediaId)).findFirst())
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No such photo or video " + mediaId));
    }

    private static long daysSince(Instant since, Instant now) {
        if (since == null) {
            return 0;
        }
        return Math.max(0, ChronoUnit.DAYS.between(LocalDate.ofInstant(since, BUSINESS_ZONE),
                LocalDate.ofInstant(now, BUSINESS_ZONE)));
    }

    private LocalDate today() {
        return LocalDate.ofInstant(clock.instant(), BUSINESS_ZONE);
    }

    private static BusinessException notFound(UUID id) {
        return new BusinessException(ErrorCode.PRODUCTION_ORDER_NOT_FOUND, "No production order " + id);
    }
}
