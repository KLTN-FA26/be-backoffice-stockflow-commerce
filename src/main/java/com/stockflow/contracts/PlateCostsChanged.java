package com.stockflow.contracts;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Published by <b>order</b> when what plate sets cost moved: a plate price was saved and they took it, or the Sales
 * Manager corrected a cost by hand. The draft quotes charging these plates follow after the commit, in a transaction of
 * their own: a quote's row is locked before the plate locks everywhere else, so it is never asked for while they are
 * held. Facts only: the listener reads the costs as they are then, so a late or repeated delivery converges.
 *
 * @param plateSetIds the sets whose cost moved, never empty
 */
public record PlateCostsChanged(List<UUID> plateSetIds) {

    public PlateCostsChanged {
        plateSetIds = List.copyOf(Objects.requireNonNull(plateSetIds, "plateSetIds"));
        if (plateSetIds.isEmpty()) {
            throw new IllegalArgumentException("No plate set changed cost");
        }
    }
}
