package com.stockflow.order.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.config.SellerProperties;
import com.stockflow.common.domain.Sku;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.AssignedWarehouses;
import com.stockflow.common.security.SignedLinks;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.common.storage.Checksums;
import com.stockflow.common.storage.DownloadLink;
import com.stockflow.common.storage.FileCategory;
import com.stockflow.common.storage.FileStorage;
import com.stockflow.common.storage.FileTransfers;
import com.stockflow.common.storage.FileUpload;
import com.stockflow.common.storage.PreparedFiles;
import com.stockflow.common.storage.StorageException;
import com.stockflow.contracts.ProductionOrderSampleApproved;
import com.stockflow.contracts.ProductionOrderSent;
import com.stockflow.contracts.ProductionOrderStopped;
import com.stockflow.design.api.DesignArtifactRole;
import com.stockflow.design.api.DesignPrint;
import com.stockflow.design.api.DesignPrints;
import com.stockflow.design.api.DesignService;
import com.stockflow.design.api.FulfillmentArtifact;
import com.stockflow.design.api.FulfillmentAsset;
import com.stockflow.design.api.FulfillmentSourceFile;
import com.stockflow.design.api.ImageRightsCommitment;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.identity.api.StaffUser;
import com.stockflow.inventory.api.PackagingRequest;
import com.stockflow.inventory.api.PackagingSpec;
import com.stockflow.inventory.api.PackagingSpecResolver;
import com.stockflow.inventory.api.WarehouseOccupancy;
import com.stockflow.notification.api.DeliveryAttemptSummary;
import com.stockflow.notification.api.NotificationService;
import com.stockflow.notification.api.ProductionOrderMail;
import com.stockflow.notification.api.ProductionOrderResends;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderRepository;
import com.stockflow.order.internal.domain.Producer;
import com.stockflow.order.internal.domain.ProducerRepository;
import com.stockflow.order.internal.domain.ProductionOrder;
import com.stockflow.order.internal.domain.ProductionOrderRepository;
import com.stockflow.order.internal.domain.ProductionOrderSlip;
import com.stockflow.order.internal.domain.ProductionOrderSlipRepository;
import com.stockflow.order.internal.domain.ProductionOrderStatus;
import com.stockflow.order.internal.domain.SalesContract;
import com.stockflow.order.internal.domain.SalesContractRepository;
import com.stockflow.product.api.CustomerSku;
import com.stockflow.product.api.CustomerSkus;
import com.stockflow.warehouse.api.WarehouseService;
import com.stockflow.warehouse.api.WarehouseView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Sending a production order to its producer (4A-3, kltn-docs 17 §4.3 steps 7, 10, 12-13, BR-23; 00 §6).
 *
 * <ul>
 *   <li><b>The coordinator sends it.</b> Before the send's transaction, the slip is drawn from what was read and kept
 *       as a {@link FileCategory#DOCUMENT} ({@link #prepareSlip}) - no lock is held while a PDF is drawn and stored;
 *       in the transaction, once the production order is SENT, the slip is recorded and {@link ProductionOrderSent}
 *       published ({@link #sent}). The send re-checks the version it read, so the slip is of the production order as
 *       sent; when the transaction fails, the stored file goes with it.</li>
 *   <li><b>The producer is told</b> by notification, through the producer's channel: e-mailed with links to the slip,
 *       the print files, the customer's original images and the rest of each design's dossier (its technical spec,
 *       production instruction, preview and source files - each only when the design holds it, task 3.3), or nothing
 *       for a producer the coordinator hands the slip.
 *       What the message says is read when it is written ({@link #mail}, behind
 *       {@code notification.api.ProductionOrderDirectory}).</li>
 *   <li><b>"Sample approved, print the batch"</b> ({@link #sampleApproved}, called by 4A-4) and <b>"stop"</b>
 *       ({@link #stopped}: a sent production order cancelled or closed) go the same way.</li>
 *   <li><b>The links</b> work for {@code stockflow.order.production-order.file-links-valid-for} and are checked again on
 *       every use ({@link #openSlip}, {@link #openPrintFile}, {@link #openDocument}, {@link #openOriginal},
 *       {@link #openSourceFile}): the signature, the production order still open, the file's digest still the
 *       approved one. Only then is a presigned URL of minutes handed out - never logged.</li>
 *   <li><b>What "checksum checked on download" checks.</b> The digest the object store keeps for the object (computed
 *       from its bytes when it was stored), against the one recorded when it was sent; the bytes are hashed only when
 *       the store kept no digest. It catches another object put under the key, not a change to the bytes that left the
 *       store's digest metadata as it was - reading every print file through the application on each download would
 *       defeat the presigned URL.</li>
 * </ul>
 */
@Service
@Transactional
public class ProductionOrderDispatch {

    private static final Logger log = LoggerFactory.getLogger(ProductionOrderDispatch.class);
    private static final String FILES = "/api/v1/production-order-files/";

    /** The slip as stored before the send commits: adopted by it, or deleted when it does not. */
    public static final class PreparedSlip implements AutoCloseable {
        private final PreparedFiles files;
        private final int totalCartons;
        private final BigDecimal volumeM3;

        private PreparedSlip(PreparedFiles files, int totalCartons, BigDecimal volumeM3) {
            this.files = files;
            this.totalCartons = totalCartons;
            this.volumeM3 = volumeM3;
        }

        /** Where the slip is stored; kept by the send, deleted by {@link #close} when it was not. */
        public String storageKey() {
            return files.single().file().key();
        }

        @Override
        public void close() {
            files.close();
        }
    }

    /** What a production order's dispatch looks like: its producer's channel, its slip and every message attempted. */
    public record DispatchView(String channel, ProductionOrderSlip slip, PageResponse<DeliveryAttemptSummary> messages,
                               List<DeliveryAttemptSummary> latest) {
    }

    /** What one file of a dossier is. */
    public enum DossierFileKind {
        SLIP, PRINT_READY, TECHNICAL_SPEC, PRODUCTION_INSTRUCTION, CUSTOMER_PREVIEW, ORIGINAL_IMAGE, SOURCE_FILE
    }

    /** One file of a dossier, with a link of minutes issued after its check; {@code checksum} is its SHA-256. */
    public record DossierFile(DossierFileKind kind, String name, String contentType, long sizeBytes, String checksum,
                              String url, Instant expiresAt) {
    }

    /**
     * A file the dossier should hold but the object store no longer does (owner item 6): named rather than failing the
     * dossier. {@code name} is the file's name when it is known without the file (null for a file of the approved
     * bundle, named by its {@code kind}); {@code reason} is {@link #NOT_IN_STORAGE}, the only one so far.
     */
    public record MissingFile(DossierFileKind kind, String name, String reason) {

        /** The store answered that it holds no object under the file's key. */
        public static final String NOT_IN_STORAGE = "NOT_IN_STORAGE";
    }

    /**
     * Everything a producer is handed for one line of a production order (task 3.4): the slip (once sent), the files
     * of the approved bundle, the customer's original images and the source files - each only when it exists - and
     * who confirmed holding the rights to its images ({@code imageRights}, null for a design approved before
     * submissions recorded the commitment). {@code missing} names what the store no longer holds.
     */
    public record Dossier(UUID productionOrderId, String productionOrderCode, UUID lineId, String sku,
                          UUID designSnapshotId, String printFileChecksum, DesignPrint print,
                          List<DossierFile> files, ImageRightsCommitment imageRights, List<MissingFile> missing) {
    }

    private final ProductionOrderRepository productionOrders;
    private final ProductionOrderSlipRepository slips;
    private final ProducerRepository producers;
    private final SalesContractRepository contracts;
    private final SellerProperties seller;
    private final IdentityService identity;
    private final WarehouseService warehouses;
    private final CustomerSkus customerSkus;
    private final PackagingSpecResolver packaging;
    private final WarehouseOccupancy occupancy;
    private final DesignService designs;
    private final NotificationService notifications;
    private final ProductionOrderResends resends;
    private final ProductionOrderSlipDocument document;
    private final FileTransfers files;
    private final FileStorage storage;
    private final SignedLinks links;
    private final ApplicationEventPublisher events;
    private final Clock clock;
    private final Duration linksValidFor;
    private final TransactionTemplate readOnly;
    private final OrderRepository orders;
    private final DesignPrints prints;

    ProductionOrderDispatch(ProductionOrderRepository productionOrders, ProductionOrderSlipRepository slips,
                            ProducerRepository producers, SalesContractRepository contracts,
                            SellerProperties seller, IdentityService identity, WarehouseService warehouses,
                            CustomerSkus customerSkus, PackagingSpecResolver packaging, DesignService designs,
                            NotificationService notifications, ProductionOrderResends resends,
                            ProductionOrderSlipDocument document,
                            FileTransfers files, FileStorage storage, SignedLinks links,
                            ApplicationEventPublisher events, Clock clock, PlatformTransactionManager transactions,
                            @Value("${stockflow.order.production-order.file-links-valid-for:P30D}")
                            Duration linksValidFor, WarehouseOccupancy occupancy, OrderRepository orders,
                            DesignPrints prints) {
        this.prints = prints;
        this.occupancy = occupancy;
        this.orders = orders;
        this.productionOrders = productionOrders;
        this.slips = slips;
        this.producers = producers;
        this.contracts = contracts;
        this.seller = seller;
        this.identity = identity;
        this.warehouses = warehouses;
        this.customerSkus = customerSkus;
        this.packaging = packaging;
        this.designs = designs;
        this.notifications = notifications;
        this.resends = resends;
        this.document = document;
        this.files = files;
        this.storage = storage;
        this.links = links;
        this.events = events;
        this.clock = clock;
        if (linksValidFor == null || linksValidFor.isNegative() || linksValidFor.isZero()) {
            throw new IllegalStateException("stockflow.order.production-order.file-links-valid-for must be positive");
        }
        this.linksValidFor = linksValidFor;
        this.readOnly = new TransactionTemplate(transactions);
        this.readOnly.setReadOnly(true);
    }

    /** The route serving a production order's slip by a signed link. */
    public static String slipPath(UUID productionOrderId) {
        return FILES + productionOrderId + "/slip";
    }

    /** The route serving the print file of one of a production order's designs by a signed link. */
    public static String printFilePath(UUID productionOrderId, UUID designSnapshotId) {
        return FILES + productionOrderId + "/print-files/" + designSnapshotId;
    }

    /** The route serving one of the customer's original images of one of a production order's designs. */
    public static String originalPath(UUID productionOrderId, UUID designSnapshotId, UUID assetId) {
        return printFilePath(productionOrderId, designSnapshotId) + "/originals/" + assetId;
    }

    /**
     * The route serving one more file of the approved bundle of one of a production order's designs (task 3.3): its
     * technical spec, production instruction or preview. The print file keeps its own route ({@link #printFilePath}).
     */
    public static String documentPath(UUID productionOrderId, UUID designSnapshotId, DesignArtifactRole role) {
        return printFilePath(productionOrderId, designSnapshotId) + "/documents/" + role.name();
    }

    /** The route serving one of the source files frozen with one of a production order's designs (task 3.3). */
    public static String sourceFilePath(UUID productionOrderId, UUID designSnapshotId, UUID sourceFileId) {
        return printFilePath(productionOrderId, designSnapshotId) + "/source-files/" + sourceFileId;
    }

    /** The files of a bundle with a route of their own beside the print file, in the order a producer reads them. */
    private static final List<DesignArtifactRole> DOCUMENTS = List.of(DesignArtifactRole.PRODUCTION_INSTRUCTION,
            DesignArtifactRole.TECHNICAL_SPEC, DesignArtifactRole.CUSTOMER_PREVIEW);

    // ---- sending ----------------------------------------------------------------------------------------------------

    /**
     * Draws the slip of {@code production} as it is sent at {@code at}, and stores it. Not transactional: called
     * before the send's transaction, with no lock held. The slip names who drew the order up, for questions; who sent
     * it is recorded in the system, and the slip needs no signature.
     *
     * @return the stored slip; close it when the send is done - it deletes the file unless the send adopted it
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    public PreparedSlip prepareSlip(ProductionOrder production, Instant at) {
        // Read in one short read-only transaction - the aggregates are mapped inside it - then drawn and stored outside.
        Slip facts = readOnly.execute(status -> slipFacts(production, at));
        byte[] pdf = document.render(facts.facts());
        PreparedFiles stored = files.prepare(FileCategory.DOCUMENT, new FileUpload(
                ProductionOrderSlip.fileName(production.code()), "application/pdf", pdf.length,
                new ByteArrayInputStream(pdf)));
        return new PreparedSlip(stored, production.lines().stream().mapToInt(ProductionOrder.Line::cartons).sum(),
                facts.volumeM3());
    }

    /** What the slip says, and the volume the warehouse is told of. */
    private record Slip(ProductionOrderSlipDocument.Facts facts, BigDecimal volumeM3) {
    }

    private Slip slipFacts(ProductionOrder production, Instant at) {
        Map<String, PackagingSpec.CartonSpec> sizes = cartonSizes(production);
        Producer producer = producers.findById(production.producerId()).orElseThrow(() -> new BusinessException(
                ErrorCode.PRODUCER_NOT_FOUND, "No producer " + production.producerId()));
        Optional<WarehouseView> warehouse = warehouses.findWarehouse(production.receivingWarehouseId());
        // The slip no longer prints the delivery batch (design 2026-11-19), but sending a production order whose
        // batch is gone from the live contract is still refused, as it was when the slip printed its window.
        boolean batchLive = contracts.findLiveByOrderId(production.salesOrderId()).map(SalesContract::schedule)
                .map(schedule -> schedule.stream().anyMatch(b -> b.id().equals(production.deliveryBatchId())))
                .orElse(false);
        if (!batchLive) {
            throw new BusinessException(ErrorCode.PRODUCTION_ORDER_NOT_ALLOWED,
                    "Production order %s: its delivery batch is gone".formatted(production.code()));
        }
        List<ProductionOrderSlipDocument.SlipLine> lines = new ArrayList<>();
        Map<String, String> names = names(production);
        Map<UUID, DesignPrint> printOf = printsOf(production);
        Map<UUID, ImageRightsCommitment> rightsOf = prints.imageRightsOf(production.lines().stream()
                .map(ProductionOrder.Line::designSnapshotId).filter(java.util.Objects::nonNull).distinct().toList());
        for (ProductionOrder.Line line : production.lines()) {
            lines.add(new ProductionOrderSlipDocument.SlipLine(line.sku(), names.get(line.sku()), line.cartons(),
                    line.unitsPerCarton(), line.totalUnits(), size(sizes.get(line.sku())), line.packingRequirements(),
                    line.designSnapshotId(), line.printFileChecksum(), printOf.get(line.designSnapshotId()),
                    rightsOf.get(line.designSnapshotId())));
        }
        var coordinator = identity.user(production.drawnUpBy());
        return new Slip(new ProductionOrderSlipDocument.Facts(production.code(), at, seller.name(), producer.code(),
                producer.name(), contact(producer),
                warehouse.map(WarehouseView::name).orElse(production.receivingWarehouseId().toString()),
                warehouse.map(WarehouseView::address).orElse(null), production.needByDate(),
                production.sampleApprovalRequired(), production.note(), person(coordinator), coordinator.email(),
                lines), volume(production,
                occupancy.cartonVolumesM3(production.lines().stream().map(ProductionOrder.Line::sku).toList())));
    }

    /**
     * In the send's transaction, once {@code production} is SENT: keeps its slip and publishes
     * {@link ProductionOrderSent}, so its producer and the receiving warehouse's managers are told after commit.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void sent(ProductionOrder production, PreparedSlip slip) {
        if (production.status() != ProductionOrderStatus.SENT || production.sentAt() == null) {
            throw new IllegalStateException("Production order " + production.code() + " is not sent");
        }
        PreparedFiles.PreparedFile file = slip.files.single();
        slips.record(new ProductionOrderSlip(production.id(), file.file().key(), file.sha256(),
                file.file().sizeBytes(), production.sentAt()));
        slip.files.adopt();
        events.publishEvent(new ProductionOrderSent(Identifiers.newId(), production.id(), production.code(),
                production.receivingWarehouseId(), production.needByDate(), slip.totalCartons, slip.volumeM3,
                production.sentAt()));
    }

    /**
     * Tells the producer of {@code production} that the customer approved its print sample, so mass printing starts
     * (17 §4.3 steps 9-10, B31), in the caller's transaction - the one moving it to IN_PRODUCTION (4A-4).
     *
     * @throws BusinessException {@code PRODUCTION_ORDER_STATUS_INVALID} unless it is IN_PRODUCTION with a sample
     *         required
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void sampleApproved(ProductionOrder production, Instant at) {
        if (production.status() != ProductionOrderStatus.IN_PRODUCTION || !production.sampleApprovalRequired()) {
            throw new BusinessException(ErrorCode.PRODUCTION_ORDER_STATUS_INVALID, ("Production order %s is %s: its "
                    + "producer is told of an approved sample when it goes into production after one")
                    .formatted(production.code(), production.status()));
        }
        events.publishEvent(new ProductionOrderSampleApproved(Identifiers.newId(), production.id(), production.code(),
                at));
    }

    /**
     * Tells the producer to stop, in the caller's transaction, when {@code production} was sent and has just been
     * cancelled or closed (17 §4.3 steps 12-13); a production order never sent has no producer to tell.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void stopped(ProductionOrder production) {
        if (production.sentAt() == null) {
            return;
        }
        Instant at = switch (production.status()) {
            case CANCELLED -> production.cancelledAt();
            case CLOSED -> production.closedAt();
            default -> throw new IllegalStateException("Production order " + production.code() + " is "
                    + production.status() + ", not stopped");
        };
        events.publishEvent(new ProductionOrderStopped(Identifiers.newId(), production.id(), production.code(),
                production.status().name(), at));
    }

    /**
     * Sends the producer of a production order still open its latest message again, with links fresh from now: the way
     * back after the automatic retries gave up, the coordinator corrected the producer's address, or the links died
     * (expired, or the links key was rotated). Notification decides which message and refuses one still on its way.
     *
     * @throws BusinessException {@code PRODUCTION_ORDER_NOT_FOUND} (also outside a warehouse-bound caller's
     *         warehouses); {@code PRODUCTION_ORDER_RESEND_NOT_ALLOWED} when it is not sent or no longer open, its
     *         producer is handed the slip by the coordinator, or its latest message is still being sent
     */
    public ProductionOrderResends.Resend resend(UUID id) {
        ProductionOrder production = visible(id);
        if (!production.sentAndOpen()) {
            throw new BusinessException(ErrorCode.PRODUCTION_ORDER_RESEND_NOT_ALLOWED, ("Production order %s is %s: "
                    + "only a sent production order still open is sent again").formatted(production.code(),
                    production.status()));
        }
        Producer producer = producers.findById(production.producerId()).orElseThrow(() -> new BusinessException(
                ErrorCode.PRODUCER_NOT_FOUND, "No producer " + production.producerId()));
        if (producer.channel() != Producer.Channel.EMAIL) {
            throw new BusinessException(ErrorCode.PRODUCTION_ORDER_RESEND_NOT_ALLOWED, ("Production order %s: its "
                    + "producer is handed the slip by the coordinator, nothing is e-mailed").formatted(
                    production.code()));
        }
        ProductionOrderResends.Resend resend = resends.resend(id, clock.instant());
        log.info("Production order {}: its {} message goes to the producer again (generation {})", production.code(),
                resend.message(), resend.generation());
        return resend;
    }

    // ---- reading ----------------------------------------------------------------------------------------------------

    /** A link of minutes to the slip a production order was sent with, for staff who may see it. */
    @Transactional(readOnly = true)
    public DownloadLink slipLink(UUID id) {
        ProductionOrder production = visible(id);
        return intactSlipLink(production);
    }

    /** The producer's channel, the slip and the messages to the producer, newest first. */
    @Transactional(readOnly = true)
    public DispatchView dispatch(UUID id, int page, int size) {
        ProductionOrder production = visible(id);
        String channel = producers.findById(production.producerId()).map(p -> p.channel().name()).orElse(null);
        return new DispatchView(channel, slips.find(id).orElse(null),
                notifications.productionOrderDeliveries(id, page, size),
                notifications.productionOrderLatestDeliveries(id));
    }

    /**
     * The whole dossier of one line of a production order (task 3.4), for staff who may see its dispatch: a link of
     * minutes to each file, each issued only after the check its producer's link makes - the slip's digest the one sent,
     * the bundle adding up to the line's checksum, each file's or image's stored digest the approved one. A manifest of
     * links rather than one archive: the bytes go from the store to the browser, never through the application, as
     * every other file here does; an archive streamed by the server would hold a request - and its transaction - for
     * as long as tens of megabytes take to read and pack.
     *
     * <p>Only what exists is listed: no slip before the production order is sent, and only the files the snapshot
     * froze. A file the store no longer holds is not a server fault (owner item 6): it is left out and named in
     * {@code missing}, told apart from a store that cannot be reached as the draw-up tells {@code PRINT_FILE_MISSING}
     * from {@code STORAGE_ERROR} - the store is asked whether the object exists once reading it failed; an unreachable
     * store still fails the whole dossier, 503. One file no longer matching refuses the whole dossier: half a dossier
     * would look complete.</p>
     *
     * @throws BusinessException {@code PRODUCTION_ORDER_NOT_FOUND} (also outside a warehouse-bound caller's
     *         warehouses, or a line of another production order); {@code PRINT_FILE_MISMATCH};
     *         {@code PRODUCTION_ORDER_SLIP_MISMATCH}; {@code STORAGE_ERROR} when the store cannot be reached
     */
    @Transactional(readOnly = true)
    public Dossier dossier(UUID id, UUID lineId) {
        ProductionOrder production = visible(id);
        ProductionOrder.Line line = production.lines().stream().filter(candidate -> candidate.id().equals(lineId))
                .findFirst().orElseThrow(() -> new BusinessException(ErrorCode.PRODUCTION_ORDER_NOT_FOUND,
                        "Production order %s has no line %s".formatted(production.code(), lineId)));
        UUID snapshot = line.designSnapshotId();
        String checksum = line.printFileChecksum();
        List<DossierFile> files = new ArrayList<>();
        List<MissingFile> missing = new ArrayList<>();
        Optional<ProductionOrderSlip> slip = slips.find(id);
        if (slip.isPresent()) {
            String slipName = ProductionOrderSlip.fileName(production.code());
            try {
                DownloadLink link = intactSlipLink(production);
                files.add(new DossierFile(DossierFileKind.SLIP, slipName, "application/pdf", slip.get().sizeBytes(),
                        slip.get().sha256(), link.url(), link.expiresAt()));
            } catch (StorageException unread) {
                // Gone, or the store unreachable: only the store's own "no such object" leaves the slip out.
                if (storage.exists(slip.get().storageKey())) {
                    throw unread;
                }
                missing.add(new MissingFile(DossierFileKind.SLIP, slipName, MissingFile.NOT_IN_STORAGE));
            }
        }
        Set<DesignArtifactRole> held = Set.copyOf(designs.confirmedRoles(snapshot));
        List<DesignArtifactRole> roles = new ArrayList<>(List.of(DesignArtifactRole.PRINT_READY));
        roles.addAll(DOCUMENTS);
        for (DesignArtifactRole role : roles.stream().filter(held::contains).toList()) {
            DossierFileKind kind = DossierFileKind.valueOf(role.name());
            stored(kind, null, missing, () -> checked(production, snapshot, () -> designs.fulfillmentDownload(snapshot,
                    checksum, role))).ifPresent(file -> files.add(new DossierFile(kind, file.originalName(),
                    file.contentType(), file.sizeBytes(), file.checksum(), file.url(), file.expiresAt())));
        }
        for (var asset : designs.confirmedAssets(snapshot)) {
            stored(DossierFileKind.ORIGINAL_IMAGE, asset.originalName(), missing, () -> checked(production, snapshot,
                    () -> designs.assetDownload(snapshot, checksum, asset.assetId())))
                    .ifPresent(file -> files.add(new DossierFile(DossierFileKind.ORIGINAL_IMAGE, file.originalName(),
                            file.contentType(), file.sizeBytes(), file.checksum(), file.url(), file.expiresAt())));
        }
        for (var original : designs.confirmedSourceFiles(snapshot)) {
            stored(DossierFileKind.SOURCE_FILE, original.originalName(), missing, () -> checked(production, snapshot,
                    () -> designs.sourceFileDownload(snapshot, checksum, original.sourceFileId())))
                    .ifPresent(file -> files.add(new DossierFile(DossierFileKind.SOURCE_FILE, file.originalName(),
                            file.contentType(), file.sizeBytes(), file.checksum(), file.url(), file.expiresAt())));
        }
        if (missing.isEmpty()) {
            log.info("Production order {}: the dossier of line {} ({} files) handed out", production.code(),
                    line.sku(), files.size());
        } else {
            log.warn("Production order {}: the dossier of line {} handed out with {} files; the store no longer holds "
                    + "{}", production.code(), line.sku(), files.size(), missing);
        }
        return new Dossier(production.id(), production.code(), line.id(), line.sku(), snapshot, checksum,
                prints.ofSnapshots(List.of(snapshot)).get(snapshot), files,
                prints.imageRightsOf(List.of(snapshot)).get(snapshot), List.copyOf(missing));
    }

    /**
     * One file of the dossier handed out, or empty when the design module answers {@code PRINT_FILE_MISSING} - the
     * store holds no object for it ({@code DesignService}) - which is then named in {@code missing}.
     */
    private static <T> Optional<T> stored(DossierFileKind kind, String name, List<MissingFile> missing,
                                          Supplier<T> handOut) {
        try {
            return Optional.of(handOut.get());
        } catch (BusinessException refused) {
            if (refused.errorCode() != ErrorCode.PRINT_FILE_MISSING) {
                throw refused;
            }
            missing.add(new MissingFile(kind, name, MissingFile.NOT_IN_STORAGE));
            return Optional.empty();
        }
    }

    /**
     * The production order as its producer reads it, with links valid for the configured time from {@code issuedAt};
     * empty when there is none. For {@code notification.api.ProductionOrderDirectory}: read when a message is written,
     * so an address or a text is never stored on the way.
     */
    @Transactional(readOnly = true)
    public Optional<ProductionOrderMail> mail(UUID id, Instant issuedAt) {
        return productionOrders.findById(id).map(production -> {
            Producer producer = producers.findById(production.producerId()).orElseThrow();
            Optional<WarehouseView> warehouse = warehouses.findWarehouse(production.receivingWarehouseId());
            Map<String, PackagingSpec.CartonSpec> sizes = cartonSizes(production);
            Map<String, String> names = names(production);
            Map<UUID, DesignPrint> printOf = printsOf(production);
            List<ProductionOrderMail.Line> lines = production.lines().stream().map(line ->
                    new ProductionOrderMail.Line(line.sku(), names.get(line.sku()), line.cartons(),
                            line.unitsPerCarton(), line.totalUnits(), size(sizes.get(line.sku())),
                            line.packingRequirements(), new ProductionOrderMail.File(line.sku() + " print file",
                            printFilePath(id, line.designSnapshotId())), originals(id, line.designSnapshotId()),
                            mailPrint(printOf.get(line.designSnapshotId())), documents(id, line.designSnapshotId()),
                            sourceFiles(id, line.designSnapshotId())))
                    .toList();
            ProductionOrderMail.File slip = slips.find(id).map(found -> new ProductionOrderMail.File(
                    ProductionOrderSlip.fileName(production.code()), slipPath(id))).orElse(null);
            String stopReason = switch (production.status()) {
                case CANCELLED -> production.cancellationReason();
                case CLOSED -> production.closingReason();
                default -> null;
            };
            return new ProductionOrderMail(id, production.code(), producer.name(), producer.channel().name(),
                    producer.email(), production.drawnUpBy(), production.status().name(), production.needByDate(),
                    warehouse.map(WarehouseView::name).orElse(production.receivingWarehouseId().toString()),
                    warehouse.map(WarehouseView::address).orElse(null), production.sampleApprovalRequired(),
                    production.note(), stopReason, lines, slip, issuedAt.plus(linksValidFor));
        });
    }

    /** A link route for each original image the design places, named as the customer uploaded it. */
    private List<ProductionOrderMail.File> originals(UUID id, UUID designSnapshotId) {
        return designs.confirmedAssets(designSnapshotId).stream().map(asset -> new ProductionOrderMail.File(
                asset.originalName(), originalPath(id, designSnapshotId, asset.assetId()))).toList();
    }

    /**
     * A link route for each file of the bundle beside the print file that the design's manifest lists (plan §10.1
     * V10): a demo snapshot, or one of the staff workflow, lists the print file alone and gets none. Named by role; the
     * message words the role.
     */
    private List<ProductionOrderMail.File> documents(UUID id, UUID designSnapshotId) {
        Set<DesignArtifactRole> held = Set.copyOf(designs.confirmedRoles(designSnapshotId));
        return DOCUMENTS.stream().filter(held::contains).map(role -> new ProductionOrderMail.File(role.name(),
                documentPath(id, designSnapshotId, role))).toList();
    }

    /** A link route for each source file frozen with the design, named as the customer uploaded it. */
    private List<ProductionOrderMail.File> sourceFiles(UUID id, UUID designSnapshotId) {
        return designs.confirmedSourceFiles(designSnapshotId).stream().map(file -> new ProductionOrderMail.File(
                file.originalName(), sourceFilePath(id, designSnapshotId, file.sourceFileId()))).toList();
    }

    /** The print facts of every line's design, in one batch. */
    private Map<UUID, DesignPrint> printsOf(ProductionOrder production) {
        return prints.ofSnapshots(production.lines().stream().map(ProductionOrder.Line::designSnapshotId)
                .filter(java.util.Objects::nonNull).distinct().toList());
    }

    /** What the producer's message says of a design's print; null when it could not be read. */
    private static ProductionOrderMail.Print mailPrint(DesignPrint print) {
        if (print == null) {
            return null;
        }
        return new ProductionOrderMail.Print(print.methodName(), print.layout(), print.colourCount(),
                print.plateCount(), print.overLimitReason(), print.inks().stream()
                .map(DesignPrint.Ink::phrase).toList());
    }

    /**
     * The production order as a stop message needs it: its code, status, reason and producer only. Nothing about its
     * lines is read - a SKU whose item or packaging went missing must not keep the producer from being told to stop.
     */
    @Transactional(readOnly = true)
    public Optional<ProductionOrderMail> stopMail(UUID id) {
        return productionOrders.findById(id).map(production -> {
            Producer producer = producers.findById(production.producerId()).orElseThrow();
            String stopReason = switch (production.status()) {
                case CANCELLED -> production.cancellationReason();
                case CLOSED -> production.closingReason();
                default -> null;
            };
            return new ProductionOrderMail(id, production.code(), producer.name(), producer.channel().name(),
                    producer.email(), production.drawnUpBy(), production.status().name(), production.needByDate(),
                    null, null, production.sampleApprovalRequired(), null, stopReason, List.of(), null, null);
        });
    }

    /**
     * The slip as sent, to attach to the message that sends it (for {@code notification.api.ProductionOrderDirectory}):
     * the stored bytes, hashed and compared with the digest recorded when it was sent, as a link checks them on every
     * use.
     * Empty when there is no slip or the stored one changed - the producer then gets the links, which refuse it too.
     */
    @Transactional(readOnly = true)
    public Optional<byte[]> slipPdf(UUID id) {
        return slips.find(id).flatMap(slip -> {
            byte[] pdf;
            try (InputStream in = storage.download(slip.storageKey())) {
                pdf = in.readAllBytes();
            } catch (IOException unreadable) {
                throw new UncheckedIOException("Could not read the slip of production order " + id, unreadable);
            }
            if (!slip.sha256().equals(Checksums.sha256Hex(pdf))) {
                log.error("Production order {}: the stored slip no longer matches what was sent; not attached", id);
                return Optional.empty();
            }
            return Optional.of(pdf);
        });
    }

    // ---- the producer's links ---------------------------------------------------------------------------------------

    /**
     * The slip, by a link its producer was sent: the signature, the production order still open, the stored slip still
     * the one sent; then a presigned URL of minutes.
     *
     * @throws BusinessException {@code PRODUCTION_ORDER_LINK_INVALID}; {@code PRODUCTION_ORDER_LINK_EXPIRED} (also once
     *         the production order is no longer open); {@code PRODUCTION_ORDER_SLIP_NOT_FOUND};
     *         {@code PRODUCTION_ORDER_SLIP_MISMATCH}
     */
    @Transactional(readOnly = true)
    public DownloadLink openSlip(UUID id, long expires, String signature) {
        return intactSlipLink(linked(slipPath(id), id, expires, signature));
    }

    /**
     * The print file of one of the production order's designs, by a link its producer was sent: the signature, the
     * production order still open, the design one of its lines', its print files still the approved ones; then a
     * presigned URL of minutes.
     *
     * @throws BusinessException {@code PRODUCTION_ORDER_LINK_INVALID}; {@code PRODUCTION_ORDER_LINK_EXPIRED};
     *         {@code PRINT_FILE_MISMATCH}; {@code NOT_FOUND} when the design has no print file
     */
    @Transactional(readOnly = true)
    public DownloadLink openPrintFile(UUID id, UUID designSnapshotId, long expires, String signature) {
        return openBundleFile(printFilePath(id, designSnapshotId), id, designSnapshotId, DesignArtifactRole.PRINT_READY,
                expires, signature);
    }

    /**
     * Another file of the approved bundle of one of the production order's designs - its technical spec, production
     * instruction or preview (task 3.3) - by a link its producer was sent, checked exactly as {@link #openPrintFile}
     * checks the print file.
     *
     * @throws BusinessException {@code PRODUCTION_ORDER_LINK_INVALID}; {@code PRODUCTION_ORDER_LINK_EXPIRED};
     *         {@code PRINT_FILE_MISMATCH}; {@code NOT_FOUND} when the design holds no such file
     */
    @Transactional(readOnly = true)
    public DownloadLink openDocument(UUID id, UUID designSnapshotId, DesignArtifactRole role, long expires,
                                     String signature) {
        return openBundleFile(documentPath(id, designSnapshotId, role), id, designSnapshotId, role, expires, signature);
    }

    private DownloadLink openBundleFile(String path, UUID id, UUID designSnapshotId, DesignArtifactRole role,
                                        long expires, String signature) {
        ProductionOrder production = linked(path, id, expires, signature);
        ProductionOrder.Line line = lineOf(production, designSnapshotId);
        FulfillmentArtifact file = checked(production, designSnapshotId, () -> designs.fulfillmentDownload(
                designSnapshotId, line.printFileChecksum(), role));
        log.info("Production order {}: {} of design {} handed out by link", production.code(), role,
                designSnapshotId);
        return new DownloadLink(file.url(), file.expiresAt());
    }

    /**
     * One of the customer's original images of one of the production order's designs, by a link its producer was sent
     * (kltn-docs 12 §3, FE request 2026-11-18 BE-6): checked as {@link #openPrintFile} checks the print file - the
     * signature, the production order still open, the design one of its lines', the image still the approved one and
     * the bundle still adding up to the line's checksum; then a presigned URL of minutes.
     *
     * @throws BusinessException {@code PRODUCTION_ORDER_LINK_INVALID}; {@code PRODUCTION_ORDER_LINK_EXPIRED};
     *         {@code PRINT_FILE_MISMATCH}; {@code NOT_FOUND} when the design places no such image
     */
    @Transactional(readOnly = true)
    public DownloadLink openOriginal(UUID id, UUID designSnapshotId, UUID assetId, long expires, String signature) {
        ProductionOrder production = linked(originalPath(id, designSnapshotId, assetId), id, expires, signature);
        ProductionOrder.Line line = lineOf(production, designSnapshotId);
        FulfillmentAsset file = checked(production, designSnapshotId, () -> designs.assetDownload(designSnapshotId,
                line.printFileChecksum(), assetId));
        log.info("Production order {}: original image {} of design {} handed out by link", production.code(), assetId,
                designSnapshotId);
        return new DownloadLink(file.url(), file.expiresAt());
    }

    /**
     * One of the source files frozen with one of the production order's designs (task 3.3), by a link its producer was
     * sent: checked as {@link #openOriginal} checks an image - the signature, the production order still open, the
     * design one of its lines', the bundle still adding up to the line's checksum and the original still the one frozen
     * at approval; then a presigned URL of minutes.
     *
     * @throws BusinessException {@code PRODUCTION_ORDER_LINK_INVALID}; {@code PRODUCTION_ORDER_LINK_EXPIRED};
     *         {@code PRINT_FILE_MISMATCH}; {@code NOT_FOUND} when the design froze no such file
     */
    @Transactional(readOnly = true)
    public DownloadLink openSourceFile(UUID id, UUID designSnapshotId, UUID sourceFileId, long expires,
                                       String signature) {
        ProductionOrder production = linked(sourceFilePath(id, designSnapshotId, sourceFileId), id, expires,
                signature);
        ProductionOrder.Line line = lineOf(production, designSnapshotId);
        FulfillmentSourceFile file = checked(production, designSnapshotId, () -> designs.sourceFileDownload(
                designSnapshotId, line.printFileChecksum(), sourceFileId));
        log.info("Production order {}: source file {} of design {} handed out by link", production.code(),
                sourceFileId, designSnapshotId);
        return new DownloadLink(file.url(), file.expiresAt());
    }

    /** The line of {@code production} printed to {@code designSnapshotId}; a link naming another design is invalid. */
    private static ProductionOrder.Line lineOf(ProductionOrder production, UUID designSnapshotId) {
        return production.lines().stream()
                .filter(candidate -> designSnapshotId.equals(candidate.designSnapshotId())).findFirst()
                .orElseThrow(() -> invalidLink("not a design of production order " + production.code()));
    }

    /**
     * Asks the design module for one checked file; its {@code CONFLICT} - the file, or the bundle it belongs to, is no
     * longer what was approved - is the production order's {@code PRINT_FILE_MISMATCH}, logged as an error.
     */
    private static <T> T checked(ProductionOrder production, UUID designSnapshotId, Supplier<T> handOut) {
        try {
            return handOut.get();
        } catch (BusinessException refused) {
            if (refused.errorCode() == ErrorCode.CONFLICT) {
                log.error("Production order {}: the files of design {} no longer match what was approved",
                        production.code(), designSnapshotId);
                throw new BusinessException(ErrorCode.PRINT_FILE_MISMATCH, ("Production order %s: the print files "
                        + "no longer match what was approved").formatted(production.code()));
            }
            throw refused;
        }
    }

    private ProductionOrder linked(String path, UUID id, long expires, String signature) {
        switch (links.verify(path, expires, signature, clock.instant())) {
            case INVALID -> throw invalidLink("the signature does not match");
            case EXPIRED -> throw new BusinessException(ErrorCode.PRODUCTION_ORDER_LINK_EXPIRED,
                    "This link has expired");
            case VALID -> {
                // checked below
            }
        }
        ProductionOrder production = productionOrders.findById(id)
                .orElseThrow(() -> invalidLink("no production order " + id));
        if (!production.sentAndOpen()) {
            throw new BusinessException(ErrorCode.PRODUCTION_ORDER_LINK_EXPIRED, ("Production order %s is %s: its "
                    + "files are no longer handed out").formatted(production.code(), production.status()));
        }
        return production;
    }

    /** The slip's presigned link, after checking the store's digest of the object is still the one sent. */
    private DownloadLink intactSlipLink(ProductionOrder production) {
        ProductionOrderSlip slip = slips.find(production.id()).orElseThrow(() -> new BusinessException(
                ErrorCode.PRODUCTION_ORDER_SLIP_NOT_FOUND, "Production order %s has no slip"
                .formatted(production.code())));
        String actual = storage.stat(slip.storageKey()).sha256();
        if (actual == null) {
            // An object the store recorded no digest for: hash its bytes (a slip is small).
            actual = hash(slip.storageKey());
        }
        if (!slip.sha256().equals(actual)) {
            log.error("Production order {}: the stored slip no longer matches what was sent", production.code());
            throw new BusinessException(ErrorCode.PRODUCTION_ORDER_SLIP_MISMATCH, ("Production order %s: the stored "
                    + "slip no longer matches what was sent").formatted(production.code()));
        }
        return files.downloadLink(slip.storageKey(), ProductionOrderSlip.fileName(production.code()));
    }

    private String hash(String key) {
        MessageDigest digest = Checksums.sha256();
        try (InputStream in = new DigestInputStream(storage.download(key), digest)) {
            in.transferTo(java.io.OutputStream.nullOutputStream());
        } catch (IOException unreadable) {
            throw new UncheckedIOException("Could not read the slip", unreadable);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    /**
     * A warehouse-bound caller (the warehouse manager) sees the production orders coming to their warehouses - the rule
     * {@code ProductionOrderService} reads them by.
     */
    private ProductionOrder visible(UUID id) {
        return productionOrders.findById(id)
                .filter(production -> WarehouseScope.restriction().map(AssignedWarehouses::ids)
                        .map(allowed -> allowed.contains(production.receivingWarehouseId())).orElse(true))
                .orElseThrow(() -> new BusinessException(ErrorCode.PRODUCTION_ORDER_NOT_FOUND,
                        "No production order " + id));
    }

    // ---- facts ------------------------------------------------------------------------------------------------------

    /** Each SKU's name, as quotes and orders show it. */
    private Map<String, String> names(ProductionOrder production) {
        Map<String, String> names = new LinkedHashMap<>();
        production.lines().forEach(line -> customerSkus.find(line.sku()).map(CustomerSku::name)
                .ifPresent(name -> names.put(line.sku(), name)));
        return names;
    }

    /**
     * Each SKU's carton as the contract was signed in it: the carton of the order line the production line was made
     * for (Q7, Q10), measured as now - so a contract signed before the company changed carton is packed as signed, not
     * in the variant's new carton. A line whose order line names no carton (older data) falls back to the packing rule
     * chain of load planning, the variant's active carton. A SKU with no measured carton is absent. Advisory: the
     * producer packs to the line's units per carton.
     */
    private Map<String, PackagingSpec.CartonSpec> cartonSizes(ProductionOrder production) {
        Map<UUID, UUID> signed = new HashMap<>();
        orders.findById(new OrderId(production.salesOrderId())).ifPresent(order -> order.lines().stream()
                .filter(line -> line.uomConversionId() != null)
                .forEach(line -> signed.put(line.id(), line.uomConversionId())));
        Map<String, PackagingSpec.CartonSpec> sizes = new LinkedHashMap<>();
        List<PackagingRequest> unsigned = new ArrayList<>();
        for (ProductionOrder.Line line : production.lines()) {
            UUID unit = signed.get(line.orderLineId());
            if (unit == null) {
                unsigned.add(new PackagingRequest(new Sku(line.sku()), line.totalUnits()));
            } else {
                packaging.unitCarton(new Sku(line.sku()), unit)
                        .ifPresent(carton -> sizes.putIfAbsent(line.sku(), carton));
            }
        }
        // Every SKU of an order has its inventory item from the order's creation on (placing the order opens it, owner
        // decision Q5): no item is a data error, thrown rather than caught - caught inside the caller's transaction it
        // would mark it rollback-only.
        if (!unsigned.isEmpty()) {
            for (PackagingSpec spec : packaging.resolveAll(unsigned)) {
                if (spec.status() == PackagingSpec.Status.RESOLVED && spec.carton() != null) {
                    sizes.putIfAbsent(spec.sku(), spec.carton());
                }
            }
        }
        return sizes;
    }

    /**
     * The volume of every carton in cubic metres (three decimals), or null when a SKU's carton has no size. Measured by
     * the carton spec of inventory (BE1), the measure the warehouse capacity board counts what is coming by, so the m³
     * the warehouse manager is told are the m³ the board adds to its incoming column - not by the packing rule chain of
     * load planning ({@link #cartonSizes(ProductionOrder)}), which only advises the producer on the slip.
     *
     * @param cartonVolumes one carton of each SKU, m³ ({@code WarehouseOccupancy.cartonVolumesM3})
     */
    private static BigDecimal volume(ProductionOrder production, Map<String, BigDecimal> cartonVolumes) {
        BigDecimal volume = BigDecimal.ZERO;
        for (ProductionOrder.Line line : production.lines()) {
            BigDecimal carton = cartonVolumes.get(line.sku());
            if (carton == null) {
                return null;
            }
            volume = volume.add(carton.multiply(BigDecimal.valueOf(line.cartons())));
        }
        return volume.setScale(3, RoundingMode.HALF_UP);
    }

    private static String size(PackagingSpec.CartonSpec carton) {
        return carton == null ? null : "%d x %d x %d mm".formatted(carton.lengthMm(), carton.widthMm(),
                carton.heightMm());
    }

    private static String contact(Producer producer) {
        List<String> parts = new ArrayList<>();
        for (String part : new String[] {producer.contactName(), producer.contactPhone(), producer.email()}) {
            if (part != null && !part.isBlank()) {
                parts.add(part);
            }
        }
        return parts.isEmpty() ? null : String.join(" - ", parts);
    }

    /** A staff member's name as the slip prints it: an account named on a production order exists (its foreign key). */
    private static String person(StaffUser user) {
        return user.fullName() == null || user.fullName().isBlank() ? user.username() : user.fullName();
    }

    private static BusinessException invalidLink(String why) {
        return new BusinessException(ErrorCode.PRODUCTION_ORDER_LINK_INVALID, "This link is not valid: " + why);
    }
}
