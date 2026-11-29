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
    private final CartonReturnService returns = new CartonReturnService(stockPackages,
            mock(StockPackageContents.class), mock(InventoryPolicyRepository.class), mock(LocationDirectory.class),
            mock(StockMovementLog.class), ownership);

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
}
