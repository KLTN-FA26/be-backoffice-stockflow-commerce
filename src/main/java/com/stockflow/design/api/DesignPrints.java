package com.stockflow.design.api;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/**
 * What approved design snapshots are printed with, by snapshot id: a production order line names the snapshot it is
 * printed to, not a SKU, and its producer's capability, its slip and its producer's e-mail read the snapshot's print
 * facts (design-3d-print plan §3.6, §5.3). Read-only.
 */
public interface DesignPrints {

    /**
     * The print facts of each of {@code designSnapshotIds}, by id, in a fixed number of reads whatever the count (one
     * for the snapshots, one per distinct print method name). An unknown id is absent; empty in, empty out.
     */
    Map<UUID, DesignPrint> ofSnapshots(Collection<UUID> designSnapshotIds);
}
