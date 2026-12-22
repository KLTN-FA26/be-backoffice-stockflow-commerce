package com.stockflow.order.internal.domain;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/** Persistence port of what each warehouse prints. */
public interface WarehousePrintProfileRepository {

    /** What {@code warehouseId} prints; {@link WarehousePrintProfile#none} when nothing was declared for it. */
    default WarehousePrintProfile of(UUID warehouseId) {
        return of(java.util.List.of(warehouseId)).get(warehouseId);
    }

    /** What each of {@code warehouseIds} prints, by warehouse id, every one present; a fixed number of reads. */
    Map<UUID, WarehousePrintProfile> of(Collection<UUID> warehouseIds);

    /**
     * Writes a warehouse's first declaration, or the changes of one read before: the version it was read at must still be
     * the stored one.
     *
     * @throws com.stockflow.common.error.BusinessException {@code OPTIMISTIC_LOCK} when it changed meanwhile
     */
    WarehousePrintProfile save(WarehousePrintProfile profile);
}
