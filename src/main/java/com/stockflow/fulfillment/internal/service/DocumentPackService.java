package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.fulfillment.internal.domain.DispatchLoad;
import com.stockflow.fulfillment.internal.domain.LoadStatus;
import com.stockflow.fulfillment.internal.entity.DispatchLoadJpaEntity;
import com.stockflow.fulfillment.internal.repository.DispatchLoadJpaRepository;
import com.stockflow.fulfillment.internal.repository.DispatchLoadStore;
import com.stockflow.order.api.OrderSummary;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.multipdf.PDFMergerUtility;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * <b>The vehicle's document pack</b> (kltn-docs 09 §4.2 steps 7-8, BR-18, BR-37; owner decisions XUAT-PACK-THUTU,
 * XUAT3-BG, XUAT4-INLAI 04/12/2026): ONE PDF the warehouse prints for a booked vehicle - a phiếu xuất kho (02-VT) per
 * order by order number, the manifest, a delivery note per shipment with a parcel on the vehicle by order number then
 * shipment code, then the loading sheet, one copy each - and the record that it was printed ({@link HandoverDocuments}):
 * who, when and the hash of what it says. The handover then ticks each of its documents and confirms
 * ({@link DispatchService#handOver}); a vehicle that changes after the print needs a new one.
 *
 * <p>Printed when the trip is {@code ASSIGNED} - a vehicle and a driver of the company, their plate and name copied onto
 * it (09 BR-23, XR-2) - or LOADING from before the change with its driver, plate and waybill number, and no carton
 * waiting for its label to be printed again; a PLANNED trip is {@code LOAD_NOT_ASSIGNED}; once DISPATCHED
 * it is a copy for whoever lost theirs, recorded the same and checked for nothing but a manifest.</p>
 *
 * <p>The paper is drawn with <b>no lock held</b> (it takes seconds: five kinds of document, each read and laid out);
 * the record is then written in a short transaction under the plan's and the load's row locks, which hashes the load
 * again and refuses ({@code 409 LOAD_DOCUMENTS_OUTDATED}) when it changed meanwhile - the dispatcher retries, nothing was
 * recorded for a paper that did not match.</p>
 *
 * <p>The pack's delivery note for a shipment lists only the cartons the plan placed on a vehicle: until the plan's first
 * handover a shipment may still hold the parcels it left behind, which become a shipment of their own then
 * ({@link LeftBehindParcels}) and are not on this paper.</p>
 */
@Service
public class DocumentPackService {

    private static final Logger log = LoggerFactory.getLogger(DocumentPackService.class);

    /** The PDF and the name it is offered under (ASCII). */
    public record Pdf(String fileName, byte[] content) {
    }

    /** What was read and found fit to print, in the first short transaction. */
    private record Prepared(HandoverDocuments.Contents contents, String hash, List<HandoverDocuments.Doc> docs) {
    }

    private final DispatchLoadJpaRepository loads;
    private final DispatchLoadStore store;
    private final PlanVehicles planVehicles;
    private final HandoverDocuments documents;
    private final IssueVoucherService vouchers;
    private final ManifestFiles manifests;
    private final DeliveryNoteService deliveryNotes;
    private final LoadingSheetService loadingSheets;
    private final TransactionOperations tx;
    private final Clock clock;

    @SuppressWarnings("java:S107")
    DocumentPackService(DispatchLoadJpaRepository loads, DispatchLoadStore store, PlanVehicles planVehicles,
                        HandoverDocuments documents, IssueVoucherService vouchers, ManifestFiles manifests,
                        DeliveryNoteService deliveryNotes, LoadingSheetService loadingSheets, TransactionOperations tx,
                        Clock clock) {
        this.loads = loads;
        this.store = store;
        this.planVehicles = planVehicles;
        this.documents = documents;
        this.vouchers = vouchers;
        this.manifests = manifests;
        this.deliveryNotes = deliveryNotes;
        this.loadingSheets = loadingSheets;
        this.tx = tx;
        this.clock = clock;
    }

    /**
     * Prints the pack of the vehicle and records it.
     *
     * @throws BusinessException {@code LOAD_NOT_FOUND}; {@code INVALID_LOAD_TRANSITION} (PLANNED, CANCELLED, or a load of
     *         no plan); {@code INVALID_LOAD_PLAN_TRANSITION} (the plan is not CONFIRMED); {@code LOAD_EMPTY};
     *         {@code LOAD_WAYBILL_MISSING}, {@code LOAD_DRIVER_MISSING}, {@code LOAD_PLATE_MISSING};
     *         {@code LABEL_REPRINT_NEEDED} ({@code details.labelCodes}); {@code LOAD_DOCUMENTS_OUTDATED} (the vehicle
     *         changed while the paper was drawn: retry)
     */
    public Pdf print(UUID loadId, CurrentUser actor) {
        Prepared prepared = tx.execute(status -> prepare(loadId));
        byte[] pack = draw(prepared, actor);
        DispatchLoadJpaEntity header = prepared.contents().header();
        tx.executeWithoutResult(status -> record(loadId, prepared, actor));
        return new Pdf("bo-chung-tu-ban-giao-%s.pdf".formatted(header.getCode()), pack);
    }

    /** Reads the vehicle and refuses what cannot be printed: the same facts the handover asks of it. */
    private Prepared prepare(UUID loadId) {
        DispatchLoadJpaEntity header = loads.findById(loadId)
                .orElseThrow(() -> new BusinessException(ErrorCode.LOAD_NOT_FOUND));
        WarehouseScope.requireWarehouse(header.getWarehouseId());
        DispatchLoad load = store.load(header);
        PlanVehicles.PlanOfLoad ctx = requirePrintable(header, load);
        HandoverDocuments.Contents contents = documents.contents(header, load, ctx);
        if (contents.shipments().isEmpty()) {
            throw new BusinessException(ErrorCode.LOAD_EMPTY,
                    "Load %s has no shipment on its manifest".formatted(load.code()));
        }
        if (load.status() != LoadStatus.DISPATCHED) {
            List<String> reprint = documents.labelsToReprint(contents);
            if (!reprint.isEmpty()) {
                throw new BusinessException(ErrorCode.LABEL_REPRINT_NEEDED, ("%d carton(s) on load %s have a label to "
                        + "print again: %s").formatted(reprint.size(), load.code(), String.join(", ", reprint)),
                        List.of(), Map.of("labelCodes", reprint));
            }
        }
        return new Prepared(contents, documents.hash(contents), documents.documents(contents));
    }

    /**
     * The statuses a pack is printed in, and the facts it needs: ASSIGNED (or LOADING of before). A vehicle that left
     * (DISPATCHED) prints a copy and needs only something on its manifest; PLANNED and CANCELLED have no pack (BR-37),
     * nor a trip back at its warehouse (COMPLETED, BR-55: the print records the status it was made in, and
     * {@code ck_dispatch_load_document_print_status} keeps to those that print).
     */
    private PlanVehicles.PlanOfLoad requirePrintable(DispatchLoadJpaEntity header, DispatchLoad load) {
        LoadStatus status = load.status();
        if (status == LoadStatus.PLANNED && header.getLoadPlanVehicleId() != null) {
            throw new BusinessException(ErrorCode.LOAD_NOT_ASSIGNED, ("Load %s is PLANNED: assign a vehicle and a driver "
                    + "before its handover documents are printed").formatted(load.code()));
        }
        if ((status != LoadStatus.ASSIGNED && status != LoadStatus.LOADING && status != LoadStatus.DISPATCHED)
                || header.getLoadPlanVehicleId() == null) {
            throw new BusinessException(ErrorCode.INVALID_LOAD_TRANSITION, ("Load %s is %s: the handover documents are "
                    + "printed for an assigned vehicle").formatted(load.code(), status));
        }
        PlanVehicles.PlanOfLoad ctx = planVehicles.read(header);
        if (status != LoadStatus.DISPATCHED) {
            PlanVehicles.requireConfirmed(ctx);
            load.requireHandoverFacts();
        }
        return ctx;
    }

    /** The pack as one PDF, its documents in the order the record lists them. */
    private byte[] draw(Prepared prepared, CurrentUser actor) {
        HandoverDocuments.Contents contents = prepared.contents();
        DispatchLoadJpaEntity header = contents.header();
        LocalDate today = LocalDate.ofInstant(clock.instant(), com.stockflow.common.document.DocumentFormats.VIETNAM);
        String printedBy = vouchers.nameOf(actor.userId());
        Map<UUID, OrderSummary> orders = contents.orders().stream()
                .collect(Collectors.toMap(OrderSummary::orderId, o -> o, (a, b) -> a));
        List<byte[]> parts = new ArrayList<>();
        for (HandoverDocuments.Doc doc : prepared.docs()) {
            switch (doc.kind()) {
                case HandoverDocuments.ISSUE_VOUCHER -> parts.add(vouchers.render(contents,
                        orders.get(UUID.fromString(doc.key().substring(doc.key().indexOf(':') + 1))), printedBy, today,
                        IssueVoucherService.mayPrice(actor)));
                case HandoverDocuments.MANIFEST -> parts.add(manifests.pdf(header.getId(), actor.userId()).content());
                case HandoverDocuments.DELIVERY_NOTE -> {
                    UUID shipmentId = UUID.fromString(doc.key().substring(doc.key().indexOf(':') + 1));
                    parts.add(deliveryNotes.deliveryNote(shipmentId, lpnsOf(contents, shipmentId)).content());
                }
                case HandoverDocuments.LOADING_SHEET -> parts.add(loadingSheets.loadingSheet(
                        contents.ctx().header().getId(), contents.ctx().vehicle().seq()).content());
                default -> throw new IllegalStateException("Unknown document " + doc);
            }
        }
        return merged(parts);
    }

    /** The LPNs of the cartons placed on this vehicle for the shipment: what its note in the pack lists. */
    private static Set<String> lpnsOf(HandoverDocuments.Contents contents, UUID shipmentId) {
        return contents.shipments().stream().filter(s -> s.shipment().getId().equals(shipmentId))
                .flatMap(s -> s.parcels().stream()).map(p -> p.getLpn()).filter(java.util.Objects::nonNull)
                .collect(Collectors.toSet());
    }

    /**
     * Writes the print under the plan's and the load's row locks, in that order (as every write to a vehicle), after
     * hashing the load again: what was drawn must be what is recorded.
     */
    private void record(UUID loadId, Prepared prepared, CurrentUser actor) {
        // A projection, not the entity: the row lock below must read the load fresh (as DispatchService does).
        DispatchLoadJpaRepository.LoadKey key = loads.findKeyById(loadId)
                .orElseThrow(() -> new BusinessException(ErrorCode.LOAD_NOT_FOUND));
        WarehouseScope.requireWarehouse(key.getWarehouseId());
        if (key.getLoadPlanVehicleId() == null) {
            throw new BusinessException(ErrorCode.INVALID_LOAD_TRANSITION,
                    "Load %s is no vehicle of a load plan".formatted(loadId));
        }
        PlanVehicles.PlanOfLoad ctx = planVehicles.lock(key.getLoadPlanVehicleId());
        DispatchLoadJpaEntity header = loads.lockById(loadId)
                .orElseThrow(() -> new BusinessException(ErrorCode.LOAD_NOT_FOUND));
        DispatchLoad load = store.load(header);
        requirePrintable(header, load);
        HandoverDocuments.Contents now = documents.contents(header, load, ctx);
        if (!documents.hash(now).equals(prepared.hash())) {
            throw new BusinessException(ErrorCode.LOAD_DOCUMENTS_OUTDATED, ("Load %s changed while its documents were "
                    + "being prepared: print them again").formatted(load.code()));
        }
        Instant at = clock.instant();
        documents.record(loadId, load.status(), prepared.hash(), actor.userId(), at, prepared.docs());
        log.info("Load {}: handover documents printed ({} document(s)){}", load.code(), prepared.docs().size(),
                load.status() == LoadStatus.DISPATCHED ? " - a copy after the handover" : "");
    }

    /** The parts one after another as one PDF, each whole. */
    private static byte[] merged(List<byte[]> parts) {
        try (PDDocument all = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDFMergerUtility merger = new PDFMergerUtility();
            for (byte[] part : parts) {
                try (PDDocument one = Loader.loadPDF(part)) {
                    merger.appendDocument(all, one);
                }
            }
            all.save(out);
            return out.toByteArray();
        } catch (IOException ex) {
            throw new UncheckedIOException("Could not join the handover documents", ex);
        }
    }
}
