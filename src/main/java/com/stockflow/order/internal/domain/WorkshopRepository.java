package com.stockflow.order.internal.domain;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Persistence port of the workshops. Each read takes a fixed number of statements, print methods included. */
public interface WorkshopRepository {

    /**
     * What still counts on a workshop: nothing is refused on it, it is shown when the workshop is taken out of use.
     *
     * @param drafts    production orders drawn up for it and not sent: they cannot be sent while it is out of use
     * @param printing  production orders sent to it and not over: they go on
     * @param plateSets live plate sets it keeps
     */
    record Usage(long drafts, long printing, long plateSets) {
    }

    /**
     * The production orders sent to a workshop and not over, in cartons summed over their lines; each figure is what the
     * line of a production order shows.
     *
     * @param awaitingReceipt handed over to the warehouse and not counted in yet
     * @param remaining       still to be made
     */
    record Progress(long productionOrders, long cartons, long awaitingReceipt, long received, long remaining) {

        public static final Progress NONE = new Progress(0, 0, 0, 0, 0);
    }

    default Optional<Workshop> find(UUID id) {
        return Optional.ofNullable(findAll(List.of(id)).get(id));
    }

    /** Each of {@code ids} that exists, ACTIVE or not. */
    Map<UUID, Workshop> findAll(Collection<UUID> ids);

    /** The ACTIVE workshops of each of {@code warehouseIds}, by code; every warehouse present, one with none with an empty list. */
    Map<UUID, List<Workshop>> activeOf(Collection<UUID> warehouseIds);

    default List<Workshop> activeOf(UUID warehouseId) {
        return activeOf(List.of(warehouseId)).get(warehouseId);
    }

    /** The workshops of {@code warehouseId} in {@code status}, by code; null: any. */
    List<Workshop> search(UUID warehouseId, Workshop.Status status);

    Usage usageOf(UUID id);

    /** By workshop id; one with no production order sent and not over is absent. */
    Map<UUID, Progress> progress();

    /**
     * Writes a new workshop, or the changes of one read before: the version it was read at must still be the stored one.
     *
     * @throws com.stockflow.common.error.BusinessException {@code OPTIMISTIC_LOCK} when it changed meanwhile;
     *         {@code WORKSHOP_CODE_TAKEN}; {@code WORKSHOP_NAME_TAKEN}
     */
    Workshop save(Workshop workshop);
}
