package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.common.storage.DownloadLink;
import com.stockflow.common.storage.FileTransfers;
import com.stockflow.fulfillment.internal.entity.DispatchLoadJpaEntity;
import com.stockflow.fulfillment.internal.entity.LoadWaybillFileJpaEntity;
import com.stockflow.fulfillment.internal.repository.DispatchLoadJpaRepository;
import com.stockflow.fulfillment.internal.repository.LoadWaybillFileJpaRepository;
import com.stockflow.identity.api.IdentityService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The carrier's waybill documents kept with a trip of before (3-2; kltn-docs 09 §4.4, BR-28), read-only: since XR-2
 * (10/12/2026) vehicles are the company's own and nothing is booked or attached any more (09 §4.4 "Không còn ... đính
 * kèm file vận đơn"); the files already kept are listed and saved, as the trip is read. Customers never see them.
 */
@Service
@Transactional(readOnly = true)
public class LoadWaybillFiles {

    /**
     * A file as a load lists it; the bytes come from {@link #downloadLink}.
     *
     * @param uploadedByName the display name of {@code uploadedBy}; null if unknown
     */
    public record WaybillFile(UUID id, UUID loadId, String fileName, String contentType, long sizeBytes,
                              UUID uploadedBy, Instant uploadedAt, String uploadedByName) {
    }

    private final DispatchLoadJpaRepository loads;
    private final LoadWaybillFileJpaRepository files;
    private final FileTransfers transfers;
    private final IdentityService identities;

    public LoadWaybillFiles(DispatchLoadJpaRepository loads, LoadWaybillFileJpaRepository files,
                            FileTransfers transfers, IdentityService identities) {
        this.identities = identities;
        this.loads = loads;
        this.files = files;
        this.transfers = transfers;
    }

    public List<WaybillFile> list(UUID loadId) {
        requireLoad(loadId);
        List<LoadWaybillFileJpaEntity> kept = files.findByLoadIdOrderByUploadedAtAscIdAsc(loadId);
        Map<UUID, String> names = identities.displayNames(kept.stream().map(LoadWaybillFileJpaEntity::getUploadedBy)
                .filter(java.util.Objects::nonNull).distinct().toList());
        return kept.stream().map(f -> view(f, f.getUploadedBy() == null ? null : names.get(f.getUploadedBy())))
                .toList();
    }

    /** A link saving the file under its name; audited, as a carrier's document leaves the system. */
    @Auditable(action = AuditAction.EXPORT, resourceType = "load-waybill-file", resourceId = "#fileId",
            details = "{loadId: #loadId}")
    public DownloadLink downloadLink(UUID loadId, UUID fileId) {
        requireLoad(loadId);
        LoadWaybillFileJpaEntity found = files.findByIdAndLoadId(fileId, loadId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "No waybill file " + fileId));
        return transfers.downloadLink(found.getStorageKey(), found.getFileName());
    }

    private DispatchLoadJpaEntity requireLoad(UUID loadId) {
        DispatchLoadJpaEntity load = loads.findById(loadId)
                .orElseThrow(() -> new BusinessException(ErrorCode.LOAD_NOT_FOUND));
        WarehouseScope.requireWarehouse(load.getWarehouseId());
        return load;
    }

    private static WaybillFile view(LoadWaybillFileJpaEntity f, String uploadedByName) {
        return new WaybillFile(f.getId(), f.getLoadId(), f.getFileName(), f.getContentType(), f.getSizeBytes(),
                f.getUploadedBy(), f.getUploadedAt(), uploadedByName);
    }
}
