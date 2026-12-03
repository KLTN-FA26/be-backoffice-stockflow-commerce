package com.stockflow.inventory.internal.service;

import com.stockflow.common.domain.Sku;
import com.stockflow.inventory.api.ReturnedCarton;
import com.stockflow.inventory.internal.domain.LocationDirectory;
import com.stockflow.inventory.internal.domain.LocationId;
import com.stockflow.inventory.internal.domain.ReturnedCartonOwnership;
import com.stockflow.inventory.internal.domain.StockMovementLog;
import com.stockflow.inventory.internal.domain.StockPackage;
import com.stockflow.inventory.internal.domain.StockPackageId;
import com.stockflow.inventory.internal.domain.StockPackageRepository;
import com.stockflow.inventory.internal.domain.StockPackageStatus;
import com.stockflow.inventory.internal.domain.StockStatus;
import com.stockflow.inventory.internal.repository.InventoryPolicyRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Owner decision Q1 (2026-11-26): a carton row is its catalogue variant's and every SKU of the variant shares it, so a
 * carton that comes back is the SKU of its own item - a customer's SKU - never asked of its carton row, which belongs to
 * no single SKU.
 */
class CartonReturnServiceTest {

    private static final String LPN = "LPN-20261109-000001";
    private static final Instant NOW = Instant.parse("2026-11-20T03:00:00Z");

    private final StockPackageRepository stockPackages = mock(StockPackageRepository.class);
    private final ReturnedCartonOwnership ownership = mock(ReturnedCartonOwnership.class);
    private final StockPackageContents contents = mock(StockPackageContents.class);
    private final LocationDirectory locations = mock(LocationDirectory.class);
    private final StockMovementLog ledger = mock(StockMovementLog.class);
    private final CartonReturnService returns = new CartonReturnService(stockPackages, contents,
            mock(InventoryPolicyRepository.class), locations, ledger, ownership);

    private static StockPackage consumed(String lpn) {
        return new StockPackage(new StockPackageId(UUID.randomUUID()), lpn, new Sku("CUP-12OZ-MOC"),
                UUID.randomUUID(), UUID.randomUUID(), 24, NOW, new LocationId("WH1-DOCK"), StockPackageStatus.CONSUMED,
                null, UUID.randomUUID(), "LOT-1", NOW, UUID.randomUUID(), NOW, List.of(), 0L);
    }

    @Test
    @DisplayName("many cartons at once: LPNs normalised and named once, opened state by carton, ownership by LPN, an "
            + "unknown LPN absent - what the return receipt's candidates are classified by")
    void findAllReadsEveryCartonsState() {
        StockPackage plain = consumed("LPN-20261109-000001");
        StockPackage opened = consumed("LPN-20261109-000002");
        StockPackage held = consumed("LPN-20261109-000003");
        List<String> asked = List.of(plain.lpn(), opened.lpn(), held.lpn(), "LPN-20261109-000009");
        when(stockPackages.findByLpns(asked)).thenReturn(List.of(plain, opened, held));
        when(stockPackages.returnOpenedAtOf(List.of(plain.id(), opened.id(), held.id())))
                .thenReturn(Map.of(opened.id(), NOW));
        when(ownership.ofLpns(List.of(plain.lpn(), opened.lpn(), held.lpn())))
                .thenReturn(Map.of(held.lpn(), ReturnedCartonOwnership.Ownership.CUSTOMER_HELD));

        List<ReturnedCarton> found = returns.findAll(List.of(" lpn-20261109-000001", plain.lpn(), opened.lpn(),
                held.lpn(), "LPN-20261109-000009", " "));

        assertThat(found).extracting(ReturnedCarton::lpn).containsExactly(plain.lpn(), opened.lpn(), held.lpn());
        assertThat(found.get(0).returnOpenedAt()).isNull();
        assertThat(found.get(0).customersGoods()).isFalse();
        assertThat(found.get(1).returnOpenedAt()).isEqualTo(NOW);
        assertThat(found.get(2).customersGoods()).isTrue();
        assertThat(found).allSatisfy(c -> assertThat(c.status()).isEqualTo("CONSUMED"));
    }

    @Test
    @DisplayName("no LPN worth looking up reads nothing")
    void findAllOfNothing() {
        assertThat(returns.findAll(List.of(" ", ""))).isEmpty();
        verifyNoInteractions(stockPackages, ownership);
    }

    @Test
    @DisplayName("a carton looked up on a return names its own SKU, the customer's, not its variant's carton row")
    void foundCartonNamesItsOwnSku() {
        StockPackage carton = new StockPackage(new StockPackageId(UUID.randomUUID()), LPN, new Sku("CUP-12OZ-MOC"),
                UUID.randomUUID(), UUID.randomUUID(), 24, NOW, new LocationId("WH1-QC01"), StockPackageStatus.IN_STOCK,
                StockStatus.QUARANTINE, UUID.randomUUID(), "LOT-1", NOW, UUID.randomUUID(), null, List.of(), 0L);
        when(stockPackages.findByLpns(List.of(LPN))).thenReturn(List.of(carton));

        ReturnedCarton found = returns.find(LPN).orElseThrow();

        assertThat(found.sku()).isEqualTo("CUP-12OZ-MOC");
    }

    // ------------------------------------------------------------------ WF-05 redelivery (team decision 2026-12-02)

    private static final String DSP = "WH1-DSP01";
    private static final UUID RECEIPT = UUID.randomUUID();
    private static final UUID ORDER = UUID.randomUUID();

    private static StockPackage availableAt(StockPackage carton, String code) {
        return new StockPackage(carton.id(), carton.lpn(), carton.sku(), UUID.randomUUID(), UUID.randomUUID(), 24, NOW,
                new LocationId(code), StockPackageStatus.IN_STOCK, StockStatus.AVAILABLE, UUID.randomUUID(), "LOT-1",
                NOW, null, null, List.of(), 0L);
    }

    @Test
    @DisplayName("scenario 5: a carrier's return for a reason Sales decide goes back, AVAILABLE, to the dispatch area "
            + "each carton left from - one RECEIPT line naming the order; nothing to put away (2026-12-03)")
    void backToTheDispatchAreaItLeftFrom() {
        StockPackage carton = consumed(LPN);
        when(stockPackages.findByLpns(List.of(LPN))).thenReturn(List.of(carton));
        when(locations.stateOf(new LocationId(DSP))).thenReturn(LocationDirectory.LocationState.USABLE);
        when(locations.isDispatchArea(new LocationId(DSP))).thenReturn(true);
        when(ownership.of(carton.id())).thenReturn(java.util.Optional.empty());
        when(contents.returnIntoDispatch(carton.id(), new LocationId(DSP))).thenReturn(availableAt(carton, DSP));

        List<ReturnedCarton> back = returns.receive(com.stockflow.inventory.api.ReceiveReturnedCartonsCommand
                .toDispatchOrigins(RECEIPT, ORDER, List.of(LPN), UUID.randomUUID(), NOW, java.util.Set.of(),
                        Map.of(LPN, DSP)));

        assertThat(back).singleElement().satisfies(c -> {
            assertThat(c.locationCode()).isEqualTo(DSP);
            assertThat(c.status()).isEqualTo("IN_STOCK");
        });
        org.mockito.ArgumentCaptor<com.stockflow.inventory.internal.domain.StockMovement> line =
                org.mockito.ArgumentCaptor.forClass(com.stockflow.inventory.internal.domain.StockMovement.class);
        org.mockito.Mockito.verify(ledger).append(line.capture());
        assertThat(line.getValue().to()).isEqualTo(new LocationId(DSP));
        assertThat(line.getValue().toStatus()).isEqualTo(StockStatus.AVAILABLE);
        org.mockito.Mockito.verify(contents, org.mockito.Mockito.never()).returnIntoQuarantine(any(), any());
    }

    private static final String QC = "WH1-QC01";

    private static StockPackage quarantinedAt(StockPackage carton, String code) {
        return new StockPackage(carton.id(), carton.lpn(), carton.sku(), UUID.randomUUID(), UUID.randomUUID(), 24, NOW,
                new LocationId(code), StockPackageStatus.IN_STOCK, StockStatus.QUARANTINE, UUID.randomUUID(), "LOT-1",
                NOW, null, null, List.of(), 0L);
    }

    @Test
    @DisplayName("2026-12-03: on the same return, a carton the warehouse found damaged goes into the quarantine area "
            + "chosen for it, QUARANTINE; the others back to their dispatch area, AVAILABLE")
    void aDamagedCartonGoesIntoQuarantine() {
        StockPackage sound = consumed(LPN);
        StockPackage damaged = consumed("LPN-20261109-000002");
        when(stockPackages.findByLpns(List.of(LPN, damaged.lpn()))).thenReturn(List.of(sound, damaged));
        when(locations.stateOf(any())).thenReturn(LocationDirectory.LocationState.USABLE);
        when(locations.isDispatchArea(new LocationId(DSP))).thenReturn(true);
        when(locations.isQuarantineArea(new LocationId(QC))).thenReturn(true);
        when(ownership.of(any())).thenReturn(java.util.Optional.empty());
        when(contents.returnIntoDispatch(sound.id(), new LocationId(DSP))).thenReturn(availableAt(sound, DSP));
        when(contents.returnIntoQuarantine(damaged.id(), new LocationId(QC))).thenReturn(quarantinedAt(damaged, QC));

        List<ReturnedCarton> back = returns.receive(com.stockflow.inventory.api.ReceiveReturnedCartonsCommand
                .toDispatchOrigins(RECEIPT, ORDER, List.of(LPN, damaged.lpn()), UUID.randomUUID(), NOW,
                        java.util.Set.of(), Map.of(LPN, DSP), Map.of(damaged.lpn(), QC)));

        assertThat(back).extracting(ReturnedCarton::locationCode).containsExactly(DSP, QC);
        org.mockito.ArgumentCaptor<com.stockflow.inventory.internal.domain.StockMovement> lines =
                org.mockito.ArgumentCaptor.forClass(com.stockflow.inventory.internal.domain.StockMovement.class);
        org.mockito.Mockito.verify(ledger, org.mockito.Mockito.times(2)).append(lines.capture());
        assertThat(lines.getAllValues()).extracting(com.stockflow.inventory.internal.domain.StockMovement::toStatus)
                .containsExactly(StockStatus.AVAILABLE, StockStatus.QUARANTINE);
    }

    @Test
    @DisplayName("2026-12-03: Sales terminated - each carton still waiting, free, at the dispatch area goes into its "
            + "warehouse's quarantine area; a warehouse with none keeps it there")
    void terminatedGoodsGoIntoQuarantine() {
        OwnReturnedCartons own = mock(OwnReturnedCartons.class);
        StockOperations operations = mock(StockOperations.class);
        returns.ownReturned(own);
        returns.operations(operations);
        UUID manager = UUID.randomUUID();
        StockPackage waiting = availableAt(consumed(LPN), DSP);
        StockPackage elsewhere = availableAt(consumed("LPN-20261109-000003"), "WH2-DSP01");
        when(own.lpnsAtDispatch(ORDER, List.of(LPN, elsewhere.lpn(), "LPN-HELD")))
                .thenReturn(java.util.Set.of(LPN, elsewhere.lpn()));
        when(stockPackages.findByLpn(LPN)).thenReturn(java.util.Optional.of(waiting));
        when(stockPackages.findByLpn(elsewhere.lpn())).thenReturn(java.util.Optional.of(elsewhere));
        when(locations.quarantineArea("WH1")).thenReturn(java.util.Optional.of(QC));
        when(locations.quarantineArea("WH2")).thenReturn(java.util.Optional.empty());

        assertThat(returns.quarantineAtDispatch(ORDER, List.of(LPN, elsewhere.lpn(), "LPN-HELD"), manager))
                .containsExactly(LPN);

        org.mockito.Mockito.verify(operations).quarantine(LPN, QC, CartonReturnService.NOT_DELIVERED_AGAIN, manager);
        org.mockito.Mockito.verifyNoMoreInteractions(operations);
    }

    @Test
    @DisplayName("scenario 6: a carton whose dispatch area nothing recorded is refused - never put into quarantine "
            + "instead")
    void unknownOriginRefused() {
        StockPackage carton = consumed(LPN);
        StockPackage other = consumed("LPN-20261109-000002");
        when(stockPackages.findByLpns(List.of(LPN, other.lpn()))).thenReturn(List.of(carton, other));
        when(locations.stateOf(new LocationId(DSP))).thenReturn(LocationDirectory.LocationState.USABLE);
        when(locations.isDispatchArea(new LocationId(DSP))).thenReturn(true);

        assertThat(InventoryFixtures.codeOf(() -> returns.receive(com.stockflow.inventory.api
                .ReceiveReturnedCartonsCommand.toDispatchOrigins(RECEIPT, ORDER, List.of(LPN, other.lpn()),
                        UUID.randomUUID(), NOW, java.util.Set.of(), Map.of(LPN, DSP)))))
                .isEqualTo(com.stockflow.common.error.ErrorCode.RETURN_DISPATCH_ORIGIN_UNKNOWN);
        verifyNoInteractions(contents, ledger);
    }

    @Test
    @DisplayName("an origin that is no longer a dispatch area, or cannot take stock, is refused the same way")
    void unusableOriginRefused() {
        when(locations.stateOf(new LocationId(DSP))).thenReturn(LocationDirectory.LocationState.UNUSABLE);

        assertThat(InventoryFixtures.codeOf(() -> returns.receive(com.stockflow.inventory.api
                .ReceiveReturnedCartonsCommand.toDispatchOrigins(RECEIPT, ORDER, List.of(LPN), UUID.randomUUID(), NOW,
                        java.util.Set.of(), Map.of(LPN, DSP)))))
                .isEqualTo(com.stockflow.common.error.ErrorCode.RETURN_DISPATCH_ORIGIN_UNKNOWN);
        verifyNoInteractions(contents, ledger);
    }
}
