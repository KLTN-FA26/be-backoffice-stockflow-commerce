package com.stockflow.fulfillment.internal.controller.dto;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * One stop of a pick task's route on the warehouse map (issue #410's walking line, for picking).
 *
 * @param sequence     its place in the walk, from 1
 * @param x            where the picker stands, in metres on the map ({@code y} too); null when the map cannot place it
 * @param path         the line to walk to it, round shelves, walls and closed doors: from where the picker is for the
 *                     first stop, else from the stop before; null when none can be drawn - draw the straight segment
 * @param lineIds      the open pick lines whose cartons are at this location
 */
public record PickRouteStopResponse(int sequence, String locationCode, BigDecimal x, BigDecimal y, List<Point> path,
                                    List<UUID> lineIds) {

    /** A point of the map, in metres. */
    public record Point(BigDecimal x, BigDecimal y) {
    }
}
