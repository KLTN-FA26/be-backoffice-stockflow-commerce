package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.PermissionCode;
import com.stockflow.common.security.Role;
import com.stockflow.common.storage.FileTransfers;
import com.stockflow.common.storage.PreparedFiles;
import com.stockflow.common.storage.StagedUploads;
import com.stockflow.common.storage.StoredFile;
import com.stockflow.common.storage.UploadSlotRequest;
import com.stockflow.fulfillment.internal.domain.ShipmentStatus;
import com.stockflow.fulfillment.internal.entity.DeliveryOutcomeCorrectionFileJpaEntity;
import com.stockflow.fulfillment.internal.entity.DeliveryOutcomeCorrectionJpaEntity;
import com.stockflow.fulfillment.internal.entity.ShipmentPodFileJpaEntity;
import com.stockflow.fulfillment.internal.repository.DeliveryOutcomeCorrectionFileJpaRepository;
import com.stockflow.fulfillment.internal.repository.DeliveryOutcomeCorrectionJpaRepository;
import com.stockflow.fulfillment.internal.repository.ShipmentJpaRepository;
import com.stockflow.fulfillment.internal.repository.ShipmentPodFileJpaRepository;
import com.stockflow.identity.api.IdentityService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.TransactionOperations;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Every delivery outcome a person sets comes with 1-5 PDFs or images (decision 2026-12-04, kltn-docs 09 §4.3 steps 2
 * and 5): which outcomes need them, the limits, and where the files are kept.
 */
class DeliveryOutcomeEvidenceTest {

    private static final Instant NOW = Instant.parse("2026-12-04T08:00:00Z");
    private static final UUID SHIPMENT = UUID.randomUUID();

    private final Shipments shipments = mock(Shipments.class);
    private final ShipmentJpaRepository shipmentRows = mock(ShipmentJpaRepository.class);
    private final ShipmentPodFileJpaRepository proofs = mock(ShipmentPodFileJpaRepository.class);
    private final DeliveryOutcomeCorrectionJpaRepository corrections = mock(DeliveryOutcomeCorrectionJpaRepository.class);
    private final DeliveryOutcomeCorrectionFileJpaRepository correctionFiles =
            mock(DeliveryOutcomeCorrectionFileJpaRepository.class);
    private final StagedUploads staged = mock(StagedUploads.class);
    private final DeliveryOutcomeEvidence evidence = new DeliveryOutcomeEvidence(shipments, shipmentRows, proofs,
            corrections, correctionFiles, mock(FileTransfers.class), staged, TransactionOperations.withoutTransaction(),
            mock(IdentityService.class), Clock.fixed(NOW, ZoneOffset.UTC));
    private final CurrentUser actor = new CurrentUser(UUID.randomUUID(), "quanly.bd", Set.of(Role.WAREHOUSE_MANAGER),
            Set.of(PermissionCode.of(FulfillmentPermissions.DELIVERY_OUTCOMES, Action.APPROVE)), DataScope.ALL,
            Set.of(), Set.of());

    private static Shipments.Outcome delivered() {
        return new Shipments.Outcome("DELIVERED", null, null);
    }

    private static List<UUID> uploads(int n) {
        return IntStream.range(0, n).mapToObj(i -> UUID.randomUUID()).toList();
    }

    private static void assertInvalid(Runnable call) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(BusinessException.class,
                ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED));
    }

    /** Files the browser uploaded and the storage layer accepted, as {@code StagedUploads.accept} hands them over. */
    private PreparedFiles accepted(String... contentTypes) {
        PreparedFiles prepared = mock(PreparedFiles.class);
        List<PreparedFiles.PreparedFile> files = new ArrayList<>();
        for (int i = 0; i < contentTypes.length; i++) {
            files.add(new PreparedFiles.PreparedFile(new StoredFile("documents/2026/12/04/pod-" + i,
                    "bien-ban-" + i, contentTypes[i], 1_000L + i, NOW), "sha" + i));
        }
        when(prepared.files()).thenReturn(files);
        when(staged.accept(any(), any(), any())).thenReturn(prepared);
        when(staged.keyOf(any(), any(), any())).thenReturn(Optional.empty());
        return prepared;
    }

    @Test
    @DisplayName("a delivery without a file, with more than five, or naming one twice is refused before anything is "
            + "recorded")
    void aDeliveryTakesOneToFiveFiles() {
        assertInvalid(() -> evidence.recordOutcome(SHIPMENT, delivered(), List.of(), actor));
        assertInvalid(() -> evidence.recordOutcome(SHIPMENT, delivered(), null, actor));
        assertInvalid(() -> evidence.recordOutcome(SHIPMENT, delivered(), uploads(6), actor));
        UUID once = UUID.randomUUID();
        assertInvalid(() -> evidence.recordOutcome(SHIPMENT, delivered(), List.of(once, once), actor));

        verifyNoInteractions(shipments, staged, proofs);
    }

    @Test
    @DisplayName("a failed delivery and a return are recorded without files, and refuse any")
    void otherOutcomesTakeNoFile() {
        Shipments.Outcome failed = new Shipments.Outcome("DELIVERY_FAILED", "CUSTOMER_ABSENT", null);
        assertInvalid(() -> evidence.recordOutcome(SHIPMENT, failed, uploads(1), actor));
        verifyNoInteractions(shipments);

        evidence.recordOutcome(SHIPMENT, failed, List.of(), actor);
        evidence.recordOutcome(SHIPMENT, new Shipments.Outcome("RETURNED", null, null), null, actor);

        verify(shipments, times(2)).recordOutcome(eq(SHIPMENT), any(), eq(actor));
        verifyNoInteractions(staged, proofs);
    }

    @Test
    @DisplayName("a delivery keeps every file as a proof of delivery in the transaction that records it")
    void aDeliveryKeepsItsFilesAsProofs() {
        PreparedFiles prepared = accepted("image/jpeg", "application/pdf");

        evidence.recordOutcome(SHIPMENT, delivered(), uploads(2), actor);

        verify(shipments).recordOutcome(eq(SHIPMENT), any(), eq(actor));
        ArgumentCaptor<ShipmentPodFileJpaEntity> kept = ArgumentCaptor.forClass(ShipmentPodFileJpaEntity.class);
        verify(proofs, times(2)).save(kept.capture());
        assertThat(kept.getAllValues()).allSatisfy(f -> {
            assertThat(f.getShipmentId()).isEqualTo(SHIPMENT);
            assertThat(f.getUploadedBy()).isEqualTo(actor.userId());
            assertThat(f.getCorrectionId()).isNull();
        });
        verify(prepared).adopt();
    }

    @Test
    @DisplayName("a Word or Excel file is not evidence: refused before the outcome is recorded, the stored copy dropped")
    void onlyPdfsAndImages() {
        PreparedFiles prepared = accepted("image/png",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");

        assertInvalid(() -> evidence.recordOutcome(SHIPMENT, delivered(), uploads(2), actor));

        verify(prepared).close();
        verify(shipments, never()).recordOutcome(any(), any(), any());
        verify(proofs, never()).save(any());
    }

    @Test
    @DisplayName("the same files sent again after the delivery committed answer with the shipment, attaching nothing")
    void aReplayAttachesNothingTwice() {
        List<UUID> files = uploads(1);
        when(staged.keyOf(any(), eq(actor.userId()), eq(files.getFirst()))).thenReturn(Optional.of("documents/k"));
        when(shipmentRows.findById(SHIPMENT)).thenReturn(Optional.of(FulfillmentFixtures.rowIn(
                ShipmentStatus.DELIVERED)));
        when(proofs.findByStorageKeyAndShipmentId("documents/k", SHIPMENT)).thenReturn(Optional.of(
                mock(ShipmentPodFileJpaEntity.class)));

        evidence.recordOutcome(SHIPMENT, delivered(), files, actor);

        verify(shipments).get(SHIPMENT);
        verify(shipments, never()).recordOutcome(any(), any(), any());
        verify(staged, never()).accept(any(), any(), any());
    }

    @Test
    @DisplayName("every correction takes files too, in both directions")
    void aCorrectionTakesFiles() {
        assertInvalid(() -> evidence.correctOutcome(SHIPMENT, new Shipments.Correction("DELIVERED", null, null,
                "hãng báo nhầm"), List.of(), actor));
        assertInvalid(() -> evidence.correctOutcome(SHIPMENT, new Shipments.Correction("DELIVERY_FAILED",
                "CUSTOMER_ABSENT", null, "khách chưa nhận"), null, actor));
        verifyNoInteractions(shipments);
    }

    @Test
    @DisplayName("corrected to delivered, the files are proofs of delivery naming the correction written under the "
            + "same id")
    void aCorrectionToDeliveredKeepsProofs() {
        accepted("image/jpeg");
        ArgumentCaptor<Shipments.Correction> asked = ArgumentCaptor.forClass(Shipments.Correction.class);
        DeliveryOutcomeCorrectionJpaEntity made = mock(DeliveryOutcomeCorrectionJpaEntity.class);
        when(made.getToStatus()).thenReturn("DELIVERED");
        when(corrections.findById(any())).thenReturn(Optional.of(made));

        evidence.correctOutcome(SHIPMENT, new Shipments.Correction("DELIVERED", null, null, "hãng báo nhầm"),
                uploads(1), actor);

        verify(shipments).correctOutcome(eq(SHIPMENT), asked.capture(), eq(actor));
        UUID correctionId = asked.getValue().correctionId();
        assertThat(correctionId).isNotNull();
        ArgumentCaptor<ShipmentPodFileJpaEntity> kept = ArgumentCaptor.forClass(ShipmentPodFileJpaEntity.class);
        verify(proofs).save(kept.capture());
        assertThat(kept.getValue().getCorrectionId()).isEqualTo(correctionId);
        verify(correctionFiles, never()).save(any());
    }

    @Test
    @DisplayName("corrected to a failure, the files are kept with the correction, not as proofs of delivery")
    void aCorrectionToFailedKeepsItsOwnFiles() {
        accepted("application/pdf", "image/heic");
        DeliveryOutcomeCorrectionJpaEntity made = mock(DeliveryOutcomeCorrectionJpaEntity.class);
        when(made.getToStatus()).thenReturn("DELIVERY_FAILED");
        when(corrections.findById(any())).thenReturn(Optional.of(made));

        evidence.correctOutcome(SHIPMENT, new Shipments.Correction("DELIVERY_FAILED", "CUSTOMER_ABSENT", null,
                "khách báo chưa nhận"), uploads(2), actor);

        ArgumentCaptor<DeliveryOutcomeCorrectionFileJpaEntity> kept =
                ArgumentCaptor.forClass(DeliveryOutcomeCorrectionFileJpaEntity.class);
        verify(correctionFiles, times(2)).save(kept.capture());
        assertThat(kept.getAllValues()).extracting(DeliveryOutcomeCorrectionFileJpaEntity::getContentType)
                .containsExactly("application/pdf", "image/heic");
        verify(proofs, never()).save(any());
    }

    @Test
    @DisplayName("a correction that changed nothing writes no row, so no file is kept")
    void aCorrectionThatChangedNothingKeepsNoFile() {
        PreparedFiles prepared = accepted("image/jpeg");
        when(corrections.findById(any())).thenReturn(Optional.empty());

        evidence.correctOutcome(SHIPMENT, new Shipments.Correction("DELIVERED", null, null, "x"), uploads(1), actor);

        verify(proofs, never()).save(any());
        verify(correctionFiles, never()).save(any());
        verify(prepared, never()).adopt();
    }

    @Test
    @DisplayName("files are uploaded once the shipment left: not while it waits for dispatch, nor after it came back")
    void uploadsOnlyOnceItLeft() {
        UploadSlotRequest request = mock(UploadSlotRequest.class);
        for (ShipmentStatus status : List.of(ShipmentStatus.READY_TO_DISPATCH, ShipmentStatus.RETURNED,
                ShipmentStatus.CANCELLED)) {
            when(shipmentRows.findById(SHIPMENT)).thenReturn(Optional.of(FulfillmentFixtures.rowIn(status)));
            assertThatThrownBy(() -> evidence.beginUpload(SHIPMENT, request, actor.userId()))
                    .isInstanceOfSatisfying(BusinessException.class,
                            ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.SHIPMENT_STATE_CONFLICT));
        }
        for (ShipmentStatus status : List.of(ShipmentStatus.HANDED_OVER, ShipmentStatus.DELIVERY_FAILED,
                ShipmentStatus.DELIVERED)) {
            when(shipmentRows.findById(SHIPMENT)).thenReturn(Optional.of(FulfillmentFixtures.rowIn(status)));
            evidence.beginUpload(SHIPMENT, request, actor.userId());
        }
        verify(staged, times(3)).begin(any(), eq(actor.userId()), eq(request));
    }
}
